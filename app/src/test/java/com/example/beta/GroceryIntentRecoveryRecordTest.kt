package com.example.beta

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GroceryIntentRecoveryRecordTest {
    @Test fun wholeMessageKindSurvivesRestorationAndRejectsPartialCurrentSource() {
        val record = GroceryIntentRecoveryRecord.begin("milk\napples")
        val full = GroceryIntentReviewV2Quote(record.instruction, 0, record.instruction.length)
        val dirty = requireNotNull(record.withDirty(full, "fresh milk\napples", GroceryIntentEditKind.WHOLE_MESSAGE))
        val restored = GroceryIntentRecoveryRecord.restore(dirty.requestId, dirty.originalInstruction,
            dirty.instruction, dirty.revision, dirty.mutationGeneration, dirty.changedRanges, dirty.dirty)
        assertEquals(dirty, restored)
        assertEquals(GroceryIntentEditKind.WHOLE_MESSAGE, restored!!.dirty!!.kind)
        val partial = GroceryIntentRecoveryRecord.PendingEdit(GroceryIntentReviewV2Quote("milk", 0, 4), "tea", GroceryIntentEditKind.WHOLE_MESSAGE)
        assertNull(GroceryIntentRecoveryRecord.restore(record.requestId, record.originalInstruction,
            record.instruction, 0, 1, emptyList(), partial))
        assertEquals(GroceryIntentEditKind.PHRASE, GroceryIntentRecoveryRecord.PendingEdit(full, "tea").kind)
    }
    private fun quote(text: String, value: String, occurrence: Int = 0): GroceryIntentReviewV2Quote {
        var start = -1
        var from = 0
        repeat(occurrence + 1) {
            start = text.indexOf(value, from)
            require(start >= 0)
            from = start + value.length
        }
        return GroceryIntentReviewV2Quote(value, start, start + value.length)
    }

    @Test fun beginAndDirtyBufferKeepLineageAndPermitEmptyUncommittedText() {
        val record = GroceryIntentRecoveryRecord.begin("2 rice and milk")
        val source = quote(record.instruction, "rice")
        val pending = requireNotNull(record.withDirty(source, ""))

        assertTrue(record.requestId.isNotBlank())
        assertEquals(record.originalInstruction, record.instruction)
        assertEquals(0, record.revision)
        assertEquals(0L, record.mutationGeneration)
        assertEquals(1L, pending.mutationGeneration)
        assertEquals(record.requestId, pending.requestId)
        assertEquals(record.originalInstruction, pending.originalInstruction)
        assertEquals(record.instruction, pending.instruction)
        assertEquals(0, pending.revision)
        assertEquals(source, pending.dirty?.quote)
        assertEquals("", pending.dirty?.text)
        assertNull(pending.commitDirty())
        assertEquals("GroceryIntentRecoveryRecord(revision=0, <redacted>)", record.toString())
        assertFalse(pending.dirty.toString().contains("rice"))
    }

    @Test fun cancelThenReopenSameBufferHasNewGenerationAndCannotAba() {
        val original = GroceryIntentRecoveryRecord.begin("rice and milk")
        val quote = quote(original.instruction, "rice")
        val firstDirty = requireNotNull(original.withDirty(quote, "oats"))
        val cancelled = requireNotNull(firstDirty.withoutDirty())
        val reopened = requireNotNull(cancelled.withDirty(quote, "oats"))

        assertEquals(0, cancelled.revision)
        assertEquals(original.instruction, cancelled.instruction)
        assertNull(cancelled.dirty)
        assertEquals(2L, cancelled.mutationGeneration)
        assertEquals(3L, reopened.mutationGeneration)
        assertNotEquals(firstDirty, reopened)
        assertFalse(firstDirty.acceptsSuccessor(reopened))
    }

    @Test fun eachDirtyCancelAndCommitCheckpointIsAnExactSuccessor() {
        val original = GroceryIntentRecoveryRecord.begin("rice and milk")
        val quote = quote(original.instruction, "rice")
        val dirty = requireNotNull(original.withDirty(quote, "oats"))
        val cancelled = requireNotNull(dirty.withoutDirty())
        val reopened = requireNotNull(cancelled.withDirty(quote, "oats"))
        val committed = requireNotNull(reopened.commitDirty())

        assertTrue(original.acceptsSuccessor(dirty))
        assertTrue(dirty.acceptsSuccessor(cancelled))
        assertTrue(cancelled.acceptsSuccessor(reopened))
        assertTrue(reopened.acceptsSuccessor(committed))
        assertFalse(original.acceptsSuccessor(cancelled))
        assertFalse(original.acceptsSuccessor(committed))
    }

    @Test fun commitUsesCurrentCoordinatesAndShiftsPriorChangedRanges() {
        val original = GroceryIntentRecoveryRecord.begin("2 rice, 1 milk")
        val milkEdit = requireNotNull(original.withDirty(quote(original.instruction, "milk"), "whole milk"))
        val milk = requireNotNull(milkEdit.commitDirty())
        assertEquals("2 rice, 1 whole milk", milk.instruction)
        assertEquals(1, milk.revision)
        assertEquals(2L, milk.mutationGeneration)
        assertEquals(listOf(GroceryIntentRecoveryRecord.ChangedRange(10, 20)), milk.changedRanges)

        val riceEdit = requireNotNull(milk.withDirty(quote(milk.instruction, "rice"), "basmati rice"))
        val both = requireNotNull(riceEdit.commitDirty())
        assertEquals("2 basmati rice, 1 whole milk", both.instruction)
        assertEquals(2, both.revision)
        assertEquals(4L, both.mutationGeneration)
        assertEquals(listOf(
            GroceryIntentRecoveryRecord.ChangedRange(2, 14),
            GroceryIntentRecoveryRecord.ChangedRange(18, 28),
        ), both.changedRanges)
        assertEquals(original.originalInstruction, both.originalInstruction)
        assertEquals(original.requestId, both.requestId)
        assertNull(both.dirty)
    }

    @Test fun overlappingFollowupEditCoalescesCurrentCoordinateRanges() {
        val original = GroceryIntentRecoveryRecord.begin("rice and milk")
        val first = requireNotNull(original.withDirty(quote(original.instruction, "rice"), "oats"))
            .commitDirty()!!
        val currentQuote = quote(first.instruction, "oats and")
        val second = requireNotNull(first.withDirty(currentQuote, "beans and"))
        val committed = requireNotNull(second.commitDirty())

        assertEquals("beans and milk", committed.instruction)
        assertEquals(listOf(GroceryIntentRecoveryRecord.ChangedRange(0, 9)), committed.changedRanges)
    }

    @Test fun restoreRejectsBadRangesQuotesTextAndRevisionButAllowsMaximumRevision() {
        val id = "11111111-1111-4111-8111-111111111111"
        val text = "cafe\u0301 milk"
        val cases = listOf(
            GroceryIntentRecoveryRecord.restore("bad-id", text, text, 0, 0L, emptyList(), null),
            GroceryIntentRecoveryRecord.restore(id, text, text, -1, 0L, emptyList(), null),
            GroceryIntentRecoveryRecord.restore(id, text, text, 0, -1L, emptyList(), null),
            GroceryIntentRecoveryRecord.restore(id, text, text, 0, 0L,
                listOf(GroceryIntentRecoveryRecord.ChangedRange(0, text.length + 1)), null),
            GroceryIntentRecoveryRecord.restore(id, text, text, 0, 0L, listOf(
                GroceryIntentRecoveryRecord.ChangedRange(0, 4), GroceryIntentRecoveryRecord.ChangedRange(4, 6),
            ), null),
            GroceryIntentRecoveryRecord.restore(id, text, text, 0, 0L, emptyList(),
                GroceryIntentRecoveryRecord.PendingEdit(GroceryIntentReviewV2Quote("e", 3, 4), "é")),
        )
        cases.forEach { assertNull(it) }

        val atMax = requireNotNull(GroceryIntentRecoveryRecord.restore(id, text, text, Int.MAX_VALUE,
            Long.MAX_VALUE, emptyList(), GroceryIntentRecoveryRecord.PendingEdit(quote(text, "milk"), "oat milk")))
        assertNull(atMax.commitDirty())
        assertNull(atMax.withoutDirty())
    }

    @Test fun sixThousandCodePointsAllowedButMalformedAndOversizedTextRejected() {
        val atLimit = GroceryIntentRecoveryRecord.begin("😀".repeat(6000))
        assertEquals(6000, atLimit.instruction.codePointCount(0, atLimit.instruction.length))
        assertNull(GroceryIntentRecoveryRecord.restore(atLimit.requestId, "x\u0001", "x\u0001", 0, 0L, emptyList(), null))
        assertNull(GroceryIntentRecoveryRecord.restore(atLimit.requestId, "😀".repeat(6001), "😀".repeat(6001),
            0, 0L, emptyList(), null))
        val first = quote(atLimit.instruction, "😀")
        // Invalid resulting requests still retain the uncommitted editor buffer.
        val dirty = requireNotNull(atLimit.withDirty(first, "😁😀"))
        assertNull(dirty.commitDirty())
        assertEquals(atLimit.instruction, dirty.instruction)
    }
}

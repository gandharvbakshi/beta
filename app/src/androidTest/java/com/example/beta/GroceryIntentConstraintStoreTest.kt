package com.example.beta

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class GroceryIntentConstraintStoreTest {
    @Test
    fun can_append_is_read_only_and_uses_the_same_deduplicated_payload_validation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context)
        val file = rawFile(context)
        val first = "If unavailable, do not substitute another brand."
        val unicode = "Keep 🥛 and दही together."

        assertTrue(store.canAppend(emptyList()))
        assertFalse(file.exists())
        assertTrue(store.canAppend(listOf(first, first, unicode)))
        assertFalse(file.exists())

        assertTrue(store.appendBeforeApply(listOf(first)))
        val before = file.readBytes()
        assertTrue(store.canAppend(listOf(first, unicode)))
        assertTrue(before.contentEquals(file.readBytes()))
        assertTrue(store.appendBeforeApply(emptyList()))
        assertTrue("empty append must remain a no-op", before.contentEquals(file.readBytes()))
        assertEquals(GroceryIntentConstraintStore.State.Ready(listOf(first)), store.read())
    }

    @Test
    fun can_append_rejects_combined_overflow_and_invalid_quotes_without_mutating_state() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context)
        val existing = (1..19).map { "Existing constraint $it." }
        assertTrue(store.appendBeforeApply(existing))
        val file = rawFile(context)
        val before = file.readBytes()

        assertTrue(store.canAppend(listOf("New constraint.")))
        assertFalse(store.canAppend(listOf("New constraint.", "Another new constraint.")))
        assertFalse(store.canAppend(listOf("x".repeat(181))))
        assertFalse(store.canAppend(listOf("line one\nline two")))
        assertFalse(store.canAppend(listOf("  padded quote")))
        assertTrue(before.contentEquals(file.readBytes()))
        assertEquals(GroceryIntentConstraintStore.State.Ready(existing), store.read())
    }

    @Test
    fun can_append_refuses_unreadable_store_and_append_rechecks_after_state_changes() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = rawFile(context)
        val store = newStore(context)
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        val corruptBefore = file.readBytes()
        assertFalse(store.canAppend(listOf("No overwrite.")))
        assertTrue(corruptBefore.contentEquals(file.readBytes()))

        file.delete()
        val nineteen = (1..19).map { "Existing constraint $it." }
        assertTrue(store.appendBeforeApply(nineteen))
        assertTrue(store.canAppend(listOf("Reviewed quote.")))
        assertTrue(store.appendBeforeApply(listOf("Intervening quote.")))
        assertFalse("preflight is not a reservation; append must revalidate capacity",
            store.appendBeforeApply(listOf("Reviewed quote.")))
        assertEquals(GroceryIntentConstraintStore.State.Ready(nineteen + "Intervening quote."), store.read())
    }

    @Test
    fun append_merges_deduplicates_and_keeps_quotes_encrypted() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context)
        val file = rawFile(context)
        val first = "If unavailable, do not substitute another brand."
        val second = "Only deliver before 8 PM."

        assertTrue(store.appendBeforeApply(listOf(first, first)))
        assertEquals(GroceryIntentConstraintStore.State.Ready(listOf(first)), store.read())
        assertTrue(store.appendBeforeApply(listOf(first, second)))
        assertEquals(GroceryIntentConstraintStore.State.Ready(listOf(first, second)), store.read())
        assertFalse(file.readBytes().containsSequence(first.toByteArray(Charsets.UTF_8)))
    }

    @Test
    fun empty_append_never_clears_and_explicit_placed_clear_persists_empty_record() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context)
        val quote = "No substitutions."

        assertTrue(store.appendBeforeApply(emptyList()))
        assertFalse(rawFile(context).exists())
        assertTrue(store.appendBeforeApply(listOf(quote)))
        assertTrue(store.appendBeforeApply(emptyList()))
        assertEquals(GroceryIntentConstraintStore.State.Ready(listOf(quote)), store.read())

        assertTrue(store.settlePlacedAfterReview(listOf(quote)))
        assertEquals(GroceryIntentConstraintStore.State.Empty, store.read())
        assertFalse(store.discardUnreadableAfterConfirmation())
        assertTrue(rawFile(context).exists())
    }

    @Test
    fun placed_settlement_never_clears_quotes_added_after_the_reviewed_snapshot() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context)
        assertTrue(store.appendBeforeApply(listOf("Bring these items today:")))
        val old = listOf("Bring these items today:")
        assertTrue(store.appendBeforeApply(listOf("Bring these groceries tomorrow:")))
        assertTrue(store.settlePlacedAfterReview(old))
        assertEquals(GroceryIntentConstraintStore.State.Ready(old + "Bring these groceries tomorrow:"), store.read())
    }

    @Test
    fun invalid_or_overflow_append_is_rejected_without_changing_saved_state() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context)
        val existing = "Keep this quote."
        assertTrue(store.appendBeforeApply(listOf(existing)))

        val tooLong = "x".repeat(181)
        val control = "line one\nline two"
        val tooMany = (1..20).map { "constraint $it" } + "constraint 21"
        assertFalse(store.appendBeforeApply(listOf(" ")))
        assertFalse(store.appendBeforeApply(listOf(tooLong)))
        assertFalse(store.appendBeforeApply(listOf(control)))
        assertFalse(store.appendBeforeApply(tooMany))
        assertEquals(GroceryIntentConstraintStore.State.Ready(listOf(existing)), store.read())
    }

    @Test
    fun corrupt_record_is_unreadable_and_blocks_append_without_overwrite() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = rawFile(context)
        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        val before = file.readBytes()
        val store = newStore(context)

        assertEquals(GroceryIntentConstraintStore.State.Unreadable, store.read())
        assertFalse(store.appendBeforeApply(listOf("No substitution.")))
        assertFalse(store.appendBeforeApply(emptyList()))
        assertTrue(before.contentEquals(file.readBytes()))
    }

    @Test
    fun unreadable_record_can_be_discarded_only_by_explicit_confirmation() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context)
        val file = rawFile(context)

        file.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertEquals(GroceryIntentConstraintStore.State.Unreadable, store.read())
        assertFalse(store.appendBeforeApply(emptyList()))
        assertTrue(store.discardUnreadableAfterConfirmation())
        assertEquals(GroceryIntentConstraintStore.State.Empty, newStore(context).read())

        assertTrue(store.appendBeforeApply(listOf("Keep original brand.")))
        File(file.parentFile, "${file.name}.bak").writeBytes(byteArrayOf(5))
        assertEquals(GroceryIntentConstraintStore.State.Unreadable, store.read())
        assertFalse(store.appendBeforeApply(listOf("Do not overwrite.")))
        assertTrue(store.discardUnreadableAfterConfirmation())
        assertEquals(GroceryIntentConstraintStore.State.Empty, newStore(context).read())

        assertTrue(store.appendBeforeApply(listOf("Keep original quantity.")))
        File(file.parentFile, "${file.name}.new").writeBytes(byteArrayOf(6))
        assertEquals(GroceryIntentConstraintStore.State.Unreadable, store.read())
        assertFalse(store.appendBeforeApply(listOf("Do not overwrite.")))
        assertTrue(store.discardUnreadableAfterConfirmation())
        assertEquals(GroceryIntentConstraintStore.State.Empty, newStore(context).read())
    }

    @Test
    fun discard_confirmation_refuses_if_record_becomes_readable_before_call() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = rawFile(context)
        val store = newStore(context)
        file.writeBytes(byteArrayOf(9, 8, 7))
        assertEquals(GroceryIntentConstraintStore.State.Unreadable, store.read())

        val quote = "Preserve this recovered quote."
        val encoded = GroceryIntentConstraintCodec.encode(listOf(quote))!!
        val underlying = SwiggyDraftStore(context, TEST_FILE_NAME, expireAfterMillis = null)
        assertTrue(underlying.save(encoded))
        assertFalse(store.discardUnreadableAfterConfirmation())
        assertEquals(GroceryIntentConstraintStore.State.Ready(listOf(quote)), newStore(context).read())
    }

    @Test
    fun recovery_artifacts_make_even_a_valid_main_record_unreadable() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = rawFile(context)
        val store = newStore(context)
        assertTrue(store.appendBeforeApply(listOf("Keep original product.")))

        File(file.parentFile, "${file.name}.bak").writeBytes(byteArrayOf(7))
        assertEquals(GroceryIntentConstraintStore.State.Unreadable, store.read())
        assertFalse(store.appendBeforeApply(listOf("Do not overwrite.")))
        File(file.parentFile, "${file.name}.bak").delete()

        File(file.parentFile, "${file.name}.new").writeBytes(byteArrayOf(8))
        assertEquals(GroceryIntentConstraintStore.State.Unreadable, store.read())
        assertFalse(store.appendBeforeApply(listOf("Do not overwrite.")))
    }

    @After
    fun cleanUpSyntheticArtifacts() {
        val file = rawFile(InstrumentationRegistry.getInstrumentation().targetContext)
        listOf(file, File(file.parentFile, "${file.name}.bak"), File(file.parentFile, "${file.name}.new"))
            .forEach { it.delete() }
    }

    private fun rawFile(context: android.content.Context): File =
        File(context.noBackupFilesDir, TEST_FILE_NAME)

    private fun newStore(context: android.content.Context) =
        GroceryIntentConstraintStore(context, fileName = TEST_FILE_NAME)

    private fun ByteArray.containsSequence(sequence: ByteArray): Boolean {
        if (sequence.isEmpty() || sequence.size > size) return false
        for (start in 0..(size - sequence.size)) {
            if (sequence.indices.all { this[start + it] == sequence[it] }) return true
        }
        return false
    }

    private companion object {
        const val TEST_FILE_NAME = "test-grocery-intent-constraints-v1.bin"
    }
}

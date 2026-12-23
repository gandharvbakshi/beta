package com.example.beta

import org.junit.Assert.*
import org.junit.Test

class ReviewFeedbackTest {
    @Test fun feedbackPriorityAndUnsupportedMilestones() {
        for (day in listOf(null, 0, 1, 5, 7)) for (order in listOf(true, false)) for (cart in listOf(true, false)) {
            val expected = when {
                order -> "confirmed_order"; cart -> "verified_cart"; day == 1 -> "retention_1"; day == 5 -> "retention_5"; else -> null
            }
            assertEquals(expected, nextFeedbackMoment(order, cart, day)?.wire)
        }
    }

    @Test fun acceptingOriginalOrCancellingIsNotACorrection() {
        for (kind in ReviewEditKind.entries) {
            assertNull(confirmedEditKind(kind, false))
            assertEquals(kind, confirmedEditKind(kind, true))
        }
    }

    @Test fun onlyChangedResubmissionFromExplicitReviewEditCountsOnce() {
        val tracker = ReviewComposerRevision()
        assertFalse(tracker.consumeChanged("new order"))
        tracker.begin("same")
        assertFalse(tracker.consumeChanged(" same "))
        tracker.begin("old")
        assertTrue(tracker.consumeChanged("edited"))
        assertFalse(tracker.consumeChanged("edited again"))
        tracker.begin("discarded"); tracker.clear()
        assertFalse(tracker.consumeChanged("later independent order"))
    }

    @Test fun editTelemetryCannotCarryContextOrContent() {
        for (kind in ReviewEditKind.entries) {
            val allowed = mapOf("edit_kind" to kind.wire)
            assertEquals(allowed, TelemetryPolicy.validated("review_edit_committed", allowed +
                mapOf("category" to "verified_cart", "instruction" to "private request", "item_count" to 3), false))
        }
        assertTrue(TelemetryPolicy.validated("review_edit_committed", mapOf("edit_kind" to "private request"), false).isEmpty())
        assertTrue(TelemetryPolicy.validated("feedback_submitted", mapOf("edit_kind" to "list", "category" to "tester_example"), false).isEmpty())
    }
}

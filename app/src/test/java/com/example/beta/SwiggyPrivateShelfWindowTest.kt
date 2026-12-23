package com.example.beta

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SwiggyPrivateShelfWindowTest {
    @Test fun onlyExplicitlyPrivatePreviewBuildsQualify() {
        val tag = "https://basket-review-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        val v3 = SwiggyBasketReview.SCOPED_CONTRACT
        assertTrue(SwiggyPrivateShelfWindow.enabled(true, false, tag, v3))
        assertFalse(SwiggyPrivateShelfWindow.enabled(false, false, tag, v3))
        assertFalse(SwiggyPrivateShelfWindow.enabled(true, true, tag, v3))
        assertFalse(SwiggyPrivateShelfWindow.enabled(true, false, tag, SwiggyBasketReview.CONTRACT))
        for (other in listOf(null, tag.replace("basket-review-qa---", ""), tag.replace("https:", "http:"),
            "$tag:443", "$tag/preview", "$tag.other.example")) {
            assertFalse(SwiggyPrivateShelfWindow.enabled(true, false, other, v3))
        }
    }

    @Test fun lookupCannotRepeatOrOutliveOriginalShelf() {
        val next = AddressNext.Server("synthetic list", GroceryIntentSelection.Enabled(
            GroceryIntentPreferences.Mode.DEEPSEEK, GroceryIntentContract.INTERPRETED))
        fun window() = SwiggyPrivateShelfWindow(next, "example", 80, 100)
        val w = window()
        assertFalse(w.fresh(99))
        assertTrue(w.takeLookup(100))
        assertFalse(w.takeLookup(101))
        assertTrue(w.fresh(75_099))
        assertFalse(w.fresh(75_100))
        assertFalse(window().takeLookup(75_100))
    }

    @Test fun catalogueOnlyShelfCanExpireButNeverAuthorizeAModelLookup() {
        val w = SwiggyPrivateShelfWindow(null, "fixture", 80, 100)
        assertTrue(w.fresh(100))
        assertFalse(w.takeLookup(100))
        assertFalse(w.bindSupplement(100, 60, 100))
        assertFalse(w.fresh(100_000))
    }

    @Test fun mixedPreviewNeverOutlivesEitherReadOrExtendsItselfOnATap() {
        val next = AddressNext.Server("synthetic list", GroceryIntentSelection.Enabled(
            GroceryIntentPreferences.Mode.DEEPSEEK, GroceryIntentContract.INTERPRETED))
        fun window() = SwiggyPrivateShelfWindow(next, "example", 80, 100)
        val w = window()
        assertFalse(w.bindSupplement(120, 20, 125))
        assertTrue(w.takeLookup(110))
        assertFalse(w.bindSupplement(99, 20, 125))
        assertFalse(w.bindSupplement(130, 20, 125))
        assertFalse(w.bindSupplement(120, 15, 125))
        assertTrue(w.bindSupplement(120, 20, 125))
        assertFalse(w.bindSupplement(121, 90, 126))
        org.junit.Assert.assertEquals(1L, w.remainingMillis(5_119))
        assertTrue(w.fresh(5_119))
        assertFalse(w.fresh(5_120))
        org.junit.Assert.assertEquals(0L, w.remainingMillis(Long.MAX_VALUE))
        val longer = window()
        assertTrue(longer.takeLookup(110))
        assertTrue(longer.bindSupplement(120, 120, 125))
        assertTrue(longer.fresh(75_099))
        assertFalse(longer.fresh(75_100))
    }
}

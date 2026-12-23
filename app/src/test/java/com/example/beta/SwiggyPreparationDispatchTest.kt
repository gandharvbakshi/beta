package com.example.beta

import org.junit.Assert.assertEquals
import org.junit.Test

class SwiggyPreparationDispatchTest {
    private val off = GroceryIntentSelection.Disabled
    private val stale = GroceryIntentSelection.Unavailable
    private val enabled = GroceryIntentSelection.Enabled(
        GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED, revision = 1,
    )
    private val selections = listOf(off, stale, enabled,
        enabled.copy(shopperPreview = true), enabled.copy(shopperPreview = true, shopperPick = true))
    private val flags = listOf(false, true)

    @Test fun signedReleaseDispatchIsFailClosedAcrossRoutingFlagsAndSelections() {
        for (debug in flags) for (signedBuild in flags) for (plan in flags) for (review in flags) {
            for ((index, selection) in selections.withIndex()) {
                val calls = Calls()
                dispatchSwiggyPreparation(selection, plan, review, calls.signed, calls.blocked, calls.legacy,
                    debug = debug, signedBuild = signedBuild)
                val expected = when {
                    debug || !signedBuild -> "legacy"
                    selection == off && plan && !review -> "signed"
                    else -> "blocked"
                }
                assertEquals("selection=$index debug=$debug signedBuild=$signedBuild plan=$plan review=$review",
                    listOf(expected), calls.visits)
            }
        }
    }

    @Test fun generatedBuildDefaultsDispatchThroughTheRealCallbacks() {
        val signedRelease = !BuildConfig.DEBUG && BuildConfig.BETA_STANDARD_CART_PLAN_ENABLED
        for ((index, selection) in selections.withIndex()) {
            val calls = Calls()
            dispatchSwiggyPreparation(selection, true, false, calls.signed, calls.blocked, calls.legacy)
            val expected = if (!signedRelease) "legacy" else if (selection == off) "signed" else "blocked"
            assertEquals("generated build dispatch for selection=$index", listOf(expected), calls.visits)
        }
    }

    private class Calls {
        val visits = mutableListOf<String>()
        val signed: () -> Unit = { visits += "signed" }
        val blocked: () -> Unit = { visits += "blocked" }
        val legacy: () -> Unit = { visits += "legacy" }
    }
}

package com.example.beta

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.not
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic renderer/gate only. No cart gateway or checkout is invoked. */
@RunWith(AndroidJUnit4::class)
class GroceryIntentFulfillmentReviewInteractionTest {
    @Test fun longBasketShowsLimitationsAndRequiresAcknowledgementBeforeItsOneShotAction() {
        val note = "Please bring these groceries tomorrow morning:"
        val gate = GroceryIntentReviewGate().apply {
            prepare(emptyList(), fulfillment = listOf(note))
        }
        val applies = AtomicInteger(0)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var dialog: SwiggyOrderStepDialog? = null
        try {
            scenario.onActivity { activity ->
                val currentDialog = SwiggyOrderStepDialog(activity)
                dialog = currentDialog
                currentDialog.show(SwiggyStepScreen(
                    eyebrow = "Synthetic review", title = "Your suggested basket",
                    message = "Delivery address: Home, Example Street. Nothing is being added.",
                    caption = "Review all 15 items together.",
                    rows = groceryIntentFulfillmentReviewRows(gate.fulfillmentConstraints) +
                        (1..15).map { SwiggyStepRow("Synthetic grocery $it", "1 exact pack") },
                    acknowledgement = SwiggyStepAcknowledgement(
                        "I checked my request and the items. Prepare this cart now; a delivery time is NOT arranged.",
                        gate::acknowledge,
                    ),
                    primary = groceryIntentCartReviewAction("Add 15 lines to cart", gate, { true }) {
                        if (gate.canApply()) applies.incrementAndGet()
                    },
                    cancel = {},
                ))
            }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            onView(withText(containsString(FULFILLMENT_LIMITATION))).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).check(matches(not(isEnabled())))
            assertFalse(gate.canApply())
            if (InstrumentationRegistry.getArguments().getString("betaCaptureFulfillmentReview") == "true") {
                assertTrue(UiDevice.getInstance(instrumentation).takeScreenshot(
                    File(instrumentation.targetContext.cacheDir, "intent-fulfillment-review.png"),
                ))
            }
            onView(withId(R.id.swiggyStepAcknowledgement)).inRoot(isDialog()).perform(scrollTo(), click())
            assertTrue(gate.canApply())
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                .check(matches(isEnabled())).perform(click())
            assertEquals(1, applies.get())
        } finally {
            scenario.onActivity { dialog?.dismiss() }
            scenario.close()
        }
    }
}

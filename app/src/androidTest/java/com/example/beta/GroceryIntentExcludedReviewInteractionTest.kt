package com.example.beta

import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.hasSibling
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.Matchers.allOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class GroceryIntentExcludedReviewInteractionTest {
    @Test
    fun excludedRowShowsNotAddedAndEditDoesNotConfirmIt(): Unit {
        val gate = GroceryIntentReviewGate().apply { prepare(emptyList(), listOf("maybe dried mango")) }
        val edits = AtomicInteger(0)
        val applies = AtomicInteger(0)
        val rows = groceryIntentExcludedReviewRows(gate.excludedText) { edits.incrementAndGet() }
        val primary = groceryIntentCartReviewAction("Apply basket", gate, { true }) { applies.incrementAndGet() }
        val (scenario, dialog) = launch(rows, primary, gate, unresolved = emptyList())

        try {
            onView(withText("maybe dried mango")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(containsString("will NOT be added"))).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                .check(matches(withText("Add shown items; leave unclear items out")))
            onView(withRowAction("maybe dried mango")).inRoot(isDialog()).perform(scrollTo(), click())

            assertEquals(1, edits.get())
            assertEquals(0, applies.get())
            assertFalse(gate.canApply())
        } finally {
            scenario.onActivity { dialog.dismiss() }
            scenario.close()
        }
    }

    @Test
    fun finalExplicitActionConfirmsExclusionOnceButUnresolvedTextStillNeedsCheckbox(): Unit {
        val unresolved = listOf("one item I could not identify")
        val gate = GroceryIntentReviewGate().apply { prepare(unresolved, unresolved) }
        gate.confirmExclusions()
        assertFalse("Exclusion confirmation alone cannot clear unresolved wording", gate.canApply())
        gate.beginReview()

        val applies = AtomicInteger(0)
        val primary = groceryIntentCartReviewAction("Apply basket", gate, { true }) { applies.incrementAndGet() }
        val button = AtomicReference<View>()
        val (scenario, dialog) = launch(
            groceryIntentExcludedReviewRows(unresolved) { }, primary, gate, unresolved,
        )

        try {
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                .check(matches(withText("Add shown items; leave unclear items out")))
                .check(matches(org.hamcrest.Matchers.not(isEnabled())))
            onView(withId(R.id.swiggyStepAcknowledgement)).inRoot(isDialog()).perform(scrollTo(), click())
            assertFalse("Acknowledging wording does not yet confirm excluded rows", gate.canApply())
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), captureView(button), click())

            assertEquals(1, applies.get())
            assertEquals(true, gate.canApply())
            scenario.onActivity { button.get().performClick() }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals("The final action is one-shot", 1, applies.get())
        } finally {
            scenario.onActivity { dialog.dismiss() }
            scenario.close()
        }
    }

    @Test
    fun detachedOldReviewActionCannotAcknowledgeNewReview(): Unit {
        val gate = GroceryIntentReviewGate().apply { prepare(emptyList(), listOf("old unclear row")) }
        var isCurrent = true
        val oldAction = groceryIntentCartReviewAction("Add shown items; leave unclear items out", gate, { isCurrent }) { }
        val staleButton = AtomicReference<View>()
        val (scenario, dialog) = launch(
            rows = listOf(SwiggyStepRow(title = "Old excluded row", action = oldAction)),
            primary = null,
            gate = gate,
            unresolved = emptyList(),
        )

        try {
            onView(withRowAction("Old excluded row")).inRoot(isDialog()).perform(scrollTo(), captureView(staleButton))
            isCurrent = false
            val freshUnresolved = listOf("new unclear row")
            gate.prepare(freshUnresolved, freshUnresolved)
            scenario.onActivity {
                dialog.show(
                    screen(
                        rows = emptyList(),
                        primary = groceryIntentCartReviewAction("Apply", gate, { false }) { },
                        gate = gate,
                        unresolved = freshUnresolved,
                    ),
                )
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { staleButton.get().performClick() }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()

            assertEquals(freshUnresolved, gate.unresolvedText)
            assertFalse(gate.canApply())
            onView(withId(R.id.swiggyStepAcknowledgement)).inRoot(isDialog()).check(matches(isDisplayed()))
        } finally {
            scenario.onActivity { dialog.dismiss() }
            scenario.close()
        }
    }

    private fun launch(
        rows: List<SwiggyStepRow>,
        primary: SwiggyStepAction?,
        gate: GroceryIntentReviewGate,
        unresolved: List<String>,
    ): Pair<ActivityScenario<MainActivity>, SwiggyOrderStepDialog> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var dialog: SwiggyOrderStepDialog
        scenario.onActivity { activity ->
            dialog = SwiggyOrderStepDialog(activity)
            dialog.show(screen(rows, primary, gate, unresolved))
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        return scenario to dialog
    }

    private fun screen(
        rows: List<SwiggyStepRow>,
        primary: SwiggyStepAction?,
        gate: GroceryIntentReviewGate,
        unresolved: List<String>,
    ) = SwiggyStepScreen(
        eyebrow = "Review",
        title = "Your suggested basket",
        message = "Synthetic combined review. Nothing is being changed.",
        caption = "Review every row together.",
        rows = rows,
        primary = primary,
        cancel = { },
        acknowledgement = if (unresolved.isEmpty()) null else SwiggyStepAcknowledgement(
            "I checked the unresolved wording against the shown items.",
        ) { checked -> gate.acknowledge(checked) },
    )

    private fun withRowAction(title: String) = allOf(
        withId(R.id.swiggyStepRowAction),
        hasSibling(androidx.test.espresso.matcher.ViewMatchers.hasDescendant(withText(title))),
    )

    private fun captureView(target: AtomicReference<View>): ViewAction = object : ViewAction {
        override fun getConstraints() = isAssignableFrom(View::class.java)
        override fun getDescription() = "capture synthetic action button"
        override fun perform(uiController: UiController, view: View) {
            target.set(view)
            uiController.loopMainThreadUntilIdle()
        }
    }
}

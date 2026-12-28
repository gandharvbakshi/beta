package com.example.beta

import android.graphics.drawable.GradientDrawable
import android.widget.RadioButton
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.*
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hamcrest.Matchers.not
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Local renderer fixture; no network, microphone, cart or order request. */
@RunWith(AndroidJUnit4::class)
class BasketReviewControlsUiTest {
    @Test fun dictationFillsOnlyAndPendingTextPreventsOldCartConfirmation(){
        var revisions=0;var mutations=0
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { host->
                val dialog=SwiggyOrderStepDialog(host)
                dialog.show(SwiggyStepScreen("Review","Your list","Nothing added.","",
                    rows=listOf(SwiggyStepRow("Change something (optional)",changeField=BasketChangeField(
                        {callback->callback("use my usual curd instead")},submit={assertEquals("use my usual curd instead",it);revisions++}))),
                    primary=SwiggyStepAction("Add to cart"){mutations++}))
            }
            onView(withId(R.id.basketShowChanges)).inRoot(isDialog()).check(matches(not(isEnabled())))
                .check { view, _ -> assertControlContrast(view as TextView) }
            onView(withId(R.id.basketChangeInstruction)).inRoot(isDialog()).check { view, _ ->
                val input = view as TextView
                assertControlContrast(input)
                assertTrue(ColorUtils.calculateContrast(input.currentHintTextColor, controlSurface(input)) >= 4.5)
            }
            onView(withText("Speak a change")).inRoot(isDialog()).perform(scrollTo(),click())
            onView(withId(R.id.basketChangeInstruction)).inRoot(isDialog()).check(matches(withText("use my usual curd instead")))
            onView(withText("Add to cart")).inRoot(isDialog()).check(matches(not(isEnabled())))
            assertEquals(0,revisions)
            onView(withId(R.id.basketShowChanges)).inRoot(isDialog()).perform(scrollTo(),click())
            assertEquals(1,revisions);assertEquals(0,mutations)
        }
    }
    @Test fun choosingAReasonIsNotSendingAReport(){
        var selected:String?=null
        ActivityScenario.launch(ComponentActivity::class.java).use{scenario->
            scenario.onActivity{host->SwiggyOrderStepDialog(host).show(SwiggyStepScreen("Review","Your basket","","",
                rows=listOf(SwiggyStepRow("Example product",reportField=BasketReportField("Example product"){v->selected=v}))))}
            onView(withText("Give item feedback")).inRoot(isDialog()).perform(scrollTo(),click())
            onView(withText(R.string.basket_report_explanation)).inRoot(isDialog()).check { view, _ ->
                val explanation = view as TextView
                assertTrue(explanation.text.contains("does not change your selection or cart"))
                assertTrue(ColorUtils.calculateContrast(explanation.currentTextColor,
                    explanation.context.getColor(R.color.beta_surface)) >= 4.5)
            }
            onView(withText("Send feedback")).inRoot(isDialog()).check(matches(not(isEnabled())))
                .check { view, _ -> assertControlContrast(view as TextView) }
            val reason = onView(withText("Wrong product")).inRoot(isDialog())
            reason.check { view, _ -> assertReasonContrast(view as RadioButton, false) }
            reason.perform(scrollTo(),click())
            reason.check { view, _ -> assertReasonContrast(view as RadioButton, true) }
            assertNull(selected)
            // No scrollTo here: selecting a reason must reveal the separate Send action.
            onView(withText("Send feedback")).inRoot(isDialog()).check(matches(isCompletelyDisplayed()))
                .check { view, _ -> assertControlContrast(view as TextView) }.perform(click())
            assertEquals("product",selected)
        }
    }

    @Test fun dictatedReplacementCanBeEditedAndSurvivesRerenderUntilExplicitSubmit() {
        var draft = ""
        var submitted: String? = null
        lateinit var dialog: SwiggyOrderStepDialog
        fun render() = dialog.show(SwiggyStepScreen("Review", "Your basket", "", "", rows = listOf(
            SwiggyStepRow("Example curd", changeField = BasketChangeField(
                { callback -> callback("2 tubs of plain yogurt") },
                itemLabel = "Example curd",
                initialText = draft,
                onDraft = { draft = it },
            ) { submitted = it }),
        )))
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { host -> dialog = SwiggyOrderStepDialog(host); render() }
            val input = onView(withId(R.id.basketChangeInstruction)).inRoot(isDialog())
            val find = onView(withContentDescription("Find replacement for Example curd")).inRoot(isDialog())
            find.check(matches(not(isEnabled())))
            onView(withContentDescription("Say replacement for Example curd")).inRoot(isDialog())
                .perform(scrollTo(), click())
            input.check(matches(withText("2 tubs of plain yogurt")))
            assertEquals("2 tubs of plain yogurt", draft)
            assertNull(submitted)
            input.perform(scrollTo(), replaceText("3 tubs of plain yogurt"))
            assertEquals("3 tubs of plain yogurt", draft)
            scenario.onActivity { render() }
            input.check(matches(withText("3 tubs of plain yogurt")))
            find.check(matches(isEnabled()))
            assertNull(submitted)
            find.perform(scrollTo(), click())
            assertEquals("3 tubs of plain yogurt", submitted)
        }
    }
    @Test fun ratingOneStageCannotRecordAnOppositeVoteOrConsumeTheDoneButton(){
        var votes=0;var done=0
        ActivityScenario.launch(ComponentActivity::class.java).use{scenario->
            scenario.onActivity{host->SwiggyOrderStepDialog(host).show(SwiggyStepScreen("Confirmed","Your order","Complete","",
                rows=listOf(SwiggyStepRow("Did we find the right items?",action=SwiggyStepAction("Yes"){votes++},
                    secondaryAction=SwiggyStepAction("No"){votes--},auxiliaryActions=true,singleAuxiliaryChoice=true)),
                primary=SwiggyStepAction("Done"){done++}))}
            onView(withText("Yes")).inRoot(isDialog()).perform(scrollTo(),click())
            onView(withText("No")).inRoot(isDialog()).check(matches(not(isEnabled())))
            onView(withText("Done")).inRoot(isDialog()).perform(scrollTo(),click())
            assertEquals(1,votes);assertEquals(1,done)
        }
    }

    private fun controlSurface(view: TextView): Int =
        (view.background.current as GradientDrawable).color!!.defaultColor

    private fun assertControlContrast(view: TextView) {
        assertTrue(ColorUtils.calculateContrast(view.currentTextColor, controlSurface(view)) >= 4.5)
        assertTrue(view.minHeight >= (48 * view.resources.displayMetrics.density).toInt())
    }

    private fun assertReasonContrast(radio: RadioButton, checked: Boolean) {
        val surface = radio.context.getColor(R.color.beta_surface)
        assertEquals(checked, radio.isChecked)
        assertTrue(ColorUtils.calculateContrast(radio.currentTextColor, surface) >= 4.5)
        val tint = requireNotNull(radio.buttonTintList)
        val indicator = tint.getColorForState(radio.drawableState, tint.defaultColor)
        assertEquals(radio.context.getColor(if (checked) R.color.beta_primary else R.color.beta_text_secondary), indicator)
        assertTrue(ColorUtils.calculateContrast(indicator, surface) >= 3.0)
        assertTrue(radio.minHeight >= (48 * radio.resources.displayMetrics.density).toInt())
    }
}

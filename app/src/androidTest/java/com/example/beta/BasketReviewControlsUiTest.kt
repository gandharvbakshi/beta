package com.example.beta

import androidx.activity.ComponentActivity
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
                        {callback->callback("use my usual curd instead")},{assertEquals("use my usual curd instead",it);revisions++}))),
                    primary=SwiggyStepAction("Add to cart"){mutations++}))
            }
            onView(withId(R.id.basketShowChanges)).inRoot(isDialog()).check(matches(not(isEnabled())))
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
            onView(withText("Wrong item? Tell us")).inRoot(isDialog()).perform(scrollTo(),click())
            onView(withText("Send")).inRoot(isDialog()).check(matches(not(isEnabled())))
            onView(withText("Wrong brand")).inRoot(isDialog()).perform(scrollTo(),click())
            assertNull(selected)
            // No scrollTo here: selecting a reason must reveal the separate Send action.
            onView(withText("Send")).inRoot(isDialog()).check(matches(isCompletelyDisplayed())).perform(click())
            assertEquals("brand",selected)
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
}

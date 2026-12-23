package com.example.beta

import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.beta.SwiggyMcpClient.SwiggyMcpResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Renderer-only, no retailer calls or carts. Run on an isolated test phone. */
@RunWith(AndroidJUnit4::class)
class StandardServerReviewUiTest {
    @Test fun oneReviewShowsMatchedAndHeldRowsThenReturnsToEditing() {
        val words = "  wheat flour, one bottle of soap  "
        var edits = 0
        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        try {
            scenario.onActivity { host ->
                val dialog = SwiggyOrderStepDialog(host)
                val flow = StandardServerReviewFlow(words, { 1000L }, { true }, { it == "saved" },
                    { original, address, id, cb ->
                        assertEquals(words,original)
                        val review = StandardServerReview.decode("""{"version":"standard-review-v1","addressId":"saved",
                            "requestId":"$id","rows":[{"source":"wheat flour","status":"selected","reason":"matched",
                            "offer":{"name":"Whole wheat flour","pack":"1 kg","cartUnits":1,"unitPricePaise":5200}},
                            {"source":"one bottle of soap","status":"not_matched","reason":"wrong_form","offer":null}]}""",
                            original,address,id)
                        cb(SwiggyMcpResult.Success(review))
                    }, { dialog.show(it) }, { edits++; dialog.dismiss() }, { dialog.dismiss() }, { fail("unexpected sign-in") })
                flow.choose("saved")
            }
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog()).check(matches(withText("Your grocery list")))
            onView(withText("Whole wheat flour · 1 kg · 1 × ₹52")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("Not selected")).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText("Edit your list")).inRoot(isDialog()).perform(click())
            assertEquals(1, edits)
        } finally { scenario.close() }
    }
}

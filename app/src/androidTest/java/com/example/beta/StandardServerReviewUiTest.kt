package com.example.beta

import android.widget.Button
import android.widget.EditText
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.beta.SwiggyMcpClient.SwiggyMcpResult
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.anyOf
import org.hamcrest.Matchers.not
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Renderer-only, no retailer calls or carts. Run on an isolated test phone. */
@RunWith(AndroidJUnit4::class)
class StandardServerReviewUiTest {
    @Test fun shopperPickShowsActualPacksAndHoldsInOneReadOnlyReview() {
        val session = ShopperPreviewSession()
        val words = "1 kg rice, half a kilo of grapes, green tea"
        val request = requireNotNull(session.begin(words, "saved", "deepseek", ShopperPreviewSession.PICK_CONSENT, 7, 1000))
        val receipt = ShopperPreviewReceipt.decode("""
            {"version":"shopper-preview-v1","consentVersion":"shopper-pick-v3","provider":"deepseek",
             "addressId":"saved","requestId":"${request.requestId}","rows":[
              {"source":"1 kg rice","status":"selected","reason":"matched","offer":{
                "name":"Rice","pack":"1 kg","cartUnits":1,"unitPricePaise":7200,"spinId":"spin-1","skuId":"sku-1"}},
              {"source":"half a kilo of grapes","status":"suggested","reason":"closest_size","offer":{
                "name":"Grapes","pack":"450 g","cartUnits":1,"unitPricePaise":5900}},
              {"source":"green tea","status":"not_matched","reason":"insufficient_evidence","offer":null}]}
        """.trimIndent(), request)
        assertTrue(session.take(request, words, "saved", "deepseek", ShopperPreviewSession.PICK_CONSENT, 7, 1001))
        var closes = 0
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            var dialog: SwiggyOrderStepDialog? = null
            try {
                scenario.onActivity { host ->
                    val preview = SwiggyOrderStepDialog(host)
                    dialog = preview
                    preview.show(shopperPreviewScreen(receipt, "Home") { closes++; preview.dismiss() })
                }
                fun visible(text: String) = onView(withText(text)).inRoot(isDialog())
                    .perform(scrollTo()).check(matches(isDisplayed()))
                visible("1 of 3 matched. Nothing has been added to your cart.")
                visible("1 kg rice")
                visible("Rice · 1 kg · 1 × ₹72")
                visible("half a kilo of grapes")
                visible("Closest size · Not selected")
                visible("Grapes · 450 g · 1 × ₹59\nThis listing comes in a different pack size from the one you asked for.")
                visible("green tea")
                visible("Not selected")
                visible("The listing did not confirm the details you asked for.")

                // Check even off-screen controls. Button also covers checkboxes and radio choices.
                val extraControl = allOf(withEffectiveVisibility(Visibility.VISIBLE), not(withId(R.id.swiggyStepPrimary)),
                    anyOf(isAssignableFrom(Button::class.java), isAssignableFrom(EditText::class.java), isClickable()))
                onView(withId(R.id.swiggyStepScroll)).inRoot(isDialog()).check(matches(not(hasDescendant(extraControl))))
                assertEquals(0, closes)
                onView(allOf(withId(R.id.swiggyStepPrimary), withText("Done"))).inRoot(isDialog())
                    .perform(scrollTo(), click())
                onView(withId(R.id.swiggyStepRoot)).check(doesNotExist())
                assertEquals(1, closes)
            } finally {
                scenario.onActivity { dialog?.dismiss() }
            }
        }
    }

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

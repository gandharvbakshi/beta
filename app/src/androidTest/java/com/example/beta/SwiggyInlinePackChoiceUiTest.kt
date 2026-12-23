package com.example.beta

import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.activity.ComponentActivity
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.CoreMatchers.allOf
import org.hamcrest.CoreMatchers.containsString
import org.hamcrest.CoreMatchers.not
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SwiggyInlinePackChoiceUiTest {
    @Test
    fun privateCountedListingTapChangesPreviewSubtotalButCannotAddToCart() =
        tapPrivateListing("two 500 ml pouches of toned milk", "synthetic-milk", "milk-500",
            "Amul Taaza Toned Milk", "500 ml pouch", "500 ml", 2800, 2, "₹56")

    @Test
    fun privatePrintedWeightListingTapChangesPreviewSubtotalButCannotAddToCart() =
        tapPrivateListing("tomato", "edition-tomato-500", "tomato-500",
            "Fresh Tomato", "500 g", "500 g", 3200, 1, "₹32", printedWeight = true)

    private fun tapPrivateListing(
        request: String, spin: String, sku: String, parent: String, edition: String, size: String,
        paise: Long, units: Int, subtotal: String, printedWeight: Boolean = false,
    ) {
        assumeTrue(BuildConfig.DEBUG && BuildConfig.BETA_NAMED_METRIC_PREVIEW &&
            BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED)
        val wire = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"displayName":"$edition","quantityDescription":"$size"}}"""
        val offer = SwiggyMcpClient.RecommendationCandidate(spin, "$parent · $edition",
            variant = size, skuId = sku, catalogueIngredients = requireNotNull(
                CatalogueIngredientEvidence.parse(JsonParser(wire).parseStrict(), spin, sku, emptySet())),
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku,
                CatalogueQuantityFields(quantityDescription = size)),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, paise),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(spin, sku, 4),
            catalogueSellerFact = "sf1:" + "1".repeat(64), merchandiseEvidenceRequested = true)
        val parsed = prepareSwiggyMcpItems(request) { null }.single()
        val shelf = SwiggyMcpClient.Recommendations(listOf(offer), suggested = offer,
            query = swiggyCatalogueLookup(parsed).first)
        val item = assessSwiggyIntentQuantity(parsed, shelf)
        val held = resolveSwiggyCartQuantity(item, offer)
        assertTrue(held is SwiggyCartQuantityResolution.Held)
        val checkedRows = listOf(item)
        val heldLine = SwiggyPackReviewLine(0, swiggyDisplayItem(item), emptyList(), null, false, emptyList(), emptyList())
        val prior = privateStandardReviewLines(checkedRows, listOf(heldLine))
        val alternative = privateListedAlternatives(checkedRows, listOf(shelf), prior).single()
        assertSame(offer, alternative.offers.single())
        assertEquals(listOf(units), alternative.quantities)
        assertNull(alternative.selected)
        if (printedWeight) {
            assertTrue(item.quantity == com.example.beta.automation.Quantity.Default)
            val label = alternative.optionLabels.single()
            assertTrue(label.startsWith("$parent · $edition"))
            assertFalse(label.contains("bag") || label.contains("piece"))
        }

        val scenario = ActivityScenario.launch(ComponentActivity::class.java)
        var dialog: SwiggyOrderStepDialog? = null
        var selections = 0
        fun render(line: SwiggyPackReviewLine) {
            dialog!!.show(swiggyInlinePackReviewScreen(listOf(line), { index, clicked ->
                assertEquals(alternative.index, index)
                assertSame(offer, clicked)
                assertTrue(alternative.productReadings.single().belongsTo(item, offer))
                selections++
                render(alternative.copy(selected = clicked))
            }, {}, {}, showPricedSubtotal = true))
        }
        val radio = onView(allOf(isAssignableFrom(RadioButton::class.java),
            isDescendantOfA(withId(R.id.swiggyStepInlinePackChoices)))).inRoot(isDialog())
        val message = onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog())
        val row = onView(withText("You asked for: $request")).inRoot(isDialog())
        val add = onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
        val choice = if (printedWeight) withText("Yes, I want $parent · $edition") else withText(containsString("Yes, I want"))
        try {
            scenario.onActivity { activity ->
                dialog = SwiggyOrderStepDialog(activity)
                render(alternative)
            }
            row.check(matches(withText("You asked for: $request")))
            message.check(matches(withText(containsString("Verified item subtotal: not available yet"))))
            add.check(matches(allOf(withText("Add to cart"), not(isEnabled()))))
            radio.perform(scrollTo()).check(matches(allOf(choice, not(isChecked())))).perform(click())
            radio.check(matches(isChecked()))
            row.check(matches(withText("You asked for: $request")))
            message.check(matches(withText(containsString("Verified item subtotal: $subtotal. Items still to review: 0."))))
            add.check(matches(allOf(withText("Add to cart"), not(isEnabled()))))
            assertEquals(1, selections)
            assertEquals(held, resolveSwiggyCartQuantity(item, offer))
        } finally {
            scenario.onActivity { dialog?.dismiss() }
            scenario.close()
        }
    }

    @Test
    fun choicesAreSingleSelectAndScopedAndBlockedPrimaryStaysInert() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var dialog: SwiggyOrderStepDialog? = null
        var changes = 0
        var primaryCalls = 0
        val screen = SwiggyStepScreen("", "Choose a pack", "", "",
            rows = listOf(SwiggyStepRow("Coffee", inlinePackChoices = listOf(
                SwiggyInlinePackChoice("200 g", true) { changes++ },
                SwiggyInlinePackChoice("500 g: " + "full pack and price details ".repeat(10), false) { changes++ },
            ))),
            primary = SwiggyStepAction("Add to cart") { primaryCalls++ },
            blockedPrimaryLabel = "Add to cart",
            acknowledgement = SwiggyStepAcknowledgement("Acknowledge") {},
            quantityAcknowledgement = SwiggyStepAcknowledgement("Review amounts") {},
        )
        val packGroup = onView(withId(R.id.swiggyStepInlinePackChoices)).inRoot(isDialog())
        try {
            scenario.onActivity { activity -> dialog = SwiggyOrderStepDialog(activity).also { it.show(screen) } }
            lateinit var oldChoice: RadioButton
            packGroup.check { view, missing ->
                if (missing != null) throw missing
                val group = view as RadioGroup
                val first = group.getChildAt(0) as RadioButton
                oldChoice = group.getChildAt(1) as RadioButton
                val info = first.createAccessibilityNodeInfo()
                assertEquals(RadioButton::class.java.name, info.className.toString())
                assertTrue(info.isCheckable && info.isChecked)
                assertFalse(oldChoice.createAccessibilityNodeInfo().isChecked)
                assertEquals(group.width - group.paddingLeft - group.paddingRight, oldChoice.width)
                assertTrue(oldChoice.height >= (56 * oldChoice.resources.displayMetrics.density).toInt())
                assertTrue(oldChoice.lineCount > 1)
            }
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).check { view, missing ->
                if (missing != null) throw missing
                val primary = view as Button
                val root = primary.rootView
                for (id in listOf(R.id.swiggyStepAcknowledgement, R.id.swiggyStepQuantityAcknowledgement)) {
                    root.findViewById<CheckBox>(id).isChecked = true
                    assertEquals("Add to cart", primary.text.toString())
                    assertFalse(primary.isEnabled)
                    assertFalse(primary.performClick())
                }
                assertEquals(0, primaryCalls)
            }
            scenario.onActivity { dialog!!.show(screen) }
            packGroup.check { view, missing ->
                if (missing != null) throw missing
                val group = view as RadioGroup
                oldChoice.performClick() // Detached, unconsumed previous presentation.
                assertEquals(0, changes)
                val first = group.getChildAt(0) as RadioButton
                val second = group.getChildAt(1) as RadioButton
                assertTrue(second.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(1, changes)
                first.performClick() // A second tap cannot change the selection or invoke another action.
                assertTrue(second.isChecked)
                assertFalse(first.isChecked)
                assertEquals(1, changes)
            }
            scenario.onActivity { dialog!!.show(screen.copy(rows = emptyList(), blockedPrimaryLabel = null,
                acknowledgement = null, quantityAcknowledgement = null)) }
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).check { view, missing ->
                if (missing != null) throw missing
                val primary = view as Button
                assertNull(primary.rootView.findViewById<View>(R.id.swiggyStepInlinePackChoices))
                assertTrue(primary.isEnabled)
                primary.performClick()
                assertEquals(1, primaryCalls)
            }
        } finally {
            scenario.onActivity { dialog?.dismiss() }
            scenario.close()
        }
    }
}

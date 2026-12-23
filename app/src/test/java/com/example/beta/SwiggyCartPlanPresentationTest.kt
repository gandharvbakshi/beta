package com.example.beta

import com.example.beta.SwiggyMcpClient.CartPlan
import com.example.beta.SwiggyMcpClient.CartPlanChange
import com.example.beta.SwiggyMcpClient.CartPlanItem
import com.example.beta.SwiggyMcpClient.CartPlanSnapshot
import org.junit.Assert.*
import org.junit.Test

/** Independent projection tests: requested quantities are not quantities being added. */
class SwiggyCartPlanPresentationTest {
    private data class Line(val source: String, val product: String, val units: Int, val price: Long,
                            val basis: String = "stated")

    private fun review(vararg lines: Line): SwiggyBasketReview {
        val instruction = lines.joinToString(", ") { it.source }
        var offset = 0
        val rows = lines.mapIndexed { index, line ->
            val start = offset
            offset += line.source.length + 2
            val offer = """{"spinId":"spin-${line.product}","skuId":"sku-${line.product}",
                "name":"${line.product}","variant":"500 g","cartUnits":${line.units},
                "unitPricePaise":${line.price},"linePricePaise":${line.units * line.price},
                "previouslyBought":false,"maxUnits":20,"quantityMode":"target","quantityBasis":"${line.basis}"}"""
            """{"id":"row$index","source":{"text":"${line.source}","start_utf16":$start,
                "end_utf16":${start + line.source.length}},"name":"${line.product}",
                "selected":$offer,"choices":[$offer],"reason":null}"""
        }.joinToString(",")
        return requireNotNull(SwiggyBasketReview.parse("""{
            "contract_version":"swiggy-basket-review-v2",
            "reviewId":"12345678-1234-4234-8234-123456789012","addressId":"saved-home",
            "instruction":"$instruction","provider":"openai","expiresInSeconds":600,
            "actionAllowed":false,"coverageClear":true,"complete":true,
            "totalEstimatePaise":${lines.sumOf { it.units * it.price }},
            "warnings":[],"disclosures":[],"rows":[$rows]
        }""", instruction, "saved-home", "openai"))
    }

    private fun item(product: String, count: Int) = CartPlanItem("spin-$product", count, "sku-$product")
    private fun change(product: String, from: Int, to: Int) = CartPlanChange(
        "spin-$product", if (from == 0) "add" else "increase", product, from, to,
    )
    private fun plan(existing: List<CartPlanItem>, proposed: List<CartPlanItem>, vararg changes: CartPlanChange) =
        CartPlan(changes.toList(), existing.size, "synthetic-token", true,
            snapshot = CartPlanSnapshot(existing, proposed))

    @Test fun targetTwoWithOneAlreadyInCartShowsOneToTwoAndPricesOnlyOneAddition() {
        val receipt = review(Line("two packs oats", "oats", 2, 7000))
        val plan = plan(listOf(item("oats", 1)), listOf(item("oats", 2)), change("oats", 1, 2))
        assertEquals("Cart line: 1 → 2 packs", swiggyCartLineChange("spin-oats", plan.changes, false))
        assertEquals(7000L, swiggyAddedItemEstimatePaise(receipt, plan))
        assertEquals(14000L, receipt.totalEstimatePaise)
    }

    @Test fun aLargerExistingLineIsNotShownAsTheSmallerRequestOrChargedAgain() {
        val receipt = review(Line("two packs oats", "oats", 2, 7000), Line("one milk", "milk", 1, 3000))
        val plan = plan(listOf(item("oats", 3)), listOf(item("oats", 3), item("milk", 1)), change("milk", 0, 1))
        assertEquals("Already in your cart: 3; no change",
            swiggyCartLineChange("spin-oats", plan.changes, false, plan.snapshot!!.existingItems))
        assertEquals(3000L, swiggyAddedItemEstimatePaise(receipt, plan))
    }

    @Test fun repeatedRowsShareOneCombinedCartChangeAndAreNotChargedTwice() {
        val receipt = review(Line("two packs oats", "oats", 2, 7000), Line("three packs oats", "oats", 3, 7000))
        val request = requireNotNull(SwiggyCartReviewRequest.buildServer(receipt))
        assertEquals(5, request.requestedItems.single().quantity)
        val plan = plan(emptyList(), listOf(item("oats", 5)), change("oats", 0, 5))
        assertEquals("Combined cart line: 0 → 5 packs", swiggyCartLineChange("spin-oats", plan.changes, true))
        assertEquals(35000L, swiggyAddedItemEstimatePaise(receipt, plan))
        assertEquals(2, receipt.rows.size)
    }

    @Test fun missingUnverifiedOrContradictorySnapshotsNeverProduceAnAddedCost() {
        val receipt = review(Line("two packs oats", "oats", 2, 7000))
        val valid = plan(listOf(item("oats", 1)), listOf(item("oats", 2)), change("oats", 1, 2))
        assertNull(swiggyAddedItemEstimatePaise(receipt, valid.copy(snapshot = null)))
        assertNull(swiggyAddedItemEstimatePaise(receipt, valid.copy(snapshot = valid.snapshot!!.copy(
            proposedItems = listOf(item("oats", 2).copy(skuId = "other-sku"))))))
        assertNull(swiggyAddedItemEstimatePaise(receipt, valid.copy(snapshot = valid.snapshot!!.copy(
            existingItems = listOf(item("oats", 3))))))
        assertNull(swiggyAddedItemEstimatePaise(receipt, valid.copy(changes = listOf(change("oats", 0, 2)))))
        assertNull(swiggyAddedItemEstimatePaise(receipt, valid.copy(changes = listOf(change("milk", 0, 1)))))
    }

    @Test fun noChangeRetainsActualExistingQuantityButDoesNotInventAnAdditionEstimate() {
        val receipt = review(Line("two packs oats", "oats", 2, 7000))
        val plan = plan(listOf(item("oats", 3)), listOf(item("oats", 3)))
        assertEquals("Already in your cart: 3; no change",
            swiggyCartLineChange("spin-oats", plan.changes, false, plan.snapshot!!.existingItems))
        assertNull(swiggyAddedItemEstimatePaise(receipt, plan))
        assertEquals("No quantity change shown in this plan", swiggyCartLineChange("spin-oats", emptyList(), false))
    }

    @Test fun malformedChangesDoNotFabricateAnEmptyCartOrAnIncrease() {
        for (change in listOf(
            CartPlanChange("spin-oats", "increase", "oats", null, 2),
            CartPlanChange("spin-oats", "increase", "oats", 1, null),
            change("oats", -1, 2), change("oats", 3, 2),
        )) {
            val text = swiggyCartLineChange("spin-oats", listOf(change), false)
            assertFalse(text, text.contains("0 →"))
            assertFalse(text, text.contains("-1"))
            assertFalse(text, text.contains("3 → 2"))
        }
    }

    @Test fun theRealRowProjectionShowsRequestedAndActualAmountsSeparately() {
        val receipt = review(Line("two packs oats", "oats", 2, 7000))
        val plan = plan(listOf(item("oats", 1)), listOf(item("oats", 2)), change("oats", 1, 2))
        val row = swiggyServerBasketRows(receipt, SwiggyCartReviewRequest.buildServer(receipt), plan) {}.single()
        assertTrue(row.detail!!.contains("Selected amount: 2 packs"))
        assertTrue(row.detail!!.contains("Cart line: 1 → 2 packs"))
        assertTrue(row.detail!!.contains("You said: two packs oats"))
        assertEquals(SwiggyStepTone.SUCCESS, row.tone)
    }

    @Test fun theRealRowProjectionDoesNotGreenCheckTheSmallerTargetOverAnExistingLargerLine() {
        val receipt = review(Line("two packs oats", "oats", 2, 7000), Line("one milk", "milk", 1, 3000))
        val plan = plan(listOf(item("oats", 3)), listOf(item("oats", 3), item("milk", 1)), change("milk", 0, 1))
        val rows = swiggyServerBasketRows(receipt, SwiggyCartReviewRequest.buildServer(receipt), plan) {}
        assertTrue(rows[0].detail!!.contains("Already in your cart: 3; no change"))
        assertEquals("No change", rows[0].badge)
        assertEquals(SwiggyStepTone.NEUTRAL, rows[0].tone)
        assertTrue(rows[1].detail!!.contains("Cart line: 0 → 1 packs"))
        assertEquals(SwiggyStepTone.SUCCESS, rows[1].tone)
    }

    @Test fun repeatedRowsRemainVisibleAndSuggestedWhileShowingOneCombinedLine() {
        val receipt = review(Line("two packs oats", "oats", 2, 7000), Line("three packs oats", "oats", 3, 7000))
        val plan = plan(emptyList(), listOf(item("oats", 5)), change("oats", 0, 5))
        val rows = swiggyServerBasketRows(receipt, SwiggyCartReviewRequest.buildServer(receipt), plan) {}
        assertEquals(2, rows.size)
        rows.forEach { row ->
            assertTrue(row.detail!!.contains("Requested together: 5 packs"))
            assertTrue(row.detail!!.contains("Combined cart line: 0 → 5 packs"))
            assertEquals(SwiggyStepTone.AMBER, row.tone)
        }
        assertTrue(rows[0].detail!!.contains("You said: two packs oats"))
        assertTrue(rows[1].detail!!.contains("You said: three packs oats"))
    }

    @Test fun defaultOneIsShownAsSuggestedNotAsAQuantityTheUserStated() {
        val receipt = review(Line("oats", "oats", 1, 7000, "default_one"))
        val plan = plan(emptyList(), listOf(item("oats", 1)), change("oats", 0, 1))
        val row = swiggyServerBasketRows(receipt, SwiggyCartReviewRequest.buildServer(receipt), plan) {}.single()
        assertTrue(row.detail!!.contains("Suggested amount: 1 pack"))
        assertFalse(row.detail!!.contains("You asked for"))
        assertEquals(SwiggyStepTone.AMBER, row.tone)
        assertEquals("Suggested pack amount", row.badge)
    }
}

package com.example.beta

import com.example.beta.automation.IntentCartQuantityMode
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class SwiggyServerReviewBindingTest {
    private fun review(basis: String = "stated"): SwiggyBasketReview {
        val file = File("../scripts/fixtures/nov14_basket_review_v2.json").takeIf { it.exists() }
            ?: File("scripts/fixtures/nov14_basket_review_v2.json")
        var text = file.readText().replace("\"quantityBasis\": \"stated\"", "\"quantityBasis\": \"$basis\"")
        if (basis == "default_one") text = text.replace("two packs oats", "oats")
            .replace("\"end_utf16\": 14", "\"end_utf16\": 4")
            .replace("\"cartUnits\": 2", "\"cartUnits\": 1").replace("14000", "7000")
        return requireNotNull(SwiggyBasketReview.parse(text, if (basis == "default_one") "oats" else "two packs oats", "saved-home", "openai"))
    }

    @Test fun serverRequestUsesSelectedExactTargetsAndNeverForgesLegacyItems() {
        val receipt = review()
        val request = requireNotNull(SwiggyCartReviewRequest.buildServer(receipt))
        assertTrue(request.origin is SwiggyCartReviewOrigin.Server)
        assertSame(receipt, (request.origin as SwiggyCartReviewOrigin.Server).review)
        val item = request.requestedItems.single()
        assertEquals("spin-oats", item.spinId)
        assertEquals("sku-oats", item.skuId)
        assertEquals(2, item.quantity)
        assertEquals(IntentCartQuantityMode.TARGET, item.quantityMode)
        assertEquals(20, item.cataloguePurchaseLimit!!.maxUnits)
        assertTrue(request.quantityProposals.isEmpty())
        assertEquals(request, SwiggyCartReviewRequest.buildServer(receipt))
        assertNotEquals(request, SwiggyCartReviewRequest.buildServer(review()))
    }

    @Test fun convertedEvidenceNeedsConsentBoundToTheExactReceiptInstance() {
        val request = requireNotNull(SwiggyCartReviewRequest.buildServer(review("converted")))
        val proposals = request.quantityProposals
        assertEquals(1, proposals.size)
        assertTrue(proposals.single().evidence is SwiggyQuantityProposalEvidence.Server)
        val gate = SwiggyQuantityProposalGate()
        gate.prepare(1L, "saved-home", "token", proposals)
        assertFalse(gate.canApply(1L, "saved-home", "token", proposals))
        assertTrue(gate.acknowledge(1L, "saved-home", "token", proposals, true))
        assertTrue(gate.canApply(1L, "saved-home", "token", proposals))
        val refetched = requireNotNull(SwiggyCartReviewRequest.buildServer(review("converted")))
        assertFalse(gate.canApply(1L, "saved-home", "token", refetched.quantityProposals))
        assertFalse(gate.canApply(1L, "saved-home", "token", proposals))
    }

    @Test fun defaultOneEvidenceIsNotAutomaticallyAcknowledged() {
        val request = requireNotNull(SwiggyCartReviewRequest.buildServer(review("default_one")))
        val gate = SwiggyQuantityProposalGate()
        gate.prepare(1L, "saved-home", "token", request.quantityProposals)
        assertFalse(gate.consumeForApply(1L, "saved-home", "token", request.quantityProposals))
    }

    @Test fun serverEvidenceCannotBindAnotherAddressOrAlterItsSelectedRow() {
        val proposal = requireNotNull(SwiggyCartReviewRequest.buildServer(review("converted"))).quantityProposals.single()
        val gate = SwiggyQuantityProposalGate()
        assertThrows(IllegalArgumentException::class.java) {
            gate.prepare(1L, "other-home", "token", listOf(proposal))
        }
        for (changed in listOf(proposal.copy(quantity = 3), proposal.copy(source = "other source"),
            proposal.copy(spinId = "other"), proposal.copy(skuId = "other"), proposal.copy(rowIndex = 1))) {
            assertThrows(IllegalArgumentException::class.java) {
                gate.prepare(1L, "saved-home", "token", listOf(changed))
            }
        }
    }

    @Test fun aForgedCallbackRevokesPreviouslyCheckedConsent() {
        val proposals = requireNotNull(SwiggyCartReviewRequest.buildServer(review("converted"))).quantityProposals
        val gate = SwiggyQuantityProposalGate()
        gate.prepare(1L, "saved-home", "token", proposals)
        assertTrue(gate.acknowledge(1L, "saved-home", "token", proposals, true))
        assertFalse(gate.canApply(1L, "saved-home", "token", listOf(proposals.single().copy(quantity = 3))))
        assertFalse(gate.canApply(1L, "saved-home", "token", proposals))
    }

    @Test fun receiptLifetimeStartsAtSendAndNeverExtendsWithAResponseOrClockRollback() {
        assertTrue(SwiggyServerBasketBinding.withinTtl(1_000L, 600, 585_999L))
        assertFalse(SwiggyServerBasketBinding.withinTtl(1_000L, 600, 586_000L))
        assertFalse(SwiggyServerBasketBinding.withinTtl(1_000L, 600, 999L))
        assertFalse(SwiggyServerBasketBinding.withinTtl(Long.MIN_VALUE, 600, Long.MAX_VALUE))
        assertFalse(SwiggyServerBasketBinding.withinTtl(1_000L, 15, 1_000L))
        assertFalse(SwiggyServerBasketBinding.withinTtl(1_000L, 601, 1_000L))
    }

    @Test fun responseBindingIncludesOriginalSourceAddressAndProvider() {
        val selection = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED, 4L)
        val receipt = review()
        fun flight(text: String = "two packs oats", address: String = "saved-home", selected: GroceryIntentSelection.Enabled = selection) =
            SwiggyServerBasketFlight(1L, 1L, text, address, selected, 1_000L)
        assertTrue(SwiggyServerBasketBinding.responseMatches(flight(), receipt))
        assertFalse(SwiggyServerBasketBinding.responseMatches(flight(text = "three packs oats"), receipt))
        assertFalse(SwiggyServerBasketBinding.responseMatches(flight(address = "other-home"), receipt))
        assertFalse(SwiggyServerBasketBinding.responseMatches(flight(selected = selection.copy(mode = GroceryIntentPreferences.Mode.GEMINI)), receipt))
    }
}

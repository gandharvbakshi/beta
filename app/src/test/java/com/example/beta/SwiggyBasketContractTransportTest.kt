package com.example.beta

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** The actual client uses these flight-owned fields, not a response-selected contract. */
class SwiggyBasketContractTransportTest {
    private val selection = GroceryIntentSelection.Enabled(
        GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED, 7L,
    )

    private fun fixture(name: String): String = listOf(
        File("../scripts/fixtures/$name"), File("scripts/fixtures/$name"),
    ).first { it.isFile }.readText()

    private fun field(json: String, name: String): String =
        ((JsonParser(json).parseStrict() as JsonValue.Obj).members.getValue(name) as JsonValue.Str).value

    private fun flight(json: String, contract: String = field(json, "contract_version")) =
        SwiggyServerBasketFlight(1L, 2L, field(json, "instruction"), field(json, "addressId"),
            selection, 1_000L, contract)

    @Test fun bothNegotiatedContractsRoundTripThroughTheSameCapturedFlight() {
        for (name in listOf("nov14_basket_review_v2.json", "nov16_basket_scope_v3.json")) {
            val body = fixture(name)
            val flight = flight(body)
            val payload = flight.requestPayload()
            assertEquals(setOf("contract_version", "instruction", "addressId", "provider"), payload.keys)
            for (key in payload.keys) assertEquals(field(body, key), payload[key])
            val review = requireNotNull(flight.decodeResponse(body))
            assertTrue(SwiggyServerBasketBinding.responseMatches(flight, review))
            assertEquals(flight.contractVersion, review.contractVersion)
            assertFalse(review.actionAllowed)
            if (review.contractVersion == SwiggyBasketReview.SCOPED_CONTRACT) {
                // Transport correctness is not qualification of the owner-linked UI/cart path.
                assertNull(SwiggyCartReviewRequest.buildServer(review))
                assertEquals("low fat", review.rows[0].requirements.single().requirement.source.text)
            }
        }
    }

    @Test fun negotiationCannotUpgradeOrDowngradeItselfFromAResponse() {
        for (name in listOf("nov14_basket_review_v2.json", "nov16_basket_scope_v3.json")) {
            val body = fixture(name)
            val opposite = if (field(body, "contract_version") == SwiggyBasketReview.CONTRACT)
                SwiggyBasketReview.SCOPED_CONTRACT else SwiggyBasketReview.CONTRACT
            assertNull(flight(body, opposite).decodeResponse(body))
            assertFalse(SwiggyServerBasketBinding.responseMatches(flight(body, opposite),
                requireNotNull(flight(body).decodeResponse(body))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            flight(fixture("nov16_basket_scope_v3.json"), "unknown")
        }
    }

    @Test fun requestPayloadCannotBeMutatedAndDoesNotRewriteUserText() {
        val text = "ಎರಡು ಹಾಲು; \"tea\"\nwithout sugar"
        val flight = SwiggyServerBasketFlight(1, 1, text, "saved-home", selection, 1000,
            SwiggyBasketReview.SCOPED_CONTRACT)
        val payload = flight.requestPayload()
        assertEquals(text, payload["instruction"])
        assertThrows(UnsupportedOperationException::class.java) {
            (payload as MutableMap<String, String>)["contract_version"] = SwiggyBasketReview.CONTRACT
        }
        assertEquals(SwiggyBasketReview.SCOPED_CONTRACT, flight.requestPayload()["contract_version"])
        assertFalse(flight.toString().contains(text))
    }

    @Test fun expectedContractNeverReplacesAddressProviderOrInstructionBinding() {
        val body = fixture("nov16_basket_scope_v3.json")
        val original = flight(body)
        val changedAddress = SwiggyServerBasketFlight(1, 2, original.instruction, "another-home", selection,
            1000, original.contractVersion)
        val changedProvider = SwiggyServerBasketFlight(1, 2, original.instruction, original.addressId,
            selection.copy(mode = GroceryIntentPreferences.Mode.GEMINI), 1000, original.contractVersion)
        val changedText = SwiggyServerBasketFlight(1, 2, original.instruction + " extra", original.addressId,
            selection, 1000, original.contractVersion)
        for (changed in listOf(changedAddress, changedProvider, changedText)) {
            assertNull(changed.decodeResponse(body))
            assertFalse(SwiggyServerBasketBinding.responseMatches(changed,
                requireNotNull(original.decodeResponse(body))))
        }
    }
}

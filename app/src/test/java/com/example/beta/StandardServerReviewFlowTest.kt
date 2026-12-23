package com.example.beta

import com.example.beta.SwiggyMcpClient.SwiggyMcpResult
import org.junit.Assert.*
import org.junit.Test

class StandardServerReviewFlowTest {
    @Test fun consentingToServerV3NeverAlsoSelectsLocallyOnTheNewPrivatePath() {
        for (privateShelf in listOf(false,true)) for (server in listOf(false,true))
            for (contract in listOf(SwiggyBasketReview.CONTRACT, SwiggyBasketReview.SCOPED_CONTRACT)) {
                val expected = privateShelf && !server && contract == SwiggyBasketReview.SCOPED_CONTRACT
                assertEquals(expected, useLegacyShelfBeforeConsentedReview(privateShelf,server,contract))
            }
    }
    private class Harness {
        val words = "  two boxes of tissues and milk without sugar  "
        var now = 100L
        var current = true
        var addressCurrent = true
        var closed = 0
        var edits = 0
        var reconnect = 0
        val screens = mutableListOf<SwiggyStepScreen>()
        val callbacks = mutableListOf<SwiggyCallback<StandardServerReview>>()
        val ids = mutableListOf<String>()
        val flow = StandardServerReviewFlow(words, { now }, { current }, { addressCurrent && it == "a" },
            { instruction, address, id, cb ->
                assertEquals(words, instruction)
                assertEquals("a", address)
                ids += id
                callbacks += cb
            }, { screens += it }, { edits++ }, { closed++ }, { reconnect++ })
        fun answer(call: Int = 0) {
            val result = StandardServerReview.decode("""{"version":"standard-review-v1","requestId":"${ids[call]}",
                "addressId":"a","rows":[{"source":"two boxes of tissues","status":"selected",
                "reason":"matched","offer":{"name":"Facial tissues","pack":"box of 100",
                "cartUnits":2,"unitPricePaise":6750}},{"source":"milk without sugar","status":"not_matched",
                "reason":"insufficient_evidence","offer":null}]}""", words, "a", ids[call])
            callbacks[call](SwiggyMcpResult.Success(result))
        }
    }

    @Test fun verbatimSubmissionDisplaysServerOrderPricesQuantitiesAndHoldsWithoutLocalSelection() {
        val h = Harness()
        h.flow.choose("a"); h.flow.choose("a")
        assertEquals(1, h.ids.size)
        h.answer()
        with(h.screens.last()) {
            assertEquals(listOf("two boxes of tissues","milk without sugar"), rows.map { it.title })
            assertTrue(rows[0].detail!!.contains("2 × ₹67.5"))
            assertEquals("Not selected", rows[1].badge)
            assertTrue(rows.all { it.action == null && it.inlinePackChoices.isEmpty() })
            assertEquals("Edit your list", primary!!.label)
            primary.onClick(); assertEquals(1,h.edits)
            assertEquals("Done", secondary!!.label)
        }
    }

    @Test fun noSilentFallbackAndExplicitRetryCannotReplayAnOldResult() {
        val h = Harness()
        h.flow.choose("a")
        h.callbacks[0](SwiggyMcpResult.Failure("Unavailable"))
        val retry = h.screens.last().primary!!
        assertEquals("Try again", retry.label)
        assertEquals(1,h.ids.size)
        retry.onClick(); retry.onClick()
        assertEquals(2,h.ids.distinct().size)
        val n = h.screens.size
        h.answer(0); assertEquals(n,h.screens.size)
        h.answer(1); h.answer(1)
        assertEquals(n+1,h.screens.size)
        retry.onClick(); assertEquals(2,h.ids.size)
    }

    @Test fun possibleMilkIsDisclosedInVisibleTextNotCountedAndHasNoAction() {
        val id = "38c9dac1-9a1f-472c-9999-1be742783f98"
        val body = """{"version":"standard-review-v1","requestId":"$id","addressId":"a","rows":[
            {"source":"plain milk","status":"suggested","reason":"flavour_unconfirmed","offer":{
            "name":"Demo Toned Milk","pack":"500 ml pouch","cartUnits":1,"unitPricePaise":3000}},
            {"source":"sugar","status":"selected","reason":"matched","offer":{
            "name":"Sugar","pack":"1 kg","cartUnits":1,"unitPricePaise":5000}}]}"""
        val result = StandardServerReview.decode(body, "plain milk, sugar", "a", id, allowOrdinarySuggestions = true)
        val screen = standardServerReviewScreen(result, {}, {})
        assertTrue(screen.message.startsWith("1 of 2 matched"))
        val row = screen.rows.first()
        assertEquals(SwiggyStepTone.AMBER, row.tone)
        assertEquals("Possible option · Not selected", row.badge)
        assertTrue(row.detail!!.contains("Demo Toned Milk · 500 ml pouch"))
        assertTrue(row.detail.contains("Swiggy doesn’t say whether this milk is flavoured."))
        assertTrue(screen.standardReviewAnnouncement().contains("Swiggy doesn’t say whether this milk is flavoured."))
        assertTrue(screen.standardReviewAnnouncement().contains("Not selected"))
        assertTrue(row.action == null && row.secondaryAction == null && row.inlinePackChoices.isEmpty())
        assertEquals("Suggested", screen.rows.last().badge)
    }

    @Test fun aPastSessionOrChangedModeCannotPublishAndAnExpiredOrChangedAddressClosesSafely() {
        for (which in 0..2) {
            val h = Harness()
            h.flow.choose("a")
            when (which) { 0 -> h.current=false; 1 -> h.addressCurrent=false; else -> h.now+=100_000 }
            h.answer()
            assertTrue(h.screens.all { it.rows.isEmpty() })
            assertEquals(if (which==0) 0 else 1,h.closed)
        }
    }

    @Test fun default_review_does_not_allow_new_private_preview_suggestion_reasons() {
        val id = "38c9dac1-9a1f-472c-9999-1be742783f98"
        for (privateReview in listOf(false, true)) {
            for (reason in listOf("check_product", "closest_size")) {
                val body = """{"version":"standard-review-v1","requestId":"$id","addressId":"a","rows":[
                    {"source":"milk","status":"suggested","reason":"$reason","offer":{
                    "name":"Demo Toned Milk","pack":"500 ml pouch","cartUnits":1,"unitPricePaise":3000}}]}"""
                assertTrue(runCatching { StandardServerReview.decode(body, "milk", "a", id, privateReview) }.isFailure)
            }
        }
    }

    @Test fun reconnectIsExplicitNotAnotherShoppingRequest() {
        val h = Harness()
        h.flow.choose("a")
        h.callbacks[0](SwiggyMcpResult.Failure("Sign in",reconnectRequired=true))
        assertEquals(1,h.reconnect)
        assertEquals(1,h.ids.size)
    }

    @Test fun authoredHandoffKeepsWhitespaceAndNumbersWhenSubmittingOriginalWords() {
        val words = "  2 x 100 g\nwithout salt  "
        val token = SwiggyOrderHandoff.issue(words, preserveWords = true)
        assertEquals(words, SwiggyOrderHandoff.consume(token))
        assertNull(SwiggyOrderHandoff.consume(token))
    }
}

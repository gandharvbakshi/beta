package com.example.beta

import org.junit.Assert.*
import org.junit.Test

class StandardServerReviewTest {
    private val id = "1e81af21-6e46-495d-8e86-a687081a34b2"
    private val address = "test-address"
    private val original = "  दो boxes, then साबुन without perfume  "
    private val body = """{"version":"standard-review-v1","requestId":"$id","addressId":"$address","rows":[
      {"source":"दो boxes","status":"selected","reason":"matched","offer":{"name":"Édition familiale","pack":"80 pulls / box","cartUnits":2,"unitPricePaise":10325}},
      {"source":"then साबुन without perfume","status":"not_matched","reason":"insufficient_evidence","offer":null}]}"""
    private fun decode(json: String = body, text: String = original, addr: String = address, req: String = id) =
        StandardServerReview.decode(json, text, addr, req)

    @Test fun displaysServerDecisionWithoutSecondProductClassifier() {
        val rows = decode().rows
        assertEquals(2, rows.size)
        assertEquals("Édition familiale", rows[0].offer!!.name)
        assertEquals("80 pulls / box", rows[0].offer!!.pack)
        assertEquals(10325L, rows[0].offer!!.unitPricePaise)
        assertEquals(2, rows[0].offer!!.cartUnits)
        assertNull(rows[1].offer)
        assertEquals("insufficient_evidence", rows[1].reason)
        assertFalse(rows.toString().contains("साबुन"))
    }

    @Test fun serverRouteFixtureRendersTwoSuggestionsAndTheHeldMiddleRow() {
        val relative = "scripts/fixtures/standard_server_review_v1.json"
        val fixture = listOf(java.io.File(relative), java.io.File("../$relative")).first { it.isFile }
        val review = StandardServerReview.decode(fixture.readText(),
            "Guavas, two boxes of facial tissues, and one bottle of dishwashing liquid", "synthetic-home",
            "38c9dac1-9a1f-472c-9999-1be742783f98")
        assertEquals(listOf("Pink Guavas", null, "Lemon Dishwashing Liquid"), review.rows.map { it.offer?.name })
        assertEquals("insufficient_evidence", review.rows[1].reason)
        assertEquals(8600L, review.rows.sumOf { it.offer?.let { o -> o.cartUnits * o.unitPricePaise } ?: 0L })
    }

    @Test fun cannotRebindToAnotherRequestAddressOrDifferentSource() {
        assertThrows(RuntimeException::class.java) { decode(req = id.replaceFirst("1","2")) }
        assertThrows(RuntimeException::class.java) { decode(addr = "other") }
        assertThrows(RuntimeException::class.java) { decode(text = original.replace("without","with")) }
        assertThrows(RuntimeException::class.java) { decode(text = "then साबुन without perfume, दो boxes") }
        assertThrows(RuntimeException::class.java) { decode(body.replace("then साबुन without perfume","दो boxes")) }
        assertThrows(RuntimeException::class.java) { decode(text = "$original except if unavailable") }
        assertThrows(RuntimeException::class.java) { decode(text = original.replace("boxes,", "boxes or else juice,")) }
    }

    @Test fun acceptsServerDelimitedHinglishButNeverSwallowsAQualifier() {
        val words = original.replace("boxes, then", "boxes aur then")
        assertEquals(2, decode(text = words).rows.size)
        assertThrows(RuntimeException::class.java) {
            decode(text = words.replace(" aur ", " aur without sugar aur "))
        }
    }

    @Test fun cannotSmuggleActionFieldsOrPricesOrTreatUnknownAsAMatch() {
        listOf(
            body.replace("\"rows\":", "\"confirmationToken\":\"not-allowed\",\"rows\":"),
            body.replace("\"pack\":", "\"spinId\":\"not-allowed\",\"pack\":"),
            body.replace("\"cartUnits\":2", "\"cartUnits\":1,\"cartUnits\":2"),
            body.replace("10325", "10.325"), body.replace("10325", "-10325"),
            body.replace("10325", "1000000001"), body.replace("\"cartUnits\":2", "\"cartUnits\":0"),
            body.replace("\"matched\"", "\"wrong_form\""), body.replace("\"not_matched\"", "\"selected\""),
            body.replace("insufficient_evidence", "magic"), body.replace("familiale", "\\u202Eevil"),
            "[".repeat(2000) + "]".repeat(2000),
        ).forEach { assertThrows(RuntimeException::class.java) { decode(it) } }
    }

    @Test fun suggestionsAreOptInAndCannotBeUpgradedToMatchesOrCommands() {
        val alternate = body.replace("\"selected\",\"reason\":\"matched\"",
            "\"suggested\",\"reason\":\"flavour_unconfirmed\"")
        fun opted(json: String) = StandardServerReview.decode(json, original, address, id, allowOrdinarySuggestions = true)
        assertThrows(RuntimeException::class.java) { decode(alternate) }
        assertEquals("suggested", opted(alternate).rows[0].status)
        assertEquals("Édition familiale", opted(alternate).rows[0].offer!!.name)
        assertEquals("selected", opted(body).rows[0].status) // legacy server, new client
        listOf(alternate.replace("\"suggested\"", "\"selected\""),
            alternate.replace("flavour_unconfirmed", "matched"),
            alternate.replace("flavour_unconfirmed", "unknown"),
            alternate.replace("not_matched", "suggested"),
            alternate.replace("10325", "-10"),
            alternate.replace("\"pack\":", "\"skuId\":\"not-allowed\",\"pack\":")
        ).forEach { assertThrows(RuntimeException::class.java) { opted(it) } }
    }

    @Test fun onlyThePrivateOriginalWordsPostCanAdvertiseOrdinarySuggestions() {
        val path = StandardServerReview.PATH
        assertTrue(StandardServerReview.canRequestSuggestions("POST", path, true))
        assertFalse(StandardServerReview.canRequestSuggestions("POST", path, false))
        assertFalse(StandardServerReview.canRequestSuggestions("GET", path, true))
        for (other in listOf("/swiggy/basket/review", "/swiggy/recommendations/batch", "/swiggy/cart/apply", "/swiggy/checkout/place"))
            assertFalse(StandardServerReview.canRequestSuggestions("POST", other, true))
    }
}

package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SwiggyShelfUnitPriceTest {
    private val ids = """"spinId":"spin-a","skuId":"sku-a""""
    private val proof = """{"version":1,"source":"search_variation_explicit_unit_rate",$ids,"currency":"INR","amountPaise":12347}"""
    private fun candidateJson(quote: String) = """{$ids,"label":"Rice","catalogueUnitPrice":$quote}"""
    // The permissive reader keeps duplicate-key flags; test that the money reader itself rejects them.
    private fun read(raw: String) = SwiggyShelfUnitPrice.read(JsonParser(raw).parse() as JsonValue.Obj)
    private val unavailable = "Price not shown by shop."
    private val sellerFact = "sf1:" + "a".repeat(64)
    private fun marked(candidate: String = candidateJson(proof), token: String = sellerFact): String =
        candidate.dropLast(1) + ""","catalogueSellerFact":"$token"}"""
    private fun sellerRows(vararg candidates: String, merchandise: Boolean = true) =
        SwiggyMcpClient.parseRecommendationBatch(
            """{"merchandiseEvidenceVersion":1,"results":[${candidates.joinToString(",") { """{"candidates":[$it]}""" }}]}""",
            expectMerchandiseEvidence = merchandise,
        )

    @Test fun catalogueSellerFactNeedsRequestedMerchandiseAndAnExactBoundPrice() {
        val candidate = marked()
        assertEquals(sellerFact, sellerRows(candidate).single().candidates.single().catalogueSellerFact)
        assertNull(sellerRows(candidate, merchandise = false).single().candidates.single().catalogueSellerFact)
        for (bad in listOf(marked(candidateJson("null")), marked(candidateJson(proof.replace("sku-a", "other"))),
            marked(token = "sf1:" + "A".repeat(64)), marked(token = "sf1:" + "a".repeat(65)),
            candidate.replace("\"catalogueSellerFact\":", "\"sku_id\":\"other\",\"catalogueSellerFact\":"))) {
            assertNull(sellerRows(bad).single().candidates.single().catalogueSellerFact)
        }
        // A duplicated JSON key invalidates the entire response before any offer is read.
        val duplicated = candidate.replace("\"catalogueSellerFact\":", "\"catalogueSellerFact\":\"$sellerFact\",\"catalogueSellerFact\":")
        val failure = runCatching { sellerRows(duplicated) }.exceptionOrNull()
        assertEquals("Duplicate JSON field", (failure as? IllegalArgumentException)?.message)
    }

    @Test fun repeatedSellerFactsCannotSurviveOmissionsConflictingValuesOrReusedIdentity() {
        val first = marked()
        assertEquals(listOf(sellerFact, sellerFact),
            sellerRows(first, first).map { it.candidates.single().catalogueSellerFact })
        for (other in listOf(candidateJson(proof), marked(token = "sf1:" + "b".repeat(64)),
            first.replace("12347", "22347"), first.replace("sku-a", "sku-other"), first.replace("spin-a", "spin-other"))) {
            for (pair in listOf(listOf(first, other), listOf(other, first))) {
                sellerRows(*pair.toTypedArray()).forEach { assertNull(it.candidates.single().catalogueSellerFact) }
                val separate = pair.map { sellerRows(it).single() }
                SwiggyMcpClient.reconcileCatalogueVetoes(separate).forEach {
                    assertNull(it.candidates.single().catalogueSellerFact)
                }
            }
        }
        val omittedSuggestion = """{"merchandiseEvidenceVersion":1,"results":[{"candidates":[$first],
            "suggested":${candidateJson(proof)}}]}"""
        val row = SwiggyMcpClient.parseRecommendationBatch(omittedSuggestion, expectMerchandiseEvidence = true).single()
        assertNull(row.candidates.single().catalogueSellerFact)
        assertNull(row.suggested?.catalogueSellerFact)
    }

    @Test fun anotherObservationOfTheSameSkuCannotHideAPriceChange() {
        fun row(json: String) = SwiggyMcpClient.parseRecommendationBatch("""{"results":[{"candidates":[$json]}]}""").single()
        val first = row(candidateJson(proof))
        for (other in listOf(row(candidateJson(proof.replace("12347", "22347"))), row(candidateJson("null")))) {
            for (order in listOf(listOf(first, other), listOf(other, first))) {
                val combined = SwiggyMcpClient.reconcileCatalogueVetoes(order)
                combined.forEach { assertNull(it.candidates.single().catalogueUnitPrice) }
            }
        }
    }

    @Test fun boundPaiseQuoteReachesExactUnitAndLineAmountsWithOptionalRate() {
        val raw = candidateJson(proof)
        val parsed = SwiggyMcpClient.parseRecommendationBatch("""{"results":[{"candidates":[$raw]}]}""")
            .single().candidates.single()
        assertEquals(SwiggyShelfUnitPrice("spin-a", "sku-a", 12347L), read(raw))
        assertEquals(read(raw), parsed.catalogueUnitPrice)
        assertEquals("₹123.47 each · ₹370.41 for 3", swiggyPackPriceLine(3, parsed, null))
        assertEquals("₹123.47 each · ₹370.41 for 3 · about ₹493.88/kg",
            swiggyPackPriceLine(3, parsed, GroceryPackMeasure.of("250".toBigDecimal(), "g")))
        assertEquals("₹123.47 each · ₹246.94 for 2 · about ₹61.74/L",
            swiggyPackPriceLine(2, parsed, GroceryPackMeasure.of("2".toBigDecimal(), "l")))
        for (offer in listOf(parsed.copy(spinId = "other"), parsed.copy(skuId = "other"),
            parsed.copy(skuId = null), parsed.copy(catalogueUnitPrice = null))) {
            assertEquals(unavailable, swiggyPackPriceLine(3, offer, null))
        }
        for (n in listOf(-1, 0, 101)) assertEquals(unavailable, swiggyPackPriceLine(n, parsed, null))
    }

    @Test fun absentLegacyMalformedOrUnboundPricesCannotAcquireCurrencyOrScale() {
        for (raw in listOf("""{$ids,"price":123.47}""", """{$ids,"observed_price":123.47}""",
            """{$ids,"unitLevelPrice":"₹123.47/kg"}""", """{$ids}""", candidateJson("null"),
            candidateJson("12347"), candidateJson("""{"amountPaise":12347}"""),
            candidateJson(proof.replace("spin-a", "spin-b")), candidateJson(proof.replace("sku-a", "sku-b")),
            candidateJson(proof.replace("INR", "USD")), candidateJson(proof.replace("INR", "inr")),
            candidateJson(proof.replace("search_variation_explicit_unit_rate", "search_variation")),
            candidateJson(proof.replace("\"version\":1", "\"version\":2")),
            candidateJson(proof.replace("\"version\":1", "\"version\":\"1\"")),
            candidateJson(proof.replace("\"currency\"", "\"extra\":true,\"currency\"")),
            candidateJson(proof.replace("\"amountPaise\":", "\"amountPaise\":100,\"amountPaise\":")),
            candidateJson(proof).replace("\"label\":", "\"skuId\":\"sku-a\",\"label\":"))) {
            assertNull(raw, read(raw))
        }
        for (amount in listOf("0", "-1", "100000001", "9223372036854775808", "123.47", "12347.0",
            "1e3", "1e999", "\"12347\"", "\"NaN\"", "true", "null")) {
            assertNull(amount, read(candidateJson(proof.replace("12347", amount))))
        }
        for (amount in listOf(1L, 100_000_000L)) {
            assertEquals(amount, requireNotNull(read(candidateJson(proof.replace("12347", amount.toString())))).amountPaise)
        }
        assertEquals(unavailable, swiggyPackPriceLine(1, RecommendationCandidate("spin-a", "₹123.47 Rice", skuId = "sku-a"), null))
    }

    @Test fun reviewedInrContractShowsTwentySevenRupeesEachAndReconcilesSamePaise() {
        val contract = proof.replace("search_variation_explicit_unit_rate", "search_variation_inr_contract_v1")
            .replace("12347", "2700")
        val raw = candidateJson(contract)
        val parsed = SwiggyMcpClient.parseRecommendationBatch("""{"results":[{"candidates":[$raw]}]}""")
            .single().candidates.single()
        assertEquals(SwiggyShelfUnitPrice("spin-a", "sku-a", 2700L), read(raw))
        assertEquals(read(raw), parsed.catalogueUnitPrice)
        val screen = swiggyPackPriceLine(1, parsed, null)
        assertEquals("₹27 each · ₹27 for 1", screen)
        assertEquals(false, "0.27" in screen || "2700" in screen)
        for (bad in listOf(contract.replace("spin-a", "spin-b"), contract.replace("sku-a", "sku-b"),
            contract.replace("search_variation_inr_contract_v1", "search_variation"))) {
            assertNull(bad, read(candidateJson(bad)))
        }
        fun row(json: String) = SwiggyMcpClient.parseRecommendationBatch("""{"results":[{"candidates":[$json]}]}""").single()
        val explicit = row(candidateJson(proof.replace("12347", "2700")))
        val normalized = row(raw)
        assertEquals(explicit.candidates.single().catalogueUnitPrice, normalized.candidates.single().catalogueUnitPrice)
        assertEquals(normalized.candidates.single().catalogueUnitPrice, explicit.candidates.single().explicitUnitRate)
        assertNull(normalized.candidates.single().explicitUnitRate)
        for (order in listOf(listOf(explicit, normalized), listOf(normalized, explicit))) {
            SwiggyMcpClient.reconcileCatalogueVetoes(order).forEach {
                assertEquals(SwiggyShelfUnitPrice("spin-a", "sku-a", 2700L), it.candidates.single().catalogueUnitPrice)
                assertNull(it.candidates.single().explicitUnitRate)
            }
        }
    }

    @Test fun catalogueListingIdentityRejectsAnythingButOneDirectParentObservation() {
        val good = identityBody()
        val accepted = readIdentity(withIdentity(good))
        assertFalse(accepted.invalid)
        assertEquals("spin-a", accepted.identity?.spinId)
        assertEquals("sku-a", accepted.identity?.skuId)
        assertEquals(sellerFact, accepted.identity?.sellerFact)
        assertEquals("Zibble Wafers", accepted.identity?.productTitle)
        assertEquals("500 g", accepted.identity?.editionTitle)
        val repeatedTitle = readIdentity(withIdentity(identityBody(edition = "Garden Zibble Wafers")))
        assertEquals("Garden Zibble Wafers", repeatedTitle.identity?.editionTitle)
        assertEquals("Zibble Wafers", repeatedTitle.identity?.productTitle)
        val absent = readIdentity(marked())
        assertNull(absent.identity)
        assertFalse(absent.invalid)
        val explicitNull = readIdentity(marked().dropLast(1) + ""","catalogueListingIdentity":null}""")
        assertNull(explicitNull.identity)
        assertFalse(explicitNull.invalid)
        assertNull(readIdentity(withIdentity(good), allowed = false).identity)
        assertFalse(readIdentity(withIdentity(good), allowed = false).invalid)
        assertNull(readIdentity(withIdentity(good), fact = null).identity)
        assertTrue(readIdentity(withIdentity(good), fact = null).invalid)
        for (bad in listOf(
            identityBody(extra = ",\"note\":\"x\""),
            identityBody(product = " "),
            identityBody(product = "Zibble\\u0001Wafers"),
            identityBody(product = "a".repeat(161)),
            identityBody(product = "Zibble · Wafers"),
            identityBody(source = "search_variation"),
            identityBody(version = "\"1\""),
            identityBody(sku = "other"),
            identityBody(spin = "other"),
            identityBody(fact = "sf1:" + "b".repeat(64)),
            identityBody(edition = ""),
        )) {
            val rejected = readIdentity(withIdentity(bad))
            assertNull(bad, rejected.identity)
            assertTrue(bad, rejected.invalid)
        }
        val parsed = JsonParser(withIdentity(good)).parseStrict() as JsonValue.Obj
        val body = parsed.members.getValue("catalogueListingIdentity") as JsonValue.Obj
        val duplicated = parsed.copy(members = parsed.members +
            ("catalogueListingIdentity" to body.copy(duplicateKeys = setOf("productTitle"))))
        val duplicate = SwiggyMcpClient.readCatalogueListingIdentity(duplicated, sellerFact, SwiggyShelfUnitPrice.read(parsed), true)
        assertNull(duplicate.identity)
        assertTrue(duplicate.invalid)
        val thrown = runCatching { projected(withIdentity(good).replace(
            "\"catalogueListingIdentity\":", "\"catalogueListingIdentity\":$good,\"catalogueListingIdentity\":"), projection = true) }
        assertEquals("Duplicate JSON field", (thrown.exceptionOrNull() as? IllegalArgumentException)?.message)
    }

    @Test fun listingIdentityStaysWithTheRetainedFactAndDoesNotCrossANeighbor() {
        fun row(json: String, projection: Boolean) = projected(json, projection = projection).single().candidates.single()
        val wire = withIdentity(identityBody())
        val attached = row(wire, true)
        assertEquals("Zibble Wafers", attached.catalogueListingIdentity?.productTitle)
        assertEquals("500 g", attached.catalogueListingIdentity?.editionTitle)
        assertEquals(sellerFact, attached.catalogueSellerFact)
        assertFalse(attached.catalogueListingIdentityInvalid)
        val ignored = row(wire, false)
        assertNull(ignored.catalogueListingIdentity)
        assertFalse(ignored.catalogueListingIdentityInvalid)
        assertEquals(sellerFact, ignored.catalogueSellerFact)
        val oldShelf = row(marked(), true)
        assertNull(oldShelf.catalogueListingIdentity)
        assertFalse(oldShelf.catalogueListingIdentityInvalid)
        val malformed = row(withIdentity(identityBody(extra = ",\"extra\":true")), true)
        assertNull(malformed.catalogueListingIdentity)
        assertTrue(malformed.catalogueListingIdentityInvalid)
        assertEquals(sellerFact, malformed.catalogueSellerFact)
        assertFalse(row(withIdentity(identityBody(extra = ",\"extra\":true")), false).catalogueListingIdentityInvalid)
        val right = row(wire, true)
        val wrongSku = row(withIdentity(identityBody(sku = "sku-b")), true)
        assertNull(wrongSku.catalogueListingIdentity)
        assertTrue(wrongSku.catalogueListingIdentityInvalid)
        assertEquals(sellerFact, wrongSku.catalogueSellerFact)
        val repeated = projected(wire, wire, projection = true)
        assertEquals(listOf("Zibble Wafers", "Zibble Wafers"), repeated.map { it.candidates.single().catalogueListingIdentity?.productTitle })
        assertTrue(repeated.none { it.candidates.single().catalogueListingIdentityInvalid })
        val conflict = projected(wire, withIdentity(identityBody(product = "Zibble Wafers Powder")), projection = true)
        assertTrue(conflict.all {
            it.candidates.single().catalogueListingIdentity == null && it.candidates.single().catalogueListingIdentityInvalid &&
                it.candidates.single().catalogueSellerFact == sellerFact
        })
        val neighbor = projected(
            withIdentity(identityBody()),
            withIdentity(identityBody(spin = "spin-b", sku = "sku-b", product = "Quartz Oats")).replace("spin-a", "spin-b").replace("sku-a", "sku-b"),
            projection = true,
        )
        assertEquals("Zibble Wafers", neighbor[0].candidates.single().catalogueListingIdentity?.productTitle)
        assertEquals("Quartz Oats", neighbor[1].candidates.single().catalogueListingIdentity?.productTitle)
        assertEquals(right.catalogueSellerFact, neighbor[0].candidates.single().catalogueSellerFact)
        val missing = SwiggyMcpClient.reconcileCatalogueVetoes(listOf(
            SwiggyMcpClient.Recommendations(listOf(attached)),
            SwiggyMcpClient.Recommendations(listOf(attached.copy(catalogueSellerFact = null,
                catalogueListingIdentity = null))),
        ))
        assertTrue(missing.all { it.candidates.single().catalogueListingIdentity == null && it.candidates.single().catalogueListingIdentityInvalid })
    }

    private fun identityBody(product: String = "Zibble Wafers", edition: String = "500 g", spin: String = "spin-a",
                             sku: String = "sku-a", fact: String = sellerFact, source: String = "search_parent_display_v1",
                             version: String = "1", extra: String = "") =
        """{"version":$version,"source":"$source","spinId":"$spin","skuId":"$sku","sellerFact":"$fact","productTitle":"$product","editionTitle":"$edition"$extra}"""

    private fun withIdentity(body: String, candidate: String = marked()) =
        candidate.dropLast(1) + ""","catalogueListingIdentity":$body}"""

    private fun readIdentity(json: String, allowed: Boolean = true, fact: String? = sellerFact): SwiggyMcpClient.CatalogueListingIdentityRead {
        val offer = JsonParser(json).parseStrict() as JsonValue.Obj
        return SwiggyMcpClient.readCatalogueListingIdentity(offer, fact, SwiggyShelfUnitPrice.read(offer), allowed)
    }

    private fun projected(vararg candidates: String, projection: Boolean) =
        SwiggyMcpClient.parseRecommendationBatch(
            """{"merchandiseEvidenceVersion":1,"results":[${candidates.joinToString(",") { """{"candidates":[$it]}""" }}]}""",
            expectMerchandiseEvidence = true,
            checkoutDisabledProjection = projection,
        )
}

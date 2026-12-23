package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class SwiggyPrivateEquivalentPackTest {
    private fun enabled() = BuildConfig.DEBUG && BuildConfig.BETA_NAMED_METRIC_PREVIEW &&
        BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED

    private fun offer(name: String, id: Char, pack: String = "500 g", price: Long = 6500): RecommendationCandidate {
        val spin = "spin-$id"
        val sku = "sku-$id"
        val fields = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"productName":"$name","packSize":"$pack"}}"""
        return RecommendationCandidate(spin, "$name · $pack", variant = pack, skuId = sku,
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(fields).parseStrict(), spin, sku, emptySet())),
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku, CatalogueQuantityFields(packSize = pack)),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, price),
            cataloguePurchaseLimit = SwiggyMcpClient.CataloguePurchaseLimit(spin, sku, 3),
            catalogueSellerFact = "sf1:" + id.toString().repeat(64), merchandiseEvidenceRequested = true)
    }

    private fun shelf(item: ParsedItem, offers: List<RecommendationCandidate>) =
        Recommendations(offers, suggested = offers.last(), requiresConfirmation = true, query = swiggyCatalogueLookup(item).first)

    private fun line(item: ParsedItem, offers: List<RecommendationCandidate>) = SwiggyPackReviewLine(
        0, swiggyDisplayItem(item), offers, null, true, offers.map { it.label }, List(offers.size) { 1 },
        privateStandardProjection = true,
    )

    @Test fun rankedEquivalentPacksStayChangeableAcrossProductFamilies() {
        for ((name, pack) in listOf("rice" to "500 g", "milk" to "500 ml")) {
            val item = ParsedItem(name, name)
            val offers = listOf(offer(name, 'a', pack), offer(name, 'b', pack, 7000))
            val shelf = shelf(item, offers)
            val projected = privateStandardReviewLines(listOf(item), listOf(line(item, offers))).single()
            assertEquals(offers, projected.offers)
            val result = privateListedAlternatives(listOf(item), listOf(shelf), listOf(projected)).single()
            if (enabled()) assertSame(offers.last(), result.selected) else assertNull(result.selected)
            assertEquals(projected, result.copy(selected = null))
            val screen = swiggyInlinePackReviewScreen(listOf(result), { _, _ -> }, {}, {})
            assertEquals(2, screen.rows.single().inlinePackChoices.size)
            assertTrue(screen.safetyNote.orEmpty().contains("Nothing has been added"))
        }
    }

    @Test fun uncertainOrEditedRowsAreNotDefaulted() {
        assumeTrue(enabled())
        val item = ParsedItem("rice", "rice")
        val first = offer("rice", 'a')
        val second = offer("rice", 'b')
        for (bad in listOf(offer("rice noodles", 'b'), offer("rice", 'b', "1 kg"),
            second.copy(variant = "500 g or 1 kg"), second.copy(catalogueUnitPrice = null),
            second.copy(catalogueSellerFact = first.catalogueSellerFact), second.copy(cataloguePurchaseLimitInvalid = true))) {
            val offers = listOf(first, bad)
            val prior = line(item, offers)
            assertSame(prior, privateListedAlternatives(listOf(item), listOf(shelf(item, offers)), listOf(prior)).single())
        }
        val offers = listOf(first, second)
        for (request in listOf(item.copy(quantity = Quantity.Count(1)), item.copy(rawText = "Example rice"),
            item.copy(rawText = "500 g rice"), item.copy(quantitySignal = "unsure"),
            item.copy(avoidPhrases = listOf("salt")), item.copy(rawText = "gluten free rice", query = "gluten free rice"))) {
            val prior = line(request, offers)
            assertSame(prior, privateListedAlternatives(listOf(request), listOf(shelf(request, offers)), listOf(prior)).single())
        }
        val shelf = shelf(item, offers)
        val prior = line(item, offers).copy(selected = first)
        assertSame(prior, privateListedAlternatives(listOf(item), listOf(shelf), listOf(prior)).single())
        assertTrue(privateListedAlternatives(listOf(item), listOf(shelf), emptyList()).isEmpty())
    }

    @Test fun printedCupEditionMustAgreeAcrossFullyNamedSkuObservations() {
        assumeTrue(enabled())
        val item = prepareSwiggyMcpItems("Plain curd aur onions") { null }.first()
        assertEquals("plain curd",item.query)
        fun cup(id: Char, maker: String, pack: String = "400 g cup", price: Long = 6500): RecommendationCandidate {
            val base = offer("Plain Curd", id, pack, price)
            val sku = requireNotNull(base.skuId)
            val fields = """{"version":1,"source":"search_variation","spinId":"${base.spinId}","skuId":"$sku","fields":{"displayName":"Plain Curd","quantityDescription":"$pack"}}"""
            return base.copy(
                catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(fields).parseStrict(), base.spinId, sku, emptySet())),
                catalogueQuantity = base.catalogueQuantity?.copy(fields = CatalogueQuantityFields(quantityDescription = pack)),
                catalogueBrand = SwiggyMcpClient.CatalogueBrandEvidence(maker, base.spinId, sku, "search_variation"),
                catalogueListingIdentity = SwiggyMcpClient.CatalogueListingIdentity(base.spinId,sku,
                    requireNotNull(base.catalogueSellerFact),"Plain Curd","Plain Curd"),
            )
        }
        val first = cup('a', "Maker One")
        val second = cup('b', "Maker Two", price = 7000)
        val offers = listOf(first, second)
        val projected = privateStandardReviewLines(listOf(item), listOf(line(item, offers))).single()
        assertEquals(offers, projected.offers)
        val result = privateListedAlternatives(listOf(item), listOf(shelf(item, offers)), listOf(projected)).single()
        assertSame(second, result.selected)
        assertEquals(projected, result.copy(selected = null))
        val uncertain = item.copy(parserConfidence = 0.70f)
        assertNull(privateEquivalentPackDefault(uncertain,shelf(uncertain,offers),projected) { true })
        for (bad in listOf(cup('b', "Maker Two", "400 g tub"), second.copy(catalogueQuantity = null),
            second.copy(catalogueBrandUncertain = true),second.copy(catalogueListingIdentity = null))) {
            val pair = listOf(first, bad)
            val prior = line(item, pair)
            assertSame(prior, privateListedAlternatives(listOf(item), listOf(shelf(item, pair)), listOf(prior)).single())
        }
    }
}

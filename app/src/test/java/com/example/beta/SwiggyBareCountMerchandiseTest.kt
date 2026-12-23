package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import org.junit.Assert.*
import org.junit.Test

class SwiggyBareCountMerchandiseTest {
    private fun seller(name: String, size: String = "1 pc", subtitle: String? = null,
                       otherName: String = name, sku: String = "first"): RecommendationCandidate {
        val spin = "spin-$sku"
        val extra = subtitle?.let { ""","subTitle":"$it"""" }.orEmpty()
        val raw = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"title":"$name","name":"$otherName","variantName":"$size"$extra}}"""
        return RecommendationCandidate(spinId = spin, skuId = sku, label = "$name · $size", variant = size,
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(raw).parseStrict(), spin, sku, emptySet())),
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku, CatalogueQuantityFields(variantName = size)),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, 3700), merchandiseEvidenceRequested = true)
    }

    private fun row(noun: String) = ParsedItem(rawText = "two $noun", query = noun, quantity = Quantity.Count(2))

    @Test fun differentProductCannotBeOfferedAsEitherPiecesOrWeightedPacks() {
        for ((noun, name) in listOf("loquats" to "Suncrest Loquat Juice", "pencils" to "Pencil Case",
                "pencils" to "Leather Case for Pencils")) for (size in listOf("1 pc", "500 g")) {
            val item = row(noun); val c = seller(name, size)
            assertTrue("$noun / $name", swiggyBareCountMerchandiseConflict(item, c))
            assertNull(swiggyOrdinaryRetailOfferContents(item, c))
        }
        val item = row("loquats")
        for (c in listOf(seller("Loquats", subtitle = "Loquat Juice"),
                seller("Loquats", otherName = "Loquat Juice"))) {
            assertNull(swiggyOrdinaryRetailOfferContents(item, c))
        }
    }

    @Test fun originalNounAndNotTheQueryOwnsTheConflictAndPackOffersStillExist() {
        val c = seller("Loquat Juice")
        assertNull(swiggyOrdinaryRetailOfferContents(row("loquats").copy(query = "loquat juice"), c))
        assertNotNull(swiggyOrdinaryRetailOfferContents(row("loquat juice"), c))
        assertNotNull(swiggyOrdinaryRetailOfferContents(row("pencil cases"), seller("Pencil Case")))
        for (title in listOf("Suncrest Loquat", "Loquats from Chile", "Loquat Edition: Classic")) {
            assertFalse(title, swiggyBareCountMerchandiseConflict(row("loquats"), seller(title)))
        }
        val brand = seller("Pencil Factory - Pencil")
        assertFalse(swiggyBareCountMerchandiseConflict(row("pencils"), brand.copy(catalogueBrand =
            SwiggyMcpClient.CatalogueBrandEvidence("Pencil Factory", brand.spinId, brand.skuId!!, "search_variation"))))
        assertNotNull(swiggyOrdinaryRetailOfferContents(row("milk"), seller("Milk", "500 ml")))
    }

    @Test fun pendingAndFinalReviewsCannotReviveAnAccessoryOrDiscardAGoodSibling() {
        val pending = row("pencils").copy(strictMatchPhrase = "pencils", requiresIntentQuantityProof = true)
        val case = seller("Pencil Case")
        val witness = requireNotNull(GroceryIntentPendingCountWitness.compile("For the meeting get two pencils", 0, pending))
        assertNull(witness.ordinaryOfferContents(case))
        val items = prepareSwiggyMcpItems("two pencils and soap") { null }
        assertEquals(2, items.size)
        val soap = seller("Soap", "100 g", sku = "second")
        val checked = items.zip(listOf(case, soap)).map { (item, offer) ->
            assessSwiggyIntentQuantity(item, Recommendations(listOf(offer), suggested = offer, query = swiggyCatalogueLookup(item).first))
        }
        assertNull(SwiggyCartReviewRequest.build(checked, mapOf(0 to case, 1 to soap), emptySet()))
        val remaining = SwiggyCartReviewRequest.build(checked, mapOf(1 to soap), setOf(0))
        assertEquals(listOf("second" to 1), remaining?.requestedItems?.map { it.skuId to it.quantity })
    }

    @Test fun sourceCourtesyIsNeutralButRepeatedPercentageIsNotAProvenCompositionRole() {
        val juice = seller("Loquat Juice")
        for (source in listOf("please get two loquats", "two loquats please", "two loquats kindly")) {
            val parsed = prepareSwiggyMcpItems(source) { null }.single()
            assertTrue(source, swiggyBareCountMerchandiseConflict(parsed, juice))
        }
        assertFalse(swiggyBareCountMerchandiseConflict(row("loquat juice").copy(query = "loquat"), juice))
        val original = row("dark chocolates")
        val edition = seller("Dark Chocolate 55% Cocoa", "55% Cocoa")
        assertTrue(swiggyBareCountMerchandiseConflict(original, edition))
        assertFalse(swiggyBareCountMerchandiseConflict(original, seller("Dark Chocolate with 55% Cocoa")))
        assertTrue(swiggyBareCountMerchandiseConflict(row("loquats"), seller("Loquat 30% Juice", "30% Juice")))
        assertTrue(swiggyBareCountMerchandiseConflict(original, seller("Dark Chocolate 55% Spread", "55% Spread")))
        assertTrue(swiggyBareCountMerchandiseConflict(original, seller("Dark Chocolate Spread 55% Cocoa", "55% Cocoa")))
        assertTrue(swiggyBareCountMerchandiseConflict(original, seller("Dark Chocolate 55% Cocoa Spread", "55% Cocoa")))
    }
}

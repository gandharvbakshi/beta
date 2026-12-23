package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A matching ingredient word is not proof that the SKU sells that ingredient as produce. */
class SwiggyProduceSellerKindFlowTest {
    private fun seller(sku: String, name: String, size: String, paise: Long): RecommendationCandidate {
        val spin = "s-$sku"
        val facts = """{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"title":"$name","variantName":"$size"}}"""
        return RecommendationCandidate(spinId = spin, skuId = sku, label = name, variant = size,
            catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(facts).parseStrict(), spin, sku, emptySet())),
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", spin, sku, CatalogueQuantityFields(variantName = size)),
            catalogueUnitPrice = SwiggyShelfUnitPrice(spin, sku, paise), merchandiseEvidenceRequested = true)
    }

    private fun checkRow(parsed: ParsedItem, offer: RecommendationCandidate, allowed: Boolean): ParsedItem {
        val rec = Recommendations(listOf(offer), suggested = offer, query = swiggyCatalogueLookup(parsed).first)
        val checked = assessSwiggyIntentQuantity(parsed, rec)
        val visible = swiggyEligibleDisplayOffers(checked, rec, 5).map { it.offer.skuId }
        // Exercise the final builder independently, even when the UI should have hidden a bad selection.
        val review = SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to offer), emptySet())
        val requested = review?.requestedItems?.map { it.skuId to it.quantity }
        assertEquals(offer.label, if (allowed) listOf(offer.skuId) to listOf(offer.skuId to 1)
            else emptyList<String?>() to null, visible to requested)
        return checked
    }

    private fun checkSingle(text: String, offer: RecommendationCandidate, allowed: Boolean) {
        checkRow(prepareSwiggyMcpItems(text) { null }.single(), offer, allowed)
    }

    @Test fun ordinarySingularsNeedOneActualPieceNotOneWeighedBag() {
        for ((request, noun) in listOf("a mango" to "Mango", "an onion" to "Onion",
                "one potato" to "Potato", "1 cucumber" to "Cucumber")) {
            val row = prepareSwiggyMcpItems(request) { null }.single()
            assertNull(request, swiggyMcpItemValidationMessage(request, listOf(row)))
            assertEquals(request, 1, row.validSourcePieceAmount()?.value?.intValueExact())
            checkRow(row, seller("single", noun, "1 pc", 2400), true)
            checkRow(row, seller("bag", noun, "500 g", 4500), false)
            checkRow(row, seller("two", noun, "2 pcs", 6500), false)
            checkRow(row, seller("prepared", "$noun Chips", "1 pc", 4900), false)
        }
    }

    @Test fun articlePieceEvidenceIsBoundToItsWholeUnmodifiedNounAndRequest() {
        val list = "a mango and a potato"
        val rows = prepareSwiggyMcpItems(list) { null }
        assertNull(swiggyMcpItemValidationMessage(list, rows))
        assertEquals(listOf("mango", "potato"), rows.map { it.query })
        assertEquals(listOf(1, 1), rows.map { it.validSourcePieceAmount()?.value?.intValueExact() })
        for (source in listOf("a packet of milk", "a kilo of mangoes", "an orange juice", "a spinach", "a peas",
                "a mango if ripe", "a mango without salt", "a mango flavoured drink", "A2 milk")) {
            val row = prepareSwiggyMcpItems(source) { null }.singleOrNull()
            assertNull(source, row?.validSourcePieceAmount())
        }
        assertNull(standardSingletonProduce("a dozen mangoes"))
        assertEquals(12, sourcePiecePurchaseAmount("a dozen mangoes")?.value?.intValueExact())
    }

    @Test fun contradictorySellerTitlesAndStrippedProofNeverAuthorizeOnePiece() {
        val row = prepareSwiggyMcpItems("a mango") { null }.single()
        val one = seller("single", "Mango", "1 pc", 2400)
        checkRow(row, withSellerField(one, "displayName", "Mango 2 pcs"), false)
        checkRow(row, withSellerField(one, "displayName", "Mango 1 pc"), true)
        checkRow(row, one.copy(catalogueQuantity = null), false)
        checkRow(row, one.copy(catalogueQuantity = seller("other", "Mango", "1 pc", 2400).catalogueQuantity), false)
        val damaged = row.copy(intentQuantityProvenance = requireNotNull(row.intentQuantityProvenance).copy(sourceCountRole = null))
        checkRow(damaged, one.copy(catalogueQuantity = null), false)
        checkRow(damaged, withSellerField(one, "displayName", "Mango 2 pcs"), false)
        checkRow(row.copy(quantity = com.example.beta.automation.Quantity.Default, logicalPieceCount = false,
            requiresIntentQuantityProof = false, intentQuantityProvenance = null, strictMatchPhrase = null),
            seller("bag", "Mango", "500 g", 4500), false)
        for (src in listOf("a mango, but only if it is ripe", "a mango or a potato", "a mango and a mango")) {
            val parsed = prepareSwiggyMcpItems(src) { null }
            org.junit.Assert.assertTrue(src, parsed.isEmpty() || swiggyMcpItemValidationMessage(src, parsed) != null ||
                parsed.none { it.validSourcePieceAmount() != null })
        }
    }

    private fun withSellerField(offer: RecommendationCandidate, field: String, value: String): RecommendationCandidate {
        val sku = requireNotNull(offer.skuId)
        val fields = JsonValue.Obj(mapOf("title" to JsonValue.Str(offer.label),
            "variantName" to JsonValue.Str(requireNotNull(offer.variant)), field to JsonValue.Str(value)))
        val raw = JsonValue.Obj(mapOf("version" to JsonValue.Num("1"), "source" to JsonValue.Str("search_variation"),
            "spinId" to JsonValue.Str(offer.spinId), "skuId" to JsonValue.Str(sku), "fields" to fields))
        return offer.copy(catalogueIngredients = requireNotNull(CatalogueIngredientEvidence.parse(raw, offer.spinId, sku, emptySet())),
            subtitle = if (field == "subTitle") value else offer.subtitle)
    }

    @Test fun exactDisplayedBananasDoNotHideAnotherOwnedTitleNamingCookingBananas() =
        checkSingle("bananas", withSellerField(seller("banana", "Bananas", "500 g", 4900), "displayName", "Raw green banana"), false)

    @Test fun greenPeasCannotIgnoreAnOwnedTitleForBlackPeas() =
        checkSingle("fresh green peas", withSellerField(seller("peas", "Fresh green peas", "250 g", 4200), "productName", "Black peas"), false)

    @Test fun exactOnionLabelCannotBorrowAnotherSkusSellerEvidence() {
        val raw = seller("onion", "Onion", "500 g", 3600)
        val other = seller("another", "Onion", "500 g", 3600)
        checkSingle("onion", raw.copy(catalogueIngredients = other.catalogueIngredients), false)
    }

    @Test fun negotiatedMerchandiseCannotUseTheDisplayLabelWhenOwnedTitlesAreMissing() {
        val raw = seller("onion", "Onion", "500 g", 3600)
        checkSingle("onion", raw.copy(catalogueIngredients = null), false)
    }

    @Test fun exactOnionTitleDoesNotOverrideAnOwnedVinegarSubtitle() =
        checkSingle("onion", withSellerField(seller("onion", "Onion", "250 g", 6900), "subTitle", "Pickled in vinegar"), false)

    @Test fun pluralProduceCannotBecomeACookedSnack() =
        checkSingle("onions", seller("rings", "Crispy Fried Onion Rings", "120 g", 6300), false)

    @Test fun vinegarPreserveCannotBeAChoiceForFreshProduce() =
        checkSingle("onion", seller("pickle", "Pickled Onions in Vinegar", "250 g", 11900), false)

    @Test fun nonfoodAccessoryDoesNotBecomeAnIngredient() =
        checkSingle("onion", seller("slicer", "Steel Slicer for Onion", "1 piece", 6900), false)

    @Test fun exactRawSellerOfferRemainsSelectable() =
        checkSingle("onion", seller("red", "Onion", "500 g", 3600), true)

    @Test fun aVarietyDoesNotIdentifyAnotherCropOrOverrideTheSellersOtherTitle() {
        for ((source, title, rival) in listOf(
            Triple("bananas", "Yelakki Banana", "Robusta Banana"),
            Triple("mangoes", "Alphonso Mango", "Kesar Mango"),
            Triple("oranges", "Nagpur Orange", "Coorg Orange"),
            Triple("guavas", "Allahabad Safeda Guava", "Banarasi Guava"),
        )) {
            val raw = seller("crop", title, "500 g", 6000)
            checkSingle(source, withSellerField(raw, "productName", rival), false)
            checkSingle(source, withSellerField(raw, "subTitle", "Dried fruit"), false)
            checkSingle(source, raw.copy(skuId = "foreign"), false)
            checkSingle(source, raw.copy(catalogueIngredients = null), false)
            checkSingle(source, seller("wrong", "Dried $title", "500 g", 6000), false)
            checkSingle(source, seller("cooked", "Cooked $title", "500 g", 6000), false)
            checkSingle(source, seller("other", "$title Juice", "500 g", 6000), false)
            checkSingle(source, seller("mixed", "$title Mix", "500 g", 6000), false)
            checkSingle(source, seller("also", title, "250 g", 3100), true)
            checkSingle(source, raw, true)
        }
    }

    @Test fun aCropEditionCannotCreateWeightOwnershipOrSatisfyAnotherVariety() {
        for ((request, title, rival) in listOf(
            Triple("bananas", "Yelakki Banana", "Robusta Banana"),
            Triple("oranges", "Nagpur Orange", "Coorg Orange"),
            Triple("guavas", "Allahabad Safeda Guava", "Banarasi Guava"),
        )) {
            val raw = seller("crop", title, "250 g", 2300)
            checkSingle(request, seller("volume", title, "250 ml", 2300), false)
            checkSingle(request, raw.copy(catalogueQuantity = null), false)
            checkSingle(request, raw.copy(catalogueBrand = SwiggyMcpClient.CatalogueBrandEvidence(
                title.substringBeforeLast(" "), raw.spinId, requireNotNull(raw.skuId), "search_variation")), false)
            checkSingle("two $request", raw, false)
            checkSingle(rival.lowercase(java.util.Locale.ROOT), raw, false)
        }
        checkSingle("oranges", seller("wrong-kind", "Yelakki Orange", "250 g", 2500), false)
        checkSingle("bananas", seller("wrong-kind", "Nagpur Banana", "250 g", 2500), false)
    }

    @Test fun namedRawVarietyRemainsSelectable() =
        checkSingle("bananas", seller("yelakki", "Yelakki Banana", "500 g", 7400), true)

    @Test fun explicitRequestCanSelectThePreparedFood() =
        checkSingle("crispy onion rings", seller("crispy", "Crispy Onion Rings", "90 g", 5900), true)

    @Test fun skippingAnUnsupportedRowKeepsAnIndependentGoodSibling() {
        val parsed = prepareSwiggyMcpItems("onions and bananas") { null }
        assertEquals(2, parsed.size)
        val snack = seller("fried", "Crispy Fried Onion Rings", "120 g", 6300)
        val fruit = seller("fruit", "Yelakki Banana", "500 g", 7400)
        val checked = parsed.zip(listOf(snack, fruit)).map { (item, offer) ->
            assessSwiggyIntentQuantity(item, Recommendations(listOf(offer), suggested = offer, query = swiggyCatalogueLookup(item).first))
        }
        val sibling = SwiggyCartReviewRequest.build(checked, mapOf(1 to fruit), setOf(0))
        assertEquals(listOf("fruit" to 1), sibling?.requestedItems?.map { it.skuId to it.quantity })
        assertNull(SwiggyCartReviewRequest.build(checked, mapOf(0 to snack, 1 to fruit), emptySet()))
    }
}

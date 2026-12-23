package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.NORMALIZED_LIST_CONFIDENCE
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.util.Locale

/** Only nominate an already-vetted option on the initial private, read-only review. */
internal fun privateEquivalentPackDefault(item: ParsedItem, shelf: Recommendations, line: SwiggyPackReviewLine,
                                          uniquelyOwned: (RecommendationCandidate) -> Boolean): RecommendationCandidate? {
    if (!BuildConfig.DEBUG || !BuildConfig.BETA_NAMED_METRIC_PREVIEW || !BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW ||
        BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED || !line.privateStandardProjection || !line.needsChoice ||
        line.selected != null || line.originalProductRequest != null || line.productReadings.isNotEmpty() ||
        line.saleUnitOnly || line.offers.size < 2 || line.quantities != List(line.offers.size) { 1 } ||
        line.optionLabels.size != line.offers.size || line.optionLabels.any { it.isBlank() }) return null
    // The ranker can request confirmation simply because two scores are close.
    // A preview default is not that confirmation; the choice controls stay visible.
    if (shelf.usualProductUnavailable || shelf.catalogueMatchUnverified ||
        shelf.searchProductsUnavailable || shelf.heldOnlySearchQuery != null ||
        shelf.query != swiggyCatalogueLookup(item).first || shelf.candidates.size != line.offers.size ||
        shelf.candidates.indices.any { shelf.candidates[it] !== line.offers[it] } ||
        swiggyIntentQuantityIssue(item, shelf) != null) return null

    fun fold(text: String) = text.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
    val name = fold(item.query)
    val literal = fold(item.rawText.trim().trimEnd('.', '।'))
    val ordinaryName = swiggyKnownUnbrandedNoun(name) || ordinarySellerEditionOf(name.substringAfter(' '), name)
    if (literal != name || name.isBlank() || !ordinaryName ||
        item.quantity != Quantity.Default || item.quantitySignal != null ||
        !(item.parserConfidence == 1.0f || item.parserConfidence == NORMALIZED_LIST_CONFIDENCE &&
            line.offers.all { it.catalogueListingIdentity != null }) ||
        item.cartQuantityMode != IntentCartQuantityMode.TARGET || item.retailPackCount || item.logicalPieceCount ||
        item.requiresIntentQuantityProof || item.intentQuantityProvenance != null || item.unprovenIdentityScope ||
        item.containerContentsProof != null || item.ingredientProvenance != null || item.sellingFormContrast != null ||
        item.measuredProduceSubject != null || item.avoidPhrases.isNotEmpty() || item.sourceLiteralExclusions.isNotEmpty() ||
        item.strictMatchPhrase?.let { fold(it) != name } == true || swiggyNeedsExactHealthProduct(item) ||
        groceryIntentUncertainScope.containsMatchIn(literal) || sourceNominalHasAmountOrRelation(literal) ||
        swiggyOuterSizeTitleHasPromotionOrRelationship(literal)) return null

    val pack = line.offers.first().variant ?: return null
    // Compare the entire printed edition, not merely the number on it. This
    // does not establish physical quantity, contents or capacity of the SKU.
    val amount = if (groceryPackMeasurePattern.matches(pack)) pack else {
        val metric = groceryPackMeasurePattern.find(pack)?.takeIf { it.range.first == 0 }?.value ?: return null
        val wrapper = pack.removePrefix(metric).takeIf { it.startsWith(' ') }?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (groceryIntentRetailContainerKey(wrapper) != wrapper || !isLiteralContentContainer(wrapper)) return null
        metric
    }
    if (!groceryPackMeasurePattern.matches(amount)) return null
    val measure = groceryPackMeasures(amount).singleOrNull()?.takeIf {
        it.dimension in setOf(GroceryPackDimension.WEIGHT, GroceryPackDimension.VOLUME) && it.baseValue.signum() > 0
    } ?: return null
    val firstFields = line.offers.first().catalogueQuantityFields() ?: return null
    if (firstFields.any { (key, value) -> key == "subTitle" || value != pack } ||
        pack != amount && ("quantityDescription" to pack) !in firstFields) return null
    for (offer in line.offers) {
        if (!uniquelyOwned(offer) || offer.spinId.isBlank() || offer.skuId.isNullOrBlank() ||
            offer.catalogueSellerFact?.let(::isSwiggySellerFactToken) != true || !offer.merchandiseEvidenceRequested ||
            offer.catalogueUnitPrice?.belongsTo(offer) != true || offer.cataloguePurchaseLimitInvalid ||
            offer.cataloguePurchaseLimit?.validFor(offer.spinId, offer.skuId) != true || offer.catalogueBrandUncertain ||
            offer.catalogueListingIdentityInvalid || offer.catalogueIngredientsInvalid || offer.subtitle != null ||
            offer.hasNonContentsMetricRole() || sellerVesselRole(offer) != null ||
            resolveSwiggyCartQuantity(item, offer) != SwiggyCartQuantityResolution.Exact(1) ||
            !isSwiggyCandidateAllowed(item, offer)) return null
        val title = offer.label.removeSuffix(" · $pack")
        if (fold(title) != name || offer.variant != pack || offer.catalogueQuantityFields() != firstFields ||
            pack == amount && swiggyCatalogueSourcePhysicalMeasure(offer, defaultVariant = true) != measure) return null
        offer.catalogueBrand?.let {
            if (it.spinId != offer.spinId || it.skuId != offer.skuId || it.source != "search_variation" ||
                it.name.isBlank() || fold(it.name) == name) return null
        }
        val evidence = offer.catalogueIngredients ?: return null
        val titles = evidence.titlesFor(offer.spinId, offer.skuId).orEmpty()
        if (titles.isEmpty() || titles.any { fold(it) != name } ||
            !evidence.agreesOnSharedFields(offer.spinId, offer.skuId, firstFields) ||
            pack != amount && !evidence.agreesWithSizeProjection(offer.spinId, offer.skuId, pack, firstFields) ||
            evidence.fieldsFor(offer.spinId, offer.skuId).orEmpty().any { fold(it) != name && it != pack }) return null
        offer.catalogueListingIdentity?.let {
            if (it.spinId != offer.spinId || it.skuId != offer.skuId || it.sellerFact != offer.catalogueSellerFact ||
                fold(it.productTitle) != name || (fold(it.editionTitle) != name && it.editionTitle != pack)) return null
        }
    }
    return shelf.suggested?.let { suggested -> line.offers.singleOrNull { it == suggested } ?: return null }
        ?: line.offers.first()
}

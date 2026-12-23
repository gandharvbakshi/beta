package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity

internal fun swiggyOfferedPackMeasure(item: ParsedItem, offer: RecommendationCandidate): GroceryPackMeasure? =
    swiggyCatalogueSourcePhysicalMeasure(offer, defaultVariant = true)
        ?: item.auditedIntent()?.let { offer.requestedSellingSize(it) }?.let { groceryPackMeasures(it.display).singleOrNull() }

internal class SwiggyProductReadingOffer private constructor(
    val candidate: RecommendationCandidate, val units: Int, private val row: ParsedItem,
    private val advertisedOuter: String? = null,
) {
    fun displayedListing(): String = swiggyIdentityListing(candidate).let { label ->
        if (advertisedOuter == null || label.contains(Regex("\\b" + Regex.escape(advertisedOuter) + "\\b",RegexOption.IGNORE_CASE)))
            label else "$label · 1 $advertisedOuter"
    }
    fun belongsTo(item: ParsedItem, offer: RecommendationCandidate): Boolean =
        offer === candidate && (item === row || row.auditedIntent()?.let { item.auditedIntent() === it } == true)
    override fun toString() = "SwiggyProductReadingOffer(<redacted>)"
    companion object {
        fun ordinaryRanked(item: ParsedItem,shelf: Recommendations,unique: (RecommendationCandidate)->Boolean):
                Pair<List<SwiggyProductReadingOffer>,RecommendationCandidate>? {
            val ranked = privateRankedListings(item,shelf,unique) ?: return null
            return ranked.options.map { SwiggyProductReadingOffer(it,ranked.units,item,ranked.outer) } to ranked.suggested
        }
        fun printedChoices(item: ParsedItem, shelf: Recommendations): List<SwiggyProductReadingOffer> =
            printedListing(item,shelf)?.let(::listOf) ?: SwiggyStandardFirstPreview.printedVariantChoices(item,shelf)
                .map { (offer,units) -> SwiggyProductReadingOffer(offer,units,item) }
        fun forRow(item: ParsedItem, recommendation: Recommendations): List<SwiggyProductReadingOffer> {
            val proof = item.auditedIntent() ?: return emptyList()
            return productReadingEvidence(item, proof, recommendation)?.let { (offer, count) ->
                listOf(SwiggyProductReadingOffer(offer, count, item))
            }.orEmpty()
        }

        /** A shopper may choose copies of one displayed listing, or one visibly
         * correct product on a bare-produce shelf. This is not an exhaustive
         * inventory, a physical-contents assertion, or cart authority. */
        fun printedListing(item: ParsedItem, shelf: Recommendations): SwiggyProductReadingOffer? {
            shelf.candidates.singleOrNull()?.let { offer ->
                val units = SwiggyStandardFirstPreview.printedListingUnits(item, shelf, offer) ?: return null
                return SwiggyProductReadingOffer(offer, units, item)
            }
            val offer = SwiggyStandardFirstPreview.exactPrintedEdition(item, shelf)
                ?: SwiggyStandardFirstPreview.nominatedBareProduceListing(item, shelf) ?: return null
            return SwiggyProductReadingOffer(offer, 1, item)
        }
    }
}

internal fun swiggyProductReadingReviewOffers(item: ParsedItem, recommendation: Recommendations): List<SwiggyProductReadingOffer> =
    SwiggyProductReadingOffer.forRow(item, recommendation)

/** Unselected preview only: the original compound is NOT evidence for this alternative
 * reading. A fresh, local explicit wording independently proves the proposed row's shape.
 * Neither that wording nor an executable ParsedItem leaves this function. */
private fun productReadingEvidence(item: ParsedItem, proof: AuditedIntentProvenance, recommendation: Recommendations): Pair<RecommendationCandidate, Int>? {
    if (swiggyIntentQuantityIssue(item, recommendation) != null) return null
    val duplicates = recommendation.candidates.groupingBy { it.skuId }.eachCount()
    if (recommendation.suggested?.let { it !in recommendation.candidates } == true) return null
    if (proof.role == "physical_total") {
        // Present precisely ONE matching listed pack, not an inferred amount of its contents.
        // Only the existing private, explicitly selected product-reading UI receives it.
        val amount = when (val q = item.quantity) {
            is Quantity.Weight -> GroceryPackMeasure.of(q.grams.toBigDecimal(), "g")
            is Quantity.Volume -> GroceryPackMeasure.of(q.ml.toBigDecimal(), "ml")
            else -> return null
        }
        if (swiggyNeedsExactHealthProduct(item)) return null
        val offer = recommendation.candidates.singleOrNull { c ->
            val label = c.physicalSellingLabel(proof)
            label != null && groceryPackMeasures(label.display) == setOf(amount) &&
                !c.skuId.isNullOrBlank() && duplicates[c.skuId] == 1 && c.spinId.isNotBlank() &&
                recommendation.candidates.count { it.spinId == c.spinId } == 1 && c.purchaseLimitHold(1) == null &&
                resolveSwiggyCartQuantity(item,c) == SwiggyCartQuantityResolution.Held("interpreted_seller_measure_missing")
        } ?: return null
        return offer to 1
    }
    val spelling = proof.merchandise.compoundOuterSpelling ?: return null
    val outer = proof.packaging?.takeIf { isHouseholdContainerOffer(it) && groceryIntentRetailContainerKey(spelling) == it }
        ?: return null
    val pack = proof.packAtom ?: return null
    val count = (item.quantity as? Quantity.Count)?.n?.takeIf { it in 1..20 } ?: return null
    if (proof.role != "retail_units" || proof.sourceGenericOuter || proof.merchandise.pieceContents != null ||
        proof.sellerProperties() != null || proof.predicates().isNotEmpty() || item.avoidPhrases.isNotEmpty() ||
        swiggyNeedsExactHealthProduct(item)) return null
    val noun = proof.merchandise.merchantNoun
    val size = GroceryPackMeasure.of(pack.value, pack.unit)
    val explicit = "$count ${pack.value.toPlainString()} ${pack.unit} $spelling of $noun"
    val alternative = prepareSwiggyMcpItems(explicit) { null }.singleOrNull() ?: return null
    val source = alternative.validNamedRetailReceipt() ?: return null
    val atom = source.size ?: return null
    if (source.packaging != outer || source.count.value != count.toBigDecimal() || source.qualifier != null ||
        !source.source.substring(source.identity).equals(noun, true) || GroceryPackMeasure.of(atom.value, atom.unit) != size)
        return null
    // The standard matcher reads a joined "1 jar · 300 g" as two identities if the
    // search also contains "300 g". Check the explicit count/form/food separately
    // from the full original size, which the independently owned SKU fact below checks.
    val named = prepareSwiggyMcpItems("$count $spelling of $noun") { null }.singleOrNull() ?: return null
    val namedReceipt = named.validNamedRetailReceipt() ?: return null
    if (namedReceipt.packaging != outer || named.quantity != item.quantity ||
        !namedReceipt.source.substring(namedReceipt.identity).equals(noun, true)) return null
    val offer = recommendation.candidates.filter { c ->
        val sku = c.skuId
        if (sku.isNullOrBlank() || duplicates[sku] != 1 || c.spinId.isBlank() || c.purchaseLimitHold(count) != null ||
            c.catalogueBrand != null || c.catalogueBrandUncertain || c.catalogueIngredientsInvalid || sellerVesselRole(c) != null ||
            !isSwiggyCandidateAllowed(named, c) || count > 1 && (!swiggyCatalogueHasSingleRetailUnit(c, outer) ||
                resolveSwiggyCartQuantity(assessSwiggyIntentQuantity(named, recommendation), c) !=
                    SwiggyCartQuantityResolution.Exact(count))) return@filter false
        val titles = c.catalogueIngredients?.titlesFor(c.spinId, sku) ?: return@filter false
        val variant = c.variant ?: return@filter false
        if (titles.isEmpty() || titles.any { !it.equals(noun, true) } ||
            !c.outerSizeDisplayName(variant, titles).equals(noun, true)) return@filter false
        c.ownedSellingSize(outer, size) { it.equals(noun, true) } != null ||
            c.ownedOuterAndNetSize() == SingleOuterNetSize(outer, size)
    }.singleOrNull() ?: return null
    // Missing or stale price must still be visible in a non-actionable row; this pair is not a cart request.
    return offer to count
}

/** Can the shopper preview ONE sellable SKU, rather than the unverified physical
 * container count? This never relaxes the ordinary quantity resolver. A positive
 * contradiction is not a missing fact. Use only with a separate, unselected choice. */
internal fun swiggySaleUnitReviewOffers(item: ParsedItem, recommendation: Recommendations): List<RecommendationCandidate> {
    if (item.hasAuditedIntent() || item.quantity != Quantity.Count(1) || swiggyNeedsExactHealthProduct(item)) return emptyList()
    val source = item.validNamedRetailReceipt() ?: return emptyList()
    if (recommendation.searchProductsUnavailable || recommendation.catalogueMatchUnverified ||
        recommendation.usualProductUnavailable || swiggyIntentQuantityIssue(item, recommendation) != null) return emptyList()
    val title = source.literalIdentity()
    val requested = source.size?.let { GroceryPackMeasure.of(it.value, it.unit) }
    val bySku = recommendation.candidates.groupingBy { it.skuId }.eachCount()
    val bySpin = recommendation.candidates.groupingBy { it.spinId }.eachCount()
    return recommendation.candidates.filter { c ->
        val ranked = recommendation.suggested
        if (bySku[c.skuId] != 1 || bySpin[c.spinId] != 1 ||
            ranked != null && ((ranked.skuId == c.skuId) != (ranked.spinId == c.spinId)) ||
            c.skuId.isNullOrBlank() || c.spinId.isBlank() || c.purchaseLimitHold(1) != null ||
            resolveSwiggyCartQuantity(item, c) != SwiggyCartQuantityResolution.Held("retail_container_not_proven") ||
            !isSwiggyCandidateAllowed(item, c) || c.catalogueIngredientsInvalid || c.catalogueBrandUncertain) return@filter false
        if (c.catalogueUnitPrice?.belongsTo(c) == true && c.printedSellingEditionFor(source) != null) return@filter true
        val size = c.variant ?: return@filter false
        val measure = swiggyCatalogueSourcePhysicalMeasure(c, defaultVariant = true) ?: return@filter false
        val fields = c.catalogueQuantityFields() ?: return@filter false
        // No partial product-name matches or free-form labels that could conceal
        // a count, alternative container, or marketing claim. E.g. a stated
        // 2-pack is a different proposition, not an uncertified single carton.
        val literalTitle = c.label.equals(title, true) || c.label.equals("$title · $size", true)
        val ownedTitles = c.catalogueIngredients?.titlesFor(c.spinId, c.skuId)
        val sellerFields = c.catalogueIngredients?.fieldsFor(c.spinId, c.skuId)
        literalTitle && (c.catalogueIngredients == null || !ownedTitles.isNullOrEmpty() && ownedTitles.all { it.equals(title, true) }) &&
            (c.catalogueIngredients == null || !sellerFields.isNullOrEmpty() && sellerFields.all { it.equals(title, true) || it == size }) &&
            (c.subtitle.isNullOrBlank() || c.subtitle == size) &&
            fields.any { (k, v) -> k in setOf("variant", "variantName", "packSize") && v == size } &&
            fields.all { (_, v) -> groceryPackMeasurePattern.matches(v.trim()) } &&
            (requested == null || requested == measure)
    }
}

/** Rank is a retrieval hint, not a shopper's choice of size. Only pass current eligible offers.
 * An explicit choice belongs to the displayed snapshot, not just its SKU identifier. */
internal fun swiggyAutomaticPackChoice(
    item: ParsedItem, usable: List<RecommendationCandidate>, ranked: RecommendationCandidate?,
    explicitChoice: RecommendationCandidate? = null,
): RecommendationCandidate? {
    if (usable.isEmpty()) return null
    if (explicitChoice != null) return usable.singleOrNull { it == explicitChoice }
    if (usable.size > 1) {
        val sizes = usable.map { swiggyOfferedPackMeasure(item, it) }
        // Two blank labels on different SKUs are not proof of the same size.
        if (sizes.distinct().size > 1 || sizes.first() == null && usable.distinct().size > 1) return null
        // Rank has no authority to spend more for the same size.
        val prices = usable.map { offer -> offer.catalogueUnitPrice?.takeIf { it.belongsTo(offer) }?.amountPaise }.distinct()
        if (prices.size > 1 || prices.single() == null && usable.distinct().size > 1) return null
    }
    return swiggyDefaultSuggestion(item, usable, ranked)
}

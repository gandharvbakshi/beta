package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import java.util.Locale

// The reader historically receives only restricted source windows; carry an opt-in, original
// Standard window without changing that public/legacy negotiation or serializing buyer text.
internal class PrivateStandardSourceWindow(private val rows: List<ParsedItem>) : AbstractList<ParsedItem>() {
    override val size: Int get() = rows.size
    override fun get(index: Int) = rows[index]
}

internal fun standardShelfSourceWindow(rows: List<ParsedItem>, privateStandard: Boolean): List<ParsedItem>? =
    if (privateStandard && BuildConfig.DEBUG && BuildConfig.BETA_NAMED_METRIC_PREVIEW &&
        BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
        rows.none { it.hasAuditedIntent() }) PrivateStandardSourceWindow(rows.toList()) else standardRestrictionWindow(rows)

private fun ParsedItem.genericOuterReceipt() = validNamedRetailReceipt()?.takeIf { r ->
    r.size == null && r.qualifier == null && r.attachedIngredient == null && r.leadingFormContrast == null &&
        !r.needsSellerNoun && r.packaging in setOf("box","bottle") && !hasAuditedIntent() && !unprovenIdentityScope &&
        ingredientProvenance == null && avoidPhrases.isEmpty() && sourceLiteralExclusions.isEmpty() && sellingFormContrast == null &&
        cartQuantityMode == com.example.beta.automation.IntentCartQuantityMode.TARGET && quantitySignal == null &&
        !swiggyNeedsExactHealthProduct(this) && !groceryIntentUncertainScope.containsMatchIn(rawText) &&
        swiggyIngredientClaimAlarms(rawText).isEmpty()
}

internal fun ordinarySourceNeedsRankedProof(item: ParsedItem) =
    SwiggyStandardFirstPreview.originalBareProduceRequest(item) || item.genericOuterReceipt() != null

internal fun PrivateStandardSourceWindow.outerHints(queries: List<String>, strict: List<String?>): List<String?>? {
    if (size != queries.size || size != strict.size || indices.any { swiggyCatalogueLookup(get(it)) != (queries[it] to strict[it]) }) return null
    return mapIndexed { i, item -> item.genericOuterReceipt()?.takeIf {
        queries[i] == it.productNoun() && strict[i] == queries[i]
    }?.packaging }.takeIf { hints -> hints.any { it != null } }
}

private val positiveInner = Regex("""[1-9]\d{0,3}\s+(?:pulls?|sheets?|pieces?|pcs?)""",RegexOption.IGNORE_CASE)
/** Deny-only: a complete SKU-bound printed sale form contradicts the requested enclosing unit.
 * Unknown wording and a scalar alone are neither positive nor negative evidence of packaging. */
internal fun privatePrintedOuterConflict(item: ParsedItem, offer: RecommendationCandidate): Boolean {
    val wanted = item.genericOuterReceipt()?.packaging ?: return false
    return offer.catalogueQuantityFields().orEmpty().any { (field, text) ->
        if (field == "subTitle") return@any false
        val (printed, outer) = printedListingPack(text.lowercase(Locale.ROOT)) ?: return@any false
        val scalar = printed.removeSuffix(" refill")
        val known = scalar == "1" || positiveInner.matches(scalar) || groceryPackMeasurePattern.matches(scalar)
        known && (outer != wanted || printed != scalar)
    }
}
// A printed contents label may be mass, volume or pieces for either supported outer. It never
// identifies the container. Keep the initial default to modest non-bulk advertised listings.
private fun ordinaryPrintedContents(scalar: String): Boolean {
    if (positiveInner.matches(scalar)) return scalar.takeWhile(Char::isDigit).toInt() <= 1000
    val m = groceryPackMeasurePattern.matchEntire(scalar) ?: return false
    val v = GroceryPackMeasure.of(m.groupValues[1].toBigDecimal(),m.groupValues[2])
    return v.baseValue.signum() > 0 && when (v.dimension) {
        GroceryPackDimension.WEIGHT -> v.baseValue <= 1000.toBigDecimal()
        GroceryPackDimension.VOLUME -> v.baseValue <= 2000.toBigDecimal()
        else -> false
    }
}
private val saleWeight = Regex("""(\d{1,4}(?:\.\d{1,3})?)(?:\s*[-–—]\s*(\d{1,4}(?:\.\d{1,3})?))?\s*(g|kg|grams?)""",RegexOption.IGNORE_CASE)
private val smallProducePieces = Regex("""([1-9]|1[0-2])\s*(?:pieces?|pcs?)""",RegexOption.IGNORE_CASE)
private fun modestPrintedWeight(s: String): Boolean {
    val m = saleWeight.matchEntire(s) ?: return false
    val lo = GroceryPackMeasure.of(m.groupValues[1].toBigDecimal(),m.groupValues[3]).baseValue
    val hi = m.groupValues[2].takeIf(String::isNotEmpty)?.let { GroceryPackMeasure.of(it.toBigDecimal(),m.groupValues[3]).baseValue } ?: lo
    // Conservative first-display policy for one ordinary unquantified listing; never infer a midpoint or pieces.
    return lo.signum() > 0 && lo <= hi && hi <= 1000.toBigDecimal()
}

internal data class PrivateRankedListings(val options: List<RecommendationCandidate>, val suggested: RecommendationCandidate,
                                         val units: Int, val outer: String?)

/** A source-bound display nomination only. Price, merchandise and outer/count never transfer
 * between alternatives. Eligibility is local; warnings, source integrity and ownership are not. */
internal fun privateRankedListings(item: ParsedItem, shelf: Recommendations,
                                  unique: (RecommendationCandidate) -> Boolean): PrivateRankedListings? {
    val receipt = shelf.subsetRank ?: return null
    if (!shelf.fromSellerReply || !receipt.belongsTo(shelf) || !SwiggyStandardFirstPreview.canReadPrintedShelf(item,shelf) ||
        shelf.query != swiggyCatalogueLookup(item).first || item.ingredientProvenance != null ||
        item.avoidPhrases.isNotEmpty() || item.sourceLiteralExclusions.isNotEmpty() || item.sellingFormContrast != null ||
        groceryIntentUncertainScope.containsMatchIn(item.rawText)) return null
    val crop = item.bareProduceSubject()?.takeIf { SwiggyStandardFirstPreview.originalBareProduceRequest(item) }
    val request = item.genericOuterReceipt()
    if (crop == null && request == null) return null
    val count = if (crop != null) 1 else (item.quantity as? Quantity.Count)?.n?.takeIf { it in 1..20 } ?: return null
    val outer = request?.packaging
    val ranked = shelf.candidates.first()
    val candidates = shelf.candidates
    val sellerFacts = candidates.mapNotNull { it.catalogueSellerFact }
    if (candidates.distinctBy { it.spinId }.size != candidates.size || candidates.distinctBy { it.skuId }.size != candidates.size ||
        sellerFacts.distinct().size != sellerFacts.size) return null
    val options = shelf.candidates.filter { c ->
        if (!unique(c) || !SwiggyStandardFirstPreview.independentlyBoundListing(c) || c.catalogueListingIdentityInvalid ||
            request != null && privatePrintedOuterConflict(item,c) ||
            c.purchaseLimitHold(count) != null || c.subtitle != null || c.explicitUnitRate != null ||
            !swiggyIntentNumericCodeMatches(item,c) || !swiggyIntentProduceConstraintMatches(item,c)) return@filter false
        val id = c.catalogueListingIdentity?.takeIf { it.spinId == c.spinId && it.skuId == c.skuId &&
            it.sellerFact == c.catalogueSellerFact } ?: return@filter false
        val q = c.catalogueQuantityFields() ?: return@filter false
        val printed = q.singleOrNull { it.first == "quantityDescription" }?.second ?: return@filter false
        val parent = id.productTitle
        val owner = c.catalogueIngredients ?: return@filter false
        val names = owner.titlesFor(c.spinId,c.skuId).orEmpty()
        val translated = c.variant == printed && crop?.ownsTranslatedSellerTitles(parent,id.editionTitle) == true
        if (names.isEmpty() || id.editionTitle !in names || !owner.agreesOnSharedFields(c.spinId,c.skuId,q) ||
            c.variant !in setOf(printed,id.editionTitle) ||
            c.label !in setOf("$parent · $printed","$parent · ${id.editionTitle}") &&
                !(translated && c.label == "${id.editionTitle} · $printed")) return@filter false
        val permitted = mutableSetOf(parent, printed)
        val pack = printedListingPack(printed)
        val scalar = pack?.first ?: printed
        if (crop != null) {
            if (swiggyCatalogueContentHold(item,c) !in setOf(null,SwiggyContentHold.UNVERIFIED_PRODUCE_KIND) ||
                !translated && !crop.sellerFieldAgrees(parent,true) || !modestPrintedWeight(scalar) && !smallProducePieces.matches(scalar) ||
                pack?.second?.let { it !in setOf("bag","box","pack","packet","pouch","tray") } == true) return@filter false
            if (translated) permitted += id.editionTitle
        } else {
            val n = request?.productNoun() ?: return@filter false
            val maker = c.catalogueBrand
            val goods = (maker?.let { if (it.spinId != c.spinId || it.skuId != c.skuId || it.source != "search_variation")
                return@filter false else c.nounAfterSellerMaker(parent,it.name) } ?: parent).lowercase(Locale.ROOT)
            val noun = n.lowercase(Locale.ROOT)
            // The whole bound merchandise title must name exactly the item and its enclosing
            // unit. "Box holder", "bottle for", extra counts, refills and compound goods do not fit.
            val named = goods in setOf("1 $outer of $noun","$noun · 1 $outer","$noun - 1 $outer","$noun (1 $outer)",
                "$noun $outer","$noun ($outer)")
            val singleOuter = "1 $outer"
            if (!named && goods != noun && !(outer == "bottle" && SwiggyStandardFirstPreview.ordinaryCleaningVariant(noun,goods))) return@filter false
            fun saysOuter(value: String) = value.equals(singleOuter,true) || value.equals("$scalar $outer",true)
            if (pack != null && pack.second != outer || !named && pack?.second != outer &&
                q.none { (key,v) -> key != "subTitle" && saysOuter(v) } && !saysOuter(id.editionTitle)) return@filter false
            if (!ordinaryPrintedContents(scalar)) return@filter false
            if (swiggyCatalogueContentHold(item,c)?.let {
                    it !in setOf(SwiggyContentHold.IDENTITY_FINAL_MATCH,SwiggyContentHold.IDENTITY_SOURCE_RETAIL)
                } == true) return@filter false
            permitted += singleOuter
            permitted += "$scalar $outer"
            // The child may name just the concrete printed edition, not another product.
            if (id.editionTitle.equals("$scalar $outer",true)) permitted += id.editionTitle
        }
        (names + q.map { it.second } + owner.fieldsFor(c.spinId,c.skuId).orEmpty()).all { field ->
            permitted.any { it.equals(field,true) }
        } && q.none { it.first == "subTitle" }
    }
    val preferred = options.firstOrNull { it === ranked } ?: run {
        // An absent or unpriced top listing may be a usual. Only bypass an independently
        // identified different product for a wholly unqualified crop, without any history.
        if (receipt.hasHistory) return null
        if (crop != null && (!SwiggyStandardFirstPreview.independentlyBoundListing(ranked) ||
            ranked.catalogueListingIdentity?.productTitle?.let { sellerNamesDifferentHead(item.query,it) } != true)) return null
        // For a named-container request a loose best search hit cannot answer the source.
        // The next listing must prove the original unmodified goods, count AND outer on its own.
        options.firstOrNull() ?: return null
    }
    return PrivateRankedListings(options,preferred,count,outer)
}

package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity

/** Admission to one read-only second opinion, never to an automatic cart action. */
internal object SwiggyStandardFirstPreview {
    /** The private caller already has current consent for its selected provider.
     * This is only a fast-path decision: never delete a row, alter the query,
     * approve an offer, or infer anything about an unseen seller. */
    @JvmOverloads
    fun canStartWithCatalogue(instruction: String, items: List<ParsedItem>,
        allowProvenPieceSiblings: Boolean = BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
            BuildConfig.BETA_NAMED_METRIC_PREVIEW && BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW): Boolean {
        if (items.isEmpty() || items.size > MAX_SWIGGY_MCP_ITEMS ||
            !groceryIntentParserClauseScopeProven(instruction, items.map { it.rawText })) return false
        var previousEnd = 0
        var usedRetailReceipt = false
        var hasUnboundCount = false
        val covered = items.all { row ->
            val start = instruction.indexOf(row.rawText, previousEnd)
            if (start < 0 || row.rawText.isBlank() || row.query.isBlank() || row.quantitySignal != null ||
                row.cartQuantityMode != IntentCartQuantityMode.TARGET || row.unprovenIdentityScope ||
                row.avoidPhrases.isNotEmpty() || row.sourceLiteralExclusions.isNotEmpty() ||
                row.ingredientProvenance != null) return@all false
            previousEnd = start + row.rawText.length
            val literal = row.rawText.trim().trimEnd('.', '!', '?', '।').trimEnd()
            // Prefer the fast catalogue path when the source actually says the
            // product, optionally preceded by its locally parsed amount. A rewrite
            // or conversational heading belongs to the full, ORIGINAL-list reader.
            val originalRoute = literal.equals(row.query, ignoreCase = true) ||
                (row.quantity != Quantity.Default && literal.endsWith(" " + row.query, ignoreCase = true) &&
                 groceryAmountWithoutProduct(literal.dropLast(row.query.length).trimEnd()))
            // A named sale unit may move after the noun in a search query. Its source receipt
            // rebinds the count, size and noun; it cannot establish the unit for a different row.
            val named = row.validNamedRetailReceipt()?.let { !it.needsSellerNoun && it.qualifier == null &&
                it.attachedIngredient == null && it.leadingFormContrast == null } == true
            // A generic packet has a source-bound number of sale units too. It still
            // needs the seller's edition and the ordinary explicit pack-choice review.
            val boundRetail = named || sourcePacketOfferSyntax(row.rawText, row.intentQuantityProvenance?.terminalContext)
                ?.let(row::packetOfferProofMatches) == true
            if (!boundRetail && (row.quantity is Quantity.Count ||
                    allowProvenPieceSiblings && row.requiresSourcePieceConversion())) {
                // A piece and a retail package may be searched together only when each
                // count belongs to its own source row. Neither proves a seller's unit.
                if (!allowProvenPieceSiblings || row.validSourcePieceAmount() == null) hasUnboundCount = true
                // If the counted selling unit is still the head of the search phrase,
                // local parsing hasn't separated what to find from what to count.
                // Keep the full source for the opted-in interpreter; don't strip a word.
                val unit = retailCountContainerPattern.find(row.query)?.range
                if (unit?.first == 0 && unit.last < row.query.lastIndex) return@all false
            }
            if (!originalRoute && boundRetail) usedRetailReceipt = true
            originalRoute || boundRetail
        }
        // Keep the existing whole-list interpreter for a mixed "containers + raw counts"
        // basket. One row's validated container does not prove that a sibling is sold per piece.
        return covered && !(usedRetailReceipt && hasUnboundCount)
    }

    @JvmOverloads
    fun shouldRequest(items: List<ParsedItem>, shelf: List<Recommendations>, lines: List<SwiggyPackReviewLine>,
                      namedMetrics: Boolean = false, editionMetrics: Boolean = false) =
        admits(items, shelf, lines, namedMetrics, editionMetrics, keepChoices = false) &&
            (!editionMetrics || hasUnansweredCandidate(shelf, privateListedAlternatives(items, shelf, lines)))

    fun canSupplement(items: List<ParsedItem>, shelf: List<Recommendations>, lines: List<SwiggyPackReviewLine>,
                      namedMetrics: Boolean = false, editionMetrics: Boolean = false) =
        lines.any { it.needsChoice } && admits(items, shelf, lines, namedMetrics, editionMetrics, keepChoices = true) &&
            (!editionMetrics || hasUnansweredCandidate(shelf, privateListedAlternatives(items, shelf, lines)))

    /** The optional review needs a real candidate that ordinary review could not display. */
    private fun hasUnansweredCandidate(shelf: List<Recommendations>, ordinary: List<SwiggyPackReviewLine>): Boolean =
        shelf.size == ordinary.size && ordinary.indices.any { i ->
            val row = ordinary[i]
            row.index == i && row.offers.isEmpty() && row.selected == null && shelf[i].candidates.isNotEmpty()
        }

    private fun admits(items: List<ParsedItem>, shelf: List<Recommendations>, lines: List<SwiggyPackReviewLine>,
                       namedMetrics: Boolean, editionMetrics: Boolean, keepChoices: Boolean): Boolean {
        if (items.isEmpty() || items.size > MAX_SWIGGY_MCP_ITEMS || lines.size != items.size ||
            !areSwiggyRecommendationsOrdered(shelf, items.map { swiggyCatalogueLookup(it).first })) return false
        val ordinary by lazy(LazyThreadSafetyMode.NONE) { privateListedAlternatives(items, shelf, lines) }
        var canImprove = false
        for (i in items.indices) {
            val item = items[i]; val rec = shelf[i]; val line = lines[i]
            if (line.index != i || line.label != swiggyDisplayItem(item) || item.cartQuantityMode != IntentCartQuantityMode.TARGET ||
                item.unprovenIdentityScope || line.saleUnitOnly || line.originalProductRequest != null ||
                line.productReadings.isNotEmpty() || rec.searchProductsUnavailable ||
                rec.usualProductUnavailable || swiggyNeedsExactHealthProduct(item) ||
                swiggyIntentQuantityIssue(item, rec) != null) return false
            // An unverified recommendation cannot enter review. An empty filtered slot
            // has no recommendation to promote; it is handled like any other held-only slot.
            if (rec.catalogueMatchUnverified && rec.candidates.isNotEmpty()) return false
            val eligible = swiggyEligibleDisplayOffers(item, rec, Int.MAX_VALUE)
            if (line.needsChoice) {
                // Preserve the original shopper decision, whether it concerns pack quantity
                // or which of several fully priced listings to use. Never invent a choice by
                // clearing a previously selected product or by trusting the displayed flag.
                if (!keepChoices || !line.privateStandardProjection || line.selected != null || eligible.isEmpty() ||
                    line.offers.size != eligible.size || eligible.indices.any { n ->
                        val c = eligible[n].offer
                        line.offers[n] !== c || line.quantities.getOrNull(n) != eligible[n].units ||
                            rec.candidates.singleOrNull { it.spinId == c.spinId || it.skuId == c.skuId } !== c
                    }) return false
                val initial = line.copy(selected = swiggyAutomaticPackChoice(item, line.offers, rec.suggested),
                    needsChoice = line.offers.size > 1)
                if (privateStandardReviewLines(items, listOf(initial)).single() != line) return false
                continue // A choice does not justify a lookup or count as a gain.
            }
            val prior = line.selected
            if (prior == null) {
                if (line.offers.isNotEmpty() || line.quantities.isNotEmpty() || line.optionLabels.isNotEmpty() ||
                    eligible.isNotEmpty()) return false
                // A clean, empty search slot can only remain held. It cannot justify a
                // lookup, supply a product, or veto an independently recoverable sibling.
                if (rec.candidates.isEmpty()) {
                    if (rec.suggested != null || !rec.requiresConfirmation || rec.heldOnlySearchQuery == null ||
                        rec.heldOnlySearchQuery != rec.query) return false
                    continue
                }
                val possible = pending(item,rec,namedMetrics,editionMetrics)
                // A locally owned shopper decision is not a model gain or a reason to veto another row.
                if (possible.isEmpty() && editionMetrics && ordinary[i].productReadings.isNotEmpty()) continue
                if (possible.isEmpty() || possible.any { c ->
                    rec.candidates.count { it.spinId == c.spinId || it.skuId == c.skuId } != 1 }) return false
                canImprove = true
            } else {
                val units = (resolveSwiggyCartQuantity(item, prior) as? SwiggyCartQuantityResolution.Exact)?.cartUnits ?: return false
                if (line.offers.singleOrNull() != prior || line.quantities.singleOrNull() != units ||
                    line.optionLabels.singleOrNull().isNullOrBlank() || eligible.singleOrNull()?.offer != prior ||
                    prior.skuId.isNullOrBlank() || prior.catalogueUnitPrice?.belongsTo(prior) != true ||
                    rec.candidates.singleOrNull { it.skuId == prior.skuId || it.spinId == prior.spinId } != prior) return false
            }
        }
        return canImprove
    }

    @JvmOverloads
    fun accepts(items: List<ParsedItem>, shelf: List<Recommendations>, lines: List<SwiggyPackReviewLine>, review: SwiggyBasketReview,
                namedMetrics: Boolean = false, editionMetrics: Boolean = false) =
        binds(items, shelf, lines, review, namedMetrics, editionMetrics, keepChoices = false)

    /** Display-only union; never a server cart receipt. Leave local choices and their identities untouched. */
    fun supplement(items: List<ParsedItem>, shelf: List<Recommendations>, lines: List<SwiggyPackReviewLine>,
                   review: SwiggyBasketReview, namedMetrics: Boolean = false, editionMetrics: Boolean = false): List<SwiggyPackReviewLine>? {
        if (lines.none { it.needsChoice } || !binds(items, shelf, lines, review, namedMetrics, editionMetrics, keepChoices = true)) return null
        return displayGains(shelf, lines, review)
    }

    /** Merge a validated receipt into the ordinary display. This does not grant cart authority. */
    fun displayGains(shelf: List<Recommendations>, ordinary: List<SwiggyPackReviewLine>,
                     review: SwiggyBasketReview): List<SwiggyPackReviewLine> =
        ordinary.mapIndexed { i, line ->
            val offer = review.rows[i].selected
            if (line.offers.isNotEmpty() || line.selected != null || offer == null) line else {
                val c = shelf[i].candidates.single { it.skuId == offer.skuId && it.spinId == offer.spinId }
                line.copy(offers = listOf(c), selected = c, quantities = listOf(offer.cartUnits), privateStandardProjection = true,
                    optionLabels = listOf("${swiggyIdentityListing(c)} — ${swiggyPackPriceLine(offer.cartUnits, c, null)}"))
            }
        }

    private fun binds(items: List<ParsedItem>, shelf: List<Recommendations>, lines: List<SwiggyPackReviewLine>,
                      review: SwiggyBasketReview, namedMetrics: Boolean, editionMetrics: Boolean, keepChoices: Boolean): Boolean {
        if (!admits(items, shelf, lines, namedMetrics, editionMetrics, keepChoices) || review.contractVersion != SwiggyBasketReview.SCOPED_CONTRACT ||
            !review.coverageClear || review.actionAllowed ||
            review.warnings.isNotEmpty() || review.rows.size != items.size || review.disclosures.any {
                it.kind != "uncovered" || it.disposition != "neutral" || it.scope != null || it.rowIds.isNotEmpty()
            }) return false
        // Do not let a model nominate its own source or downgrade the original scope. Local parsing must
        // independently recover the same ordered shopping rows before the literal spans can bind them.
        val parsed = prepareSwiggyMcpItems(review.instruction) { null }
        if (parsed.size != items.size || swiggyMcpItemValidationMessage(review.instruction,parsed) != null) return false
        // Partial is a display state, not permission to omit a row from an order.
        // Only independent source clauses can gain priced siblings; a shared
        // condition, correction or unowned text must retain the original shelf.
        if (!review.complete && (parsed.any { !affirmativeRequestMember(it.rawText) } ||
                !groceryIntentParserClauseScopeProven(review.instruction, parsed.map { it.rawText }))) return false
        val seenSku = mutableSetOf<String>(); val seenSpin = mutableSetOf<String>()
        val ordinary by lazy(LazyThreadSafetyMode.NONE) { privateListedAlternatives(items, shelf, lines) }
        var gained = false
        return review.rows.withIndex().all { (i, row) ->
            val item = items[i]; val original = parsed[i]; val prior = lines[i].selected
            if (original.rawText != item.rawText || original.query != item.query || original.quantity != item.quantity ||
                original.avoidPhrases != item.avoidPhrases || original.sourceLiteralExclusions != item.sourceLiteralExclusions ||
                !literalRow(review.instruction, i == items.lastIndex, item.rawText, row.source)) return@all false
            if (row.requirements.isNotEmpty()) {
                // An inline requirement still holds its own row. It must not suppress an
                // independent sibling when neither reader has any offer for this row.
                val staysEmpty = !lines[i].needsChoice && shelf[i].candidates.isEmpty() && prior == null &&
                    row.reason == "held" && row.selected == null && row.heldChoiceFact == null
                val staysChoice = lines[i].needsChoice && row.heldChoiceFact != null &&
                    lines[i].offers.singleOrNull()?.catalogueSellerFact == row.heldChoiceFact
                if (!editionMetrics || !(staysEmpty || staysChoice) || !row.requirements.all {
                        it.origin == "inline" && it.elementId == null && it.requirement.kind == "seller" &&
                            it.requirement.ingredientPredicates.isEmpty()
                    }) return@all false
            }
            if (lines[i].needsChoice) return@all row.selected == null && row.choices.isEmpty() && row.reason == "held" &&
                row.namedMetricSku == null && row.packetReading == null && lines[i].offers.all { c ->
                    c.skuId != null && seenSku.add(c.skuId) && seenSpin.add(c.spinId)
                }
            val offer = row.selected ?: run {
                if (row.choices.isNotEmpty() || row.packetReading != null || row.namedMetricSku != null || prior != null)
                    return@all false
                if (shelf[i].candidates.isEmpty()) return@all row.reason == "held"
                // The one locally identified SKU for this held row cannot also
                // appear as another row's selection, even under a different title.
                val waiting = pending(item,shelf[i],namedMetrics,editionMetrics).ifEmpty {
                    if (editionMetrics) ordinary[i].takeIf { it.productReadings.isNotEmpty() }?.offers.orEmpty() else emptyList()
                }
                return@all waiting.isNotEmpty() &&
                    row.reason in setOf("held", "needs_clarification") &&
                    waiting.all { it.skuId != null && seenSku.add(it.skuId) && seenSpin.add(it.spinId) }
            }
            val c = shelf[i].candidates.singleOrNull { it.skuId == offer.skuId || it.spinId == offer.spinId } ?: return@all false
            if (row.sellerFact != null && (!editionMetrics || c.catalogueSellerFact != row.sellerFact)) return@all false
            if (row.reason != null || row.choices != listOf(offer) ||
                !seenSku.add(offer.skuId) || !seenSpin.add(offer.spinId) || c.spinId != offer.spinId || c.skuId != offer.skuId ||
                c.variant != offer.variant || (c.label != offer.name && c.label != "${offer.name} · ${offer.variant}" &&
                    !(row.sellerFact != null && printedEdition(c)?.product == offer.name)) ||
                c.catalogueUnitPrice?.let { it.belongsTo(c) && it.amountPaise == offer.unitPricePaise } != true ||
                offer.quantityMode != "target" || offer.cartUnits !in 1..20 || offer.maxUnits < offer.cartUnits ||
                offer.linePricePaise != offer.unitPricePaise * offer.cartUnits || c.purchaseLimitHold(offer.cartUnits) != null ||
                c.cataloguePurchaseLimit?.let { offer.maxUnits > it.maxUnits } == true) return@all false
            if (prior != null) prior == c && lines[i].quantities.singleOrNull() == offer.cartUnits && isSwiggyCandidateAllowed(item,c)
            else (offer.cartUnits == 1 && when (offer.quantityBasis) {
                SwiggyBasketReview.QuantityBasis.CONVERTED -> singleNetCandidate(item,c,shelf[i].candidates.size == 1,
                    namedMetrics && row.namedMetricSku == offer.skuId, editionMetrics && row.sellerFact != null)
                SwiggyBasketReview.QuantityBasis.DEFAULT_ONE -> kindCandidate(item,c)
                else -> false
            }).also { if (it) gained = true }
        } && gained
    }

    private fun literalRow(text: String, last: Boolean, raw: String, s: SwiggyBasketReview.Source): Boolean {
        if (s.startUtf16 < 0 || s.endUtf16 !in (s.startUtf16 + 1)..text.length || text.substring(s.startUtf16,s.endUtf16) != s.text) return false
        if (raw == s.text) return true
        // Standard includes the final punctuation in rawText; the scoped receipt excludes it.
        return last && s.endUtf16 == text.lastIndex && text.last() in ".?!।" && raw == s.text + text.last()
    }

    private fun singleNetCandidate(item: ParsedItem, c: RecommendationCandidate, sole: Boolean,
                                   namedMetric: Boolean, sameEdition: Boolean = false): Boolean {
        if (c.skuId.isNullOrBlank() || c.catalogueUnitPrice?.belongsTo(c) != true || c.purchaseLimitHold(1) != null ||
            c.catalogueBrandUncertain || c.hasNonContentsMetricRole() || sellerVesselRole(c) != null ||
            item.avoidPhrases.isNotEmpty() || item.sourceLiteralExclusions.isNotEmpty() || item.sellingFormContrast != null ||
            item.ingredientProvenance != null || !isSwiggyCandidateAllowed(item,c) ||
            (resolveSwiggyCartQuantity(item,c) as? SwiggyCartQuantityResolution.Held)?.reason != "physical_contents_unproven") return false
        val fields = c.catalogueQuantityFields() ?: return false
        val owner = c.catalogueIngredients ?: return false
        val titles = owner.titlesFor(c.spinId,c.skuId).orEmpty()
        // A per-call request is not the build's permission to use a shared seller fact.
        val sharedEdition = sameEdition && BuildConfig.DEBUG && BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW &&
            !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED
        val repeated = if (sharedEdition && c.catalogueListingIdentity != null) c.printedPackEdition() else null
        if (titles.isEmpty() || repeated == null && !owner.agreesOnSharedFields(c.spinId,c.skuId,fields)) return false
        if (sharedEdition && c.catalogueSellerFact != null && c.cataloguePurchaseLimit?.validFor(c.spinId,c.skuId) == true &&
            !c.cataloguePurchaseLimitInvalid && swiggyCatalogueContentHold(item,c) == null) {
            // Selection also needs the reviewed row's matching whole-observation token.
            // Here only bind the original amount, the sold title and one seller-stated scalar.
            val field = fields.singleOrNull()
            // The same seller observation may give its net-size display as "1 kg pouch".
            // It only nominates this variation. Accepting a result still needs the same
            // separately checked sellerFact, an exact source amount and one priced unit.
            val projected = repeated?.product ?: printedEdition(c)?.product
            val title = projected ?: titles.distinct().singleOrNull()
            if (title != null && sellerNamesDifferentHead(item.query,title)) return false
            val size = field?.second
            val measure = repeated?.size ?: size?.takeIf { groceryPackMeasurePattern.matches(it) }?.let { groceryPackMeasures(it).singleOrNull() }
            val source = item.rawText.trim().trimEnd('.', '!', '?', '।').trimEnd()
            if (field?.first in setOf("variantName","packSize","quantityDescription") && size == c.variant &&
                title != null && (title.equals(item.query,true) || title.endsWith(" " + item.query,true)) &&
                (projected != null || c.label == title || c.label == "$title · $size") &&
                source.endsWith(" " + item.query,true) && groceryAmountWithoutProduct(source.dropLast(item.query.length).trimEnd()) &&
                measure != null && when(val q=item.quantity) {
                    is Quantity.Weight -> measure.dimension == GroceryPackDimension.WEIGHT && measure.baseValue.compareTo(q.grams.toBigDecimal()) == 0
                    is Quantity.Volume -> measure.dimension == GroceryPackDimension.VOLUME && measure.baseValue.compareTo(q.ml.toBigDecimal()) == 0
                    else -> false
                }) return true
        }
        val net = c.ownedOuterAndNetSize(requireDeclaredNet = true)
            ?: return sole && oneListedMetric(item,c,fields,titles.toSet(),namedMetric)
        if (titles.any { !it.equals(item.query,ignoreCase = true) } || fields.none { it == ("quantityDescription" to "1 ${net.outer}") } ||
            owner.fieldsFor(c.spinId,c.skuId)?.contains("1 ${net.outer}") != true) return false
        return when (val q = item.quantity) {
            is Quantity.Weight -> net.size.dimension == GroceryPackDimension.WEIGHT && net.size.baseValue.compareTo(q.grams.toBigDecimal()) == 0
            is Quantity.Volume -> net.size.dimension == GroceryPackDimension.VOLUME && net.size.baseValue.compareTo(q.ml.toBigDecimal()) == 0
            else -> false
        }
    }

    internal fun canReadPrintedShelf(item: ParsedItem, shelf: Recommendations) =
        BuildConfig.DEBUG && BuildConfig.BETA_NAMED_METRIC_PREVIEW && BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW &&
            !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED && !item.hasAuditedIntent() && !item.unprovenIdentityScope &&
            item.quantitySignal == null && item.cartQuantityMode == IntentCartQuantityMode.TARGET &&
            !swiggyNeedsExactHealthProduct(item) && !shelf.usualProductUnavailable && !shelf.searchProductsUnavailable &&
            !shelf.catalogueMatchUnverified && swiggyIntentQuantityIssue(item,shelf) == null

    /** One original, independently priced variation for human review. The other sizes cannot supply facts for it. */
    internal fun exactPrintedEdition(item: ParsedItem, shelf: Recommendations): RecommendationCandidate? {
        val offers = shelf.candidates
        if (offers.size < 2 || item.quantity !is Quantity.Weight && item.quantity !is Quantity.Volume ||
            // The JSON suggestion is decoded separately. Require a complete matching
            // offer, not JVM object identity (and never just a matching SKU string).
            !canReadPrintedShelf(item,shelf) || shelf.suggested?.let { s -> s !in offers } == true ||
            offers.distinctBy { it.spinId }.size != offers.size || offers.distinctBy { it.skuId }.size != offers.size ||
            offers.distinctBy { it.catalogueSellerFact }.size != offers.size) return null
        val editions = offers.map { c ->
            val pack = c.printedPackEdition(requireBoundEdition = true) ?: return null
            if (c.catalogueBrand?.name.isNullOrBlank()) return null
            pack
        }
        // All shelf evidence above must bind. Only editions of the requested product
        // compete on size: a different, fully identified product is not a size tie.
        // A child labelled only "250 g" cannot distinguish two parent products.
        // Keep the original homogeneous-shelf requirement for that weaker layout.
        val selfNamed = offers.all { c -> c.catalogueListingIdentity?.let { it.editionTitle == it.productTitle } == true }
        val relevant = offers.indices.filter { i -> !selfNamed || offers[i].matchesPrintedSubject(item.query,editions[i].product) }
        val firstIndex = relevant.firstOrNull() ?: return null
        val first = editions[firstIndex]
        if (relevant.any { i -> editions[i].product != first.product || editions[i].outer != first.outer ||
                editions[i].size.dimension != first.size.dimension || offers[i].catalogueBrand?.name != offers[firstIndex].catalogueBrand?.name }) return null
        return relevant.singleOrNull { i -> repeatedNamePackListingUnits(item,shelf,offers[i],editions[i]) == 1 }
            ?.let(offers::get)
    }

    /** Human acceptance binds the displayed SKU and count, not the physical
     * fulfillment of the original request. No arithmetic across printed pack sizes. */
    internal fun printedListingUnits(item: ParsedItem, shelf: Recommendations, c: RecommendationCandidate): Int? {
        if (!canReadPrintedShelf(item,shelf) || !c.merchandiseEvidenceRequested ||
            shelf.candidates.singleOrNull() !== c || shelf.suggested?.let { it != c } == true ||
            c.catalogueUnitPrice?.belongsTo(c) != true ||
            c.cataloguePurchaseLimit?.validFor(c.spinId,c.skuId) != true || c.cataloguePurchaseLimitInvalid) return null
        val boundPack by lazy(LazyThreadSafetyMode.NONE) { c.printedPackEdition(requireBoundEdition = true) }
        val edition = printedEdition(c, declaredProduce = originalBareProduceRequest(item)) ?: if (item.quantity is Quantity.Count) {
            // Some sellers repeat the product name on the variant and put "size + outer"
            // in quantityDescription. Normalize that layout to the same printed edition.
            // Do not turn a suffix match or a bare number into new pack evidence.
            boundPack?.takeIf { pack ->
                val noun = item.validNamedRetailReceipt()?.productNoun() ?: return@takeIf false
                c.matchesPrintedSubject(noun, pack.product)
            }?.let { PrintedEdition(it.product, it.size, it.outer) }?.takeIf { it.hasStandaloneName() }
        } else null
        // The child may be only the measure while quantityDescription carries the
        // seller's net declaration. Same explicit one-unit reading; not a new screen.
        if (edition == null) {
            if (item.quantity == Quantity.Default) {
                val request = item.bareProduceSubject() ?: return null
                val repeated = c.printedPackEdition(::printedProduceListing) ?: return null
                return 1.takeIf { c.catalogueListingIdentity != null && !bareProduceListingBlocked(item,shelf) &&
                    originalBareProduceRequest(item) && unresolvedDefaultProduce(item,c) &&
                    repeated.size.dimension == GroceryPackDimension.WEIGHT &&
                    isNeutralProduceSaleSize(repeated.scalar) && request.sellerFieldAgrees(repeated.product, true) }
            }
            return namedParentNetUnits(item, c) ?: repeatedNamePackListingUnits(item, shelf, c)
        }
        // One displayed copy for an explicit choice. The crop hold stays in place,
        // so this unit is not a cart quantity, a physical piece, or net contents.
        // A neutral weight with no printed outer is that same listing.
        if (item.quantity is Quantity.Default)
            return 1.takeIf { displayedBareProduceEdition(item, c, edition) }
        if (item.quantity !is Quantity.Count)
            return 1.takeIf { singleNetCandidate(item,c,sole = true,namedMetric = true,sameEdition = true) }
        val request = item.validNamedRetailReceipt() ?: return null
        val size = request.size
        val units = item.quantity.n
        val noun = request.productNoun()
        return units.takeIf {
            units in 1..20 && c.purchaseLimitHold(units) == null && !request.needsSellerNoun &&
                request.qualifier == null && request.attachedIngredient == null && request.leadingFormContrast == null &&
                item.avoidPhrases.isEmpty() && item.sourceLiteralExclusions.isEmpty() && item.sellingFormContrast == null &&
                item.ingredientProvenance == null && !c.catalogueBrandUncertain && !c.hasNonContentsMetricRole() &&
                sellerVesselRole(c) == null && edition.outer != null &&
                (request.packaging == edition.outer && isSwiggyCandidateAllowed(item,c) ||
                    size != null && swiggyGenericPackContentsMatch(item,c)) &&
                (size?.let { GroceryPackMeasure.of(it.value,it.unit) == edition.size } ?:
                    (shelf.heldOnlySearchQuery == null && shelf.query == swiggyCatalogueLookup(item).first &&
                        boundPack?.let { pack ->
                            pack.outer == request.packaging && c.matchesPrintedSubject(noun,pack.product)
                        } == true)) &&
                (edition.product.equals(noun,true) || edition.product.endsWith(" " + noun,true)) &&
                !sellerNamesDifferentHead(noun,edition.product) &&
                resolveSwiggyCartQuantity(item,c) == SwiggyCartQuantityResolution.Held(
                    if (size == null) "retail_container_not_proven" else "named_retail_seller_size_unproven")
        }
    }

    /** One visibly correct bare-produce edition on this shelf. The person may choose
     * it; the list is not an exhaustive inventory and grants no cart authority.
     * Identity is decided for every offer before any uniqueness test. */
    internal fun nominatedBareProduceListing(item: ParsedItem, shelf: Recommendations): RecommendationCandidate? {
        if (shelf.candidates.size < 2 || bareProduceListingBlocked(item, shelf) || !originalBareProduceRequest(item))
            return null
        val spins = mutableSetOf<String>()
        val skus = mutableSetOf<String>()
        val matches = mutableListOf<RecommendationCandidate>()
        for (c in shelf.candidates) {
            val sku = c.skuId
            if (c.spinId.isBlank() || sku.isNullOrBlank()) return null
            if (!spins.add(c.spinId) || !skus.add(sku) || !independentlyBoundListing(c)) return null
            val edition = boundPrintedEdition(c, declaredProduce = true) ?: return null
            if (edition.hasStandaloneName() && displayedBareProduceEdition(item, c, edition)) matches += c
        }
        val chosen = matches.singleOrNull() ?: return null
        if (shelf.suggested?.let { it != chosen } == true) return null
        return chosen
    }

    private fun bareProduceListingBlocked(item: ParsedItem, shelf: Recommendations) =
        !BuildConfig.DEBUG || !BuildConfig.BETA_NAMED_METRIC_PREVIEW || !BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW ||
            BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED ||
            item.hasAuditedIntent() || item.unprovenIdentityScope || item.quantitySignal != null ||
            item.cartQuantityMode != IntentCartQuantityMode.TARGET || swiggyNeedsExactHealthProduct(item) ||
            shelf.usualProductUnavailable || shelf.searchProductsUnavailable || shelf.catalogueMatchUnverified ||
            shelf.heldOnlySearchQuery != null || shelf.query != swiggyCatalogueLookup(item).first ||
            swiggyIntentQuantityIssue(item, shelf) != null

    internal fun originalBareProduceRequest(item: ParsedItem): Boolean {
        if (item.quantity != Quantity.Default || item.retailPackCount || item.logicalPieceCount ||
            item.avoidPhrases.isNotEmpty() || item.sourceLiteralExclusions.isNotEmpty() ||
            item.ingredientProvenance != null || item.sellingFormContrast != null ||
            item.strictMatchPhrase?.let { !it.equals(item.query, ignoreCase = true) } == true) return false
        val request = item.bareProduceSubject() ?: return false
        val literal = item.rawText.trim().trimEnd('.', '!', '?', '।').trimEnd()
        return request.qualifiers.isEmpty() && literal.equals(item.query, ignoreCase = true)
    }

    /** Price, fact, limit and role must each belong to this SKU. A compound neighbour
     * can bind without becoming the requested crop. */
    internal fun independentlyBoundListing(c: RecommendationCandidate) =
        c.merchandiseEvidenceRequested && c.catalogueUnitPrice?.belongsTo(c) == true &&
            c.catalogueSellerFact?.let(::isSwiggySellerFactToken) == true &&
            c.cataloguePurchaseLimit?.validFor(c.spinId, c.skuId) == true && !c.cataloguePurchaseLimitInvalid &&
            !c.catalogueBrandUncertain && !c.catalogueIngredientsInvalid && !c.catalogueQuantityInvalid &&
            !c.hasNonContentsMetricRole() && sellerVesselRole(c) == null && !swiggyCatalogueQuantityConflict(c)

    /** Keep the parent merchandise, printed amount and form together on the
     * same sellable variation. None is a net-contents or physical-count receipt. */
    private data class PrintedEdition(val product: String, val size: GroceryPackMeasure, val outer: String?)
    private fun PrintedEdition.hasStandaloneName() = !sourceNominalHasAmountOrRelation(product) &&
        !swiggyOuterSizeTitleHasPromotionOrRelationship(product)
    private fun printedEdition(c: RecommendationCandidate, declaredProduce: Boolean = false) =
        boundPrintedEdition(c, declaredProduce)?.takeIf { it.hasStandaloneName() }

    /** Independently bound printed amount and form for this SKU. A relational
     * product name still binds; it does not name the requested crop. */
    private fun boundPrintedEdition(c: RecommendationCandidate, declaredProduce: Boolean = false): PrintedEdition? {
        if (c.catalogueSellerFact?.let(::isSwiggySellerFactToken) != true || c.catalogueIngredientsInvalid ||
            c.catalogueQuantityInvalid || c.subtitle != null) return null
        val fields = c.catalogueQuantityFields() ?: return null
        val size = fields.singleOrNull()?.takeIf { it.first == "quantityDescription" }?.second ?: return null
        if (size != c.variant || !groceryPackMeasurePattern.matches(size)) return null
        val owner = c.catalogueIngredients ?: return null
        val printed = owner.titlesFor(c.spinId,c.skuId)?.singleOrNull() ?: return null
        if (!owner.agreesOnSharedFields(c.spinId,c.skuId,fields) ||
            owner.fieldsFor(c.spinId,c.skuId)?.toSet() != setOf(size,printed)) return null
        val name = c.label.removeSuffix(" · $printed")
        if (name == c.label || name.isBlank() || '·' in name) return null
        val measure = groceryPackMeasures(size).singleOrNull() ?: return null
        if (declaredProduce && literalNetMetric(printed) == measure) {
            // The child names the amount, not the groceries. Only the exact parent on the same merchant record can name them.
            val parent = c.catalogueListingIdentity ?: return null
            return PrintedEdition(name, measure, null).takeIf { !c.catalogueListingIdentityInvalid &&
                parent.spinId == c.spinId && parent.skuId == c.skuId && parent.sellerFact == c.catalogueSellerFact &&
                parent.productTitle == name && parent.editionTitle == printed }
        }
        val outer = printed.removePrefix("$size ")
        if (printed != size && (outer == printed || groceryIntentRetailContainerKey(outer) != outer)) return null
        return PrintedEdition(name, measure, outer.takeIf { printed != size })
    }

    /** A second, independently scoped review can explain one unchanged sale variation.
     * A scalar alone does not establish net contents or create local cart authority. */
    private fun oneListedMetric(item: ParsedItem, c: RecommendationCandidate, fields: List<Pair<String,String>>,
                                titles: Set<String>, namedMetric: Boolean): Boolean {
        val title = titles.singleOrNull() ?: return false
        val size = c.variant ?: return false
        if (!c.merchandiseEvidenceRequested || c.catalogueBrand != null || c.catalogueIngredientsInvalid ||
            swiggyCatalogueContentHold(item,c) != null ||
            c.cataloguePurchaseLimitInvalid || c.cataloguePurchaseLimit?.validFor(c.spinId,c.skuId) != true ||
            c.label != "$title · $size" || fields != listOf("variantName" to size) || c.subtitle != null ||
            c.catalogueIngredients?.variantsFor(c.spinId,c.skuId) != listOf(size) ||
            c.catalogueIngredients?.fieldsFor(c.spinId,c.skuId)?.all { it == title || it == size } != true) return false
        // A complete source noun at the end of a seller's name can nominate a listing.
        // It is not semantic proof: accepts() separately requires the negotiated evidence
        // for this exact SKU, unless the pre-existing Standard-first evidence already suffices.
        if (!ordinarySellerEditionOf(item.query,title) && !(namedMetric &&
                (title.equals(item.query,ignoreCase = true) || title.endsWith(" " + item.query,ignoreCase = true)))) return false
        // Own the entire source clause. Neither a cropped query nor a calorie figure is an amount.
        val source = item.rawText.trim().trimEnd('.', '!', '?', '।').trimEnd()
        val occurrence = groceryPackMeasurePattern.findAll(source).singleOrNull() ?: return false
        val noun = when {
            occurrence.range.first == 0 -> source.substring(occurrence.range.last+1).takeIf { it.startsWith(' ') }
            occurrence.range.last == source.lastIndex -> source.substring(0,occurrence.range.first).takeIf { it.endsWith(' ') }
            else -> null
        }?.trim() ?: return false
        if (!noun.equals(item.query,ignoreCase = true) || !groceryPackMeasurePattern.matches(size)) return false
        val matched = groceryPackMeasures(size).singleOrNull() ?: return false
        return groceryPackMeasures(occurrence.value) == setOf(matched) && when (val q = item.quantity) {
            is Quantity.Weight -> matched.dimension == GroceryPackDimension.WEIGHT && matched.baseValue.compareTo(q.grams.toBigDecimal()) == 0
            is Quantity.Volume -> matched.dimension == GroceryPackDimension.VOLUME && matched.baseValue.compareTo(q.ml.toBigDecimal()) == 0
            else -> false
        }
    }

    private fun pending(item: ParsedItem, rec: Recommendations, namedMetrics: Boolean, editionMetrics: Boolean): List<RecommendationCandidate> {
        val types = rec.candidates.filter { kindCandidate(item,it) }
        return types.ifEmpty { listOfNotNull(rec.candidates.singleOrNull { singleNetCandidate(item,it,rec.candidates.size == 1,namedMetrics,editionMetrics) }) }
    }

    /** Default bare produce whose only open question is the crop. A priced SKU
     * and this hold do not make the row cart-eligible. */
    private fun unresolvedDefaultProduce(item: ParsedItem, c: RecommendationCandidate): Boolean {
        if (item.quantity != Quantity.Default || item.hasAuditedIntent() || item.avoidPhrases.isNotEmpty() ||
            item.sourceLiteralExclusions.isNotEmpty() || item.ingredientProvenance != null ||
            item.sellingFormContrast != null || c.skuId.isNullOrBlank() || !c.merchandiseEvidenceRequested ||
            c.catalogueBrandUncertain || c.catalogueIngredientsInvalid || c.catalogueQuantityInvalid ||
            c.catalogueUnitPrice?.belongsTo(c) != true || c.purchaseLimitHold(1) != null ||
            swiggyCatalogueContentHold(item,c) != SwiggyContentHold.UNVERIFIED_PRODUCE_KIND ||
            !swiggyIntentProduceConstraintMatches(item,c) || !swiggyIntentNumericCodeMatches(item,c) ||
            (resolveSwiggyCartQuantity(item,c) as? SwiggyCartQuantityResolution.Held)?.reason != "default_identity_not_proven" ||
            swiggyDefaultSaleUnitIssue(item,c) != null) return false
        return item.bareProduceSubject()?.qualifiers?.isEmpty() == true &&
            item.rawText.trim().trimEnd('.', '!', '?', '।').trimEnd().equals(item.query, ignoreCase = true)
    }

    /** Parent name names the requested crop. The edition is one neutral positive
     * weight. A printed retail outer is optional: when the seller printed that
     * weight as both the edition title and the quantity, the missing outer is
     * not a bag, piece, pack, or physical unit. */
    private fun displayedBareProduceEdition(item: ParsedItem, c: RecommendationCandidate, edition: PrintedEdition): Boolean {
        if (item.retailPackCount || item.logicalPieceCount ||
            item.strictMatchPhrase?.let { !it.equals(item.query, ignoreCase = true) } == true) return false
        val request = item.bareProduceSubject() ?: return false
        // boundPrintedEdition leaves outer null only when the title and the
        // quantity description are the same measure. Do not fill that word in.
        val outer = edition.outer
        return unresolvedDefaultProduce(item, c) &&
            independentlyBoundListing(c) &&
            request.sellerFieldAgrees(edition.product, requireSubject = true) &&
            edition.size.dimension == GroceryPackDimension.WEIGHT &&
            c.variant?.let(::isNeutralProduceSaleSize) == true &&
            (outer == null || groceryIntentRetailContainerKey(outer) == outer)
    }

    /** Only the kind of one currently priced selling unit remains unresolved. A
     * server decision is a scoped preview; it never changes local cart eligibility. */
    private fun kindCandidate(item: ParsedItem, c: RecommendationCandidate): Boolean {
        if (!unresolvedDefaultProduce(item, c)) return false
        val owner = c.catalogueIngredients ?: return false
        val size = c.variant?.takeIf(::isNeutralProduceSaleSize) ?: return false
        val name = c.label.removeSuffix(" · $size")
        val titles = owner.titlesFor(c.spinId,c.skuId).orEmpty()
        val quantities = c.catalogueQuantityFields() ?: return false
        return titles.isNotEmpty() && titles.all { it == name } &&
            quantities.isNotEmpty() && quantities.all { it.second == size } &&
            owner.agreesOnSharedFields(c.spinId,c.skuId,quantities) &&
            owner.fieldsFor(c.spinId,c.skuId)?.all { it == name || it == size } == true &&
            c.subtitle?.let { it != name && it != size } != true
    }

    /** Parent from the label, child from owned titles, net amount from the typed
     * quantity. One sale unit for an explicit choice. No pack arithmetic and no Exact. */
    private data class NamedNetEdition(val product: String, val scalar: String, val size: GroceryPackMeasure, val outer: String? = null)

    /** Compare the whole requested subject to this SKU's displayed name. A neutral seller
     * prefix may be shown on a bound listing for explicit review; never strip a buyer constraint. */
    private fun RecommendationCandidate.matchesPrintedSubject(noun: String, title: String): Boolean {
        val maker = catalogueBrand
        if (maker != null && (maker.source != "search_variation" || maker.spinId != spinId || maker.skuId != skuId))
            return false
        if (noun.equals(title,true)) return maker == null || nounAfterSellerMaker(title,maker.name) != null ||
            catalogueListingIdentity != null && !title.equals(maker.name,true)
        val name = maker?.let { nounAfterSellerMaker(title,it.name) } ?: title
        if (name.equals(noun,true)) return true
        return catalogueListingIdentity != null && !name.equals(maker?.name,true) &&
            (name.startsWith("fresh ",true) || name.startsWith("plain ",true)) &&
            name.substringAfter(' ').equals(noun,true)
    }

    private fun repeatedNamePackListingUnits(item: ParsedItem, shelf: Recommendations, c: RecommendationCandidate,
                                            edition: NamedNetEdition? = c.printedPackEdition()): Int? {
        if (c.purchaseLimitHold(1) != null ||
            shelf.heldOnlySearchQuery != null || shelf.query != swiggyCatalogueLookup(item).first ||
            item.retailPackCount || item.logicalPieceCount || item.avoidPhrases.isNotEmpty() ||
            item.sourceLiteralExclusions.isNotEmpty() || item.sellingFormContrast != null ||
            item.ingredientProvenance != null || validatedSellerPropertyRequirement(item) != null ||
            item.strictMatchPhrase?.equals(item.query, ignoreCase = true) == false ||
            !isSwiggyCandidateAllowed(item,c) ||
            resolveSwiggyCartQuantity(item,c) != SwiggyCartQuantityResolution.Held("physical_contents_unproven")) return null
        val (title, _, size) = edition ?: return null
        val maker = c.catalogueBrand
        val noun = item.query
        if (!c.matchesPrintedSubject(noun,title)) return null
        val sellerNoun = maker?.let { c.nounAfterSellerMaker(title,it.name) } ?: title
        if (listOf(title,sellerNoun,noun).any { name ->
            name.isBlank() || name.any { !it.isLetter() && it != ' ' && it != '-' } ||
                sourceNominalHasAmountOrRelation(name) || swiggyOuterSizeTitleHasPromotionOrRelationship(name) ||
                groceryIntentRetailContainerKey(name.substringAfterLast(' ')) != null ||
                GroceryPackMeasure.dimensionOf(name.substringAfterLast(' ')) in setOf(GroceryPackDimension.PIECES, GroceryPackDimension.PACKS) ||
                hasGroceryIntentPropertyObligationClause(name) || propertyHasUnprovedNegation(name) ||
                swiggyIngredientClaimAlarms(name,includeProcessing = false).isNotEmpty() ||
                nutritionMeasureEvidence(name).let { it.unsupported || it.claims.isNotEmpty() }
        }) return null
        val requested = when (val q = item.quantity) {
            is Quantity.Weight -> GroceryPackMeasure.of(q.grams.toBigDecimal(),"g")
            is Quantity.Volume -> GroceryPackMeasure.of(q.ml.toBigDecimal(),"ml")
            else -> return null
        }
        if (size.baseValue.signum() <= 0 || !samePack(size,requested)) return null
        val source = item.rawText.trim().trimEnd('.', '!', '?', '।').trimEnd()
        val amount = when {
            source.startsWith("$noun ",true) -> source.substring(noun.length + 1)
            source.endsWith(" $noun",true) -> source.dropLast(noun.length + 1)
            else -> return null
        }
        // Read one advertised selling pack; never use it as a net-contents receipt.
        val local = item.intentQuantityProvenance?.local
        val scalar = if (local?.source == item.rawText && isSourcePhysicalTotal(local) && source.endsWith(" $noun",true))
            amount.removeSuffix(" of") else amount
        return 1.takeIf { exclusivePack(scalar)?.let { samePack(it,size) } == true }
    }

    /** Both seller views must attach the one size field to this same SKU. A printed
     * selling unit is not proof of its contents. Used only for private review. */
    private fun RecommendationCandidate.printedPackEdition(
        readLabel: (String) -> Pair<String, String>? = ::printedListingPack,
        requireBoundEdition: Boolean = false,
    ): NamedNetEdition? = boundPrintedForm(readLabel, requireBoundEdition)?.let { (title,scalar,outer) ->
        exclusivePack(scalar)?.let { NamedNetEdition(title,scalar,it,outer) }
    }

    /** Read, but do not interpret, the descriptor inside a single displayed selling package. */
    private fun RecommendationCandidate.boundPrintedForm(
        readLabel: (String) -> Pair<String, String>?, requireBoundEdition: Boolean,
    ): Triple<String,String,String>? {
        if (!independentlyBoundListing(this) || catalogueListingIdentityInvalid || subtitle != null) return null
        val owner = catalogueIngredients ?: return null
        val fields = catalogueQuantityFields() ?: return null
        val printed = fields.singleOrNull()?.takeIf { it.first == "quantityDescription" }?.second ?: return null
        val (scalar, outer) = readLabel(printed) ?: return null
        val child = owner.titlesFor(spinId,skuId)?.distinct()?.singleOrNull() ?: return null
        val identity = catalogueListingIdentity
        if (requireBoundEdition && (identity == null || identity.editionTitle != child)) return null
        // When the bound child repeats its size, the same seller record names the goods.
        // Only explicit choices opt in; the child still owns the size, price and other checks.
        val title = if (requireBoundEdition && child == printed) identity?.productTitle ?: return null else child
        if (variant != printed || label != "$title · $printed" ||
            !owner.agreesWithSizeProjection(spinId,skuId,printed,fields) ||
            owner.fieldsFor(spinId,skuId,"quantityDescription" to printed)?.any { it != child } != false) return null
        catalogueListingIdentity?.let { parent ->
            if (parent.spinId != spinId || parent.skuId != skuId || parent.sellerFact != catalogueSellerFact ||
                parent.productTitle != title || parent.editionTitle != title && parent.editionTitle != printed) return null
        }
        catalogueBrand?.let { if (it.source != "search_variation" || it.spinId != spinId || it.skuId != skuId) return null }
        return Triple(title,scalar,outer)
    }

    /** Keep the printed inner count as a label; the number
     * of purchased packages comes exclusively from the original, verified buyer request. */
    internal fun printedVariantChoices(item: ParsedItem, shelf: Recommendations): List<Pair<RecommendationCandidate,Int>> {
        val candidates = shelf.candidates
        if (!canReadPrintedShelf(item,shelf) || candidates.size !in 1..8 || shelf.heldOnlySearchQuery != null ||
            shelf.query != swiggyCatalogueLookup(item).first || shelf.suggested?.let { it !in candidates } == true ||
            candidates.any { !independentlyBoundListing(it) || it.skuId.isNullOrBlank() || it.spinId.isBlank() } ||
            candidates.distinctBy { it.spinId }.size != candidates.size ||
            candidates.distinctBy { it.skuId }.size != candidates.size ||
            candidates.distinctBy { it.catalogueSellerFact }.size != candidates.size) return emptyList()
        val produce = item.bareProduceSubject()?.takeIf { originalBareProduceRequest(item) }
        val retail = item.validNamedRetailReceipt()?.takeIf {
            it.size == null && it.qualifier == null && it.attachedIngredient == null && !it.needsSellerNoun &&
                it.leadingFormContrast == null && item.avoidPhrases.isEmpty() && item.sourceLiteralExclusions.isEmpty() &&
                item.sellingFormContrast == null && item.ingredientProvenance == null
        }
        if (produce == null && retail == null) return emptyList()
        return candidates.mapNotNull { c ->
            val (title, inside, outer) = c.boundPrintedForm(::printedListingPack, true) ?: return@mapNotNull null
            if (c.catalogueListingIdentity?.editionTitle != title) return@mapNotNull null
            if (produce != null) {
                if (candidates.size < 2 || !unresolvedDefaultProduce(item,c) || !isNeutralProduceSaleSize(inside) ||
                    !produce.sellerFieldAgrees(title, true)) return@mapNotNull null
                c to 1
            } else {
                val request = retail ?: return@mapNotNull null
                val units = (item.quantity as? Quantity.Count)?.n ?: return@mapNotNull null
                if (units !in 1..20 || c.purchaseLimitHold(units) != null || !printedInnerCount.matches(inside) ||
                    outer != request.packaging || !c.matchesPrintedSubject(request.productNoun(), title) ||
                    !isSwiggyCandidateAllowed(item,c) ||
                    resolveSwiggyCartQuantity(item,c) != SwiggyCartQuantityResolution.Held("retail_container_not_proven"))
                    return@mapNotNull null
                c to units
            }
        }
    }

    private val printedInnerCount = Regex("""[1-9][0-9]{0,3}\s+(?:pulls?|sheets?|pieces?|pcs?)""", RegexOption.IGNORE_CASE)

    /** First-display preference only. A single printed reading may represent an interpretation;
     * leave it to the shopper. Only compare the validated, ordinary multi-option variant menu. */
    internal fun preferredPrintedVariant(item: ParsedItem, shelf: Recommendations, readings: List<SwiggyProductReadingOffer>,
                                         uniquelyOwned: (RecommendationCandidate) -> Boolean): RecommendationCandidate? {
        // The confirmation flag alone cannot distinguish a score tie from a material warning.
        // A tied shelf must also consist entirely of options vetted below for this exact request.
        if (readings.size < 2 || (shelf.fromSellerReply || shelf.requiresConfirmation) &&
                (shelf.previewShelfRank?.belongsTo(shelf) != true || readings.size != shelf.candidates.size)) return null
        val vetted = printedVariantChoices(item, shelf)
        if (vetted.size != readings.size || vetted.indices.any { i ->
                val (c, units) = vetted[i]
                !readings[i].belongsTo(item, c) || readings[i].units != units || !uniquelyOwned(c)
            } || vetted.map { it.second }.distinct().size != 1) return null
        // These descriptors were validated by boundPrintedForm on the same variation above.
        val packs = vetted.map { (c, _) -> c.variant?.let(::printedListingPack) ?: return null }
        if (packs.map { it.second }.distinct().size != 1) return null
        val titles = vetted.map { (c, _) -> c.catalogueListingIdentity?.productTitle ?: return null }
        if (titles.any { sourceNominalHasAmountOrRelation(it) || swiggyOuterSizeTitleHasPromotionOrRelationship(it) }) return null
        if (originalBareProduceRequest(item)) {
            val weights = packs.map { (inside, _) -> exclusivePack(inside)?.takeIf {
                it.dimension == GroceryPackDimension.WEIGHT && it.baseValue.signum() > 0
            } ?: return null }
            if (weights.distinct().size != 1) return null
        } else {
            val request = item.validNamedRetailReceipt() ?: return null
            if (titles.any { !it.equals(titles.first(), ignoreCase = true) } ||
                request.packaging != packs.first().second || packs.any { !printedInnerCount.matches(it.first) } ||
                packs.map { it.first.substringAfterLast(' ').lowercase(java.util.Locale.ROOT).removeSuffix("s") }.distinct().size != 1)
                return null
        }
        // Suggestions are separately decoded copies. Do not replace an ineligible recommendation
        // with a cheaper SKU, and use stable IDs to break ties only within this vetted menu.
        shelf.suggested?.let { ranked -> return vetted.singleOrNull { it.first == ranked }?.first }
        return vetted.minWithOrNull(compareBy<Pair<RecommendationCandidate, Int>>(
            { (c, n) -> requireNotNull(c.catalogueUnitPrice).amountPaise * n },
            { it.first.skuId }, { it.first.spinId }))?.first
    }

    /** Catalogue-only default: the complete requested merchandise and outer must still be
     * present. Only a known optional scent, on a generic household cleaning family, can
     * differ. This establishes copies of a displayed bottle, never a cart quantity. */
    internal fun ordinaryScentedBottle(item: ParsedItem, shelf: Recommendations): Pair<RecommendationCandidate,Int>? {
        if (!canReadPrintedShelf(item,shelf) || shelf.heldOnlySearchQuery != null ||
            shelf.query != swiggyCatalogueLookup(item).first) return null
        val c = shelf.candidates.singleOrNull() ?: return null
        if (shelf.suggested?.let { it != c } == true || !independentlyBoundListing(c) ||
            !isSwiggyCandidateAllowed(item,c)) return null
        val request = item.validNamedRetailReceipt() ?: return null
        val units = (item.quantity as? Quantity.Count)?.n ?: return null
        if (request.packaging != "bottle" || request.size != null || request.qualifier != null ||
            request.attachedIngredient != null || request.leadingFormContrast != null || request.needsSellerNoun ||
            item.avoidPhrases.isNotEmpty() || item.sourceLiteralExclusions.isNotEmpty() ||
            item.sellingFormContrast != null || item.ingredientProvenance != null || units !in 1..20 ||
            c.purchaseLimitHold(units) != null) return null
        val (title, amount, outer) = c.boundPrintedForm(::printedListingPack, true) ?: return null
        if (outer != request.packaging || !groceryPackMeasurePattern.matches(amount) ||
            exclusivePack(amount)?.dimension != GroceryPackDimension.VOLUME ||
            resolveSwiggyCartQuantity(item,c) != SwiggyCartQuantityResolution.Held("retail_container_not_proven")) return null
        val noun = request.productNoun().lowercase(java.util.Locale.ROOT)
        if (noun !in householdCleaningFamilies) return null
        val name = (c.catalogueBrand?.let { c.nounAfterSellerMaker(title,it.name) } ?: title).lowercase(java.util.Locale.ROOT)
        return (c to units).takeIf { ordinaryCleaningVariant(noun,name) }
    }

    internal fun ordinaryCleaningVariant(noun: String, name: String) =
        noun in householdCleaningFamilies && name.endsWith(" $noun") &&
            name.removeSuffix(" $noun").removeSuffix("-scented") in simpleScents

    // Optional-attribute vocabulary by merchandise family, not substitutions or SKU aliases.
    private val householdCleaningFamilies = setOf("dishwashing liquid", "dishwash liquid", "floor cleaner",
        "glass cleaner", "surface cleaner", "laundry detergent")
    private val simpleScents = setOf("lemon", "lime", "citrus", "lavender", "floral", "jasmine", "pine")

    private fun namedParentNetUnits(item: ParsedItem, c: RecommendationCandidate): Int? {
        val edition = namedParentNetEdition(c) ?: return null
        if (c.purchaseLimitHold(1) != null || c.catalogueBrand != null || !isSwiggyCandidateAllowed(item, c) ||
            resolveSwiggyCartQuantity(item, c) !is SwiggyCartQuantityResolution.Held) return null
        return 1.takeIf { namedParentNetRequest(item, edition) }
    }

    private fun namedParentNetEdition(c: RecommendationCandidate): NamedNetEdition? {
        if (!independentlyBoundListing(c) || c.subtitle != null || c.catalogueBrand != null) return null
        val owner = c.catalogueIngredients ?: return null
        val fields = c.catalogueQuantityFields() ?: return null
        if (!owner.agreesOnSharedFields(c.spinId, c.skuId, fields)) return null
        val declared = fields.singleOrNull { it.first == "quantityDescription" }?.second ?: return null
        val parsed = declaredNetScalar(declared) ?: return null
        val net = parsed.first
        val scalar = parsed.second
        if (fields.any { it.first !in setOf("quantityDescription", "variant", "variantName") ||
                !repeatsNet(it.second, scalar, declared, net) }) return null
        val titles = owner.titlesFor(c.spinId, c.skuId)?.takeIf { it.isNotEmpty() } ?: return null
        if (titles.any { !it.equals(titles.first(), ignoreCase = true) }) return null
        val child = titles.first()
        val childSize = exclusivePack(child) ?: declaredNetScalar(child)?.first ?: return null
        if (!samePack(childSize, net)) return null
        val owned = owner.fieldsFor(c.spinId, c.skuId) ?: return null
        if (owned.any { !repeatsNet(it, scalar, declared, net) }) return null
        val shown = c.variant
        if (shown != null && !repeatsNet(shown, scalar, declared, net)) return null
        val product = recoverNetParent(c.label, child, shown, scalar, declared, net) ?: return null
        if (product.any { !it.isLetter() && it != ' ' } || sourceNominalHasAmountOrRelation(product) ||
            swiggyOuterSizeTitleHasPromotionOrRelationship(product) ||
            exclusivePack(product) != null || declaredNetScalar(product) != null) return null
        return NamedNetEdition(product, scalar, net)
    }

    private fun namedParentNetRequest(item: ParsedItem, edition: NamedNetEdition): Boolean {
        if (item.retailPackCount || item.logicalPieceCount || item.avoidPhrases.isNotEmpty() ||
            item.sourceLiteralExclusions.isNotEmpty() || item.sellingFormContrast != null ||
            item.ingredientProvenance != null ||
            item.strictMatchPhrase?.let { !it.equals(item.query, ignoreCase = true) } == true) return false
        if (!sameDeclaredNoun(edition.product, item.query)) return false
        val verified = when (val quantity = item.quantity) {
            is Quantity.Weight -> edition.size.dimension == GroceryPackDimension.WEIGHT &&
                edition.size.baseValue.compareTo(quantity.grams.toBigDecimal()) == 0
            is Quantity.Volume -> edition.size.dimension == GroceryPackDimension.VOLUME &&
                edition.size.baseValue.compareTo(quantity.ml.toBigDecimal()) == 0
            else -> false
        }
        if (!verified) return false
        val source = item.rawText.trim().trimEnd('.', '!', '?', '।').trimEnd()
        val noun = item.query
        // Exact printed number and unit, with the literal product on either side.
        return source.equals("${edition.scalar} $noun", ignoreCase = true) ||
            source.equals("$noun ${edition.scalar}", ignoreCase = true)
    }

    private fun sameDeclaredNoun(product: String, noun: String): Boolean =
        noun.isNotBlank() && !sellerNamesDifferentHead(noun, product) &&
            (product.equals(noun, ignoreCase = true) || ordinarySellerEditionOf(noun, product))

    private fun recoverNetParent(label: String, child: String, shown: String?, scalar: String,
                                 declared: String, net: GroceryPackMeasure): String? {
        val suffix = when {
            label.endsWith(" · $child") -> child
            shown != null && label.endsWith(" · $shown") && repeatsNet(shown, scalar, declared, net) -> shown
            else -> return null
        }
        val parent = label.removeSuffix(" · $suffix")
        if (parent.isBlank() || parent == label || '·' in parent) return null
        return withoutSameFinalMeasure(parent, net)
    }

    /** Drop only a final measure that is the same corroborated net amount. */
    private fun withoutSameFinalMeasure(title: String, net: GroceryPackMeasure): String? {
        val matches = groceryPackMeasurePattern.findAll(title).toList()
        if (matches.isEmpty()) return title
        if (matches.size != 1 || matches.single().range.last != title.lastIndex) return null
        val measure = groceryPackMeasures(matches.single().value).singleOrNull() ?: return null
        if (!samePack(measure, net)) return null
        val trimmed = title.removeRange(matches.single().range).trimEnd()
        return trimmed.takeIf { it.isNotEmpty() && !it.endsWith('·') }
    }

    private fun repeatsNet(text: String, scalar: String, declared: String, net: GroceryPackMeasure): Boolean {
        if (text.equals(scalar, ignoreCase = true) || text.equals(declared, ignoreCase = true)) return true
        exclusivePack(text)?.let { if (samePack(it, net)) return true }
        declaredNetScalar(text)?.let { if (samePack(it.first, net)) return true }
        return false
    }

    private fun exclusivePack(text: String): GroceryPackMeasure? {
        val trimmed = text.trim()
        if (!groceryPackMeasurePattern.matches(trimmed)) return null
        return groceryPackMeasures(trimmed).singleOrNull()
    }

    /** Typed net weight or net volume only. The returned scalar keeps the seller's number and unit. */
    private fun declaredNetScalar(field: String): Pair<GroceryPackMeasure, String>? {
        val net = literalNetMetric(field) ?: return null
        if (net.dimension != GroceryPackDimension.WEIGHT && net.dimension != GroceryPackDimension.VOLUME) return null
        val kind = if (net.dimension == GroceryPackDimension.WEIGHT) "weight" else "volume"
        val words = field.trim().split(Regex("[ \\t]+"))
        if (words.size != 4 || !words[0].equals("net", ignoreCase = true) ||
            !words[1].equals(kind, ignoreCase = true)) return null
        val scalar = words[2] + " " + words[3]
        val parsed = exclusivePack(scalar) ?: return null
        return if (samePack(parsed, net)) net to scalar else null
    }

    private fun samePack(left: GroceryPackMeasure, right: GroceryPackMeasure) =
        left.dimension == right.dimension && left.baseValue.compareTo(right.baseValue) == 0
}

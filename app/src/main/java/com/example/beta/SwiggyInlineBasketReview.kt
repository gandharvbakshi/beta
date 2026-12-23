package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.ParsedItem

internal data class SwiggyPackReviewLine(
    val index: Int,
    val label: String,
    val offers: List<RecommendationCandidate>,
    val selected: RecommendationCandidate?,
    val needsChoice: Boolean,
    val optionLabels: List<String>,
    val quantities: List<Int?>,
    val saleUnitOnly: Boolean = false,
    val originalProductRequest: String? = null,
    val productReadings: List<SwiggyProductReadingOffer> = emptyList(),
    val privateStandardProjection: Boolean = false,
)

/** A plausibility decision is supplied upstream. This only validates a displayed, priced choice. */
internal fun SwiggyPackReviewLine.canChooseIdentityOffer(index: Int): Boolean {
    if (originalProductRequest.isNullOrBlank() || saleUnitOnly || index !in offers.indices ||
        offers.size != quantities.size || offers.size != optionLabels.size || optionLabels.any { it.isBlank() }) return false
    val offer = offers[index]
    return offer.label.isNotBlank() && offer.spinId.isNotBlank() && !offer.skuId.isNullOrBlank() &&
        offers.count { it.skuId == offer.skuId } == 1 && quantities[index]?.let { it in 1..20 } == true &&
        offer.catalogueUnitPrice?.belongsTo(offer) == true
}

internal fun swiggyIdentityListing(offer: RecommendationCandidate): String =
    listOfNotNull(offer.label, offer.variant?.takeIf { it.isNotBlank() && !offer.label.endsWith(it) }).joinToString(" · ")

/** First display only. A default suggested by ranking is not the shopper accepting a pack amount.
 * Subsequent clicks retain selections on these projected rows; no cart permission is produced. */
internal fun privateStandardReviewLines(items: List<ParsedItem>, lines: List<SwiggyPackReviewLine>): List<SwiggyPackReviewLine> =
    lines.map { line ->
        val item = items.getOrNull(line.index)
        val skuCounts = line.offers.groupingBy { it.skuId }.eachCount()
        val listed = if (!line.saleUnitOnly || item == null) emptyList()
            else swiggySaleUnitReviewOffers(item, SwiggyMcpClient.Recommendations(line.offers))
        val blockedParentTitles = mutableSetOf<Int>()
        val eligible = line.offers.mapIndexedNotNull { i, offer ->
            val units = line.quantities.getOrNull(i)?.takeIf { it in 1..20 } ?: return@mapIndexedNotNull null
            if (item == null || offer.spinId.isBlank() || offer.skuId.isNullOrBlank() ||
                skuCounts[offer.skuId] != 1 || offer.catalogueUnitPrice?.belongsTo(offer) != true)
                return@mapIndexedNotNull null
            val proposal = when {
                line.originalProductRequest != null -> {
                    if (!line.canChooseIdentityOffer(i) || line.productReadings.none { it.belongsTo(item, offer) && it.units == units })
                        return@mapIndexedNotNull null
                    null
                }
                line.saleUnitOnly -> {
                    if (units != 1 || offer !in listed)
                        return@mapIndexedNotNull null
                    null
                }
                else -> {
                    if (!swiggyIntentQuantityCandidateChecked(item, offer) || !isSwiggyCandidateAllowed(item, offer))
                        return@mapIndexedNotNull null
                    val nounReview = sellerNounReview(item, offer)
                    if (nounReview == SellerNounReview.WRONG_KIND) return@mapIndexedNotNull null
                    when (val amount = resolveSwiggyCartQuantity(item, offer)) {
                        is SwiggyCartQuantityResolution.RetailProposal -> amount.takeIf { it.cartUnits == units } ?: return@mapIndexedNotNull null
                        is SwiggyCartQuantityResolution.Exact -> {
                            if (amount.cartUnits != units) return@mapIndexedNotNull null
                            if (nounReview == SellerNounReview.WITHHOLD_DEFAULT) blockedParentTitles += i
                            null
                        }
                        is SwiggyCartQuantityResolution.Held -> return@mapIndexedNotNull null
                    }
                }
            }
            val listing = swiggyIdentityListing(offer)
            val wording = proposal?.let {
                val packs = if (units == 1) "1 pack" else "$units packs"
                "Yes, I want $packs of ${it.packSize}: $listing"
            } ?: listing
            Triple(i, proposal != null, "$wording — ${swiggyPackPriceLine(units, offer, null)}")
        }
        val selected = eligible.singleOrNull { (i, proposal, _) ->
            !proposal && line.selected === line.offers[i] && i !in blockedParentTitles
        }
        line.copy(offers = eligible.map { line.offers[it.first] }, quantities = eligible.map { line.quantities[it.first] },
            optionLabels = eligible.map { it.third }, selected = selected?.let { line.offers[it.first] }, privateStandardProjection = true,
            needsChoice = line.needsChoice || eligible.size != line.offers.size || eligible.any { it.second } ||
                line.saleUnitOnly || line.originalProductRequest != null || blockedParentTitles.isNotEmpty())
    }

private enum class SellerNounReview { UNCHANGED, WITHHOLD_DEFAULT, WRONG_KIND }

/** Only a bound parent naming different goods can remove an ordinary preview
 * option. An unknown alias, flattened label or pack-only field cannot do so. */
private fun sellerNounReview(item: ParsedItem, offer: RecommendationCandidate): SellerNounReview {
    val noun = supportedSourceNoun(item) ?: return SellerNounReview.UNCHANGED
    return when (val title = ownedPrimaryMerchandiseTitle(offer)) {
        is OwnedMerchandiseTitle.Goods -> {
            if (!sellerNamesDifferentHead(noun, title.text)) SellerNounReview.UNCHANGED
            else if (title.isParent && namesDifferentGoods(noun, title.text, offer)) SellerNounReview.WRONG_KIND
            else SellerNounReview.WITHHOLD_DEFAULT
        }
        OwnedMerchandiseTitle.Withhold -> SellerNounReview.WITHHOLD_DEFAULT
        OwnedMerchandiseTitle.Limited -> SellerNounReview.UNCHANGED
    }
}

private val plainMerchandiseTitle = Regex("[\\p{L}\\p{M}]+(?:['’\\-][\\p{L}\\p{M}]+|[ \\t]+[\\p{L}\\p{M}]+)*")
private val merchandiseRelation = Regex("\\b(?:for|with|from|of|contains|containing)\\b", RegexOption.IGNORE_CASE)

private fun namesDifferentGoods(noun: String, title: String, offer: RecommendationCandidate): Boolean {
    val maker = offer.catalogueBrand?.takeIf {
        !offer.catalogueBrandUncertain && it.source == "search_variation" && it.spinId == offer.spinId &&
            it.skuId == offer.skuId && it.name.isNotBlank()
    }?.name
    val goods = (maker?.let { offer.nounAfterSellerMaker(title, it) } ?: title).trim()
    if (!plainMerchandiseTitle.matches(goods)) return false
    // Discard neither an arbitrary missing noun nor a detached display tag.
    // The entire request must occur in a subordinate role in an affirmative title.
    val relation = merchandiseRelation.find(goods)
    val head = (relation?.let { goods.substring(0, it.range.first) } ?: goods).trim()
    if (head.isEmpty() || sourceNominalHasRelation(head) || groceryIntentUncertainScope.containsMatchIn(goods) ||
        swiggyClaimIdentityView(goods).operandTexts.isNotEmpty()) return false
    val wrapper = head.split(Regex("[ \\t]+")).last()
    if (groceryIntentRetailContainerKey(wrapper) != null)
        return relation == null && sellerNamesDifferentHead(noun, head.dropLast(wrapper.length).trimEnd())
    return sellerNamesDifferentHead(noun, goods)
}

private sealed class OwnedMerchandiseTitle {
    class Goods(val text: String, val isParent: Boolean) : OwnedMerchandiseTitle()
    object Withhold : OwnedMerchandiseTitle()
    object Limited : OwnedMerchandiseTitle()
}

private fun supportedSourceNoun(item: ParsedItem): String? {
    val receipt = item.validNamedRetailReceipt()
    if (receipt != null) {
        if (receipt.needsSellerNoun || receipt.qualifier != null || receipt.attachedIngredient != null ||
            receipt.leadingFormContrast != null) return null
        return receipt.productNoun().takeIf { it.isNotBlank() && '·' !in it }
    }
    val query = item.query.trim()
    if (query.isBlank() || '·' in query || item.strictMatchPhrase?.equals(query, ignoreCase = true) == false) return null
    val literal = item.rawText.trim().trimEnd('.', '!', '?', '।').trimEnd()
    if (literal.equals(query, ignoreCase = true)) return query
    if (!literal.endsWith(" $query", ignoreCase = true)) return null
    return query.takeIf { groceryAmountWithoutProduct(literal.dropLast(query.length).trimEnd()) }
}

private fun ownedPrimaryMerchandiseTitle(offer: RecommendationCandidate): OwnedMerchandiseTitle {
    if (offer.catalogueListingIdentityInvalid) return OwnedMerchandiseTitle.Withhold
    val identity = offer.catalogueListingIdentity
    if (identity != null) {
        if (identity.spinId != offer.spinId || identity.skuId != offer.skuId || identity.sellerFact != offer.catalogueSellerFact ||
            !isSwiggySellerFactToken(identity.sellerFact) || !offer.merchandiseEvidenceRequested ||
            offer.catalogueUnitPrice?.belongsTo(offer) != true) return OwnedMerchandiseTitle.Withhold
        return goodsTitle(identity.productTitle, offer, isParent = true) ?: if (packSizeOnly(identity.productTitle))
            OwnedMerchandiseTitle.Withhold else OwnedMerchandiseTitle.Limited
    }
    return structuredGoodsTitle(offer)
}

private fun packSizeOnly(title: String): Boolean {
    if (!groceryPackMeasurePattern.containsMatchIn(title)) return false
    val rest = groceryPackMeasurePattern.replace(title.trim(), " ").trim().replace(Regex("\\s+"), " ")
    return rest.isEmpty() || rest.equals("pack", ignoreCase = true) || rest.equals("packs", ignoreCase = true)
}

/** The child edition is not consulted. A pure pack size does not name the goods. */
private fun goodsTitle(title: String, offer: RecommendationCandidate, isParent: Boolean = false): OwnedMerchandiseTitle.Goods? {
    if (title.isBlank() || '·' in title || groceryPackMeasurePattern.containsMatchIn(title)) return null
    val brand = offer.catalogueBrand?.takeIf {
        !offer.catalogueBrandUncertain && it.source == "search_variation" && it.spinId == offer.spinId &&
            it.skuId == offer.skuId && it.name.isNotBlank()
    }
    if (brand != null && title.equals(brand.name, ignoreCase = true)) return null
    return OwnedMerchandiseTitle.Goods(title, isParent)
}

private fun structuredGoodsTitle(offer: RecommendationCandidate): OwnedMerchandiseTitle {
    if (offer.catalogueIngredientsInvalid || offer.catalogueBrandUncertain || offer.skuId.isNullOrBlank() || offer.spinId.isBlank())
        return OwnedMerchandiseTitle.Limited
    val brand = offer.catalogueBrand
    if (brand != null && (brand.source != "search_variation" || brand.spinId != offer.spinId ||
            brand.skuId != offer.skuId || brand.name.isBlank())) return OwnedMerchandiseTitle.Limited
    val titles = offer.catalogueIngredients?.titlesFor(offer.spinId, offer.skuId) ?: return OwnedMerchandiseTitle.Limited
    if (titles.isEmpty()) return OwnedMerchandiseTitle.Limited
    if (titles.all(::packSizeOnly)) return OwnedMerchandiseTitle.Withhold
    val title = titles.distinctBy { it.lowercase(java.util.Locale.ROOT) }.singleOrNull() ?: return OwnedMerchandiseTitle.Limited
    return goodsTitle(title, offer) ?: OwnedMerchandiseTitle.Limited
}

/** Last resort on the terminal private review. Never displace a prior match, more
 * precise second opinion, or pack choice. A candidate appearing under two source
 * rows has no unambiguous owner. No search, model call or new cart authority. */
internal fun privateListedAlternatives(items: List<ParsedItem>, shelf: List<SwiggyMcpClient.Recommendations>,
                                      lines: List<SwiggyPackReviewLine>): List<SwiggyPackReviewLine> {
    if (items.size != shelf.size || lines.size != items.size ||
        !areSwiggyRecommendationsOrdered(shelf,items.map { swiggyCatalogueLookup(it).first })) return lines
    val all = shelf.flatMap { it.candidates }
    val skus = all.groupingBy { it.skuId }.eachCount()
    val spins = all.groupingBy { it.spinId }.eachCount()
    val sellerFacts = all.groupingBy { it.catalogueSellerFact }.eachCount()
    return lines.mapIndexed { i, original ->
        if (!original.privateStandardProjection || original.index != i || original.label != swiggyDisplayItem(items[i]) ||
            original.originalProductRequest != null || original.productReadings.isNotEmpty()) return@mapIndexed original
        val protectedWindow = shelf[i].fromSellerReply && BuildConfig.DEBUG && BuildConfig.BETA_NAMED_METRIC_PREVIEW &&
            BuildConfig.BETA_SHARED_SELLER_FACT_PREVIEW && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED
        val kept = original.offers.indices.filterNot { j -> protectedWindow && privatePrintedOuterConflict(items[i],original.offers[j]) }
        val removedConflict = kept.size != original.offers.size
        if (removedConflict && (original.quantities.size != original.offers.size || original.optionLabels.size != original.offers.size))
            return@mapIndexed original.copy(offers=emptyList(),quantities=emptyList(),optionLabels=emptyList(),selected=null,needsChoice=true)
        val line = if (!removedConflict) original else original.copy(offers=kept.map(original.offers::get),
            quantities=kept.map(original.quantities::get),optionLabels=kept.map(original.optionLabels::get),
            selected=original.selected?.takeIf { choice -> kept.any { original.offers[it] === choice } },needsChoice=true)
        if (!line.saleUnitOnly && (line.offers.isNotEmpty() || !line.needsChoice || removedConflict)) {
            val proposal = SwiggyProductReadingOffer.ordinaryRanked(items[i],shelf[i]) { c ->
                skus[c.skuId] == 1 && spins[c.spinId] == 1 && sellerFacts[c.catalogueSellerFact] == 1
            }
            if (proposal != null) {
                val (readings,preferred) = proposal
                // Keep all independently vetted existing menu options; never replace a shopper edit.
                if (line.offers.all { prior -> readings.any { it.candidate === prior } } &&
                    (line.selected == null || line.selected === preferred || shelf[i].suggested == preferred)) {
                    return@mapIndexed line.copy(offers=readings.map { it.candidate },selected=preferred,
                        quantities=readings.map { it.units },originalProductRequest=items[i].rawText,
                        productReadings=readings,needsChoice=true,optionLabels=readings.map {
                            "${it.displayedListing()} — ${swiggyPackPriceLine(it.units,it.candidate,null)}" })
                }
            }
            if (proposal == null && protectedWindow && line.offers.isNotEmpty() && ordinarySourceNeedsRankedProof(items[i])) {
                // An inherited Exact(1) is one sale unit, not proof that the seller's unrequested
                // 5 kg size or a refill with a conflicting bottle field is a reasonable default.
                return@mapIndexed line.copy(selected=null,needsChoice=true)
            }
        }
        if (line.selected != null) return@mapIndexed line
        if (line.offers.isNotEmpty()) {
            val preferred = privateEquivalentPackDefault(items[i], shelf[i], line) { c ->
                skus[c.skuId] == 1 && spins[c.spinId] == 1 && sellerFacts[c.catalogueSellerFact] == 1 &&
                    sellerNounReview(items[i], c) == SellerNounReview.UNCHANGED
            }
            return@mapIndexed if (preferred == null) line else line.copy(selected = preferred)
        }
        if (line.quantities.isNotEmpty() ||
            line.optionLabels.isNotEmpty() || line.needsChoice || line.originalProductRequest != null ||
            line.saleUnitOnly || line.productReadings.isNotEmpty()) return@mapIndexed line
        SwiggyStandardFirstPreview.ordinaryScentedBottle(items[i],shelf[i])?.let { (c,units) ->
            if (skus[c.skuId] == 1 && spins[c.spinId] == 1 && sellerFacts[c.catalogueSellerFact] == 1 &&
                (!protectedWindow || !privatePrintedOuterConflict(items[i],c)) &&
                sellerNounReview(items[i],c) == SellerNounReview.UNCHANGED)
                return@mapIndexed line.copy(offers = listOf(c), selected = c, quantities = listOf(units),
                    optionLabels = listOf("${swiggyIdentityListing(c)} — ${swiggyPackPriceLine(units,c,null)}"))
        }
        val readings = SwiggyProductReadingOffer.printedChoices(items[i],shelf[i]).filterNot {
            protectedWindow && privatePrintedOuterConflict(items[i],it.candidate)
        }
        if (readings.isEmpty() || readings.any { r -> val c = r.candidate
                skus[c.skuId] != 1 || spins[c.spinId] != 1 || sellerNounReview(items[i],c) == SellerNounReview.WRONG_KIND
            }) return@mapIndexed line
        val preferred = SwiggyStandardFirstPreview.preferredPrintedVariant(items[i], shelf[i], readings) { c ->
            skus[c.skuId] == 1 && spins[c.spinId] == 1 && sellerFacts[c.catalogueSellerFact] == 1 &&
                sellerNounReview(items[i],c) == SellerNounReview.UNCHANGED
        }
        line.copy(offers = readings.map { it.candidate }, quantities = readings.map { it.units }, selected = preferred,
            originalProductRequest = items[i].rawText, productReadings = readings, needsChoice = true,
            optionLabels = readings.map { "${swiggyIdentityListing(it.candidate)} — ${swiggyPackPriceLine(it.units,it.candidate,null)}" })
    }
}

/** Presentation only. A shopper may change the preview, never mutate a cart from this screen. */
internal fun swiggyInlinePackReviewScreen(
    lines: List<SwiggyPackReviewLine>,
    onChoice: (Int, RecommendationCandidate?) -> Unit,
    onSpeak: () -> Unit,
    onCancel: () -> Unit,
    notice: String? = null,
    onEdit: ((Int) -> Unit)? = null,
    showPricedSubtotal: Boolean = false,
): SwiggyStepScreen {
    var sizes = 0
    var saleUnitChoices = 0
    var unconfirmedContainerCounts = 0
    var prices = 0
    var unknownQuantities = 0
    var missing = 0
    var identityChoices = 0
    var identityBlocked = 0
    var verifiedPaise = 0L
    var verifiedRows = 0
    val identityPreview = lines.any { it.originalProductRequest != null }
    val rows = lines.map { line ->
        val remove = SwiggyStepAction("Remove ${line.label}") { onChoice(line.index, null) }
        val base = SwiggyStepRow(title = line.label, action = remove, tone = SwiggyStepTone.AMBER)
        line.originalProductRequest?.let { source ->
            val eligible = line.offers.indices.filter(line::canChooseIdentityOffer)
            fun retained(offer: RecommendationCandidate) = if (line.privateStandardProjection) line.selected === offer else line.selected == offer
            val chosen = eligible.singleOrNull { retained(line.offers[it]) }
            if (eligible.isEmpty()) identityBlocked++ else if (chosen == null) identityChoices++ else {
                verifiedRows++
                verifiedPaise += requireNotNull(line.offers[chosen].catalogueUnitPrice).amountPaise * requireNotNull(line.quantities[chosen])
            }
            fun description(i: Int): String {
                val offer = line.offers[i]
                val amount = line.quantities.getOrNull(i)?.takeIf { it in 1..20 }
                val rate = offer.catalogueUnitPrice?.takeIf { it.belongsTo(offer) }
                val detail = when {
                    rate == null -> "Price not confirmed. This item can’t be added."
                    amount == null -> "Quantity not verified; line total unavailable."
                    i !in eligible -> "Offer details unavailable."
                    else -> swiggyPackPriceLine(amount,offer,null)
                }
                val listing = line.productReadings.getOrNull(i)?.takeIf { it.candidate === offer }?.displayedListing()
                    ?: swiggyIdentityListing(offer)
                return "Shop sells: $listing — $detail"
            }
            val edit = onEdit?.takeIf { eligible.isEmpty() }?.let { callback -> SwiggyStepAction("Edit my list") { callback(line.index) } }
            fun number(i: Int) = if (line.offers.size > 1) "Option ${i + 1}. " else ""
            val listings = line.offers.indices.map { i -> number(i) + description(i) }
            return@map base.copy(title = "You asked for: $source",
                detail = if (listings.isEmpty()) "No matching shop item was confirmed." else listings.joinToString("\n"),
                action = edit ?: remove, secondaryAction = if (edit == null) null else remove,
                inlinePackChoices = eligible.map { i -> SwiggyInlinePackChoice("Yes, I want ${swiggyIdentityListing(line.offers[i])}", selected = i == chosen) {
                    if (line.canChooseIdentityOffer(i)) onChoice(line.index,line.offers[i])
                } },
                tone = if (chosen == null) SwiggyStepTone.AMBER else SwiggyStepTone.NEUTRAL)
        }
        if (line.offers.isEmpty()) {
            missing++
            return@map base.copy(badge = "No match", detail = "No matching pack was found.")
        }
        if (line.offers.size != line.optionLabels.size || line.offers.size != line.quantities.size ||
            line.optionLabels.any { it.isBlank() } || line.saleUnitOnly && line.quantities.any { it != 1 }) {
            missing++
            return@map base.copy(badge = "Offer details unavailable", detail = "The shop’s pack details could not be matched to this item.")
        }
        fun quote(i: Int) = line.offers[i].let { offer -> offer.catalogueUnitPrice?.takeIf { it.belongsTo(offer) } }
        fun quantity(i: Int) = line.quantities[i]?.takeIf { it in 1..100 }
        fun listing(i: Int): String {
            val price = quote(i)
            if (price != null && quantity(i) != null) return line.optionLabels[i]
            val offer = line.offers[i]
            val size = offer.variant?.takeIf { it.isNotBlank() && !offer.label.endsWith(it) }
            return listOfNotNull(offer.label, size,
                price?.let { "${showSwiggyRupees(it.amountPaise)} each" } ?: "Price not shown by shop.",
                "Quantity not verified; line total unavailable.".takeIf { quantity(i) == null },
            ).joinToString(" · ")
        }
        val disclosure = "The shop lists this form and size but does not confirm how many individual containers are inside."
        fun label(i: Int): String = if (line.saleUnitOnly) "Choose one sale unit as listed: ${listing(i).trimEnd('.')}. $disclosure" else listing(i)
        val picked = when {
            line.selected != null -> line.offers.indices.singleOrNull {
                if (line.privateStandardProjection) line.offers[it] === line.selected else line.offers[it] == line.selected
            }
            !line.saleUnitOnly && !line.needsChoice && line.offers.size == 1 -> 0
            else -> null
        }
        val controls = if (line.saleUnitOnly || line.needsChoice || picked == null) line.offers.mapIndexed { i, offer ->
            SwiggyInlinePackChoice(label(i), selected = i == picked) { onChoice(line.index, offer) }
        } else emptyList()
        if (picked == null) {
            if (line.saleUnitOnly) saleUnitChoices++ else sizes++
            base.copy(badge = if (line.saleUnitOnly) "Sale unit not confirmed" else "Choose a pack",
                detail = if (line.saleUnitOnly) "You can choose one sale unit or remove this item." else "Select one of the packs below.",
                inlinePackChoices = controls)
        } else {
            val hasQuantity = quantity(picked) != null
            val hasPrice = quote(picked) != null
            if (!hasQuantity) unknownQuantities++
            if (!hasPrice) prices++
            if (line.saleUnitOnly) unconfirmedContainerCounts++
            if (hasQuantity && hasPrice && !line.saleUnitOnly) {
                verifiedRows++
                verifiedPaise += requireNotNull(quote(picked)).amountPaise * requireNotNull(quantity(picked))
            }
            base.copy(badge = when {
                !hasQuantity -> "Quantity unavailable"
                !hasPrice -> "Price unavailable"
                line.saleUnitOnly -> "Sale unit selected"
                else -> "Pack selected"
            }, detail = if (line.saleUnitOnly) "${listing(picked).trimEnd('.')}. $disclosure" else listing(picked),
                inlinePackChoices = controls,
                tone = if (hasQuantity && hasPrice && !line.saleUnitOnly) SwiggyStepTone.NEUTRAL else SwiggyStepTone.AMBER)
        }
    }
    val summary = when {
        rows.isEmpty() -> "There are no items left in this preview."
        sizes + saleUnitChoices + prices + missing + unknownQuantities + unconfirmedContainerCounts + identityChoices + identityBlocked == 0 ->
            "Preview only. Every item has a pack, quantity and displayed price."
        else -> listOfNotNull(
            "Product choice needed: $identityChoices.".takeIf { identityChoices > 0 },
            "Items without a confirmed offer: $identityBlocked.".takeIf { identityBlocked > 0 },
            "Pack choice needed: $sizes.".takeIf { sizes > 0 },
            "Sale unit choice needed: $saleUnitChoices.".takeIf { saleUnitChoices > 0 },
            "The shop has not confirmed the physical container count for the selected sale units.".takeIf { unconfirmedContainerCounts > 0 },
            "Quantity unavailable: $unknownQuantities.".takeIf { unknownQuantities > 0 },
            "Price unavailable: $prices.".takeIf { prices > 0 },
            "Missing matches or offer details: $missing.".takeIf { missing > 0 },
        ).joinToString(" ")
    }
    return SwiggyStepScreen(
        eyebrow = "Swiggy Instamart", title = "Review your basket",
        message = listOfNotNull(notice?.takeIf { it.isNotBlank() }, summary,
            swiggyPricedItemsSummary(verifiedPaise, verifiedRows, lines.size)
                .takeIf { identityPreview || showPricedSubtotal }).joinToString("\n\n"),
        caption = when {
            rows.isEmpty() -> "Close the preview to go back."
            identityPreview -> buildList {
                if (identityChoices > 0) add("Choose a listed product, or say “yes to” followed by its shop name and size.")
                if (identityBlocked > 0) add(if (onEdit != null) "Edit your list or remove the items without a confirmed offer."
                    else "Remove the items without a confirmed offer.")
                if (sizes > 0) add("Tap a pack or say its size.")
                if (saleUnitChoices > 0) add(if (lines.any { it.saleUnitOnly && it.selected == null && it.offers.size > 1 })
                    "Tap a listed pack, or say “add one as listed” followed by its size."
                    else "Tap a listed pack or say “add one as listed”.")
                if (isEmpty()) add("Review your items or close the preview.")
                add("Nothing is added to your cart.")
            }.joinToString(" ")
            lines.any { it.saleUnitOnly && it.offers.size > 1 } ->
                "Say “add one as listed” followed by the size, or tap the listed pack. Nothing is added to your cart."
            lines.any { it.saleUnitOnly } -> "To choose one sale unit, tap the listed pack or say “add one as listed”. Nothing is added to your cart."
            else -> "Say a pack size, or say “remove” followed by the item name."
        },
        rows = rows, blockedPrimaryLabel = "Add to cart",
        safetyNote = "Nothing has been added to your cart. The shop’s current prices must be checked again before adding.",
        secondary = if (rows.isEmpty()) null else SwiggyStepAction("Speak a change", onSpeak),
        tertiary = SwiggyStepAction("Close preview", onCancel),
        cancel = onCancel,
    )
}

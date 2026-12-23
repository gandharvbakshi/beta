package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import java.util.Locale

private val packVoiceSpace = Regex(" +")
private val packVoiceUnsafe = Regex("""\b(?:if|unless|when|except|instead|otherwise|maybe|or|then|not|never|don't|remove|add|pay|checkout|confirm)\b""")
private val packVoiceMetric = Regex("""(\d{1,7}(?:\.\d{1,4})?|[a-z]+(?: [a-z]+){0,3})\s*(kilograms?|kilos?|kgs?|grams?|gms?|g|millilit(?:er|re)s?|ml|lit(?:er|re)s?|ltr|l)""")
private fun packVoiceText(text: String) = text.trim().lowercase(Locale.ROOT).replace(packVoiceSpace, " ")

/** Speaking an ordinary size is NOT consent to trade an uncertain physical
 * count for one sale unit. This spoken button changes only a preview row. */
internal fun swiggySpokenReviewChoice(
    text: String, lines: List<SwiggyPackReviewLine>, itemNames: Map<Int, String>,
): Pair<Int, RecommendationCandidate?>? {
    if (text.length !in 1..200 || text.any(Char::isISOControl)) return null
    val body = packVoiceText(text).removeSuffix(".")
    if (lines.map { it.index }.distinct().size != lines.size) return null
    val affirmative = listOf("yes to ", "yes i want ", "yes, i want ").firstOrNull { body.startsWith(it) }
    if (body == "yes" || body.startsWith("yes for ") || affirmative != null) {
        val identity = lines.filter { it.originalProductRequest != null }
        fun onlyOffer(row: SwiggyPackReviewLine) = row.offers.singleOrNull()?.takeIf { row.canChooseIdentityOffer(0) }
            ?.let { row.index to it }
        if (body == "yes") {
            val row = identity.singleOrNull { it.selected == null } ?: return null
            // An unqualified response is unsafe if any other row is held or still offers a choice.
            if (lines.any { other -> other !== row && (other.saleUnitOnly || other.needsChoice || other.offers.size != 1 ||
                    other.quantities.size != 1 || other.quantities.single()?.let { it in 1..20 } != true ||
                    other.optionLabels.size != 1 || other.optionLabels.single().isBlank() ||
                    other.selected != null && other.selected != other.offers.single() ||
                    other.originalProductRequest != null && (other.selected == null || !other.canChooseIdentityOffer(0)) ||
                    other.offers.single().let { it.catalogueUnitPrice?.belongsTo(it) != true }) }) return null
            return onlyOffer(row)
        }
        val target = body.substringAfter(affirmative ?: "yes for ").replace(" · ", " ")
        if (target.isBlank() || packVoiceUnsafe.containsMatchIn(target)) return null
        if (body.startsWith("yes for ")) {
            val row = lines.singleOrNull { target == packVoiceText(itemNames[it.index].orEmpty()) ||
                target == packVoiceText(it.originalProductRequest.orEmpty()) } ?: return null
            return onlyOffer(row)
        }
        // Compare ALL displayed offers before eligibility: an identically named unpriced sibling is not consent.
        val (row, i) = lines.flatMap { line -> line.offers.indices.filter { i ->
            val offer = line.offers[i]
            target == packVoiceText(offer.label.replace(" · ", " ")) || target == packVoiceText(swiggyIdentityListing(offer).replace(" · ", " "))
        }.map { i -> line to i } }.singleOrNull() ?: return null
        return if (row.canChooseIdentityOffer(i)) row.index to row.offers[i] else null
    }
    val buttons = setOf("add one as listed", "choose one sale unit as listed")
    val named = buttons.firstOrNull { body == it || body.startsWith("$it ") }
    fun choices(saleUnitsOnly: Boolean) = lines.associate { row ->
        row.index to (itemNames.getValue(row.index) to if (row.saleUnitOnly || !saleUnitsOnly && (row.needsChoice || row.originalProductRequest != null)) row.offers else emptyList())
    }
    if (named != null) {
        val tail = body.removePrefix(named).trimStart()
        val target = tail.removePrefix("for ")
        if (packVoiceUnsafe.containsMatchIn(target) || target.startsWith("choose ")) return null
        val namedRows = when {
            tail.isEmpty() -> lines.filter { it.saleUnitOnly }
            tail.startsWith("for ") -> lines.filter { packVoiceText(itemNames[it.index].orEmpty()) == target }
            else -> emptyList()
        }
        if (namedRows.isNotEmpty()) {
            val row = namedRows.singleOrNull()?.takeIf { it.saleUnitOnly && it.originalProductRequest == null } ?: return null
            return row.offers.singleOrNull()?.let { row.index to it }
        }
        // The explicit sale-unit button owns the count; the ordinary size resolver
        // must still identify exactly one displayed, SKU-bound option.
        return resolveSpokenPackChoice(target, choices(saleUnitsOnly = true), listedSize = true)?.takeIf { change ->
            lines.none { it.index == change.first && it.originalProductRequest != null }
        }
    }
    val change = swiggySpokenPackChoice(text, choices(saleUnitsOnly = false)) ?: return null
    // Include all displayed sizes when checking ambiguity; a bare size cannot
    // implicitly select a sale unit, or silently fall through to a different row.
    return change.takeIf { it.second == null || lines.none { row -> row.index == it.first && (row.saleUnitOnly || row.originalProductRequest != null) } }
}

private fun spokenMetric(text: String): GroceryPackMeasure? {
    val match = packVoiceMetric.matchEntire(text) ?: return null
    val (number, spelling) = match.destructured
    val value = parseIntentCorrectionAmount(number) ?: return null
    val unit = when {
        spelling.startsWith("k") -> "kg"
        spelling.startsWith("g") -> "g"
        spelling.startsWith("m") -> "ml"
        else -> "l"
    }
    return GroceryPackMeasure.of(value, unit)
}

/** This is a choice among already eligible, displayed offers, NOT a source of pack or cart authority. */
internal fun swiggySpokenPackChoice(
    text: String, lines: Map<Int, Pair<String, List<RecommendationCandidate>>>,
): Pair<Int, RecommendationCandidate?>? = resolveSpokenPackChoice(text, lines, listedSize = false)

private fun resolveSpokenPackChoice(
    text: String, lines: Map<Int, Pair<String, List<RecommendationCandidate>>>, listedSize: Boolean,
): Pair<Int, RecommendationCandidate?>? {
    if (text.length !in 1..200 || text.any(Char::isISOControl)) return null
    val command = packVoiceText(text).removeSuffix(".")
    val remove = command.startsWith("remove ")
    val body = command.removePrefix(if (remove) "remove " else "choose ")
    if (body.isBlank() || packVoiceUnsafe.containsMatchIn(body)) return null
    if (remove) {
        val line = lines.entries.singleOrNull { packVoiceText(it.value.first) == body } ?: return null
        return line.key to null
    }
    val bare = spokenMetric(body)
    val scoped = if (bare != null) lines.keys.map { it to bare } else {
        val named = lines.mapNotNull { (id, line) ->
            val name = packVoiceText(line.first).takeIf(String::isNotBlank) ?: return@mapNotNull null
            val rest = when {
                body.startsWith("$name ") -> body.removePrefix("$name ")
                body.endsWith(" for $name") -> body.removeSuffix(" for $name")
                body.endsWith(" $name") -> body.removeSuffix(" $name")
                else -> return@mapNotNull null
            }
            spokenMetric(rest)?.let { id to it }
        }.singleOrNull() ?: return null
        listOf(named)
    }
    // Count matching visible options BEFORE validating the chosen snapshot. A changed
    // or unbound duplicate is not permission to guess the remaining matching SKU.
    val (id, offer) = scoped.flatMap { (i, wanted) -> lines.getValue(i).second.mapNotNull { c ->
        val variant = c.variant ?: return@mapNotNull null
        val printed = packVoiceText(variant).let { if (it.endsWith(" pack")) it.removeSuffix(" pack") else it.removeSuffix(" packet") }
        val size = parseSingleOuterNetSize(variant)?.size ?: spokenMetric(printed)
            ?: if (listedSize) printedListingPack(variant)?.first?.let { spokenMetric(packVoiceText(it)) } else null
        if (size == wanted) i to c else null
    } }.singleOrNull() ?: return null
    // A family may advertise multiple sizes. A repeated sellable SKU is ambiguous;
    // an independently bound, distinct SKU in that family is not. Preview only.
    if (offer.skuId.isNullOrBlank() || lines.getValue(id).second.count { it.skuId == offer.skuId } != 1) return null
    val fields = offer.catalogueQuantityFields() ?: return null
    if (fields.none { (key, value) -> key in setOf("variantName", "variant", "packSize", "quantityDescription") &&
            value == offer.variant } || fields.any { (key, value) -> key in setOf("variantName", "variant") && value != offer.variant } ||
        swiggyCatalogueQuantityConflict(offer) || swiggyCatalogueHasUnresolvedBundle(swiggyRawCatalogueFields(offer))) return null
    return id to offer
}

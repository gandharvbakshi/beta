package com.example.beta

import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.ParsedItem
import java.util.Locale

// Diagnostic vocabulary only. Occurrence of a packaging word is not evidence of the sale unit.
private val shapeOuter = Regex("""\b(box(?:es)?|bottles?|bags?|pouch(?:es)?|refills?|packs?|packets?|cartons?|cans?|tins?|tubs?|jars?|sachets?|tubes?|rolls?|trays?|bunch(?:es)?)\b""", RegexOption.IGNORE_CASE)
private val shapeCount = Regex("""\d+(?:\.\d+)?\s*(?:pulls?|sheets?|pcs?|pieces?|counts?|units?)\b""", RegexOption.IGNORE_CASE)
private val shapeRange = Regex("""\d(?:\.\d+)?\s*(?:[a-z]+)?\s*(?:[-–—]|\bto\b)\s*\d""", RegexOption.IGNORE_CASE)
private val shapeMulti = Regex("""\d\s*[x×]\s*\d|\b(?:multi[- ]?pack|(?:pack|set|bundle)\s+of\s+[2-9]\d*)\b""", RegexOption.IGNORE_CASE)
private fun outerWords(field: String): Set<String> = shapeOuter.findAll(field).map { m ->
    when (m.value.lowercase(Locale.ROOT)) {
        "box","boxes" -> "box"
        "bottle","bottles" -> "bottle"
        "bag","bags" -> "bag"
        "pouch","pouches" -> "pouch"
        "refill","refills" -> "refill"
        else -> "other"
    }
}.toSet()

/** Counts over the first eight decoded offers. Neither the caller nor a log sink receives any source text,
 * quantity, identifier, price or label. The result is never consulted by a selection or cart decision. */
internal fun privateShelfShapeCounts(item: ParsedItem, shelf: Recommendations): Map<String,Int> {
    val counts = mutableMapOf<String,Int>()
    fun add(key: String) { counts[key] = counts.getOrDefault(key,0) + 1 }
    val noun = item.validNamedRetailReceipt()?.productNoun() ?: item.query
    val crop = item.bareProduceSubject()
    if (shelf.requiresConfirmation) add("flag_confirm")
    if (shelf.previewShelfRank?.belongsTo(shelf) == true) add("rank_receipt")
    for (c in shelf.candidates.take(8)) {
        // Count the same-SKU priced subset too; totals alone cannot tell whether an outer
        // word on an unpriced neighbour describes the priced offer.
        val priced = c.catalogueUnitPrice?.belongsTo(c) == true
        fun classify(key: String) { add(key); if (priced) add("priced_" + key) }
        val q = c.catalogueQuantityFields().orEmpty()
        val declared = q.singleOrNull { it.first == "quantityDescription" }?.second.orEmpty()
        val listing = c.catalogueListingIdentity?.takeIf {
            !c.catalogueListingIdentityInvalid && it.spinId == c.spinId && it.skuId == c.skuId &&
                c.catalogueSellerFact?.let(::isSwiggySellerFactToken) == true && it.sellerFact == c.catalogueSellerFact
        }
        val owned = c.catalogueIngredients?.takeUnless { c.catalogueIngredientsInvalid }
        val titles = listOfNotNull(listing?.productTitle,listing?.editionTitle) + owned?.titlesFor(c.spinId,c.skuId).orEmpty()
        val altFields = q.filter { it.first != "quantityDescription" }.map { it.second } +
            owned?.variantsFor(c.spinId,c.skuId).orEmpty()
        val qtyOuters = outerWords(declared)
        val titleOuters = titles.flatMap(::outerWords).toSet()
        val fieldOuters = altFields.flatMap(::outerWords).toSet()
        if (qtyOuters.isNotEmpty()) classify("outer_quantity")
        if (titleOuters.isNotEmpty()) classify("outer_title")
        if (fieldOuters.isNotEmpty()) classify("outer_other_field")
        val outer = qtyOuters + titleOuters + fieldOuters
        classify(when {
            outer.isEmpty() -> "outer_none"
            outer == setOf("pouch","refill") -> "outer_refill"
            outer.size != 1 -> "outer_conflict"
            else -> "outer_" + outer.single()
        })
        // Classify the actual quantity field; a word elsewhere stays visible separately.
        val scalar = groceryPackMeasurePattern.matchEntire(declared.trim())
        classify(when {
            shapeMulti.containsMatchIn(declared) -> "multi"
            shapeRange.containsMatchIn(declared) -> "range"
            shapeCount.matches(declared.trim()) -> "count_only"
            scalar != null -> when (GroceryPackMeasure.dimensionOf(scalar.groupValues[2])) {
                GroceryPackDimension.WEIGHT -> "mass_only"
                GroceryPackDimension.VOLUME -> "volume_only"
                GroceryPackDimension.PIECES -> "count_only"
                else -> "shape_other"
            }
            qtyOuters.isNotEmpty() && (groceryPackMeasurePattern.containsMatchIn(declared) ||
                shapeCount.containsMatchIn(declared)) -> "metric_outer"
            else -> "shape_other"
        })
        val parent = listing?.productTitle
        classify(when {
            parent == null -> "title_unknown"
            parent.equals(noun,true) -> "title_exact"
            crop?.sellerFieldAgrees(parent,true) == true -> "title_crop"
            else -> "title_other"
        })
        if (!c.cataloguePurchaseLimitInvalid && c.cataloguePurchaseLimit?.validFor(c.spinId,c.skuId) == true) classify("capped")
        if (shelf.suggested == c) { add("ranked_offer"); if (priced) add("priced_ranked") }
    }
    return counts
}

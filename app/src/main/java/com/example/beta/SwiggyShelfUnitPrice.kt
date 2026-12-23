package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import java.math.BigDecimal
import java.math.RoundingMode

/** Observed contract-normalized INR per SKU, not necessarily a literal INR label; never a payable cart total. */
data class SwiggyShelfUnitPrice internal constructor(val spinId: String, val skuId: String, val amountPaise: Long) {
    internal fun belongsTo(offer: RecommendationCandidate) =
        spinId == offer.spinId && skuId == offer.skuId && amountPaise in 1..MAX_PAISE

    override fun toString() = "SwiggyShelfUnitPrice(<redacted>)"

    companion object {
        private const val MAX_PAISE = 100_000_000L
        private val skuKey = Regex("[A-Za-z0-9_-]{1,128}")
        private val keys = setOf("version", "source", "spinId", "skuId", "currency", "amountPaise")
        private val sources = setOf("search_variation_explicit_unit_rate", "search_variation_inr_contract_v1")
        internal fun read(offer: JsonValue.Obj): SwiggyShelfUnitPrice? {
            val quote = offer.members["catalogueUnitPrice"] as? JsonValue.Obj ?: return null
            if (offer.duplicateKeys.isNotEmpty() || quote.duplicateKeys.isNotEmpty() || quote.members.keys != keys ||
                (quote.members["version"] as? JsonValue.Num)?.raw != "1" ||
                (quote.members["source"] as? JsonValue.Str)?.value !in sources ||
                (quote.members["currency"] as? JsonValue.Str)?.value != "INR") return null
            fun bound(key: String) = (quote.members[key] as? JsonValue.Str)?.value?.takeIf {
                skuKey.matches(it) && quote.members[key] == offer.members[key]
            }
            val amount = (quote.members["amountPaise"] as? JsonValue.Num)?.raw?.toLongOrNull()
                ?.takeIf { it in 1..MAX_PAISE } ?: return null
            return SwiggyShelfUnitPrice(bound("spinId") ?: return null, bound("skuId") ?: return null, amount)
        }
    }
}

internal fun showSwiggyRupees(paise: Long): String = "₹" + BigDecimal.valueOf(paise, 2).stripTrailingZeros().toPlainString()

/** Printed sale label from an agreeing parent and variation; never a piece/weight divisor. */
data class SwiggySaleDeclaration internal constructor(val price: SwiggyShelfUnitPrice, val title: String, val printed: String) {
    override fun toString() = "SwiggySaleDeclaration(<redacted>)"

    internal fun matches(c: RecommendationCandidate): Boolean {
        if (!price.belongsTo(c) || price != c.catalogueUnitPrice || c.catalogueBrandUncertain ||
            c.catalogueIngredientsInvalid || c.catalogueQuantityIssue() != null || swiggyCatalogueQuantityConflict(c) ||
            c.variant != printed || c.label != "$title · $printed" ||
            c.subtitle?.let { it !in setOf(title, printed, c.label) } == true ||
            swiggyCatalogueHasUnresolvedBundle(swiggyRawCatalogueFields(c))) return false
        val fields = c.catalogueQuantityFields() ?: return false
        if (("quantityDescription" to printed) !in fields || fields.any { it.second != printed }) return false
        val extra = c.catalogueIngredients ?: return true
        return extra.agreesOnSharedFields(c.spinId,c.skuId,fields) &&
            extra.titlesFor(c.spinId,c.skuId)?.toSet() == setOf(title) &&
            extra.fieldsFor(c.spinId,c.skuId)?.all { it in setOf(title, printed, c.label) } == true
    }

    companion object {
        private val keys = setOf("version","source","spinId","skuId","title","quantityDescription","amountPaise")
        private val count = Regex("[1-9][0-9]{0,2} [A-Za-z]{2,32}")
        private val name = Regex("[A-Za-z]+(?:[ -][A-Za-z]+){0,15}")
        internal fun read(offer: JsonValue.Obj, price: SwiggyShelfUnitPrice?): SwiggySaleDeclaration? {
            val d = offer.members["catalogueSaleDeclaration"] as? JsonValue.Obj ?: return null
            if (price == null || offer.duplicateKeys.isNotEmpty() || d.duplicateKeys.isNotEmpty() || d.members.keys != keys ||
                d.members["source"] != JsonValue.Str("search_variation_declared_count") ||
                (d.members["version"] as? JsonValue.Num)?.raw != "1" || d.members["skuId"] != JsonValue.Str(price.skuId) ||
                d.members["spinId"] != JsonValue.Str(price.spinId) ||
                (d.members["amountPaise"] as? JsonValue.Num)?.raw != price.amountPaise.toString()) return null
            val title = (d.members["title"] as? JsonValue.Str)?.value?.takeIf { it.length <= 160 && name.matches(it) } ?: return null
            val printed = (d.members["quantityDescription"] as? JsonValue.Str)?.value?.takeIf(count::matches) ?: return null
            return SwiggySaleDeclaration(price,title,printed)
        }
    }
}

internal fun swiggyUnitAndLinePrice(each: Long, line: Long, count: Int) =
    "${showSwiggyRupees(each)} each · ${showSwiggyRupees(line)} for $count"

internal fun swiggyPricedItemsSummary(paise: Long, priced: Int, total: Int) =
    "Verified item subtotal: ${if (priced == 0) "not available yet" else showSwiggyRupees(paise)}. Items still to review: ${total - priced}."

internal fun swiggyPackPriceLine(itemCount: Int, offer: RecommendationCandidate, measure: GroceryPackMeasure?): String {
    val price = offer.catalogueUnitPrice?.takeIf { it.belongsTo(offer) && itemCount in 1..100 }
        ?: return "Price not shown by shop."
    val each = price.amountPaise
    val unit = when (measure?.dimension) {
        GroceryPackDimension.WEIGHT -> "kg"
        GroceryPackDimension.VOLUME -> "L"
        else -> null
    }
    val rate = if (unit != null && measure != null && measure.baseValue.signum() > 0)
        " · about ₹" + BigDecimal.valueOf(each, 2).movePointRight(3)
            .divide(measure.baseValue, 2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString() + "/$unit" else ""
    return swiggyUnitAndLinePrice(each, each * itemCount, itemCount) + rate
}

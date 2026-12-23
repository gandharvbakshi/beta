package com.example.beta

import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.ParsedItem
import java.math.BigDecimal
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** Fixed exposed DEV only; seller metadata evidence, never a production selector or release score. */
internal object DietarySizeCanaryOracle {
    const val CASE = "dietary-size-review-v22"
    const val FLAG = "betaDietarySizeReviewReadOnly"
    const val INSTRUCTION = "Please get one 1 litre carton of lactose-free milk and one 500 gram packet of plain oats."
    val spans = listOf("one 1 litre carton of lactose-free milk", "one 500 gram packet of plain oats")
    private fun norm(s: String) = s.lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    private val measure = Regex("(?<![\\p{L}\\d])([0-9]+(?:\\.[0-9]+)?)\\s*(kg|kilograms?|g|grams?|ml|millilitres?|l|litres?|liters?)(?![\\p{L}\\d])")
    private val veto = Regex("\\b(plant|soy|soya|almond|coconut|oat milk|chocolate|vanilla|strawberry|flavou?red|masala|porridge|ready dish|muesli|granola|contains lactose|with lactose|not lactose[- ]free|no lactose[- ]free)\\b")
    private val ambiguous = Regex("\\b(not|without|low|reduced|may|suitable|friendly|buy|gift|offer|combo|promo|regular|ordinary)\\b")
    private val composition = Regex("\\b(pack of|each|total|servings?|per serving|protein|nutrition|nutrient)\\b|[×*]|\\d\\s*x\\s*\\d|\\d\\s*\\+")

    // No joined-field claims, guessed translations, arbitrary parentheses or brand dictionaries.
    fun seller(row: Int, candidate: SwiggyMcpClient.RecommendationCandidate): String {
        val e = candidate.catalogueQuantity ?: return "UNKNOWN"
        if (candidate.catalogueQuantityInvalid || candidate.catalogueIngredientsInvalid || e.version != 1 ||
            e.source != "search_variation" || candidate.spinId.isBlank() || candidate.skuId.isNullOrBlank() ||
            e.spinId != candidate.spinId || e.skuId != candidate.skuId) return "UNKNOWN"
        val q = e.fields.let { listOfNotNull(it.variantName, it.variant, it.packSize, it.quantityDescription, it.subTitle) }
        val ingredients = candidate.catalogueIngredients?.fieldsFor(candidate.spinId, candidate.skuId)
        if (candidate.catalogueIngredients != null && ingredients == null) return "UNKNOWN"
        val original = q + ingredients.orEmpty()
        val display = listOfNotNull(candidate.label, candidate.variant, candidate.subtitle)
        if (original.isEmpty() || (original + display).any { it.isBlank() || it.length > 500 || it.any(Char::isISOControl) }) return "UNKNOWN"
        val all = (original + display + listOfNotNull(candidate.catalogueBrand?.name)).map(::norm)
        if (all.any { veto.containsMatchIn(it) }) return "WRONG"
        if (all.any { ambiguous.containsMatchIn(it) ||
                Regex("\\bfree\\b").containsMatchIn(it.replace(Regex("lactose[- ]free"), "")) }) return "UNKNOWN"
        if (all.any { Regex(if (row == 0) "\\boats\\b" else "\\bmilk\\b").containsMatchIn(it) }) return "WRONG"
        if (all.any { composition.containsMatchIn(it) }) return "UNKNOWN"
        val allowed = if (row == 0) setOf("lactose", "free", "milk", "plain", "carton") else setOf("plain", "oats", "packet", "instant", "quick")
        val brand = candidate.catalogueBrand
        if (brand != null && (brand.source != "search_variation" || brand.spinId != candidate.spinId || brand.skuId != candidate.skuId ||
                brand.name.length !in 1..120 || brand.name != brand.name.trim() || !Regex("[A-Za-z]+(?: [A-Za-z]+)*").matches(brand.name) ||
                norm(brand.name).split(" ").any { it in allowed || it in setOf("milk", "oats", "carton", "packet", "instant", "quick") })) return "UNKNOWN"
        fun undecorated(field: String): String = if (brand != null && field.startsWith(brand.name + " ")) field.removePrefix(brand.name + " ") else field
        val lexical = (original + display).map { norm(undecorated(it)) }
        if (lexical.any { field -> measure.replace(field, "").replace("lactose-free", "lactose free")
                .replace(" · ", " ").split(Regex("\\s+")).filter(String::isNotBlank).any { it !in allowed } }) return "UNKNOWN"
        val expected = if (row == 0) 1000 else 500
        var boundMeasure = false
        for (field in all) {
            val matches = measure.findAll(field).toList()
            if (matches.size > 1) return "UNKNOWN"
            for (m in matches) {
                val unit = m.groupValues[2]
                val volume = unit.startsWith("l") || unit.startsWith("m")
                val base = m.groupValues[1].toBigDecimal().multiply(if (unit.startsWith("k") || unit.startsWith("l")) BigDecimal(1000) else BigDecimal.ONE)
                if (volume != (row == 0) || base.compareTo(expected.toBigDecimal()) != 0) return "WRONG"
            }
        }
        for (field in original.map(::norm)) if (measure.containsMatchIn(field)) boundMeasure = true
        if (!boundMeasure) return "UNKNOWN"
        val noun = if (row == 0) "milk" else "oats"
        val wrapper = if (row == 0) "carton" else "packet"
        // Attribute and noun must coexist in ONE untouched seller-original field.
        val positive = if (row == 0) Regex("\\blactose[- ]free milk\\b") else Regex("\\bplain oats\\b")
        if (original.none { positive.containsMatchIn(norm(it)) } || original.none { Regex("\\b$wrapper\\b").containsMatchIn(norm(it)) }) return "UNKNOWN"
        val variant = candidate.variant
        val title = if (candidate.label.contains(" · ")) {
            val parts = candidate.label.split(" · ")
            if (parts.size != 2 || variant.isNullOrBlank() || parts[1] != variant || q.none { it == variant }) return "UNKNOWN"
            parts[0]
        } else candidate.label
        // Conservative exact English vocabulary. Unknown brands/variants stay UNKNOWN.
        val stripped = measure.replace(norm(undecorated(title)), "").replace("lactose-free", "lactose free")
            .split(Regex("\\s+")).filter(String::isNotBlank)
        if (noun !in stripped || stripped.any { it !in allowed }) return "UNKNOWN"
        return "PROVEN"
    }

    fun report(source: List<GroceryIntentItem>, parsed: List<ParsedItem>, selected: Map<Int, SwiggyMcpClient.RecommendationCandidate>,
        previews: List<SwiggyMcpClient.RequestedItem>, request: SwiggyCartReviewRequest?): JSONObject {
        val rows = JSONArray()
        val used = mutableSetOf<Int>()
        var proven = 0; var wrong = 0
        for ((gold, span) in spans.withIndex()) {
            val index = source.indices.singleOrNull { source[it].sourceText == span }
            var state = "UNKNOWN"
            if (index != null && used.add(index) && parsed.getOrNull(index)?.rawText == span) {
                val original = source[index]
                val c = selected[index]
                if (original.quantity?.compareTo(BigDecimal.ONE) != 0 || original.quantityUnit !in setOf("pack", "count") ||
                    original.packValue?.multiply(if (original.packUnit in setOf("l", "kg")) BigDecimal(1000) else BigDecimal.ONE)
                        ?.compareTo((if (gold == 0) 1000 else 500).toBigDecimal()) != 0 ||
                    original.packUnit !in (if (gold == 0) setOf("l", "ml") else setOf("g", "kg"))) state = "UNKNOWN"
                else if (c != null) {
                    val p = previews.filter { it.spinId == c.spinId && it.skuId == c.skuId }
                    state = if (p.size != 1 || p.single().quantity != 1 || p.single().quantityMode != IntentCartQuantityMode.TARGET) "WRONG" else seller(gold, c)
                }
            }
            if (state == "PROVEN") proven++
            if (state == "WRONG") wrong++
            rows.put(JSONObject().put("originalRow", gold + 1).put("evidence", state))
        }
        val reused = selected.values.map { it.skuId }.distinct().size != selected.size ||
            selected.values.map { it.spinId }.distinct().size != selected.size
        val bijection = source.size == 2 && parsed.size == 2 && selected.size == 2 && selected.keys == used &&
            selected.values.map { it.skuId }.distinct().size == 2 && selected.values.map { it.spinId }.distinct().size == 2 &&
            previews.size == 2 && request?.requestedItems == previews
        return JSONObject().put("rows", rows).put("provenSelectedRows", proven).put("wrongSelectedRows", wrong)
            .put("unknownOrHeldRows", 2 - proven - wrong).put("partialPreview", previews.isNotEmpty() && !bijection)
            .put("productionCompleteRequest", request != null)
            .put("verdict", if (wrong > 0 || reused) "WRONG" else if (proven == 2 && bijection) "TWO_ROWS_PROVEN" else "UNKNOWN_HELD")
            .put("scope", "targeted_synthetic_dev_metadata_only").put("releaseScore", false)
    }
}

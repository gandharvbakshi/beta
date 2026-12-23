package com.example.beta

import com.example.beta.automation.IntentCartQuantityMode
import com.example.beta.automation.ParsedItem
import java.math.BigDecimal
import java.util.Locale

/** Frozen synthetic DEV only. No production matching/ranking/quantity validator adjudicates correctness.
 * VERIFIED is narrow metadata evidence, not human, delivered-product or release qualification. */
internal object ProduceReferenceOracle {
    enum class Verdict { VERIFIED, WRONG, UNKNOWN }
    data class Result(val verdict: Verdict, val reason: String)
    enum class Dimension { MASS, VOLUME, PIECE }
    data class GoldRow(val subject: String, val dimension: Dimension, val total: Int,
        val fresh: Boolean = false, val whole: Boolean = false, val oneLitreTetra: Boolean = false)
    private val originalGold = listOf(GoldRow("potato", Dimension.MASS, 1000), GoldRow("green_chilli", Dimension.MASS, 100))
    const val MEASURED_DEV_FLAG = "betaAttestedMeasuredProduceDevReadOnly"
    val measuredDevSources = mapOf(
        "fresh-hi-okra-carrot-2" to listOf("आधा किलो भिंडी", "ढाई सौ ग्राम गाजर"),
        "exposed-basic078-produce-4" to listOf("दो किलो आलू", "एक किलो शकरकंद", "लहसुन सौ ग्राम", "हरी मिर्च पचास ग्राम"))
    private val measuredDevNames = mapOf("okra" to setOf("भिंडी", "okra"), "carrot" to setOf("गाजर", "carrot", "carrots"),
        "potato" to setOf("आलू", "potato", "potatoes"), "sweet_potato" to setOf("शकरकंद", "sweet potato", "sweet potatoes"),
        "garlic" to setOf("लहसुन", "garlic"), "green_chilli" to setOf("हरी मिर्च", "green chilli", "green chillies"))
    private val nativeMeasuredGold = mapOf(
        "native-measured-reference-2" to originalGold,
        "native-measured-basic042-3" to listOf(GoldRow("potato", Dimension.MASS, 1000),
            GoldRow("tomato", Dimension.MASS, 500), GoldRow("green_chilli", Dimension.MASS, 50)),
        "market-legend-availability-control-2" to listOf(GoldRow("potato", Dimension.MASS, 2000),
            GoldRow("green_chilli", Dimension.MASS, 200)),
    )
    // Exact predeclared seller names, separately evidenced; never a general bracket remover.
    private val stockControlTitles = mapOf("Potato (Aloo Gadde)" to "potato",
        "Green Chilli (Hasiru Menasinakaayi)" to "green_chilli")
    // Transcribed before inference from nov04_three_basket_phone_dev_gold.json, never from catalog output.
    val devGold = mapOf(
        "fresh-hi-okra-carrot-2" to listOf(GoldRow("okra", Dimension.MASS, 500), GoldRow("carrot", Dimension.MASS, 250)),
        "exposed-basic078-produce-4" to listOf(GoldRow("potato", Dimension.MASS, 2000), GoldRow("sweet_potato", Dimension.MASS, 1000),
            GoldRow("garlic", Dimension.MASS, 100), GoldRow("green_chilli", Dimension.MASS, 50)),
        "new-en-produce-3" to listOf(GoldRow("okra", Dimension.MASS, 500, fresh = true),
            GoldRow("red_onion", Dimension.MASS, 1000, fresh = true),
            GoldRow("cucumber", Dimension.PIECE, 2, fresh = true, whole = true)),
        "new-roman-pack-2" to listOf(GoldRow("milk", Dimension.VOLUME, 1000, oneLitreTetra = true),
            GoldRow("tomato", Dimension.MASS, 500, fresh = true)),
        "new-hi-produce-3" to listOf(GoldRow("potato", Dimension.MASS, 1000, fresh = true),
            GoldRow("green_chilli", Dimension.MASS, 250, fresh = true),
            GoldRow("lemon", Dimension.PIECE, 4, fresh = true, whole = true)),
    )
    private data class Measure(val dimension: Dimension, val base: BigDecimal)
    private data class Subject(val name: String, val fresh: Boolean, val whole: Boolean)
    private fun normalized(value: String) = value.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
    private fun subject(value: String, measuredDev: Boolean = false): Subject? {
        val words = normalized(value).split(" ")
        val core = words.filterNot { it in setOf("fresh", "whole") }.joinToString(" ")
        val name = when (core) {
            "potato", "potatoes" -> "potato"
            "sweet potato", "sweet potatoes" -> if (measuredDev) "sweet_potato" else return null
            "carrot", "carrots" -> if (measuredDev) "carrot" else return null
            "garlic" -> if (measuredDev) "garlic" else return null
            "green chilli", "green chillies", "green chili", "green chilies" -> "green_chilli"
            "okra", "bhindi" -> "okra"
            "red onion", "red onions" -> "red_onion"
            "onion", "onions" -> "onion"
            "white onion", "white onions" -> "white_onion"
            "cucumber", "cucumbers" -> "cucumber"
            "tomato", "tomatoes" -> "tomato"
            "lemon", "lemons" -> "lemon"
            "lime", "limes" -> "lime"
            "milk", "amul taaza toned milk", "amul taaza toned milk tetra pack" -> "milk"
            else -> return null
        }
        return Subject(name, "fresh" in words, "whole" in words)
    }
    private fun measure(value: String): Measure? {
        val match = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(g|gm|grams?|kg|kilograms?|ml|millilitres?|l|litres?|liters?|pieces?|pcs?)")
            .matchEntire(value) ?: return null
        val unit = match.groupValues[2]
        val dimension = when {
            unit in setOf("g", "gm", "gram", "grams", "kg", "kilogram", "kilograms") -> Dimension.MASS
            unit.startsWith("p") -> Dimension.PIECE
            else -> Dimension.VOLUME
        }
        val multiplier = if (unit.startsWith("k") || unit in setOf("l", "litre", "litres", "liter", "liters")) 1000 else 1
        return Measure(dimension, match.groupValues[1].toBigDecimal().multiply(BigDecimal(multiplier)))
    }
    fun judge(sourceRowCount: Int, selected: Map<Int, SwiggyMcpClient.RecommendationCandidate>,
        requested: List<SwiggyMcpClient.RequestedItem>?): Result = evaluate(originalGold, sourceRowCount, selected, requested)
    fun judgeDev(caseId: String, sourceRowCount: Int, selected: Map<Int, SwiggyMcpClient.RecommendationCandidate>,
        requested: List<SwiggyMcpClient.RequestedItem>?): Result =
        evaluate(requireNotNull(devGold[caseId]), sourceRowCount, selected, requested, measuredDev = caseId in measuredDevSources)
    fun measuredDevIntentMatches(caseId: String, items: List<GroceryIntentItem>): Boolean {
        val spans = measuredDevSources.getValue(caseId)
        val gold = devGold.getValue(caseId)
        return items.size == gold.size && spans.indices.all { i ->
            val item = items.singleOrNull { it.sourceText == spans[i] } ?: return@all false
            val quantity = item.quantity ?: return@all false
            normalized(item.name) in measuredDevNames.getValue(gold[i].subject) &&
                item.quantityUnit in setOf("kg", "g") && quantity.multiply(if (item.quantityUnit == "kg") BigDecimal(1000) else BigDecimal.ONE)
                    .compareTo(BigDecimal(gold[i].total)) == 0 && item.packValue == null && item.packUnit == "unspecified" &&
                item.required.isEmpty() && item.excluded.isEmpty() && !item.needsClarification
        }
    }
    fun judgeMeasuredDev(caseId: String, source: List<GroceryIntentItem>, parsed: List<ParsedItem>,
        selected: Map<Int, SwiggyMcpClient.RecommendationCandidate>, requested: List<SwiggyMcpClient.RequestedItem>?): Result {
        if (!measuredDevIntentMatches(caseId, source) || parsed.size != source.size ||
            parsed.indices.any { parsed[it].rawText != source[it].sourceText }) return Result(Verdict.UNKNOWN, "original_source_binding_unverified")
        val remapped = measuredDevSources.getValue(caseId).mapIndexedNotNull { goldIndex, span ->
            val originalIndex = source.indexOfFirst { it.sourceText == span }
            selected[originalIndex]?.let { goldIndex to it }
        }.toMap()
        if (selected.keys.any { it !in source.indices }) return Result(Verdict.WRONG, "extra_selected_row")
        return judgeDev(caseId, source.size, remapped, requested)
    }
    fun judgeNativeMeasured(caseId: String, sourceRowCount: Int, selected: Map<Int, SwiggyMcpClient.RecommendationCandidate>,
        requested: List<SwiggyMcpClient.RequestedItem>?): Result =
        evaluate(requireNotNull(nativeMeasuredGold[caseId]), sourceRowCount, selected, requested,
            if (caseId == "market-legend-availability-control-2") stockControlTitles else emptyMap())

    private fun evaluate(gold: List<GoldRow>, sourceRowCount: Int,
        selected: Map<Int, SwiggyMcpClient.RecommendationCandidate>, requested: List<SwiggyMcpClient.RequestedItem>?,
        frozenTitles: Map<String, String> = emptyMap(), measuredDev: Boolean = false): Result {
        fun unknown(reason: String) = Result(Verdict.UNKNOWN, reason)
        fun wrong(reason: String) = Result(Verdict.WRONG, reason)
        if (sourceRowCount != gold.size || selected.keys != gold.indices.toSet() || requested == null)
            return unknown("incomplete_selection_or_request")
        if (requested.size != gold.size) return wrong("request_row_bijection")
        if (selected.values.map { it.spinId to it.skuId }.distinct().size != gold.size) return wrong("reused_selected_offer")
        if (selected.values.map { it.skuId }.distinct().size != gold.size) return wrong("reused_selected_sku")
        for ((sourceIndex, candidate) in selected) {
            val row = gold[sourceIndex]
            val sku = candidate.skuId?.takeIf { it.isNotBlank() } ?: return unknown("missing_sku")
            if (candidate.spinId.isBlank()) return unknown("missing_spin")
            val requests = requested.filter { it.spinId == candidate.spinId && it.skuId == sku }
            if (requests.size != 1) return wrong("selected_request_binding")
            val request = requests.single()
            if (request.quantity <= 0 || request.quantityMode != IntentCartQuantityMode.TARGET) return wrong("request_quantity_mode")
            val evidence = candidate.catalogueQuantity ?: return unknown("missing_seller_quantity")
            if (candidate.catalogueQuantityInvalid || evidence.version != 1 || evidence.source != "search_variation" ||
                evidence.spinId != candidate.spinId || evidence.skuId != sku) return unknown("unbound_seller_quantity")
            val seller = listOfNotNull(evidence.fields.variantName, evidence.fields.variant, evidence.fields.packSize,
                evidence.fields.quantityDescription, evidence.fields.subTitle).map(::normalized).filter(String::isNotEmpty)
            val display = listOfNotNull(candidate.variant, candidate.subtitle).map(::normalized).filter(String::isNotEmpty)
            val fields = seller + display
            val allText = listOf(normalized(candidate.label)) + fields
            if (allText.any { Regex("\\b(powder|paste|chips|puree|pickle|juice|canned|salad)\\b").containsMatchIn(it) })
                return wrong("incompatible_product_attribute")
            val variantWords = if (measuredDev) "chopped|peeled|sliced|frozen|dried|baby|organic" else "chopped|peeled|sliced|frozen|dried|sweet|baby|organic"
            if (allText.any { Regex("\\b($variantWords)\\b").containsMatchIn(it) })
                return unknown("variant_attribute_unverified")
            if (row.oneLitreTetra && allText.any { Regex("\\b(pouch|bottle|skimmed|full cream|double toned|lactose free)\\b").containsMatchIn(it) })
                return wrong("incompatible_milk_formulation_or_pack")
            val parts = candidate.label.split(" · ")
            val variant = candidate.variant
            val title = when {
                '·' !in candidate.label -> candidate.label
                parts.size == 2 && parts.none { '·' in it || it.isBlank() } && !variant.isNullOrBlank() &&
                    parts[1] == variant && seller.any { it == normalized(variant) } -> parts[0]
                else -> return unknown("unproven_display_join")
            }
            val frozenSubject = frozenTitles[title]?.takeIf { parts.size == 2 }
            val product = subject(title, measuredDev) ?: frozenSubject?.let { Subject(it, false, false) }
                ?: return unknown("identity_or_language_unverified")
            if (product.name != row.subject) {
                if (row.subject == "red_onion" && product.name == "onion") return unknown("onion_color_unverified")
                return wrong("selected_source_row_identity")
            }
            val measures = mutableListOf<Measure>()
            val subjectFacts = mutableListOf(product)
            for (field in fields) {
                val measured = measure(field)
                if (measured != null) measures += measured
                else {
                    val fact = subject(field, measuredDev) ?: frozenTitles.entries.singleOrNull {
                        frozenSubject != null && normalized(it.key) == field
                    }?.let { Subject(it.value, false, false) }
                    if (fact?.name == product.name) subjectFacts += fact
                    else if (!(row.oneLitreTetra && field in setOf("taaza", "toned", "tetra pack", "amul")))
                        return unknown("ambiguous_seller_metadata")
                }
            }
            if (row.fresh && subjectFacts.none { it.fresh }) return unknown("fresh_form_unverified")
            if (row.whole && subjectFacts.none { it.whole }) return unknown("whole_form_unverified")
            val boundMeasures = seller.mapNotNull(::measure)
            if (boundMeasures.isEmpty()) return unknown("missing_bound_pack_weight")
            if (measures.any { it.dimension != measures.first().dimension || it.base.compareTo(measures.first().base) != 0 })
                return unknown("conflicting_pack_sources")
            val pack = boundMeasures.first()
            if (pack.base.signum() <= 0) return unknown("nonpositive_pack_weight")
            if (pack.dimension == Dimension.PIECE && pack.base.stripTrailingZeros().scale() > 0)
                return unknown("fractional_piece_contents")
            if (pack.dimension != row.dimension) return unknown("required_dimension_unverified")
            if (row.oneLitreTetra) {
                val brand = candidate.catalogueBrand ?: return unknown("milk_brand_unverified")
                if (brand.spinId != candidate.spinId || brand.skuId != sku || brand.source != "search_variation")
                    return unknown("milk_brand_unbound")
                if (normalized(brand.name) != "amul") return wrong("milk_brand_wrong")
                val sellerWords = seller.joinToString(" ")
                if (!Regex("\\btaaza\\b").containsMatchIn(sellerWords) || !Regex("\\btoned\\b").containsMatchIn(sellerWords) ||
                    !Regex("\\btetra pack\\b").containsMatchIn(sellerWords)) return unknown("milk_attributes_unverified")
                if (request.quantity != 1 || pack.base.compareTo(BigDecimal(1000)) != 0) return wrong("one_litre_single_pack_required")
            }
            if (pack.base.multiply(BigDecimal(request.quantity)).compareTo(BigDecimal(row.total)) != 0)
                return wrong("pack_times_units_not_gold")
        }
        return Result(Verdict.VERIFIED, if (gold === originalGold) "two_plain_english_produce_rows_exact" else "predeclared_dev_rows_exact")
    }
}

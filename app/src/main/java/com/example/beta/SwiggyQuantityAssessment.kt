package com.example.beta

import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity

/** A measurement request from the existing independently audited source, not a new parser. */
internal data class SwiggyQuantityRequirement private constructor(
    val source: String, val quote: String, val start: Int, val end: Int, val amount: Int, val unit: String,
) {
    fun toPayload(): Map<String, Any> = mapOf("sourceText" to source, "measureText" to quote,
        "startUtf16" to start, "endUtf16" to end, "amount" to amount, "unit" to unit)

    fun matchesPayload(raw: JsonValue?): Boolean {
        val obj = raw as? JsonValue.Obj ?: return false
        return obj.duplicateKeys.isEmpty() && obj.members.keys == toPayload().keys &&
            toPayload().all { (key, value) -> obj.members[key] == when (value) {
                is Int -> JsonValue.Num(value.toString())
                else -> JsonValue.Str(value as String)
            } }
    }
    override fun toString() = "SwiggyQuantityRequirement(<redacted>)"

    companion object {
        fun from(item: ParsedItem): SwiggyQuantityRequirement? {
            val proof = item.auditedIntent() ?: return null
            val atom = proof.amountAtoms().singleOrNull() ?: return null
            if (proof.role != "physical_total" || proof.packAtom != null || atom.source != item.rawText ||
                atom.source.length !in 1..640 || atom.startUtf16 !in atom.source.indices ||
                atom.endUtf16 !in (atom.startUtf16 + 1)..atom.source.length) return null
            val (amount, unit) = when (val q = item.quantity) {
                is Quantity.Weight -> q.grams to "g"
                is Quantity.Volume -> q.ml to "ml"
                else -> return null
            }
            if (amount !in 1..999_999_999 || GroceryIntentInterpretedAmounts(atom.source)
                    .bind(amount.toBigDecimal(), unit) != atom) return null
            return SwiggyQuantityRequirement(atom.source, atom.source.substring(atom.startUtf16, atom.endUtf16),
                atom.startUtf16, atom.endUtf16, amount, unit)
        }
    }
}

/** A model role classification is usable only with unchanged source and selected-SKU fields.
 * It provides no arithmetic, stock, dietary, product-identity or cart authority. */
class SwiggyQuantityAssessment private constructor(
    internal val snapshotFingerprint: String,
    private val requirement: SwiggyQuantityRequirement,
    private val snapshot: SwiggyMcpClient.RecommendationCandidate,
    private val fields: List<Pair<String, String>>,
) {
    internal fun physicalMeasure(item: ParsedItem, candidate: SwiggyMcpClient.RecommendationCandidate): GroceryPackMeasure? {
        if (SwiggyQuantityRequirement.from(item) != requirement || comparable(candidate) != snapshot ||
            candidate.catalogueQuantityIssue() != null || candidate.catalogueIngredientsInvalid ||
            candidate.catalogueBrandUncertain || sellerVesselRole(candidate) != null ||
            swiggyCatalogueQuantityConflict(candidate) || candidate.hasNonContentsMetricRole()) return null
        val raw = candidate.catalogueQuantityFields() ?: return null
        if (!candidate.catalogueIngredients!!.agreesOnSharedFields(candidate.spinId, candidate.skuId, raw) ||
            fields.any { it !in raw }) return null
        // Role and a singular outer are context, never the amount. Arithmetic is only
        // the shared catalogue measure; no fallback if it is missing or no non-subtitle
        // citation is exactly that measure.
        val actual = swiggyCatalogueSourcePhysicalMeasure(candidate, defaultVariant = true,
            acceptsIndependentOuter = { _ -> true }) ?: return null
        if (fields.none { (key, text) ->
                val trimmed = text.trim()
                key != "subTitle" && groceryPackMeasurePattern.matches(trimmed) &&
                    groceryPackMeasures(trimmed) == setOf(actual)
            }) return null
        return actual
    }
    override fun toString() = "SwiggyQuantityAssessment(<redacted>)"

    internal companion object {
        private fun comparable(candidate: SwiggyMcpClient.RecommendationCandidate) = candidate.copy(
            quantityAssessment = null, sellerAssessment = null, merchandiseEvidenceRequested = false)

        fun parse(raw: JsonValue?, rawCandidate: JsonValue.Obj, expected: SwiggyQuantityRequirement,
                  candidate: SwiggyMcpClient.RecommendationCandidate): SwiggyQuantityAssessment {
            val obj = raw as? JsonValue.Obj ?: error("Missing quantity assessment")
            require(obj.duplicateKeys.isEmpty() && obj.members.keys ==
                setOf("policy", "snapshotFingerprint", "requirement", "candidate", "fields"))
            require(obj.members["policy"] == JsonValue.Str("quantity-role-v1"))
            require((obj.members["snapshotFingerprint"] as? JsonValue.Str)?.value?.matches(Regex("[0-9a-f]{64}")) == true)
            require(expected.matchesPayload(obj.members["requirement"]))
            val mirror = obj.members["candidate"] as? JsonValue.Obj ?: error("Missing quantity candidate")
            require(mirror.duplicateKeys.isEmpty() && rawCandidate.duplicateKeys.isEmpty() && mirror.members.keys ==
                setOf("spinId", "skuId", "label", "variant", "subtitle", "catalogueIngredients"))
            require(mirror.members.all { (key, value) -> value == (rawCandidate.members[key] ?: JsonValue.Null) })
            require(candidate.catalogueIngredients != null && !candidate.catalogueIngredientsInvalid)
            val array = obj.members["fields"] as? JsonValue.Arr ?: error("Missing measurement fields")
            require(array.items.size in 1..16)
            val fields = array.items.map { value ->
                val field = value as? JsonValue.Obj ?: error("Invalid measurement field")
                require(field.duplicateKeys.isEmpty() && field.members.keys == setOf("field", "value"))
                val name = (field.members["field"] as? JsonValue.Str)?.value ?: error("Invalid field name")
                val text = (field.members["value"] as? JsonValue.Str)?.value ?: error("Invalid field text")
                require(name in setOf("variantName", "variant", "packSize", "quantityDescription", "subTitle"))
                require(text.isNotBlank() && text.length <= 1024)
                name to text
            }
            require(fields.all { it in candidate.catalogueQuantityFields().orEmpty() })
            return SwiggyQuantityAssessment((obj.members["snapshotFingerprint"] as JsonValue.Str).value,
                expected, comparable(candidate), fields.toList())
        }
    }
}

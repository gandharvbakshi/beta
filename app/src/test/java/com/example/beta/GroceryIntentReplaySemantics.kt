package com.example.beta

import com.example.beta.automation.IntentLocalAmount
import com.example.beta.automation.IntentQuantityProvenance
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity

/** Private test-artifact data only. Never a semantic pass, log event, or production payload. */
internal class GroceryIntentReplaySemantics(
    caseIds: List<String>,
    private val enabled: Boolean,
    private val serializePreparation: (GroceryIntentPreparation, List<Pair<Int, String>>) -> String = ::preparationJson,
) {
    private class Entry(val caseId: String) {
        var status = "not_processed"
        var validation = "not_run"
        var preparationJson: String? = null
        var propertyObligationsJson: String? = null
        var preparationReturned = false
        val snapshotErrors = linkedSetOf<String>()
    }

    private val entries = if (enabled) caseIds.associateWith { Entry(it) } else emptyMap()

    init {
        require(caseIds.distinct().size == caseIds.size) { "Duplicate replay case IDs" }
    }

    fun backendRejected(caseId: String) {
        if (!enabled) return
        entries.getValue(caseId).status = "backend_review_rejected"
    }

    /** Serialize the actual returned object now, before downstream checks can fail. */
    fun prepared(caseId: String, preparation: GroceryIntentPreparation, rawReadySources: List<Pair<Int, String>> = emptyList()) {
        if (!enabled) return
        val entry = entries.getValue(caseId)
        if (entry.preparationReturned) {
            entry.snapshotErrors += "duplicate_preparation_capture"
            return
        }
        entry.preparationReturned = true
        entry.status = "prepared"
        try {
            entry.preparationJson = serializePreparation(preparation, rawReadySources)
        } catch (_: Exception) {
            entry.snapshotErrors += "preparation_serialization_failed"
        }
    }

    fun itemValidation(caseId: String, accepted: Boolean) {
        if (!enabled) return
        entries.getValue(caseId).validation = if (accepted) "accepted" else "rejected"
    }

    /** Recomputed separately; early-return preparation paths may not have used these diagnostics. */
    fun propertyObligations(caseId: String, obligations: List<GroceryIntentPropertyObligation>?) {
        if (!enabled) return
        val entry = entries.getValue(caseId)
        try {
            entry.propertyObligationsJson = obligations?.joinToString(",", "[", "]", transform = ::replayPropertyJson)
        } catch (_: Exception) {
            entry.snapshotErrors += "property_diagnostics_serialization_failed"
        }
    }

    fun failed(caseId: String) {
        if (!enabled) return
        val entry = entries.getValue(caseId)
        entry.status = if (entry.preparationReturned) "post_preparation_rejected" else "dto_or_preparation_rejected"
    }

    /** Leading comma permits omission of the entire field when not explicitly opted in. */
    fun reportFieldJson(): String = if (!enabled) "" else
        ",\"preparation_snapshots\":{\"kind\":\"preparation_snapshot\",\"cases\":[" +
            entries.values.joinToString(",") { entry ->
                "{\"case_id\":${replaySemanticQuote(entry.caseId)},\"status\":${replaySemanticQuote(entry.status)}," +
                    "\"item_validation\":${replaySemanticQuote(entry.validation)}," +
                    "\"snapshot_status\":${replaySemanticQuote(if (entry.snapshotErrors.isNotEmpty()) "snapshot_error" else if (entry.preparationJson != null) "captured" else "not_captured")}," +
                    "\"snapshot_errors\":${replayStrings(entry.snapshotErrors.toList())}," +
                    "\"recomputed_property_diagnostics\":{\"relationship_to_preparation\":\"not_asserted_used_by_preparation\"," +
                    "\"obligations\":${entry.propertyObligationsJson ?: "null"}}," +
                    "\"preparation_snapshot\":${entry.preparationJson ?: "null"}}"
            } + "]}"

    companion object {
        const val ENV = "BETA_INTENT_V2_REPLAY_SEMANTICS"
        fun enabled(value: String?): Boolean = value == "true"
    }
}

private fun preparationJson(prepared: GroceryIntentPreparation, rawReadySources: List<Pair<Int, String>>): String =
    "{\"items\":[${prepared.items.joinToString(",") { replayItemJson(it, rawReadySources) }}]," +
        "\"unresolvedText\":${replayStrings(prepared.unresolvedText)}," +
        "\"excludedText\":${replayStrings(prepared.excludedText)}," +
        "\"sharedGroupNotes\":${replayStrings(prepared.sharedGroupNotes)}," +
        "\"fulfillmentConstraints\":${replayStrings(prepared.fulfillmentConstraints)}}"

private fun replayItemJson(item: ParsedItem, rawReadySources: List<Pair<Int, String>>): String =
    "{\"rawText\":${replaySemanticQuote(item.rawText)},\"query\":${replaySemanticQuote(item.query)}," +
        "\"quantitySignal\":${item.quantitySignal?.let(::replaySemanticQuote) ?: "null"}," +
        "\"strictMatchPhrase\":${item.strictMatchPhrase?.let(::replaySemanticQuote) ?: "null"}," +
        "\"quantity\":${replayQuantityJson(item.quantity)},\"retailPackCount\":${item.retailPackCount}," +
        "\"logicalPieceCount\":${item.logicalPieceCount},\"cartQuantityMode\":${replaySemanticQuote(item.cartQuantityMode.name)}," +
        "\"avoidPhrases\":${replayStrings(item.avoidPhrases)},\"requiresIntentQuantityProof\":${item.requiresIntentQuantityProof}," +
        "\"rawReadyRowBinding\":${replayRawRowBindingJson(item, rawReadySources)}," +
        "\"intentQuantityProvenance\":${item.intentQuantityProvenance?.let(::replayProvenanceJson) ?: "null"}}"

private fun replayRawRowBindingJson(item: ParsedItem, rawReadySources: List<Pair<Int, String>>): String {
    val primary = item.intentQuantityProvenance?.primaryText
    val matches = if (primary == null) emptyList() else rawReadySources.filter { it.second == primary }
    val issue = when {
        primary == null -> "provenance_primary_missing"
        matches.isEmpty() -> "source_row_missing"
        matches.size != 1 -> "source_row_ambiguous"
        else -> null
    }
    return "{\"rowIndex\":${if (issue == null) matches.single().first.toString() else "null"}," +
        "\"issue\":${issue?.let(::replaySemanticQuote) ?: "null"}}"
}

private fun replayPropertyJson(proof: GroceryIntentPropertyObligation): String =
    "{\"source\":{\"text\":${replaySemanticQuote(proof.source.text)},\"startUtf16\":${proof.source.startUtf16}," +
        "\"endUtf16\":${proof.source.endUtf16}},\"selector\":${replaySemanticQuote(proof.selector)}," +
        "\"memberIndices\":[${proof.memberIndices.joinToString(",")}],\"required\":${replayStrings(proof.required)}," +
        "\"excluded\":${replayStrings(proof.excluded)},\"ingredientPredicates\":[" +
        proof.ingredientPredicates.joinToString(",") { predicate ->
            "{\"operator\":${replaySemanticQuote(predicate.operator.name)},\"operand\":${replaySemanticQuote(predicate.operand)}}"
        } + "]}"

private fun replayQuantityJson(quantity: Quantity): String = when (quantity) {
    is Quantity.Count -> "{\"kind\":\"count\",\"value\":${quantity.n}}"
    is Quantity.Weight -> "{\"kind\":\"grams\",\"value\":${quantity.grams}}"
    is Quantity.Volume -> "{\"kind\":\"ml\",\"value\":${quantity.ml}}"
    Quantity.Default -> "{\"kind\":\"default\",\"value\":null}"
}

private fun replayProvenanceJson(proof: IntentQuantityProvenance): String =
    "{\"origin\":${replaySemanticQuote(proof.origin.name)},\"primaryText\":${replaySemanticQuote(proof.primaryText)}," +
        "\"resolvedQuantity\":${replayQuantityJson(proof.resolvedQuantity)}," +
        "\"produceCategory\":${proof.produceCategory?.name?.let(::replaySemanticQuote) ?: "null"}," +
        "\"opaqueNumericLabels\":${replayStrings(proof.opaqueNumericLabels.toList())}," +
        "\"cartQuantityMode\":${replaySemanticQuote(proof.cartQuantityMode.name)}," +
        "\"retailContainer\":${proof.retailContainer?.let(::replaySemanticQuote) ?: "null"}," +
        "\"unitSize\":${proof.unitSize?.let { replayAmountJson("unit_size", it) } ?: "null"}," +
        "\"local\":${proof.local?.let { replayAmountJson("local", it) } ?: "null"}," +
        "\"corrected\":${proof.corrected?.let { replayAmountJson("corrected", it) } ?: "null"}}"

private fun replayAmountJson(kind: String, amount: IntentLocalAmount): String =
    "{\"kind\":${replaySemanticQuote(kind)},\"source\":${replaySemanticQuote(amount.source)}," +
        "\"startUtf16\":${amount.startUtf16},\"endUtf16\":${amount.endUtf16},\"atom\":${replaySemanticQuote(amount.atom)}," +
        "\"value\":${amount.value.toPlainString()},\"unit\":${replaySemanticQuote(amount.unit)}}"

private fun replayStrings(values: List<String>): String = values.joinToString(",", "[", "]", transform = ::replaySemanticQuote)

private fun replaySemanticQuote(value: String): String = buildString {
    append('"')
    value.forEach { char ->
        when (char) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (char.code < 0x20 || char.isSurrogate()) append("\\u%04x".format(char.code)) else append(char)
        }
    }
    append('"')
}

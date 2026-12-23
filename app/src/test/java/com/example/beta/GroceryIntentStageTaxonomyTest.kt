package com.example.beta

import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Offline attribution, not a second implementation of the cart matcher. Echo only
 * fixed codes and known synthetic case IDs; never a draft, source span or message. */
class GroceryIntentStageTaxonomyTest {
    private fun str(v: JsonValue?) = (v as JsonValue.Str).value
    private val namedNumeric = setOf("numeric_atom_unowned", "numeric_atom_multiple_roles",
        "distributive_each_as_purchase_count", "distributive_marker_as_purchase", "legacy_amount_source_mismatch",
        "physical_unit_size_ambiguous", "physical_piece_size_ambiguous", "quantity_name_atom_reused")

    @Test fun traceUnchangedPreparationAndIndependentBlockers() {
        val paths = System.getenv("BETA_DEV_STAGE_TAXONOMY")?.split(';').orEmpty()
        assumeTrue("Exposed offline captures only", paths.isNotEmpty())
        val providers = listOf("gemini", "deepseek", "openai", "laboratory")
        require(paths.size == providers.size)
        paths.zip(providers).forEach { (path, provider) ->
            val file = File(path)
            require(file.name == if (provider == "laboratory") "nov04-distributive-marker-lab-replay-private.json"
                else "nov04-basic100-$provider-v1-split-total-final-replay-private.json")
            val root = (JsonParser(file.readText()).parseStrict() as JsonValue.Obj).members
            val cases = (root["cases"] as JsonValue.Arr).items.map { (it as JsonValue.Obj).members }
            val ids = cases.map { str(it["case_id"]) }
            val expected = if (provider == "laboratory") listOf("two", "poha", "bar").flatMap { listOf("$it-baseline", "$it-witness") }
                else (1..100).map { "nov04_basic_" + it.toString().padStart(3, '0') }
            require(ids.size == expected.size && ids.toSet() == expected.toSet())
            cases.forEach { r ->
                val id = str(r["case_id"])
                val tags = sortedSetOf<String>()
                val rowTags = sortedSetOf<String>()
                fun emit(route: String, observed: Boolean) {
                    println(listOf("STAGE_V1", provider, id, route, if (observed) "known" else "unknown",
                        tags.joinToString(","), rowTags.joinToString(",")).joinToString("|"))
                }
                if (str(r["preparation_status"]) != "ready") {
                    emit("upstream-unavailable", false)
                } else {
                    val instruction = str(r["instruction"])
                    val draft = try { GroceryIntentResponse.parse(str(r["response_json"]), instruction).draft }
                        catch (_: IllegalArgumentException) { null }
                    if (draft == null) {
                        tags += "DTO"; emit("editor", false)
                    } else {
                        val prepared = try { draft.prepareForReview() } catch (_: IllegalArgumentException) { null }
                        val route = if (prepared == null) "editor" else {
                            val validation = prepared.inputRepair == null && swiggyMcpItemValidationMessage("", prepared.items) != null
                            if (validation) tags += "ITEM_VALIDATION"
                            if (prepared.inputRepair != null) tags += "INPUT_REPAIR"
                            if (prepared.recoverySnapshot != null) tags += "RECOVERY"
                            if (prepared.unresolvedText.isNotEmpty()) tags += "UNRESOLVED"
                            if (prepared.items.isEmpty()) tags += "EMPTY"
                            groceryIntentPreparationRoute(prepared.inputRepair != null, true, prepared.recoverySnapshot != null,
                                prepared.unresolvedText.isNotEmpty(), validation, prepared.items.isEmpty()).name.lowercase().replace('_', '-')
                        }
                        // Multi-hold assessment shares the legacy V1 checks ONLY where
                        // the measured-list adapter could not select a different path.
                        val samePath = compileMeasuredProduceList(instruction, draft.items) == null
                        val a = if (!samePath) null else try { draft.assessForContextReview() } catch (_: IllegalArgumentException) { null }
                        if (a != null) {
                            require((prepared == null) == (a.preparation == null))
                            a.holds.forEach { h ->
                                tags += h.check.name
                                draft.items.forEachIndexed { i, item -> if (item.sourceText in h.affectedSourceText) rowTags += "$i:${h.check.name}" }
                            }
                            a.grounding.issues.forEach { rowTags += "${it.rowIndex}:${it.kind.name}" }
                            a.grounding.unevaluatedPropertyRows.forEach { rowTags += "$it:PROPERTY_NOT_EVALUATED" }
                            if (a.grounding.review.isNotEmpty()) tags += "GROUNDING_REVIEW"
                            if (a.quantityReviews.isNotEmpty()) tags += "QUANTITY_REVIEW"
                            if (uncoveredGroceryIntentSegments(instruction, draft.items.map { it.sourceText }).isNotEmpty()) tags += "UNCOVERED"
                            draft.items.forEachIndexed { i, item ->
                                item.legacyNumericOwnershipIssue()?.let { why -> rowTags += "$i:NUM_${why.takeIf(namedNumeric::contains) ?: "other"}" }
                            }
                        } else tags += if (!samePath) "MEASURED_LIST_BRANCH" else "ASSESSMENT_UNAVAILABLE"
                        emit(route, a != null)
                    }
                }
            }
        }
    }
}

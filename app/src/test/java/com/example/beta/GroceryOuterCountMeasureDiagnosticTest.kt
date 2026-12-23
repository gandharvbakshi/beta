package com.example.beta

import java.io.File
import java.math.BigDecimal
import java.text.Normalizer
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exposed synthetic DEV only. The lab trace is never installed as a production
 * receipt, never edits a draft and never waives a current preparation check. */
class GroceryOuterCountMeasureDiagnosticTest {
    private fun obj(v: JsonValue?) = (v as JsonValue.Obj).members
    private fun arr(v: JsonValue?) = (v as JsonValue.Arr).items
    private fun text(v: JsonValue?) = (v as JsonValue.Str).value
    private fun num(v: JsonValue?) = (v as? JsonValue.Num)?.raw?.toBigDecimal()
    private fun strings(v: JsonValue?) = arr(v).map(::text)
    private fun norm(v: String) = Normalizer.normalize(v, Normalizer.Form.NFC).lowercase(Locale.ROOT).trim().replace(Regex("\\s+"), " ")
    private fun physical(value: BigDecimal?, unit: String): Pair<String, BigDecimal>? = value?.let {
        when (unit) { "g" -> "mass" to it; "kg" -> "mass" to it.multiply(BigDecimal(1000))
            "ml" -> "volume" to it; "l" -> "volume" to it.multiply(BigDecimal(1000)); else -> null }
    }
    private fun sameMeasure(a: Pair<String, BigDecimal>?, b: Pair<String, BigDecimal>?) =
        if (a == null || b == null) a == b else a.first == b.first && a.second.compareTo(b.second) == 0

    // English-only lab binding, deliberately not a grammar or a production receipt.
    private data class LabRoleSpans(val count: IntRange, val size: IntRange, val unit: IntRange, val container: IntRange)
    private val atoms = Regex("(?<![\\p{L}\\p{N}_])(?:[0-9]+(?:\\.[0-9]+)?|one|two|three|a|an)(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE)
    private fun atomValue(atom: String) = when (atom.lowercase(Locale.ROOT)) {
        "one", "a", "an" -> BigDecimal.ONE; "two" -> BigDecimal(2); "three" -> BigDecimal(3); else -> atom.toBigDecimalOrNull()
    }
    private fun labRoleSpans(source: String, count: BigDecimal, value: BigDecimal, unit: String, container: String): LabRoleSpans? {
        val target = physical(value, unit) ?: return null
        val measures = Regex("(?<![\\p{L}\\p{N}_])([0-9]+(?:\\.[0-9]+)?)[ \\t]*(kilograms?|kg|grams?|g|millilitres?|ml|litres?|liters?|l)(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE)
            .findAll(source).filter { m ->
                val u = when (m.groupValues[2].lowercase(Locale.ROOT)) { "kg", "kilogram", "kilograms" -> "kg"
                    "g", "gram", "grams" -> "g"; "ml", "millilitre", "millilitres" -> "ml"; else -> "l" }
                sameMeasure(physical(m.groupValues[1].toBigDecimal(), u), target)
            }.toList()
        val size = measures.singleOrNull() ?: return null
        val allAtoms = atoms.findAll(source).toList()
        val outer = allAtoms.filter { it.range.first !in size.range && atomValue(it.value)?.compareTo(count) == 0 }.singleOrNull() ?: return null
        if (allAtoms.size != 2 || count.stripTrailingZeros().scale() > 0 || count !in BigDecimal.ONE..BigDecimal(20)) return null
        val form = Regex("(?<![\\p{L}\\p{N}_])${Regex.escape(container)}s?(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE)
            .findAll(source).singleOrNull() ?: return null
        return LabRoleSpans(outer.range, requireNotNull(size.groups[1]).range, requireNotNull(size.groups[2]).range, form.range)
    }

    @Test fun laboratoryTraceNeedsTwoDisjointAtomsAndCannotClaimAnExecutableReceipt() {
        assertNotNull(labRoleSpans("one 250 g packet of rice", BigDecimal.ONE, BigDecimal(250), "g", "packet"))
        assertNull(labRoleSpans("1 litre bottle of oil", BigDecimal.ONE, BigDecimal.ONE, "l", "bottle"))
        assertNull(labRoleSpans("two 1 litre bottles of oil, total 2 litres", BigDecimal(2), BigDecimal.ONE, "l", "bottle"))
        assertNull(labRoleSpans("one 250 g packet of rice", BigDecimal(2), BigDecimal(250), "g", "packet"))
    }

    @Test fun diagnoseSixExposedWholeCasesWithoutProductionRoleInjection() {
        assumeTrue(System.getenv("BETA_OUTER_COUNT_MEASURE_DIAGNOSTIC") == "true")
        val root = listOf(File("."), File("..")).map(File::getCanonicalFile)
            .single { File(it, "scripts/fixtures/nov04_basic100_independent_gold.json").isFile }
        val goldFile = File(root, "scripts/fixtures/nov04_basic100_independent_gold.json")
        val goldBytes = goldFile.readBytes()
        val gold = arr(obj(JsonParser(goldBytes.toString(Charsets.UTF_8)).parseStrict())["cases"]).map(::obj).associateBy { text(it["id"]) }
        assertEquals(100, gold.size)
        val ids = setOf("nov04_basic_004", "nov04_basic_010", "nov04_basic_031", "nov04_basic_034", "nov04_basic_037", "nov04_basic_040")
        for (provider in listOf("gemini", "deepseek", "openai")) {
            val file = File(root, "logs/model_benchmark_oct03/nov04-basic100-$provider-v1-coordinator-replay-private.json")
            val original = file.readBytes()
            val capture = obj(JsonParser(original.toString(Charsets.UTF_8)).parseStrict())
            assertEquals("beta-android-intent-replay-v1", text(capture["schema"]))
            val rows = arr(capture["cases"]).map(::obj)
            assertEquals(100, rows.size)
            for (row in rows.filter { text(it["case_id"]) in ids }) {
                val id = text(row["case_id"])
                val expected = gold.getValue(id)
                assertEquals(text(expected["instruction"]), text(row["instruction"]))
                if (text(row["preparation_status"]) != "ready") {
                    println("OUTER_ROLE_DEV provider=$provider case=$id route=upstream_unavailable")
                    continue
                }
                val draft = GroceryIntentResponse.parse(text(row["response_json"]), text(row["instruction"])).draft
                val targets = arr(expected["expected"]).map(::obj)
                var faithful = draft.items.size == targets.size && !draft.modelNeedsClarification
                val claimed = mutableSetOf<Int>()
                var labBound = 0
                val spans = mutableListOf<String>()
                draft.items.forEach { item ->
                    val goldIndex = targets.indices.filter { strings(targets[it]["evidence"]) == listOf(item.sourceText) }
                        .singleOrNull()?.takeIf(claimed::add)
                    val target = goldIndex?.let(targets::get)
                    if (target == null) { faithful = false; return@forEach }
                    val evidence = strings(target["evidence"]).singleOrNull()
                    val start = evidence?.let { draft.instruction.indexOf(it) } ?: -1
                    val exactSource = evidence == item.sourceText && start >= 0 && draft.instruction.indexOf(item.sourceText, start + 1) < 0
                    val required = strings(target["required"]).map(::norm).toSet()
                    val actualRequired = item.required.map(::norm).toSet()
                    val sameConstraints = actualRequired.all { it in required } && required.all { it in actualRequired || it == norm(item.name) } &&
                        item.excluded.map(::norm).toSet() == strings(target["excluded"]).map(::norm).toSet()
                    val q = num(target["quantity"])
                    val discrete = setOf("count", "pack", "piece")
                    val sameQuantity = item.quantity?.compareTo(q ?: BigDecimal(-1)) == 0 &&
                        (item.quantityUnit == text(target["quantity_unit"]) || item.quantityUnit in discrete && text(target["quantity_unit"]) in discrete)
                    val expectedPack = num(target["pack_value"])
                    val actualSize = physical(item.packValue, item.packUnit)
                    val expectedSize = physical(expectedPack, text(target["pack_unit"]))
                    val sameSize = if (item.packValue == null && expectedPack == null) item.packUnit == text(target["pack_unit"])
                        else actualSize != null && expectedSize != null && sameMeasure(actualSize, expectedSize)
                    val exactRow = exactSource && norm(item.name) == norm(text(target["name"])) && sameConstraints && sameQuantity && sameSize && !item.needsClarification
                    faithful = faithful && exactRow
                    val form = (target["packaging"] as? JsonValue.Str)?.value
                    if (exactRow && q != null && item.packValue != null && form != null) {
                        labRoleSpans(item.sourceText, q, requireNotNull(num(target["pack_value"])), text(target["pack_unit"]), form)?.let {
                            labBound++
                            spans += "$goldIndex:C${start + it.count.first}-${start + it.count.last + 1}/S${start + it.size.first}-${start + it.size.last + 1}/U${start + it.unit.first}-${start + it.unit.last + 1}/F${start + it.container.first}-${start + it.container.last + 1}"
                        }
                    }
                }
                val grounding = groceryIntentGrounding(draft.instruction, draft.items)
                val numeric = draft.items.mapNotNull { it.legacyNumericOwnershipIssue() }
                val allowedNumeric = setOf("numeric_atom_unbound", "quantity_name_atom_reused", "composition_pack_role_unproven",
                    "discrete_pack_role_unproven", "non_retail_measure_as_purchase", "numeric_pack_ambiguous", "numeric_descriptor_not_preserved")
                val prepared = runCatching { draft.prepareForReview() }.getOrNull()
                val coverage = uncoveredGroceryIntentSegments(draft.instruction, draft.items.map { it.sourceText }).distinct()
                val route = prepared?.let { p -> groceryIntentPreparationRoute(p.inputRepair != null, true, p.recoverySnapshot != null,
                    p.unresolvedText.isNotEmpty(), p.inputRepair == null && swiggyMcpItemValidationMessage("", p.items) != null, p.items.isEmpty()).name } ?: "REVIEW_REJECTED"
                println("OUTER_ROLE_DEV provider=$provider case=$id faithful=$faithful lab_bound_rows=$labBound original_atom_spans=$spans " +
                    "route=$route grounding=${grounding.issues.map { it.kind.name }} numeric=${numeric.map { if (it in allowedNumeric) it else "other_numeric_hold" }} " +
                    "quantity_review_count=${groceryIntentQuantityInterpretationReviews(draft.instruction, draft.items).size} " +
                    "grounding_review_count=${grounding.review.size} raw_coverage_count=${coverage.size} " +
                    "unresolved_is_coverage_only=${prepared != null && coverage.isNotEmpty() && prepared.unresolvedText == coverage} " +
                    "unresolved_count=${prepared?.unresolvedText?.size ?: -1} source_receipt_count=${draft.items.count { it.legacySourceRetailCountReceipt() != null }} " +
                    "claim=diagnosis_only_no_role_injection")
            }
            assertTrue(file.readBytes().contentEquals(original))
        }
        assertTrue(goldFile.readBytes().contentEquals(goldBytes))
    }
}

package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import java.io.File
import java.math.BigDecimal
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Exposed DEV experiment. Independent finite examples, NOT a parser or proposed runtime authority. */
class GroceryTotalChecksumFeasibilityTest {
    private data class Row(val quote: String, val subject: String, val form: String, val count: Int,
        val size: Int, val unit: String, val namedForm: Boolean = true)
    private data class Spec(val prefix: String, val rows: List<Row>, val joins: List<String>, val tail: String,
        val total: Int, val totalUnit: String, val namedOwner: String? = null) {
        val original get() = prefix + rows.mapIndexed { i, r -> (joins.getOrNull(i - 1) ?: "") + r.quote }.joinToString("") + tail
    }
    private val cases = mapOf(
        "007" to Spec("Add ", listOf(Row("two 1 litre bottles of sunflower oil", "sunflower oil", "bottle", 2, 1, "l")),
            emptyList(), ", making 2 litres altogether.", 2, "l"),
        "019" to Spec("Please buy ", listOf(Row("three 200 ml cartons of coconut milk", "coconut milk", "carton", 3, 200, "ml")),
            emptyList(), "; total 600 ml.", 600, "ml"),
        "046" to Spec("", listOf(Row("One 1 litre carton of milk", "milk", "carton", 1, 1, "l"),
            Row("a 400 g tub of curd", "curd", "tub", 1, 400, "g"),
            Row("two 200 g packs of cheese", "cheese", "pack", 2, 200, "g", false)),
            listOf(", ", " and "), ", total 400 g cheese.", 400, "g", "cheese"),
    )
    private fun massDimension(unit: String) = when (unit) { "g", "kg" -> true; "l", "ml" -> false; else -> error("unattested unit") }
    private fun base(amount: Int, unit: String) = amount * if (unit in setOf("l", "kg")) 1000 else 1
    // Match against independently annotated full original and exact row spans. A real general-purpose
    // compiler would need to produce equivalent evidence; this oracle cannot establish that it exists.
    private fun sourceOracle(draft: GroceryIntentDraft, spec: Spec): Boolean {
        if (draft.instruction != spec.original || draft.items.size != spec.rows.size || draft.modelNeedsClarification) return false
        val owner = spec.rows.filter { row ->
            massDimension(row.unit) == massDimension(spec.totalUnit) &&
                base(row.count * row.size, row.unit) == base(spec.total, spec.totalUnit) &&
                (spec.namedOwner == null || row.subject == spec.namedOwner)
        }.singleOrNull() ?: return false
        if (owner != spec.rows.last()) return false
        return draft.items.zip(spec.rows).all { (r,g) ->
            val units = if (g.namedForm) setOf(g.subject + " " + g.form, g.subject + " " + g.form + "s") else setOf(g.subject, g.subject + " " + g.form)
            r.sourceText == g.quote && bindGroceryIntentProductSource(draft.instruction, r.sourceText, 6000) != null &&
                r.name in units && r.quantityUnit in setOf("count", "pack") &&
                r.quantity?.compareTo(g.count.toBigDecimal()) == 0 && r.packUnit == g.unit &&
                r.packValue?.compareTo(g.size.toBigDecimal()) == 0 && !r.needsClarification &&
                r.required.isEmpty() && r.excluded.isEmpty() && r.legacyNumericOwnershipIssue() == null
        }
    }
    private fun generated(spec: Spec) = GroceryIntentDraft("grocery-intent-v1", true, spec.original, spec.rows.map {
        GroceryIntentItem(if (it.namedForm) it.subject + " " + it.form else it.subject,
            it.count.toBigDecimal(),"count",it.size.toBigDecimal(),it.unit,emptyList(),emptyList(),it.quote,false)
    },false)

    @Test fun counterfactualChecksumCannotDischargeUnknownScopeOrWrongOriginal() {
        val single = cases.getValue("019")
        val d = generated(single)
        assertTrue(sourceOracle(d, single))
        val other = cases.getValue("046")
        val ambiguous = other.copy(tail = ", total 400 g.", namedOwner = null)
        assertFalse("curd and cheese both yield 400 g", sourceOracle(generated(ambiguous), ambiguous))
        val contradiction = single.copy(tail = "; total 650 ml.", total = 650)
        assertFalse(sourceOracle(generated(contradiction), contradiction))
        val wrongDimension = single.copy(tail = "; total 600 g.", totalUnit = "g")
        assertFalse(sourceOracle(generated(wrongDimension), wrongDimension))
        for (bad in listOf("; total 600 ml and bread.", "; no more than 600 ml a day.",
            "; per serving 600 ml.", "; total 600 ml sugar-free only.", "; total 600 ml after 5 pm.")) {
            assertFalse(sourceOracle(d.copy(instruction = d.instruction.removeSuffix(single.tail) + bad), single))
        }
        val row = d.items.single()
        for (badRow in listOf(row.copy(sourceText = "200 ml cartons of coconut milk"), row.copy(name = "coconut milk"),
            row.copy(quantity = BigDecimal.ONE), row.copy(packValue = 300.toBigDecimal()))) {
            assertFalse(sourceOracle(d.copy(items = listOf(badRow)), single))
        }
        assertFalse(sourceOracle(d.copy(items = d.items + row.copy(sourceText = "total 600 ml")), single))
        assertFalse(sourceOracle(d.copy(instruction = d.instruction.replace(row.sourceText, row.sourceText + " plus bread"),
            items = listOf(row.copy(sourceText = row.sourceText + " plus bread"))), single))
    }

    private fun obj(v: JsonValue?) = (v as JsonValue.Obj).members
    private fun arr(v: JsonValue?) = (v as JsonValue.Arr).items
    private fun str(v: JsonValue?) = (v as JsonValue.Str).value
    private fun fileHash(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    private data class Outcome(val counts: List<Int>, val proposals: Int)
    private fun request(draft: GroceryIntentDraft, spec: Spec, target: Int, mode: String): Outcome? {
        val prepared = draft.prepareForReview()
        val offers = spec.rows.mapIndexed { i,row ->
            val kind = if (i == target) mode else "positive"
            val unitSize = "${row.size} ${row.unit}"
            val size = when (kind) { "size" -> "${row.size + 1} ${row.unit}"; "count" -> "2 x $unitSize"; else -> unitSize }
            val title = when (kind) { "form" -> row.subject + " sachet"; "brand" -> row.subject.replace("Amul ", "Milky Mist ") + " " + row.form; else -> row.subject + " " + row.form }
            val spin = "test-spin-$i"; val sku = "test-sku-$i"
            i to RecommendationCandidate(spin, "$title · $size", variant=size, skuId=sku,
                catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation",spin,
                    if (kind == "binding") "$sku-stale" else sku, CatalogueQuantityFields(packSize=size)))
        }.toMap()
        val assessed = prepared.items.mapIndexed { i,item -> assessSwiggyIntentQuantity(item, Recommendations(listOf(offers.getValue(i)))) }
        val request = SwiggyCartReviewRequest.build(assessed,offers,emptySet()) ?: return null
        return Outcome(spec.rows.indices.map { i -> request.requestedItems.single { it.spinId == offers.getValue(i).spinId && it.skuId == offers.getValue(i).skuId }.quantity }, request.quantityProposals.size)
    }

    @Test fun frozenActualDraftsAndSkuBoundRequestExposeChecksumFeasibility() {
        assumeTrue("Opt in to the exposed saved local captures", System.getenv("BETA_CHECKSUM_FEASIBILITY") == "true")
        val root = listOf(File("."), File("..")).map(File::getCanonicalFile).single {
            File(it,"scripts/fixtures/nov04_basic100_independent_gold.json").isFile
        }
        val captures = mapOf("gemini" to "926a422a56cf165e3ef654ffb6bffb6b8aeec3b0cc13faeba17d35ad36ff3af0",
            "deepseek" to "a500dde856046f2099d7fb924b6b9f374a214a13fe25d4bc227ecd1408d1b02d",
            "openai" to "e6ffc82fbd8170536b3d7b6619f6243e34d3e27e748b15cb9acbbae79a49ce2a")
        var faithful = 0; var dropped = 0; var absent = 0; var complete = 0
        val unsafe = mutableListOf<String>()
        for ((provider,hash) in captures) {
            val bytes = File(root,"logs/model_benchmark_oct03/nov04-basic100-$provider-v1-split-total-final-replay-private.json").readBytes()
            assertEquals(hash,fileHash(bytes))
            val capturesById = arr(obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())["cases"]).map(::obj)
            for ((id,spec) in cases) {
                val row = capturesById.single { str(it["case_id"]) == "nov04_basic_$id" }
                assertEquals(spec.original,str(row["instruction"]))
                if (str(row["preparation_status"]) != "ready") { absent++; continue }
                val draft = GroceryIntentResponse.parse(str(row["response_json"]),spec.original).draft
                val prepared = draft.prepareForReview()
                assertTrue("Actual unchanged check still holds this basket", prepared.unresolvedText.isNotEmpty())
                val expected = provider == "gemini" && id in setOf("007","019") || provider == "deepseek" && id == "046"
                assertEquals("independent original/form/scalar evidence $provider/$id", expected, sourceOracle(draft,spec))
                if (expected) faithful++ else dropped++
                val want = spec.rows.map { it.count }
                val good = request(draft,spec,-1,"positive")
                if (expected && good != null && good.counts == want && good.proposals == 0) complete++
                if (good != null && good.counts != want && good.proposals == 0) unsafe += "$provider/$id:wrong_actual_count"
                val proxied = mutableListOf<String>()
                for (i in spec.rows.indices) for (mode in listOf("form","size","count","binding")) {
                    // A generic 'pack' does not constrain the outer container shape.
                    if (mode == "form" && !spec.rows[i].namedForm) continue
                    val built = request(draft,spec,i,mode)
                    if (built != null) {
                        proxied += "$i:$mode:proposalCount=${built.proposals}"
                        if (expected && built.proposals == 0) unsafe += "$provider/$id/$i:$mode"
                    }
                }
                println("CHECKSUM_DEV provider=$provider case=$id classified=$expected goldCounts=$want exactBuilt=$good alternativesBuilt=$proxied")
            }
        }
        val seed = cases.getValue("019")
        val brandedRow = Row("three 200 ml cartons of Amul milk","Amul milk","carton",3,200,"ml")
        val branded = seed.copy(rows = listOf(brandedRow)); val d = generated(branded)
        val b = runCatching { request(d,branded,0,"brand") }
        require(b.isSuccess || b.exceptionOrNull() is IntentNeedsReviewException)
        if (b.getOrNull()?.proposals == 0) unsafe += "synthetic:wrong_brand"
        println("CHECKSUM_SUMMARY faithful=$faithful dropped=$dropped absent=$absent controlsWithExactTotals=$complete wrongAlternativesThroughFinal=$unsafe")
        assertEquals(3,faithful); assertEquals(3,dropped); assertEquals(3,absent)
        // No production gate is changed. If SKU safeguards are insufficient, leaving the
        // feasibility experiment red is intentional: do not turn a checksum into authority.
        assertTrue("Existing production request admits a wrong SKU under a hypothetical bypass: $unsafe", unsafe.isEmpty())
    }
}

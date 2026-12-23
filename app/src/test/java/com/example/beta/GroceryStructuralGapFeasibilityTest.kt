package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.Quantity
import java.io.File
import java.math.BigDecimal
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Two exposed measured-only whole baskets. Laboratory route ablation, NOT executable source proof. */
class GroceryStructuralGapFeasibilityTest {
    // Independent English seller names for the four attested whole fresh commodities.
    private val market078 = listOf("potato", "sweet potato", "garlic", "green chilli")
    private fun obj(v: JsonValue?) = (v as JsonValue.Obj).members
    private fun arr(v: JsonValue?) = (v as JsonValue.Arr).items
    private fun str(v: JsonValue?) = (v as JsonValue.Str).value
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun structural(source: String, quotes: List<String>): Boolean {
        if (quotes.isEmpty() || quotes.distinct().size != quotes.size) return false
        var end = 0
        for ((i, quote) in quotes.withIndex()) {
            val at = source.indexOf(quote)
            if (quote.isBlank() || at < end || source.indexOf(quote, at + 1) >= 0) return false
            val gap = source.substring(end, at)
            if (if (i == 0) gap.isNotEmpty() else gap !in setOf(", ", " और ")) return false
            end = at + quote.length
        }
        return source.substring(end) in setOf("।", " भेज देना।")
    }

    /** Laboratory only: contrast outer syntax with independently bound contents of EACH quote. */
    @Test fun adversarialQuoteInteriorsAreNotProvedByAClosedListFrame() {
        val path = System.getenv("BETA_LIST_FRAME_NEGATIVES")
        assumeTrue("Opt in with the frozen synthetic interior mutations", !path.isNullOrBlank())
        val file = File(requireNotNull(path))
        require(file.name == "nov04-list-frame-interior-lab-private.json")
        val rows = arr(obj(JsonParser(file.readText()).parseStrict())["cases"]).map(::obj)
        val modes = setOf("original", "inside_extra_product", "inside_diet", "inside_condition", "inside_time",
            "inside_extra_count", "outside_alternative")
        val expected = listOf("078", "072").flatMap { n -> modes.map { "$n-$it" } }.toSet()
        require(rows.size == expected.size && rows.map { str(it["case_id"]) }.toSet() == expected)
        var good = 0; var hiddenPassingOuter = 0; var hiddenBuilds = 0; var wrapperProofOnBad = 0
        for (r in rows) {
            val id = str(r["case_id"]); val positive = id.endsWith("-original")
            if (str(r["preparation_status"]) != "ready") { require(!positive); continue }
            val original = str(r["instruction"])
            val draft = GroceryIntentResponse.parse(str(r["response_json"]), original).draft
            val outer = structural(original, draft.items.map { it.sourceText })
            val literalComplete = outer && draft.items.all { row ->
                val source = row.sourceText; val asked = row.quantity
                val a = asked?.let { sourceLocalAmount(source, it, row.quantityUnit) } ?: return@all false
                val u = GroceryIntentPhysicalUnitMatcher.after(source, a.endUtf16, row.quantityUnit) ?: return@all false
                val before = source.substring(0, a.startUtf16); val after = source.substring(u.end)
                val noun = when {
                    before.isEmpty() && after.startsWith(" ") -> after.trim(' ')
                    after.isEmpty() && before.endsWith(" ") -> before.trim(' ')
                    else -> return@all false
                }
                noun == row.name && row.required.isEmpty() && row.excluded.isEmpty() && row.packValue == null &&
                    !groceryIntentHasUncompiledNativeSourceScope(source) && "और" !in noun.split(' ')
            }
            val prepared = try { draft.prepareForReview() } catch (_: IllegalArgumentException) { null }
            val wrongWouldBuild = if (!outer || prepared == null || prepared.items.size != draft.items.size) false else {
                // Unchanged final guards processing the incomplete model interpretation,
                // with exact hypothetical stock for its represented items and NO offer for
                // the maliciously hidden extra item/condition/diet/timing obligation.
                val selected = draft.items.mapIndexed { i, item ->
                    val volume = item.quantityUnit in setOf("ml", "l")
                    val base = requireNotNull(item.quantity).multiply(if (item.quantityUnit in setOf("kg","l")) 1000.toBigDecimal() else BigDecimal.ONE)
                    val size = base.stripTrailingZeros().toPlainString() + if (volume) " ml" else " g"
                    val title = if (id.startsWith("078-") && prepared.items[i].measuredProduceSubject != null)
                        market078[i] else item.name
                    i to RecommendationCandidate("lab-$i", "$title · $size", variant=size, skuId="lab-sku-$i",
                        catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation","lab-$i","lab-sku-$i",CatalogueQuantityFields(packSize=size)))
                }.toMap()
                val checked=prepared.items.mapIndexed { i,item -> assessSwiggyIntentQuantity(item, Recommendations(listOf(selected.getValue(i)))) }
                SwiggyCartReviewRequest.build(checked, selected, emptySet()) != null
            }
            if (positive) { assertTrue(literalComplete && wrongWouldBuild); good++ } else {
                if (outer) hiddenPassingOuter++; if (wrongWouldBuild) hiddenBuilds++; if (literalComplete) wrapperProofOnBad++
            }
            println("FRAME_INTERIOR_DEV id=$id outer=$outer rowCoverage=$literalComplete prepared=${prepared != null} syntheticBuild=$wrongWouldBuild")
        }
        assertEquals(2,good); assertEquals(0,wrapperProofOnBad)
        println("FRAME_INTERIOR_SUMMARY completePos=$good unsafeVariantsWithOuter=$hiddenPassingOuter unsafeSyntheticBuilds=$hiddenBuilds")
    }

    @Test fun twoFrozenMeasuredBasketsExposeRouteVersusFinalCartCapability() {
        assumeTrue(System.getenv("BETA_STRUCTURAL_GAP_FEASIBILITY") == "true")
        val root = listOf(File("."), File("..")).map(File::getCanonicalFile)
            .single { File(it, "scripts/fixtures/nov04_basic100_independent_gold.json").isFile }
        val goldBytes = File(root, "scripts/fixtures/nov04_basic100_independent_gold.json").readBytes()
        assertEquals("3e809d3b971bfe547d4ae8bc24dcc3aafedbd42f7c749250e0f233b3338b7918", hash(goldBytes))
        val golds = arr(obj(JsonParser(goldBytes.toString(Charsets.UTF_8)).parseStrict())["cases"]).map(::obj)
        val captures = listOf(Triple("gemini", "078", "926a422a56cf165e3ef654ffb6bffb6b8aeec3b0cc13faeba17d35ad36ff3af0"),
            Triple("deepseek", "072", "a500dde856046f2099d7fb924b6b9f374a214a13fe25d4bc227ecd1408d1b02d"))
        for ((provider, number, sha) in captures) {
            val id = "nov04_basic_$number"
            val bytes = File(root, "logs/model_benchmark_oct03/nov04-basic100-$provider-v1-split-total-final-replay-private.json").readBytes()
            assertEquals(sha, hash(bytes))
            val saved = arr(obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())["cases"]).map(::obj).single { str(it["case_id"]) == id }
            val gold = golds.single { str(it["id"]) == id }
            val source = str(gold["instruction"])
            assertEquals(source, str(saved["instruction"]))
            val draft = GroceryIntentResponse.parse(str(saved["response_json"]), source).draft
            val expected = arr(gold["expected"]).map(::obj)
            assertEquals(4, expected.size); assertEquals(4, draft.items.size)
            draft.items.zip(expected).forEach { (item, target) ->
                assertEquals(str(target["name"]), item.name)
                assertEquals(arr(target["evidence"]).map(::str), listOf(item.sourceText))
                assertEquals(0, (target["quantity"] as JsonValue.Num).raw.toBigDecimal().compareTo(item.quantity))
                assertEquals(str(target["quantity_unit"]), item.quantityUnit)
                assertNull(item.packValue); assertTrue(item.required.isEmpty() && item.excluded.isEmpty() && !item.needsClarification)
            }
            val prepared = draft.prepareForReview()
            val gaps = uncoveredGroceryIntentSegments(source, draft.items.map { it.sourceText })
            assertTrue(structural(source, draft.items.map { it.sourceText }))
            if (number == "078") {
                assertEquals(emptyList<String>(), prepared.unresolvedText)
                assertEquals(market078, prepared.items.map { it.measuredProduceSubject })
            } else assertEquals(gaps, prepared.unresolvedText)
            fun route(ignoreGap: Boolean) = groceryIntentPreparationRoute(prepared.inputRepair != null, true,
                prepared.recoverySnapshot != null, !ignoreGap && prepared.unresolvedText.isNotEmpty(),
                prepared.inputRepair == null && swiggyMcpItemValidationMessage("", prepared.items) != null, prepared.items.isEmpty())
            println("STRUCTURAL_GAP_DEV case=$id provider=$provider baseline=${route(false)} counterfactual=${route(true)} gaps=${gaps.size} diet=ungraded market=unobserved")
            assertEquals(if (number == "078") GroceryIntentPreparationRoute.DISCOVERY else GroceryIntentPreparationRoute.EDITOR, route(false))
            val bases = expected.map { target -> (target["quantity"] as JsonValue.Num).raw.toBigDecimal()
                .multiply(if (str(target["quantity_unit"]) == "kg") BigDecimal(1000) else BigDecimal.ONE).intValueExact() }
            val units = expected.map { if (str(it["quantity_unit"]) == "ml") "ml" else "g" }
            prepared.items.forEachIndexed { i, item -> assertEquals(if (units[i] == "ml") Quantity.Volume(bases[i]) else Quantity.Weight(bases[i]), item.quantity) }
            fun offer(i: Int, mode: String): RecommendationCandidate {
                val name = if (number == "078") market078[i] else str(expected[i]["name"])
                val title = when (mode) { "identity" -> "साबुन"; "substring" -> "अ${name}अ"; else -> name }
                val contents = when (mode) { "amount" -> "${bases[i] + 1} ${units[i]}"; "multipack" -> "2 x ${bases[i]} ${units[i]}"; else -> "${bases[i]} ${units[i]}" }
                return RecommendationCandidate("lab-$i", "$title · $contents", variant = contents, skuId = "lab-sku-$i",
                    catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "lab-$i", "lab-sku-$i", CatalogueQuantityFields(quantityDescription = contents)))
            }
            val modes = listOf("positive") + (0..3).flatMap { i -> listOf("identity", "amount", "substring", "multipack").map { "$i:$it" } }
            for (scenario in modes) {
                val changed = scenario.substringBefore(':').toIntOrNull()
                val candidates = prepared.items.indices.associateWith { i -> offer(i, if (changed == i) scenario.substringAfter(':') else "positive") }
                val assessed = prepared.items.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, Recommendations(listOf(candidates.getValue(i)))) }
                val identities = assessed.indices.count { isSwiggyCandidateAllowed(assessed[it], candidates.getValue(it)) }
                val usable = assessed.indices.count { swiggyUsableCandidates(assessed[it], Recommendations(listOf(candidates.getValue(it)))).isNotEmpty() }
                val request = SwiggyCartReviewRequest.build(assessed, candidates, emptySet())
                var conserved = request != null
                if (request != null) for (i in assessed.indices) {
                    val requested = request.requestedItems.singleOrNull { it.skuId == candidates.getValue(i).skuId && it.spinId == candidates.getValue(i).spinId }
                    val actualPerUnit = if (changed == i && scenario.endsWith("multipack")) bases[i] * 2 else if (changed == i && scenario.endsWith("amount")) bases[i] + 1 else bases[i]
                    conserved = conserved && requested != null && requested.quantity * actualPerUnit == bases[i]
                }
                println("STRUCTURAL_GAP_DEV case=$id scenario=$scenario identity_rows=$identities usable_rows=$usable built=${request != null} conserved=$conserved")
                assertEquals("Only the fully evidenced synthetic basket can build", scenario == "positive", request != null)
                if (request != null) {
                    assertEquals("whole request has exact row bijection", 4, request.requestedItems.size)
                    assertTrue("independent delivered total", conserved)
                    assertEquals("no wrong identity or substring can build", "positive", scenario)
                }
            }
        }
    }
}

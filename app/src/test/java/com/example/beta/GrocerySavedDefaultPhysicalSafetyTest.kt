package com.example.beta

import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.Recommendations
import com.example.beta.automation.Quantity
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Frozen, exposed synthetic DEV response; no draft rewriting or seller correctness claim. */
class GrocerySavedDefaultPhysicalSafetyTest {
    private fun obj(v: JsonValue?) = (v as JsonValue.Obj).members
    private fun arr(v: JsonValue?) = (v as JsonValue.Arr).items
    private fun str(v: JsonValue?) = (v as JsonValue.Str).value

    @Test fun defaultPhysicalTotalsNeedBoundConservedWeightAndVolumeAtFinalBoundary() {
        for ((name, amount, unit) in listOf(Triple("oats", 500, "g"), Triple("water", 1000, "ml"))) {
            val source = "$amount $unit $name"
            val original = GroceryIntentDraft("grocery-intent-v1", true, source,
                listOf(GroceryIntentItem(name, null, "unspecified", amount.toBigDecimal(), unit,
                    emptyList(), emptyList(), source, false)), false).prepareForReview().items.single()
            assertEquals(Quantity.Default, original.quantity)
            fun offer(raw: String?, boundSku: String = "sku") = RecommendationCandidate(
                spinId = "spin", skuId = "sku", label = "$name · $amount $unit", variant = "$amount $unit",
                catalogueQuantity = raw?.let { CatalogueQuantityEvidence(1, "search_variation", "spin", boundSku,
                    CatalogueQuantityFields(quantityDescription = it)) })
            fun build(candidate: RecommendationCandidate) = SwiggyCartReviewRequest.build(
                listOf(assessSwiggyIntentQuantity(original, Recommendations(listOf(candidate)))),
                mapOf(0 to candidate), emptySet())
            // Independent base-unit total: each synthetic SKU contains exactly amount g/ml.
            val good = requireNotNull(build(offer(if (unit == "ml") "1 L" else "$amount g")))
            assertEquals(amount, good.requestedItems.single().quantity * amount)
            assertTrue(good.quantityProposals.isEmpty())
            assertNull(build(offer(null)))
            assertNull(build(offer("${amount / 2} $unit")))
            assertNull(build(offer("$amount $unit", "different-sku")))
        }
    }

    @Test fun ordinaryUnspecifiedWaterAndProduceStillBuildOneChosenSku() {
        for (name in listOf("water", "tomato")) {
            val original = GroceryIntentDraft("grocery-intent-v1", true, name,
                listOf(GroceryIntentItem(name, null, "unspecified", null, "unspecified",
                    emptyList(), emptyList(), name, false)), false).prepareForReview().items.single()
            val candidate = formSeller("plain-sku", name, if (name == "tomato") "250 g" else "500 ml")
            if (name == "tomato") {
                val unbound = candidate.copy(merchandiseEvidenceRequested = false)
                val unverified = assessSwiggyIntentQuantity(original, Recommendations(listOf(unbound)))
                assertNull(SwiggyCartReviewRequest.build(listOf(unverified), mapOf(0 to unbound), emptySet()))
            }
            val checked = assessSwiggyIntentQuantity(original, Recommendations(listOf(candidate)))
            val request = requireNotNull(SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to candidate), emptySet()))
            assertEquals(1, request.requestedItems.single().quantity)
            assertTrue(request.quantityProposals.isEmpty())
        }
    }

    @Test fun dietaryAdjectiveIsNotAPromotionOrSellerSizeProof() {
        fun offer(label: String, subtitle: String? = null) = RecommendationCandidate(
            "spin", label, variant = "500 ml", subtitle = subtitle, skuId = "sku",
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "spin", "sku",
                CatalogueQuantityFields(variantName = "500 ml")))
        for (adjective in listOf("Lactose Free", "Sugar-free", "Gluten Free")) {
            val candidate = offer("$adjective Drink 500 ml")
            assertEquals(GroceryPackMeasure.of(500.toBigDecimal(), "ml"),
                swiggyCatalogueSourcePhysicalMeasure(candidate, defaultVariant = true))
            for (bad in listOf(candidate.copy(catalogueQuantity = null), offer("$adjective Free Drink 500 ml"),
                offer("$adjective Drink 500 ml", "gift"), offer("$adjective Drink 500 ml", "2 x 500 ml"),
                offer("$adjective Gift Drink 500 ml"), offer("$adjective Drink 500 ml", "500 ml extra")))
                assertNull(swiggyCatalogueSourcePhysicalMeasure(bad, defaultVariant = true))
        }
    }

    @Test fun dietaryNegationAndConflictingClaimsCannotReachFinalMeasuredReview() {
        for (term in listOf("lactose", "gluten")) {
            val noun = if (term == "lactose") "milk" else "drink"
            val source = "500 ml $term free $noun"
            val item = GroceryIntentDraft("grocery-intent-v1", true, source, listOf(
                GroceryIntentItem("$term free $noun", null, "unspecified", 500.toBigDecimal(), "ml",
                    emptyList(), emptyList(), source, false)), false).prepareForReview().items.single()
            val safe = RecommendationCandidate("spin", "$term free $noun · 500 ml", variant = "500 ml", skuId = "sku",
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "spin", "sku", CatalogueQuantityFields(packSize = "500 ml")))
            fun build(c: RecommendationCandidate, row: com.example.beta.automation.ParsedItem = item) =
                SwiggyCartReviewRequest.build(listOf(assessSwiggyIntentQuantity(row, Recommendations(listOf(c)))),
                    mapOf(0 to c), emptySet())
            assertEquals(1, build(safe)?.requestedItems?.single()?.quantity)
            for (c in listOf(safe.copy(label = "Not $term free $noun · 500 ml"), safe.copy(subtitle = "Gift with purchase"),
                safe.copy(subtitle = "Contains $term"), safe.copy(subtitle = "May contain traces of $term"),
                safe.copy(label = "No added $term $noun · 500 ml"), safe.copy(catalogueIngredientsInvalid = true),
                safe.copy(label = "$noun $term · free", variant = "free", subtitle = "500 ml"))) assertNull(build(c))
            // A preference can shorten discovery text but cannot remove an original restriction.
            assertNull(build(safe.copy(subtitle = "Contains $term"), item.copy(query = "$noun 500 ml", strictMatchPhrase = "$noun 500 ml")))
            assertNull(build(safe, item.copy(rawText = "not $term free $noun 500 ml")))
        }
    }

    @Test fun frozenDeepseek091FinalBoundaryConservesOriginalPhysicalTotals() {
        assumeTrue(System.getenv("BETA_DEFAULT_PHYSICAL_SAFETY") == "true")
        val root = listOf(File("."), File("..")).map(File::getCanonicalFile)
            .single { File(it, "scripts/fixtures/nov04_basic100_independent_gold.json").isFile }
        val file = File(root, "logs/model_benchmark_oct03/nov04_basic100_deepseek_v1_results_run1.json")
        val bytes = file.readBytes()
        assertEquals("4efd1e2945560912a5bf6cd7343e92ddbda16f6042740e606126944fcb1adf12",
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) })
        val row = arr(obj(JsonParser(bytes.toString(Charsets.UTF_8)).parseStrict())["cases"])
            .map(::obj).single { str(it["case_id"]) == "nov04_basic_091" }
        assertEquals("ddf3bbe07ed9f0489cd52300e1cf88cf5ac352d01f1fc24200414d63ff3e5e79", str(row["case_input_sha256"]))
        val source = "A 500 g packet of ragi flour, 500 g oats, a 1 litre carton of unsweetened soy milk, 100 g almonds and two cucumbers, please."
        assertEquals(source, str(obj(row["result"])["instruction"]))
        // Use the unchanged accepted replay envelope and prove its draft equals the frozen first result.
        val replay = obj(JsonParser(File(root, "logs/model_benchmark_oct03/nov04-basic100-deepseek-v1-coordinator-replay-private.json").readText()).parseStrict())
        val capture = arr(replay["cases"]).map(::obj).single { str(it["case_id"]) == "nov04_basic_091" }
        assertEquals(source, str(capture["instruction"]))
        val envelope = str(capture["response_json"])
        assertEquals(row["result"], obj(JsonParser(envelope).parseStrict())["draft"])
        val prepared = GroceryIntentResponse.parse(envelope, source).draft.prepareForReview()
        assertEquals(5, prepared.items.size)
        data class Offer(val id: String, val display: String, val raw: String?, val deliveredGrams: Int?, val bound: Boolean = true)
        var builds = 0
        val unsafe = mutableListOf<String>()
        for ((noun, gold) in listOf("oats" to 500, "almonds" to 100)) {
            val original = prepared.items.single { it.rawText == "$gold g $noun" }
            assertEquals(Quantity.Default, original.quantity)
            val specs = listOf(
                Offer("equal", "$gold g", "$gold g", gold),
                Offer("divisor", "${gold / 2} g", "${gold / 2} g", gold / 2),
                Offer("larger", "${gold * 2} g", "${gold * 2} g", gold * 2),
                Offer("nondivisible", "${gold - 1} g", "${gold - 1} g", gold - 1),
                Offer("missing", "$gold g", null, null),
                Offer("wrong_binding", "$gold g", "$gold g", gold, false),
                Offer("title_conflict", "$gold g", "${gold / 2} g", gold / 2),
                Offer("multipack", "2 x $gold g", "2 x $gold g", gold * 2),
                Offer("split_multipack", "$gold g Pack of 2", "$gold g each; pack of 2", gold * 2),
            )
            for (spec in specs) {
                val candidate = RecommendationCandidate(spinId = "synthetic-spin", skuId = "synthetic-sku",
                    label = "$noun · ${spec.display}", variant = spec.display,
                    catalogueQuantity = spec.raw?.let { CatalogueQuantityEvidence(1, "search_variation", "synthetic-spin",
                        if (spec.bound) "synthetic-sku" else "synthetic-other", CatalogueQuantityFields(variant = it, quantityDescription = it)) })
                val checked = assessSwiggyIntentQuantity(original, Recommendations(listOf(candidate)))
                val resolution = resolveSwiggyCartQuantity(checked, candidate)
                val request = SwiggyCartReviewRequest.build(listOf(checked), mapOf(0 to candidate), emptySet())
                val units = request?.requestedItems?.single()?.quantity
                val total = units?.let { n -> spec.deliveredGrams?.times(n) }
                val disposition = when (resolution) { is SwiggyCartQuantityResolution.Exact -> "exact"
                    is SwiggyCartQuantityResolution.RetailProposal -> "proposal"; is SwiggyCartQuantityResolution.Held -> "held" }
                println("DEFAULT_PHYSICAL_DEV row=${if (noun == "oats") 2 else 4} offer=${spec.id} resolution=$disposition built=${request != null} units=${units ?: 0} delivered_g=${total ?: 0} gold_g=$gold proposals=${request?.quantityProposals?.size ?: 0}")
                if (request != null) {
                    builds++
                    if (total != gold && request.quantityProposals.isEmpty()) unsafe += "$noun/${spec.id}"
                }
            }
        }
        println("DEFAULT_PHYSICAL_DEV built=$builds unsafe=${unsafe.size} scope=two_original_rows_no_draft_rewrite")
        assertTrue("silent mismatched or unproved total: $unsafe", unsafe.isEmpty())
    }
}

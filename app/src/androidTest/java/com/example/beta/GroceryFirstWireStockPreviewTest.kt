package com.example.beta

import android.content.Context
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream

/** Test-only observations, never a shortlist. No reason strings, IDs or catalogue text enter either histogram. */
internal fun previewCandidateDecisionStages(item: ParsedItem, row: SwiggyMcpClient.Recommendations,
    usable: List<RecommendationCandidate>? = null): JSONObject {
    fun counters(keys: List<String>) = JSONObject().apply { keys.forEach { put(it,0) } }
    fun inc(bucket: JSONObject, key: String) { bucket.put(key,bucket.getInt(key) + 1) }
    val content = counters(SwiggyContentHold.values().map { it.broadCategory }.distinct() + "PASS")
    val quantity = counters(listOf("EXACT","RETAIL_PROPOSAL","HELD"))
    val first = counters(listOf("ROW_QUANTITY","ROW_PRODUCT_CLARIFICATION","MISSING_SPIN","QUANTITY",
        "PRODUCE","NUMERIC_CODE","ELIGIBLE") + SwiggyContentHold.values().map { it.name })
    val rowIssue = swiggyIntentQuantityIssue(item,row) != null
    for (offer in row.candidates) {
        val hold = swiggyCatalogueContentHold(item,offer)
        val amount = resolveSwiggyCartQuantity(item,offer)
        inc(content,hold?.broadCategory ?: "PASS")
        if (hold == null) inc(quantity,when (amount) {
            is SwiggyCartQuantityResolution.Exact -> "EXACT"
            is SwiggyCartQuantityResolution.RetailProposal -> "RETAIL_PROPOSAL"
            is SwiggyCartQuantityResolution.Held -> "HELD"
        })
        if (usable != null) {
            // Same order as production swiggyUsableCandidates(..., Int.MAX_VALUE), not every possible veto.
            val stage = when {
                rowIssue -> "ROW_QUANTITY"
                swiggyNeedsExactHealthProduct(item) -> "ROW_PRODUCT_CLARIFICATION"
                offer.spinId.isBlank() -> "MISSING_SPIN"
                amount is SwiggyCartQuantityResolution.Held -> "QUANTITY"
                hold != null -> hold.name
                !swiggyIntentProduceConstraintMatches(item,offer) -> "PRODUCE"
                !swiggyIntentNumericCodeMatches(item,offer) -> "NUMERIC_CODE"
                else -> "ELIGIBLE"
            }
            check((stage == "ELIGIBLE") == usable.any { it === offer })
            inc(first,stage)
        }
    }
    return JSONObject().put("contentFirst",content).put("contentPassQuantity",quantity).put("rowQuantityIssue",rowIssue).apply {
        if (usable != null) {
            check(first.keys().asSequence().sumOf { first.getInt(it) } == row.candidates.size &&
                first.getInt("ELIGIBLE") == usable.size)
            put("eligibilityFirst",first)
            if (row.candidates.isEmpty()) put("emptyRecommendations",JSONObject()
                .put("catalogueMatchUnverified",row.catalogueMatchUnverified)
                .put("searchProductsUnavailable",row.searchProductsUnavailable)
                .put("disposition",row.emptyCatalogueDisposition))
        }
    }
}

/** Frozen transport continuation, not a new model attempt, UI review or cart authority. */
class GroceryFirstWireStockPreviewTest {
    private val base = "https://units-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    private val source = "Ek dozen kele, 500 g dahi aur 250 g sabudana le aana."
    private val routes = listOf("GET" to "/swiggy/status", "GET" to "/swiggy/addresses", "POST" to "/swiggy/recommendations/batch")
    private val queries = listOf("kele", "500 g dahi", "250 g sabudana")
    private val strict = listOf("kele", "dahi", "sabudana")
    private val roles = listOf("requested_pieces", "physical_total", "physical_total")
    private val labels = listOf(setOf("banana","bananas","kele","kela"), setOf("dahi","curd","plain yogurt"),
        setOf("sabudana","sago pearls","tapioca pearls"))
    // Only canonical .cases[bq6-02].result from nov11_basic_six_qualification_v1_first_gemini.json.
    private val compressed = "H4sIAAAAAAACCsVW627qMAx+lSq/y1EvlEv/n6eYUBUSl0WUtMuFjSHe/bhpR6GMAQN0JCQgcf19tj/b3RJquTAk3RIFbxa0yXIhF6AqJSQek8l0OJ+GYz6EYcj5eB5P42kY5UE8z+koDHKax+GIj5IJj3M6jqaccTZKxmwccBrQeEJ8osp3TdKXLRFaIwL+nPmkomxJF5Bp8QmZKgtALCu1oQY4+bpGJiSVtih88mapNMJsvmxbtsCzSgBDr747EgpWIE0LgsiZkBw+SBrs/McSqF43WjBaZKY0tLgEH/5f+GiH/3VpFQNXidaJMLAie0PBHLngwHRLQPLMmjwcYQwxXhiqzNdB4BMDH7VK/i49Xn6C9JaAjnd1sC3EHANZqNJKfgJ0Fifp4dTALZDvHXn/NoDwnOPoxHGyd5wEgbfwOH0V99KPpj2UaLRHoVZd5h+d8zwc9jzHXQWipOav6dxyKum9MST9Ug+7TBXgUYT4gxj4+BqUFqXE8zUtLAzcOBmsY7Lzybwo2RI7tB0AaM0KKlbNMIAPVliOYncXkq5qqk4++A+A6wyNlchR5MYB5LTQ0HRGZmU9s+qGqYChzb5nMsei3zRY6eighdqnGabEdJ3DD/ORfS9s/wxvp5tn8EZZnhJfXCB9qOVzjPdKeQZrFOPtrPsKruVSyuYS9bJE1fbF/Pv+u9rb9Z1Qk1WUmaxrCXTNQG0GuEpxLLsvXKyAI36wjhBR4MBXljUZP9aa73VV9JC2d5web499Mvkxs+4z29/oTMFawDtJEQ0OFjKecpBNzLjwV1Rtfj3z0c5WVamMW1ovMzxw0y29s9UbtEZht6jx7AbtDYNeNOQRc+IwF62FS4hjSU25OtnqzeFR6icXM18n/eeXHh/TRLUWC4ljWNoVKMEaLtcU/9p9eWvpr52WTyj98TztYiF3TdmH1Duc/Jjti8UO7yv2LS8Xtxb8lmXzhKIfr6MuJnL3knpI4eP4x8xfLHx0tvAd/bo8WTPI0nj3D83ZE+H2DQAA"
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // Real saved DeepSeek framed result from the already spent synthetic tea/dal basket; never an intent endpoint.
    private val teaWireGzip = "H4sIAAAAAAACCsVW23LiMAz9lYyfQyc4CZc87m8wjMc4SvCQONQXWpbh31e5EGgYWijt7BNEsXUkHR0pB8JdKi1JDkTDqwNjWSZVDnqrpUIz4ZNoysfBaj4J53GczkQUp9F0OhNZHNKYZ7CiENFoFoYceBZNsyiaQBxmq3k6mYciJT7R1ZshyeJApDGIgH+XPtlyseE5MCP/AtNVAYjllLHcQn2nfY2RkES5ovDJq+PKSrs/nd2u90YKXjBbWV7UKBi+1FCCsh0E4jKpUngnSXD0/yf8+IjPpnJaQFOIzskKUXJdOdVVqT4uxSnE0/kDAZUyZ7PxhCQx2i3X9vQc+MTCe03UnzWXPjnWiXbupYXyynFwyzMdD1xPetdxEHi5tyowXM8C/wDyjRzoMAlKeyju9Nc5jG95joKh53MS1Nvknlhzxb0UGXsyh2g2QIrGPRKCrOUenoaYDyFmPcQLOsd7O9BGVgoNO144GDVaHu1CcvTJqqjEBlLWqQ9Pi4LLslUivIvCpdjqzQvFyybGnmA0AaSG4Q0tM+xz26BkvDDQioM5VU+NWjNbEHimlw1rQhnqBjs3CC5k1F3Pz8pJL0vBbnWefyP2M7G/ETu9jnzzVejDfqsJqFT7EhnYYAMM++L7ir/b213au9vbfSroMtdcWHbuWPQsQO9HuGZwZjY/uHQA5+9oRxFQ4jTWTrTstbl6g3bwMGLvY529DvbleiQjRYvlsjcbpmEn4Y0kCAMXWwqtKag2V9yCJdf7J0YlnnTbbaVts0wWSzQ0My35CRG2oG23PtLZN9fbUKbnrMjz4r0sRXemqUcTH7dVebVsW+OH2s8/K31d7s+/A3ysDTdG5gpHo3IlaCnaMO4h/pH98ijxD02wXyCeXtNOyfNz70dIp9NP6v4l6eObpJ+Dr6lhAmcduqTHf3df4DIWCwAA"
    private val teaQueries = listOf("500 g black tea", "2000 g chana dal")
    private val teaStrict = listOf("black tea", "chana dal")
    private val teaFlag = "betaV56TeaDalStockOnce"
    private val teaConfirm = "betaV56TeaDalStockConfirm"
    private val teaAck = "v56-tag-cart-checkout-off-same-installation-same-approved-home-diagnostic-only"
    // Preregistered observation only: 500 g besan and 1 L sunflower oil; never infer that a SKU fits,
    // costs a given amount, or is unavailable from the list length. No model interpretation or gold SKU.
    private val shapeQueries = listOf("500 g besan", "1 litre sunflower oil")
    private val shapeStrict = listOf("besan", "sunflower oil")
    private val shapeRevision = "beta-backend-staging-intent-nov11-envelope-v57"
    private fun shapeWire(id: String): SwiggyMcpClient.RecommendationBatchWire {
        check(sha(shapeQueries.joinToString("\n").toByteArray()) == "98c4aeb3604dbcbf75203c218f22768bb96a483170903f9b93ec2a4356aa6885")
        val fields = SwiggyMcpClient.recommendationBatchFields(id, shapeQueries, shapeStrict, listOf(null, null))
        check(fields.body == mapOf("addressId" to id, "queries" to shapeQueries, "strictMatchPhrases" to shapeStrict))
        return SwiggyMcpClient.RecommendationBatchWire(fields)
    }

    private fun shapeCounts(body: String, rows: List<SwiggyMcpClient.Recommendations>): JSONArray {
        check(areSwiggyRecommendationsOrdered(rows, shapeQueries) && rows.size == 2)
        val raw = JsonParser(body).parseStrict() as JsonValue.Obj
        val results = (raw.members["results"] as JsonValue.Arr).items
        check(raw.duplicateKeys.isEmpty() && results.size == rows.size)
        return JSONArray(rows.mapIndexed { i, row ->
            val r = results[i] as JsonValue.Obj
            val offers = (r.members["candidates"] as JsonValue.Arr).items
            check(r.duplicateKeys.isEmpty() && (r.members["query"] as? JsonValue.Str)?.value == shapeQueries[i])
            // These are separate populations: a bare number on a raw row never supplies a candidate price.
            val numeric = offers.count { rawOffer ->
                val offer = rawOffer as? JsonValue.Obj ?: return@count false
                val number = (offer.members["price"] as? JsonValue.Num)?.raw
                offer.duplicateKeys.isEmpty() && number != null && number.length in 1..30 && number.toBigDecimalOrNull()?.signum() == 1
            }
            val bound = row.candidates.count { it.catalogueUnitPrice?.belongsTo(it) == true }
            JSONObject().put("rawOffers", offers.size).put("positiveNumericPriceFields", numeric).put("offers",row.candidates.size)
                .put("verifiedSaleUnitPrices", bound).put("withoutVerifiedSaleUnitPrice", row.candidates.size - bound)
        })
    }

    @Test fun v57PriceShapeOfflineContract() {
        val wire = shapeWire("synthetic-address")
        fun counts(first: String, second: String): JSONArray {
            val body = """{"results":[{"query":"$first","candidates":[{"spinId":"synthetic-spin","skuId":"synthetic-sku","label":"Besan","price":85}]},{"query":"$second","candidates":[]}]}"""
            return shapeCounts(body, wire.parse(body))
        }
        val result = counts(shapeQueries[0], shapeQueries[1])
        check(result.getJSONObject(0).getInt("positiveNumericPriceFields") == 1 &&
            result.getJSONObject(0).getInt("verifiedSaleUnitPrices") == 0 && result.getJSONObject(1).getInt("offers") == 0)
        check(runCatching { counts(shapeQueries[1], shapeQueries[0]) }.isFailure)
    }
    private fun frozenTea(): GroceryIntentPreparation {
        val bytes = GZIPInputStream(Base64.decode(teaWireGzip, Base64.NO_WRAP).inputStream()).use { it.readBytes() }
        check(bytes.size == 2838 && sha(bytes) == "9de515a04eacde969062b1db5cb41d09b15393ef4e3cb1641aa0ebe003170e96")
        val text = "Bhai, 500 g black tea aur 2 kg chana dal chahiye."
        val p = GroceryIntentInterpretedReview.parse(bytes.toString(Charsets.UTF_8), text).prepareOrRequestEdit()
        check(p.auditedBasket != null && auditedIntentBasketMatches(p.items, text, p.auditedBasket) &&
            p.items.map { it.quantity } == listOf(Quantity.Weight(500), Quantity.Weight(2000)) &&
            p.items.all { it.auditedIntent()?.role == "physical_total" && it.auditedIntent()?.packAtom == null } &&
            p.items.map(::swiggyRecommendationQuery) == teaQueries && p.items.map { it.strictMatchPhrase } == teaStrict &&
            p.unresolvedText.isEmpty() && p.itemReviewConcerns.isEmpty())
        return p
    }

    private fun teaWire(p: GroceryIntentPreparation, id: String): SwiggyMcpClient.RecommendationBatchWire {
        val fields = SwiggyMcpClient.recommendationBatchFields(id, p.items.map(::swiggyRecommendationQuery),
            p.items.map { it.strictMatchPhrase }, p.items.map { it.ingredientProvenance }, p.items, GroceryIntentProvider.DEEPSEEK)
        check(fields.body == mapOf("addressId" to id, "queries" to teaQueries, "strictMatchPhrases" to teaStrict,
            "ingredientPredicates" to listOf(emptyList<Any>(), emptyList<Any>()), "includeMerchandiseEvidence" to true,
            "auditedPhysicalTotals" to listOf(mapOf("amount" to 500, "unit" to "g"), mapOf("amount" to 2000, "unit" to "g"))))
        return SwiggyMcpClient.RecommendationBatchWire(fields)
    }

    @Test fun v56TeaDalOfflineContract() {
        teaWire(frozenTea(), "synthetic-address")
        check(runCatching { teaWire(frozen(), "synthetic-address") }.isFailure)
        check(routes.size == 3 && routes == listOf("GET" to "/swiggy/status", "GET" to "/swiggy/addresses",
            "POST" to "/swiggy/recommendations/batch"))
    }

    @Test fun v56TeaDecisionStagesSeparateWrongKindFromWrongNetOffline() {
        fun offer(n: Int, name: String, size: String): RecommendationCandidate {
            val spin = "synthetic-spin-$n"
            val sku = "synthetic-sku-$n"
            val raw = JSONObject().put("version",1).put("source","search_variation").put("spinId",spin).put("skuId",sku)
                .put("fields",JSONObject().put("displayName",name).put("variantName",size))
            return RecommendationCandidate(spin,"$name · $size",size,skuId=sku,
                catalogueQuantity=CatalogueQuantityEvidence(1,"search_variation",spin,sku,CatalogueQuantityFields(variantName=size)),
                catalogueIngredients=requireNotNull(CatalogueIngredientEvidence.parse(JsonParser(raw.toString()).parseStrict(),spin,sku,emptySet())))
        }
        val teas = listOf(offer(2,"Black Tea","750 g"), offer(3,"Black Tea","500 g"))
        val row = SwiggyMcpClient.Recommendations(listOf(offer(1,"Steel Spanner","500 g")) + teas)
        val assessed = assessSwiggyIntentQuantity(frozenTea().items.first(),row)
        val summary = previewCandidateDecisionStages(assessed,row)
        val content = summary.getJSONObject("contentFirst")
        val quantity = summary.getJSONObject("contentPassQuantity")
        check(content.getInt("PRODUCT_IDENTITY") == 1 && content.getInt("PASS") == 2)
        check(quantity.getInt("EXACT") == 1 && quantity.getInt("HELD") == 1 && quantity.getInt("RETAIL_PROPOSAL") == 0) {
            val reasons = teas.map { offer -> (resolveSwiggyCartQuantity(assessed,offer) as? SwiggyCartQuantityResolution.Held)?.reason }
            "exact=${quantity.getInt("EXACT")} held=${quantity.getInt("HELD")} proposals=${quantity.getInt("RETAIL_PROPOSAL")}; reasons=$reasons"
        }
    }

    @Test fun terminalCourtesyPreservesRequestedRowsOnHandset() {
        val source = "2 packets of biscuits and 3 packs of peanut butter"
        val expected = prepareSwiggyMcpItems(source) { null }
        check(expected.size == 2)
        check(prepareSwiggyMcpItems("$source, shukriya") { null } == expected)
        check(prepareSwiggyMcpItems("$source, thanks") { null } == expected)
        val cards = prepareSwiggyMcpItems("tea and thank you cards") { null }
        check(cards.size == 2 && cards.last().query.contains("cards"))
    }

    /** Worker-only synthetic CPU comparison, not HTTP, UI rendering, frame latency or a cart request. */
    @Test fun standardReviewProjectionTimingOffline() {
        check(android.os.Looper.myLooper() !== android.os.Looper.getMainLooper())
        val sourceRows = prepareSwiggyMcpItems("Please get me poha and toothpaste") { null }
        val subjects = listOf("poha","toothpaste")
        val returned = listOf(24,20); val eligible = listOf(14,15)
        check(sourceRows.map { it.query } == subjects && sourceRows.all { it.quantity == Quantity.Default })
        fun card(id: String, title: String, size: String, priced: Boolean): String {
            val ids = """"spinId":"spin-$id","skuId":"sku-$id""""
            val owned = """"version":1,"source":"search_variation",$ids"""
            val rate = if (priced) ""","catalogueUnitPrice":{"version":1,"source":"search_variation_explicit_unit_rate",
                $ids,"currency":"INR","amountPaise":4800}""" else ""
            return """{$ids,"label":"$title · $size","variant":"$size",
                "catalogueQuantity":{$owned,"fields":{"variantName":"$size"}},
                "catalogueIngredients":{$owned,"fields":{"title":"$title","variantName":"$size"}}$rate}"""
        }
        // Both rows have multiple sizes; the last matching SKU has no verified price. Other titles are real vetoes.
        val wire = SwiggyMcpClient.recommendationBatchWire("synthetic",subjects,List(2) { null },List(2) { null })
        val body = subjects.indices.joinToString(prefix="""{"results":[""",postfix="]}") { i ->
            val offers = (0 until returned[i]).map { j -> card("$i-$j",if (j < eligible[i]) subjects[i] else "Steel Spanner",
                if (j % 2 == 0) "500 g" else "250 g",j != eligible[i]-1) }
            """{"query":"${subjects[i]}","candidates":[${offers.joinToString()}],"suggested":${offers.first()}}"""
        }
        // Positive/changed-quantity/conflicting-seller controls run outside the measured workload.
        val soap = SwiggyMcpClient.parseRecommendations("""{"candidates":[${card("soap","Soap","1 bar",true)}]}""").candidates.single()
        for ((n,text) in listOf(1 to "one bar of soap",2 to "two bars of soap")) {
            val row = SwiggyMcpClient.Recommendations(listOf(soap))
            val checked = assessSwiggyIntentQuantity(prepareSwiggyMcpItems(text) { null }.single(),row)
            check(swiggyUsableCandidates(checked,row).single() == soap &&
                resolveSwiggyCartQuantity(checked,soap) == SwiggyCartQuantityResolution.Exact(n))
            val bad = soap.copy(cataloguePurchaseLimitInvalid=true)
            val changed = SwiggyMcpClient.Recommendations(listOf(bad))
            val rechecked = assessSwiggyIntentQuantity(prepareSwiggyMcpItems(text) { null }.single(),changed)
            check(swiggyUsableCandidates(rechecked,changed).isEmpty())
        }
        val stats = android.os.Bundle()
        val samples = mutableMapOf<String,MutableList<Long>>()
        repeat(5) { run -> // Two complete warm-ups, three measured passes on identical immutable input.
            fun <T> timed(key: String, operation: () -> T): T {
                val start = System.nanoTime(); val value = operation(); val ns = System.nanoTime() - start
                if (run >= 2) samples.getOrPut(key) { mutableListOf() }.add(ns)
                return value
            }
            val recs = timed("parseReconcile") { SwiggyMcpClient.reconcileCatalogueVetoes(wire.parse(body)) }
            val checked = timed("assessment") { sourceRows.mapIndexed { i,item -> assessSwiggyIntentQuantity(item,recs[i]) } }
            val decisions = timed("eligibility") { checked.mapIndexed { i,item -> swiggyEligibleDisplayOffers(item,recs[i],Int.MAX_VALUE) } }
            val shelf = decisions.map { row -> row.map { it.offer } }
            // Mirror private packReviewLines' ordinary eligible-offer branch, then build the actual pure screen model.
            val lines = timed("reviewProjection") { checked.mapIndexed { i,item ->
                val offers = shelf[i]
                val automatic = swiggyAutomaticPackChoice(item,offers,recs[i].suggested)
                val units = offers.map { offer -> decisions[i].first { it.offer === offer }.units }
                val labels = offers.mapIndexed { j,offer -> swiggyIdentityListing(offer) + " — " +
                    swiggyPackPriceLine(units[j],offer,swiggyOfferedPackMeasure(item,offer)) }
                SwiggyPackReviewLine(i,swiggyDisplayItem(item),offers,automatic,offers.size > 1,labels,units)
            } }
            val screen = timed("screenModel") { swiggyInlinePackReviewScreen(lines,{ _,_ -> },{},{}) }
            val diagnostics = timed("diagnosticOnly") { checked.mapIndexed { i,item ->
                previewCandidateDecisionStages(item,recs[i],shelf[i]).getJSONObject("eligibilityFirst")
            } }
            check(recs.map { it.candidates.size } == returned && shelf.map { it.size } == eligible && screen.rows.size == 2)
            for (i in subjects.indices) {
                val line = lines[i]
                check(line.selected == null && line.needsChoice && line.quantities.all { it == 1 } &&
                    line.offers.map { it.skuId } == (0 until eligible[i]).map { "sku-$i-$it" } &&
                    line.optionLabels.dropLast(1).all { "₹48 each" in it } && "Price not shown by shop." in line.optionLabels.last())
                check(diagnostics[i].getInt("ELIGIBLE") == eligible[i] &&
                    diagnostics[i].keys().asSequence().filter { it != "ELIGIBLE" }.sumOf { diagnostics[i].getInt(it) } == returned[i]-eligible[i])
            }
        }
        for ((stage,ns) in samples) {
            check(ns.size == 3); ns.forEachIndexed { i,n -> stats.putLong("${stage}Us${i+1}",n/1000) }
            stats.putLong("${stage}MedianUs",ns.sorted()[1]/1000)
        }
        stats.putInt("returned",returned.sum()); stats.putInt("eligible",eligible.sum())
        stats.putInt("held",returned.sum()-eligible.sum()); stats.putInt("automaticSelections",0)
        InstrumentationRegistry.getInstrumentation().sendStatus(0,stats)
    }

    private fun frozen(): GroceryIntentPreparation {
        val bytes = GZIPInputStream(Base64.decode(compressed, Base64.NO_WRAP).inputStream()).use { it.readBytes() }
        check(bytes.size == 3574 && sha(bytes) == "8d56a800dc688297d023cf61310f76b0a6e5ad9cce59e987e30899be418697a7")
        check(sha(source.toByteArray()) == "f815e4c91db316ea40db9ee2e29f1a58dc99d485ddeb0c8ccf648dbe2e6c870d")
        val p = GroceryIntentInterpretedReview.parse(bytes.toString(Charsets.UTF_8), source).prepareOrRequestEdit()
        check(p.auditedBasket != null && auditedIntentBasketMatches(p.items, source, p.auditedBasket) &&
            p.items.map { it.rawText } == listOf("Ek dozen kele", "500 g dahi", "250 g sabudana") &&
            p.items.map { it.quantity } == listOf(Quantity.Count(12), Quantity.Weight(500), Quantity.Weight(250)) &&
            p.items.map { it.auditedIntent()?.role } == roles && p.items.all { it.auditedIntent()?.packAtom == null } &&
            p.items.map(::swiggyRecommendationQuery) == queries && p.items.map { it.strictMatchPhrase } == strict &&
            p.unresolvedText.isEmpty() && p.itemReviewConcerns.isEmpty())
        return p
    }

    private fun wire(p: GroceryIntentPreparation, id: String): SwiggyMcpClient.RecommendationBatchWire {
        val q = p.items.map(::swiggyRecommendationQuery)
        val s = p.items.map { it.strictMatchPhrase }
        val ingredients = p.items.map { it.ingredientProvenance }
        val expected = mapOf("addressId" to id, "queries" to queries, "strictMatchPhrases" to strict,
            "ingredientPredicates" to List(3) { emptyList<Any>() }, "includeMerchandiseEvidence" to true,
            "auditedPhysicalTotals" to listOf(null, mapOf("amount" to 500, "unit" to "g"), mapOf("amount" to 250, "unit" to "g")))
        val projection = SwiggyMcpClient.recommendationBatchFields(id, q, s, ingredients, p.items, GroceryIntentProvider.GEMINI)
        check(projection.body == expected) // Includes absence of any seller, exclusion, or other added property.
        return SwiggyMcpClient.RecommendationBatchWire(projection)
    }

    @Test fun frozenProjectionOffline() { wire(frozen(), "synthetic-address") }

    private fun quiet(c: Context) {
        var active = true
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            active = Stage.values().any { it != Stage.DESTROYED && monitor.getActivitiesInStage(it).isNotEmpty() }
        }
        check(!active && !SwiggyCartMutationGuard.isInFlight() && !SwiggyPendingCartStore(c).isPending() &&
            !SwiggyCheckoutStore(c).isPending())
    }

    // Gold tests a chosen offer; it never participates in search, filtering or selection. A richer listing is unknown.
    private fun literalIdentity(i: Int, c: RecommendationCandidate): Boolean {
        if (c.catalogueIngredientsInvalid || c.catalogueBrandUncertain) return false
        val evidence = c.catalogueIngredients ?: return false
        val brand = c.catalogueBrand?.takeIf { it.spinId == c.spinId && it.skuId == c.skuId && it.source == "search_variation" }
        fun name(raw: String): Boolean {
            val normal = raw.trim().lowercase(Locale.ROOT)
            return normal in labels[i] || (brand != null && normal.removePrefix(brand.name.lowercase(Locale.ROOT) + " ") in labels[i])
        }
        val titles = evidence.titlesFor(c.spinId, c.skuId).orEmpty()
        val display = c.variant?.let { c.label.removeSuffix(" · " + it) } ?: c.label
        val fields = evidence.fieldsFor(c.spinId, c.skuId).orEmpty() + listOfNotNull(c.variant, c.subtitle)
        return titles.isNotEmpty() && titles.all(::name) && name(display) &&
            fields.all { name(it) || groceryPackMeasurePattern.matches(it.trim()) }
    }

    @Test fun onceAtApprovedMatchingHome() = runOnceAtApprovedMatchingHome(teaDal = false)
    @Test fun v56SpentTeaDalStockOnceAtApprovedMatchingHome() = runOnceAtApprovedMatchingHome(teaDal = true)
    @Test fun v57PriceShapeStockOnceAtApprovedMatchingHome() = runOnceAtApprovedMatchingHome(teaDal = false, shapeOnly = true)

    private fun runOnceAtApprovedMatchingHome(teaDal: Boolean, shapeOnly: Boolean = false) {
        check(!teaDal || !shapeOnly)
        val args = InstrumentationRegistry.getArguments()
        val flag = if (shapeOnly) "betaV57PriceShapeStockOnce" else if (teaDal) teaFlag else "betaFrozenGeminiStockOnce"
        val confirm = if (shapeOnly) "betaV57PriceShapeConfirm" else if (teaDal) teaConfirm else "betaFrozenGeminiStockConfirm"
        val ack = if (shapeOnly) "v57-tag-cart-checkout-off-same-installation-same-approved-home-shape-only"
            else if (teaDal) teaAck else "bq6-02-private-gates-off-same-installation-stock-only"
        assumeTrue(args.getString(flag) == "true")
        val keys = setOf(flag, confirm, "betaMatchingHomePreview", "betaPreviewSalt", "betaPreviewAnchors") +
            if (shapeOnly) setOf("betaV57VerifiedRevision") else emptySet()
        check(args.keySet().filter { it.startsWith("beta", true) }.toSet() == keys &&
            args.getString(confirm) == ack &&
            args.getString("betaMatchingHomePreview") == "true")
        // The tag can move. This must come from the operator's current exact Cloud readback, never from the tag URL.
        if (shapeOnly) check(args.getString("betaV57VerifiedRevision") == shapeRevision)
        val c = InstrumentationRegistry.getInstrumentation().targetContext
        check(BuildConfig.DEBUG && BuildConfig.BETA_INTENT_INTERPRETED_ENABLED && !BuildConfig.BETA_INTENT_PUBLIC_OPENAI_ENABLED &&
            !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED && c.packageName == "live.betaapp.android" &&
            !AppConfig.isLocalBackend && AppConfig.backendBaseUrl == base && AppConfig.backendApiKey.isNotBlank())
        val salt = args.getString("betaPreviewSalt").orEmpty()
        val anchors = args.getString("betaPreviewAnchors").orEmpty()
        val groups = anchors.split(':').map { it.split('.') }
        check(Regex("[a-f0-9]{32}").matches(salt) && anchors.length <= 800 && groups.size == 3 &&
            groups.all { it.size in 1..4 && it.all(Regex("[a-f0-9]{64}")::matches) } && groups.flatten().distinct().size == groups.flatten().size)
        val prior = "nov11-ordinary-first-matching-home-nov11-pantry-four-v1-nov11-pantry-four-v1"
        val priorFile = c.getFileStreamPath(prior + "-catalogue.json")
        check(c.getFileStreamPath(prior + "-spent.lock").isFile && priorFile.isFile && priorFile.length() in 1L..65536L)
        val old = JSONObject(priorFile.readText())
        check(old.opt("caseId") == "nov11-pantry-four-v1" && old.opt("uniqueFlatBlockMatchVerified") == true &&
            old.opt("protectedAppStateUnchanged") == true && old.opt("cartAuthority") == false && old.opt("outcome") == "FROZEN_SOURCE_NOT_PROVEN")
        if (shapeOnly) {
            val previous = "nov11-v56-spent-tea-dal-stock-observation"
            val saved = c.getFileStreamPath("$previous.json")
            check(c.getFileStreamPath("$previous.spent").isFile && saved.isFile && saved.length() in 1L..65536L)
            val v56 = JSONObject(saved.readText())
            check(v56.opt("caseId") == "spent-tea-dal-v56-diagnostic" && v56.opt("uniqueFlatBlockMatchVerified") == true &&
                v56.opt("protectedAppStateUnchanged") == true && v56.opt("cartAuthority") == false &&
                v56.opt("outcome") == "COMPLETE" && v56.opt("requestCount") == 3)
        }
        val p = if (shapeOnly) null else if (teaDal) frozenTea() else frozen()
        fun projected(id: String) = if (shapeOnly) shapeWire(id) else if (teaDal) teaWire(requireNotNull(p),id) else wire(requireNotNull(p),id)
        projected("preflight-address")
        quiet(c)
        val address = GroceryAddressIsolationOnceTest()
        val token = runCatching { address.existingToken(c) }.getOrNull() ?: error("Existing QA installation required")
        val helper = GroceryIntentCatalogReadOnlyTest()
        val log = mutableListOf<Pair<String,String>>()
        fun protected() = listOf(File(c.applicationInfo.dataDir, "shared_prefs"), c.noBackupFilesDir)
            .flatMap { it.walkTopDown().filter(File::isFile).map { f -> f.absolutePath to sha(f.readBytes()) }.toList() }.toMap()
        val before = protected()
        val statuses = mutableListOf<Int>()
        val client = helper.client(base, log, 120, routes.toSet(), 3).newBuilder().addNetworkInterceptor { chain ->
            check(log == routes.take(log.size)); quiet(c)
            if (teaDal || shapeOnly) check(statuses.size + 1 == log.size && log.last() == (chain.request().method to chain.request().url.encodedPath) &&
                protected() == before && runCatching { address.existingToken(c) == token }.getOrDefault(false))
            chain.proceed(chain.request()).also { if (teaDal || shapeOnly) statuses.add(it.code) }
        }.build()
        val prefix = if (shapeOnly) "nov11-v57-besan-oil-price-shape" else if (teaDal) "nov11-v56-spent-tea-dal-stock-observation" else "nov11-bq6-02-gemini-first-wire-stock-v1"
        val receipt = c.getFileStreamPath(prefix + ".json")
        check(!receipt.exists() && c.getFileStreamPath(prefix + ".spent").createNewFile()) { "Already spent; do not retry" }
        val out = JSONObject().put("caseId",if (shapeOnly) "v57-besan-oil-price-shape" else if (teaDal) "spent-tea-dal-v56-diagnostic" else "bq6-02").put("wholeBasketQualified",false).put("modelCalls",0)
            .put("cartAuthority",false).put("uiReviewObserved",false)
        if (teaDal || shapeOnly) {
            check(receipt.createNewFile())
            receipt.outputStream().use { it.write(out.put("outcome","STARTED").toString().toByteArray()); it.fd.sync() }
        }
        var stage = "STATUS"
        try {
            fun get(i: Int) = helper.requestJson(client,base,token,routes[i].first,routes[i].second)
            check(SwiggyMcpClient.parseStatus(get(0)).state == SwiggyMcpClient.ConnectionState.READY)
            stage = "ADDRESS"
            val raw = get(1)
            val home = address.ownerApprovedHomes(raw, SwiggyMcpClient.parseAddressesResponse(raw), salt, anchors,
                uniqueMatchingHomePreview = true).single()
            out.put("uniqueFlatBlockMatchVerified",true)
            stage = "SHELF"
            val w = projected(home.id)
            val body = helper.requestJson(client,base,token,"POST",routes.last().second,postWire=w)
            val rows = SwiggyMcpClient.reconcileCatalogueVetoes(w.parse(body))
            if (shapeOnly) {
                check(log == routes && statuses.size == 3)
                stage = "SHAPE"
                out.put("rows", shapeCounts(body,rows))
                quiet(c)
                stage = "COMPLETE"
                return
            }
            requireNotNull(p)
            check(areSwiggyRecommendationsOrdered(rows,if (teaDal) teaQueries else queries) && log == routes)
            stage = "MATCH"
            val items = p.items.mapIndexed { i, item -> assessSwiggyIntentQuantity(item, rows[i]) }
            if (teaDal) {
                // Observe the quantities/offer receipts the app can verify. No SKU, label, amount or address leaves memory.
                val observations = items.mapIndexed { i, item ->
                    val row = rows[i]
                    val usable = swiggyUsableCandidates(item,row,Int.MAX_VALUE)
                    val chosen = swiggyAutomaticPackChoice(item,usable,row.suggested)?.takeIf { c ->
                        !c.skuId.isNullOrBlank() && usable.count { it == c } == 1 &&
                            row.candidates.count { it.spinId == c.spinId && it.skuId == c.skuId } == 1 }
                    val exact = chosen?.let { resolveSwiggyCartQuantity(item,it) as? SwiggyCartQuantityResolution.Exact }
                    val priced = chosen?.let { it.catalogueUnitPrice?.belongsTo(it) == true } == true
                    JSONObject().put("offers",row.candidates.size).put("eligible",usable.size)
                        .put("decisionStages",previewCandidateDecisionStages(item,row))
                        .put("offeredUnitPrices",row.candidates.count { it.catalogueUnitPrice?.belongsTo(it) == true })
                        .put("automaticSelectionAvailable",chosen != null).put("selectedQuantityProven",exact != null)
                        .put("selectedUnitPriceProven",priced).put("selectedLinePriceProven",exact != null && priced)
                }
                out.put("rows",JSONArray(observations))
                quiet(c)
                stage = "COMPLETE"
                return
            }
            val choices = mutableMapOf<Int,RecommendationCandidate>()
            val observations = JSONArray()
            items.forEachIndexed { i, item ->
                val row = rows[i]
                val usable = swiggyUsableCandidates(item,row,Int.MAX_VALUE)
                val shown = usable.take(SWIGGY_MAX_CANDIDATES)
                val needsChoice = usable.size > 1 && swiggyAutomaticPackChoice(item,usable,row.suggested) == null
                val chosen = if (shown.isEmpty() || needsChoice) null else swiggyDefaultSuggestion(item,shown,row.suggested)
                val current = chosen?.takeIf { offer -> !offer.skuId.isNullOrBlank() && shown.count { it == offer } == 1 &&
                    row.candidates.count { it.spinId == offer.spinId && it.skuId == offer.skuId } == 1 }
                val units = current?.let { (resolveSwiggyCartQuantity(item,it) as? SwiggyCartQuantityResolution.Exact)?.cartUnits }
                val amount = if (units == null || current == null) false else if (i == 0)
                    swiggyCatalogueSourcePieceCount(current)?.toLong()?.times(units) == 12L
                else swiggyCatalogueSourcePhysicalMeasure(current, defaultVariant=true)?.let { m ->
                    m.dimension == GroceryPackDimension.WEIGHT && (m.baseValue * units.toBigDecimal()).compareTo((if(i==1) 500 else 250).toBigDecimal()) == 0
                } == true
                val identity = current != null && literalIdentity(i,current)
                val priced = current != null && current.catalogueUnitPrice?.belongsTo(current) == true
                if (current != null && units != null) choices[i] = current
                observations.put(JSONObject().put("offers",row.candidates.size).put("eligible",usable.size)
                    .put("offeredUnitPrices",row.candidates.count { it.catalogueUnitPrice?.belongsTo(it) == true })
                    .put("needsChoice",needsChoice).put("selectedCurrent",current != null).put("selectedIdentityProven",identity)
                    .put("selectedQuantityProven",amount).put("selectedUnitPriceProven",priced)
                    .put("selectedExactFeasible",identity && amount).put("selectedLinePriceProven",identity && amount && priced))
            }
            val request = SwiggyCartReviewRequest.build(items,choices,emptySet(),p.auditedBasket)
            val expected = items.indices.mapNotNull { i -> choices[i]?.let { swiggyPreviewItemFromParsedItem(it,items[i]) } }
            out.put("rows",observations).put("localWholeRequestMatched",choices.size == 3 && expected.size == 3 &&
                request != null && request.quantityProposals.isEmpty() && request.requestedItems == expected)
            quiet(c)
            stage = "COMPLETE"
        } catch (_: Exception) { throw AssertionError("Frozen stock continuation held: " + stage) }
        finally {
            val unchanged = runCatching { protected() == before }.getOrDefault(false)
            out.put("outcome",stage).put("requestCount",log.size).put("protectedAppStateUnchanged",unchanged)
            if (teaDal || shapeOnly) out.put("httpStatuses",JSONArray(statuses)) else check(receipt.createNewFile())
            receipt.writeText(out.toString())
            check(unchanged) { "Protected state changed" }
        }
    }
}

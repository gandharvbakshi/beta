package com.example.beta

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Owner-opted one-product preview; no personal rows/IDs written to disk or returned. */
@RunWith(AndroidJUnit4::class)
class SwiggyCurdPreferencePreviewTest {
    private fun rows(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { a?.optJSONObject(it) }
    private fun words(s: String) = s.lowercase().replace(Regex("[^a-z0-9.]+"), " ").trim()
    private fun text(o: JSONObject) = listOf("name", "itemName", "displayName", "productName", "title",
        "variant", "variantName", "quantityDescription", "packSize", "brandName", "label")
        .mapNotNull { o.opt(it) as? String }.joinToString(" ")
    private fun brand(s: String) = when {
        Regex("""\bmilky\s*mist\b""").containsMatchIn(words(s)) -> "milky_mist"
        Regex("""\bakshayakalpa\b""").containsMatchIn(words(s)) -> "akshayakalpa"
        else -> "other_or_unknown"
    }
    private fun target(s: String): Boolean {
        val w = words(s)
        return brand(w) == "milky_mist" && Regex("""\bcurd\b""").containsMatchIn(w) &&
            Regex("""\b(?:1(?:\.0+)?\s*k(?:ilo)?g(?:ram)?s?|1000\s*(?:g|gm|gram)s?)\b""").containsMatchIn(w) &&
            !Regex("""\b(?:pack of|combo|flavou?red|sweetened|[2-9]\s*x)\b""").containsMatchIn(w)
    }
    @Test fun oneReadOnlyHomeCurdPreview() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("curdPreviewOnce") == "yes")
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val base = AppConfig.backendBaseUrl.trimEnd('/')
        val service = "beta-backend-staging-kvuem5t7mq-el.a.run.app"
        require(base in setOf("https://$service", "https://basket-review-qa---$service"))
        val scope = GroceryAddressIsolationOnceTest()
        val token = scope.existingToken(ctx)
        val io = GroceryIntentCatalogReadOnlyTest()
        val routes = setOf("GET" to "/swiggy/status", "GET" to "/swiggy/addresses", "GET" to "/swiggy/orders",
            "POST" to "/swiggy/recommendations/batch")
        val calls = mutableListOf<Pair<String,String>>()
        val client = io.client(base, calls, 60, routes, routes.size)
        val out = Bundle()
        fun get(path: String) = io.requestJson(client, base, token, "GET", "/swiggy/$path")
        fun data(raw: String): JSONObject = JSONObject(raw).let { it.optJSONObject("data") ?: it }
        var stage = "status"
        try {
            out.putString("previewHost", if (base.contains("basket-review-qa")) "private" else "public")
            val state = SwiggyMcpClient.parseStatus(get("status")).state
            out.putString("connection",state.name)
            check(state == SwiggyMcpClient.ConnectionState.READY) { "reconnect_required" }
            stage = "approved_home"
            val saved = get("addresses")
            val home = scope.ownerApprovedHomes(saved, SwiggyMcpClient.parseAddressesResponse(saved),
                args.getString("salt").orEmpty(), args.getString("anchors").orEmpty(),
                uniqueMatchingHomePreview=true).single()
            stage = "history"
            val history = rows(data(get("orders")).getJSONArray("orders")).take(10)
            val items = history.map { rows(it.optJSONArray("items")).map(::text) }
            out.putInt("ordersRead",items.size)
            out.putInt("curdOrders",items.count { lines -> lines.any { Regex("""\bcurd\b""").containsMatchIn(words(it)) } })
            out.putInt("targetOrders",items.count { lines -> lines.any(::target) })
            out.putInt("brandCurdOrders",items.count { lines -> lines.any { brand(it)=="milky_mist" && "curd" in words(it).split(" ") } })
            stage = "curd_preview"
            val item = prepareSwiggyMcpItems("curd") { null }.single()
            val query = swiggyCatalogueLookup(item)
            check(query.first.equals("curd",true))
            val wire = SwiggyMcpClient.recommendationBatchWire(home.id, listOf(query.first), listOf(query.second),
                listOf(null), standardPhysicalEvidence = true)
            val raw = io.requestJson(client, base, token, "POST", "/swiggy/recommendations/batch", postWire=wire)
            val result = data(raw).getJSONArray("results").getJSONObject(0)
            val offers = rows(result.getJSONArray("candidates"))
            val first = result.optJSONObject("suggested")
            out.putInt("offers",offers.size)
            out.putString("firstBrand",first?.let { brand(text(it)) } ?: "no_suggestion")
            out.putBoolean("targetSuggested",first?.let { target(text(it)) } == true)
            out.putInt("targetRank",offers.indexOfFirst { target(text(it)) } + 1)
            out.putBoolean("targetFirstSearchBacked",first?.optJSONArray("sources")?.let { a ->
                (0 until a.length()).any { a.optString(it)=="search" } } == true && first.let { target(text(it)) })
            val suggestion = SwiggyMcpClient.parseRecommendationBatch(data(raw).toString()).single()
            val usable = suggestion.candidates.filter { isSwiggyCandidateAllowed(item,it) && isSwiggyCandidateCountCompatible(item,it) }
            out.putBoolean("targetIsAppDefaultAmongCompatible",usable.isNotEmpty() &&
                target(swiggyDefaultSuggestion(item,usable,suggestion.suggested).label))
            stage = "complete"
        } finally {
            out.putString("previewStage",stage)
            inst.sendStatus(0,out)
        }
    }
}

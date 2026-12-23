package com.example.beta

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A single opted-in HTTP-to-production-decoder development probe, not UI/cart qualification.
 * It deliberately does not exercise the async app client or treat held rows as usable. */
@RunWith(AndroidJUnit4::class)
class SwiggyHostedBasketReviewTest {
    private val base = "https://basket-review-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
    private val routes = listOf("GET" to "/swiggy/status", "GET" to "/swiggy/addresses",
        "POST" to "/swiggy/basket/review")
    private val nov23Pass = "bound-preview-v80-nov23"
    private val nov23Clauses = listOf("1 litre sunflower oil", "1 litre apple juice")

    private fun permitRoute(index: Int, route: Pair<String, String>) = routes.getOrNull(index) == route

    @Test fun routeOrderAndBudgetAreReadOnly() {
        routes.forEachIndexed { index, route -> assertTrue(permitRoute(index, route)) }
        for (index in -1..4) {
            assertFalse(permitRoute(index, "GET" to "/swiggy/cart/snapshot"))
            assertFalse(permitRoute(index, "POST" to "/swiggy/cart/apply"))
            assertFalse(permitRoute(index, "POST" to "/swiggy/checkout"))
        }
        assertFalse(permitRoute(0, routes[2]))
        assertFalse(permitRoute(1, routes[0]))
        assertFalse(permitRoute(3, routes[2]))
    }

    @Test fun onePrivateHostedBasketRoundTripWhenOptedIn() =
        runOnce(GroceryIntentPreferences.Mode.OPENAI, "nov17-hosted-basket-roundtrip")

    @Test fun onePrivateHostedGeminiBasketRoundTripWhenOptedIn() =
        runOnce(GroceryIntentPreferences.Mode.GEMINI, "nov17-hosted-basket-roundtrip-gemini")

    @Test fun onePrivateHostedDeepSeekBasketRoundTripWhenOptedIn() =
        runOnce(GroceryIntentPreferences.Mode.DEEPSEEK, "nov17-hosted-basket-roundtrip-deepseek")

    @Test fun onePricedDiagnosticsGeminiBasketWhenOptedIn() =
        runOnce(GroceryIntentPreferences.Mode.GEMINI, "nov17-priced-diagnostics-gemini", "priced-diagnostics-v77")

    @Test fun onePricedDiagnosticsDeepSeekBasketWhenOptedIn() =
        runOnce(GroceryIntentPreferences.Mode.DEEPSEEK, "nov17-priced-diagnostics-deepseek", "priced-diagnostics-v77")

    @Test fun oneRuntimeLiteGeminiShortBasketWhenOptedIn() =
        runOnce(GroceryIntentPreferences.Mode.GEMINI, "nov17-runtime-lite-short", "runtime-lite-v78",
            expectedRows = 3)

    @Test fun onePrivateV79BasicOpenAiBasketWhenOptedIn() =
        runOnce(GroceryIntentPreferences.Mode.OPENAI, "nov21-v79-basic-openai-once", "basic-v79",
            instruction = "500 g toor dal, 1 kg iodized salt, and 200 g salted butter.", expectedRows = 3,
            verifyBasicV79 = true)

    @Test fun privateV80StatusOnlyWhenOptedIn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaHostedBasketStatusOnly") == "true")
        assumeTrue(args.getString("betaHostedBasketPass") == nov23Pass)
        val inst = InstrumentationRegistry.getInstrumentation()
        val start = SystemClock.elapsedRealtime()
        val scalar = JSONObject().put("pass", nov23Pass).put("outcome", "CONFIG_FAILED")
            .put("httpStatus", 0)
        val requestLog = mutableListOf<Pair<String, String>>()
        val networkCount = AtomicInteger()
        try {
            val ctx = inst.targetContext
            require(args.getString("betaIntentBaseUrl") == null && args.getString("betaHostedBasketRoundTripOnce") != "true" &&
                ctx.packageName == "live.betaapp.android" &&
                !AppConfig.isLocalBackend && AppConfig.backendBaseUrl == base && AppConfig.backendApiKey.isNotBlank())
            scalar.put("outcome", "EXISTING_IDENTITY_UNAVAILABLE")
            val token = GroceryAddressIsolationOnceTest().existingToken(ctx)
            val helper = GroceryIntentCatalogReadOnlyTest()
            val statusRoute = routes.first()
            val client = helper.client(base, requestLog, 15, setOf(statusRoute), 1).newBuilder()
                .addNetworkInterceptor { chain ->
                    check((chain.request().method to chain.request().url.encodedPath) == statusRoute &&
                        networkCount.compareAndSet(0, 1))
                    chain.proceed(chain.request()).also { scalar.put("httpStatus", it.code) }
                }.build()
            try {
                scalar.put("outcome", "NETWORK_FAILED")
                val body = helper.requestJson(client, base, token, statusRoute.first, statusRoute.second)
                scalar.put("outcome", "STATUS_PARSE_FAILED")
                val root = JsonParser(body).parseStrict() as? JsonValue.Obj ?: error("Invalid status object")
                check(listOf("state", "status", "connectionState", "connection_state").any {
                    (root.members[it] as? JsonValue.Str)?.value?.trim()?.uppercase(Locale.ROOT) in
                        setOf("READY", "CONNECTED", "ACTIVE", "DISCONNECTED", "RECONNECT_REQUIRED")
                } || listOf("ready", "isReady", "connected", "isConnected").any { root.members[it] is JsonValue.Bool })
                val state = SwiggyMcpClient.parseStatus(body).state
                check(requestLog == listOf(statusRoute) && networkCount.get() == 1)
                scalar.put("statusState", state.name)
                    .put("outcome", if (state == SwiggyMcpClient.ConnectionState.READY) "READY" else "NOT_READY")
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        } catch (_: Exception) {
            if (scalar.getString("outcome") == "NETWORK_FAILED" && scalar.getInt("httpStatus") != 0) {
                scalar.put("outcome", if (scalar.getInt("httpStatus") in 200..299) "STATUS_READ_FAILED" else "STATUS_HTTP_FAILED")
            }
        } finally {
            scalar.put("requestCount", networkCount.get()).put("elapsedMs", SystemClock.elapsedRealtime() - start)
            inst.sendStatus(0, Bundle().apply { putString("basket_status", scalar.toString()) })
        }
        assertEquals("Private status preflight did not reach READY; inspect scalar outcome", "READY", scalar.getString("outcome"))
    }

    @Test fun onePrivateV80BoundOpenAiBasketWhenOptedIn() =
        runOnce(GroceryIntentPreferences.Mode.OPENAI, "nov23-v80-bound-openai-once", nov23Pass,
            instruction = "1 litre sunflower oil and 1 litre apple juice.", expectedRows = 2)

    @Test fun oneRuntimeLiteGeminiBasketWhenOptedIn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaHostedBasketRoundTripOnce") == "true")
        assumeTrue(args.getString("betaHostedBasketProvider") ==
            GroceryIntentPreferences.Mode.GEMINI.name.lowercase(Locale.ROOT))
        assumeTrue((args.getString("betaHostedBasketPass") ?: "transport-v76") == "runtime-lite-v78")
        val cases = mapOf(
            "long_a" to Triple("nov17-runtime-lite-long_a",
                "56da53665570db98db965f897642e261eb099a5eb3c9a329e036cd98a734cff3", 15),
            "long_f" to Triple("nov17-runtime-lite-long_f",
                "658583d8ae8ff022478cbaee2941b41b61712430f0698c4b8f8ef5126f018316", 20)
        )
        val caseName = args.getString("betaHostedBasketCase") ?: error("Rejected basket case")
        val (evidenceName, pinnedHash, rows) = cases[caseName] ?: error("Rejected basket case")
        val encoded = args.getString("betaHostedBasketInstructionB64")
        require(encoded != null && encoded.length in 1..12000) { "Rejected basket instruction" }
        require(encoded.length % 4 == 0 && Regex("[A-Za-z0-9+/]+={0,2}").matches(encoded)) {
            "Rejected basket instruction"
        }
        val bytes = try {
            Base64.getDecoder().decode(encoded)
        } catch (rejected: IllegalArgumentException) {
            error("Rejected basket instruction")
        }
        require(Base64.getEncoder().encodeToString(bytes) == encoded) { "Rejected basket instruction" }
        val instruction = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (rejected: CharacterCodingException) {
            error("Rejected basket instruction")
        }
        val actualHash = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
        require(actualHash == pinnedHash) { "Rejected basket instruction" }
        runOnce(GroceryIntentPreferences.Mode.GEMINI, evidenceName, "runtime-lite-v78", instruction, rows)
    }

    private fun runOnce(mode: GroceryIntentPreferences.Mode, evidenceName: String, pass: String = "transport-v76",
        instruction: String = "one tetra pack milk, two dark chocolates, one ready-made butter popcorn",
        expectedRows: Int? = null, verifyBasicV79: Boolean = false) {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaHostedBasketRoundTripOnce") == "true")
        val providerName = mode.name.lowercase(Locale.ROOT)
        assumeTrue(args.getString("betaHostedBasketProvider") == providerName)
        assumeTrue((args.getString("betaHostedBasketPass") ?: "transport-v76") == pass)
        val verifyBoundV80 = pass == nov23Pass
        if (verifyBoundV80) {
            val digest = MessageDigest.getInstance("SHA-256").digest(instruction.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
            require(digest == "43e8c1d2d9c8beeeced221a58132ec1d88750bb3d183588073439daed8c18c24" &&
                args.getString("betaHostedBasketInstructionB64") == null && args.getString("betaHostedBasketCase") == null &&
                args.getString("betaHostedBasketStatusOnly") != "true")
        }
        if (verifyBasicV79) {
            val digest = MessageDigest.getInstance("SHA-256").digest(instruction.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
            require(digest == "3ad0e22ca729c7851862c0089c27331cd69e9d79a54612bc2a2088e9930e6168" &&
                args.getString("betaHostedBasketInstructionB64") == null && args.getString("betaHostedBasketCase") == null)
        }
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        require(args.getString("betaIntentBaseUrl") == null && ctx.packageName == "live.betaapp.android" &&
            !AppConfig.isLocalBackend && AppConfig.backendBaseUrl == base && AppConfig.backendApiKey.isNotBlank()) {
            "Private probe configuration unavailable"
        }
        val salt = args.getString("betaPreviewSalt").orEmpty()
        val anchors = args.getString("betaPreviewAnchors").orEmpty()
        require(Regex("[a-f0-9]{32}").matches(salt) && anchors.length in 1..800) { "Missing preview scope" }
        val isolation = GroceryAddressIsolationOnceTest()
        val token = runCatching { isolation.existingToken(ctx) }.getOrNull()
            ?: error("Existing QA identity unavailable")
        val output = File(ctx.filesDir, "$evidenceName-scalar.json")
        require(!output.exists() && File(ctx.filesDir, "$evidenceName-spent.lock").createNewFile()) {
            "Private probe already claimed; no retry"
        }
        val helper = GroceryIntentCatalogReadOnlyTest()
        val requests = mutableListOf<Pair<String, String>>()
        val step = AtomicInteger()
        val statusHttpCode = AtomicInteger()
        val client = helper.client(base, requests, 75, routes.toSet(), 3).newBuilder()
            .addNetworkInterceptor { chain ->
                val index = step.getAndIncrement()
                check(permitRoute(index, chain.request().method to chain.request().url.encodedPath)) {
                    "Private probe request sequence rejected"
                }
                chain.proceed(chain.request()).also { if (verifyBasicV79 && index == 0) statusHttpCode.set(it.code) }
            }.build()
        val start = SystemClock.elapsedRealtime()
        val scalar = JSONObject().put("provider", providerName).put("pass", pass)
            .put("outcome", "LOCAL_PRECONDITION").put("httpStatus", 0)
            .put("rowCount", -1).put("selectedCount", -1).put("choiceCount", -1).put("disclosureCount", -1)
            .put("complete", false).put("coverageClear", false).put("actionAllowed", false)
            .put("cartGuardClosed", false).put("appClientCallbackExercised", false)
        if (expectedRows != null) scalar.put("expectedRowCount", expectedRows)
        if (verifyBoundV80) scalar.put("boundRowCount", 0).put("selectedOnBoundRows", 0)
        if (verifyBasicV79) scalar.put("sourceBound", false).put("transportOk", false).put("statusReadComplete", false)
        var passed = false
        try {
            scalar.put("outcome", if (verifyBasicV79) "STATUS_READ_FAILED" else "STATUS_FAILED")
            val state = helper.requestJson(client, base, token, "GET", routes[0].second).let { text ->
                if (verifyBasicV79) scalar.put("statusReadComplete", true).put("outcome", "STATUS_PARSE_FAILED")
                SwiggyMcpClient.parseStatus(text).state.also { parsed ->
                    // parseStatus intentionally defaults malformed input to DISCONNECTED. Do not report that as a server state.
                    if (verifyBasicV79 && runCatching { JsonParser(text).parse() }.getOrNull() is JsonValue.Obj) {
                        scalar.put("statusState", parsed.name)
                        if (parsed != SwiggyMcpClient.ConnectionState.READY) scalar.put("outcome", "STATUS_NOT_READY")
                    }
                }
            }
            check(state == SwiggyMcpClient.ConnectionState.READY)
            scalar.put("outcome", "ADDRESS_FAILED")
            val raw = helper.requestJson(client, base, token, "GET", routes[1].second)
            val response = SwiggyMcpClient.parseAddressesResponse(raw)
            val home = isolation.ownerApprovedHomes(raw, response, salt, anchors,
                uniqueMatchingHomePreview = true).singleOrNull() ?: error("Preview address is not unique")
            val flight = SwiggyServerBasketFlight(1, 1,
                instruction, home.id,
                GroceryIntentSelection.Enabled(mode,
                    GroceryIntentContract.INTERPRETED, 1L), SystemClock.elapsedRealtime(),
                SwiggyBasketReview.SCOPED_CONTRACT, packetReadings = verifyBasicV79 || verifyBoundV80)
            scalar.put("outcome", "REVIEW_HTTP_FAILED")
            val body = helper.requestJson(client, base, token, "POST", routes[2].second,
                body = JSONObject(flight.requestPayload()))
            scalar.put("outcome", "DECODE_FAILED")
            val review = flight.decodeResponse(body) ?: error("Private review decode failed")
            scalar.put("outcome", "BINDING_FAILED")
            check(SwiggyServerBasketBinding.responseMatches(flight, review))
            if (verifyBasicV79) scalar.put("sourceBound", true)
            check(SwiggyServerBasketBinding.withinTtl(flight.sentAtElapsedRealtime, review.expiresInSeconds,
                SystemClock.elapsedRealtime()))
            check(!review.actionAllowed && SwiggyCartReviewRequest.buildServer(review) == null)
            check(requests == routes)
            if (verifyBasicV79) scalar.put("transportOk", true)
            scalar.put("rowCount", review.rows.size)
                .put("selectedCount", review.rows.count { it.selected != null })
                .put("choiceCount", review.rows.sumOf { it.choices.size }).put("disclosureCount", review.disclosures.size)
                .put("complete", review.complete).put("coverageClear", review.coverageClear).put("cartGuardClosed", true)
            val rowReasonCounts = JSONObject()
            listOf(
                "malformed_name", "needs_clarification", "search_unavailable", "search_timed_out",
                "search_budget_exhausted", "page_incomplete", "conflict", "held", "quantity_limit",
                "cart_relative", "cart_unsupported", "sku_conflict"
            ).forEach { key ->
                rowReasonCounts.put(key, review.rows.count { it.selected == null && it.reason == key })
            }
            scalar.put("rowReasonCounts", rowReasonCounts)
            if (expectedRows != null) {
                scalar.put("outcome", "CARDINALITY_FAILED")
                check(review.rows.size == expectedRows)
            }
            if (verifyBoundV80) {
                scalar.put("outcome", "ROW_SOURCE_BINDING_FAILED")
                val bound = review.rows.zip(nov23Clauses).filter { (row, clause) ->
                    row.source.text.removeSuffix(".") == clause
                }
                scalar.put("boundRowCount", bound.size)
                    .put("selectedOnBoundRows", bound.count { (row, _) -> row.selected != null })
                check(bound.size == nov23Clauses.size)
            }
            if (verifyBasicV79) {
                val selected = review.rows.mapNotNull { it.selected }
                val pricedUnits = selected.count { it.cartUnits in 1..it.maxUnits && it.unitPricePaise > 0 &&
                    it.linePricePaise == Math.multiplyExact(it.unitPricePaise, it.cartUnits.toLong()) }
                val subtotal = selected.fold(0L) { acc, offer -> Math.addExact(acc, offer.linePricePaise) }
                scalar.put("pricedQuantityRows", pricedUnits).put("selectedListingUnits", selected.sumOf { it.cartUnits })
                    .put("selectedSubtotalPaise", subtotal).put("receiptSubtotalMatches", subtotal == review.totalEstimatePaise)
                    .put("independentSkuVerified", false).put("outcome", "PRICE_QUANTITY_FAILED")
                check(pricedUnits == selected.size && subtotal == review.totalEstimatePaise)
                scalar.put("outcome", "BASIC_BASKET_INCOMPLETE")
                check(review.complete && review.coverageClear && selected.size == expectedRows)
            }
            scalar.put("outcome", "TRANSPORT_OK")
            passed = true
        } catch (failure: Exception) {
            val code = Regex("^Read-only intent catalogue HTTP ([0-9]{3});")
                .find(failure.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull() ?: 0
            scalar.put("httpStatus", code)
        } finally {
            if (verifyBasicV79) scalar.put("statusHttpCode", statusHttpCode.get())
            scalar.put("elapsedMs", SystemClock.elapsedRealtime() - start).put("requestCount", requests.size)
            try {
                check(output.createNewFile()) { "Private scalar output already exists" }
                output.writeText(scalar.toString())
                inst.sendStatus(0, Bundle().apply { putString("basket_transport", scalar.toString()) })
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
        assertTrue("Private hosted basket transport probe failed; inspect scalar outcome", passed)
    }
}

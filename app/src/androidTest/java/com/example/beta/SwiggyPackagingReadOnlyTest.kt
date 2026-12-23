package com.example.beta

import android.content.Context
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.beta.automation.InstructionParser
import com.example.beta.automation.ParsedItem
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Explicitly opted-in, read-only packaging diagnostic for the Swiggy Instamart MCP path.
 *
 * These probes only read saved addresses, may request synthetic discovery preview, and ask for
 * one recommendation batch. They never read or change the cart, check out, place an order,
 * apply a plan, or write addresses. Existing ranking artifacts are app-private; the v48 probe
 * stores scalar counts only.
 */
@RunWith(AndroidJUnit4::class)
class SwiggyPackagingReadOnlyTest {
    @Test fun freshLexicalPackRankDiagnosticWhenSeparatelyOptedIn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(FRESH_RANK_FLAG) == "true")
        require(!AppConfig.isLocalBackend && AppConfig.backendApiKey.isNotBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse("First attempt already consumed", context.getFileStreamPath(FRESH_RANK_FILE).exists())
        check(context.getFileStreamPath(FRESH_RANK_FILE).createNewFile()) { "First attempt already consumed" }
        val report = JSONObject().put("caseId", "fresh-lexical-pack-rank-v23").put("stage", "PREFLIGHT_PENDING")
            .put("attempt", 1).put("releaseScore", false).put("wholeBasketVerified", false)
        fun persist() = savePrivateArtifact(context, FRESH_RANK_FILE, report.toString(2))
        persist() // Consume before any authentication/preflight; failures never permit a retry.
        val token = SwiggyInstallationIdentity.installationToken(context)
        val calls = mutableListOf<String>()
        val expected = listOf("GET /swiggy/status", "GET /swiggy/addresses", "POST /swiggy/recommendations/batch")
        val client = okHttpClient(calls, expected.toSet(), maxRequests = 3)
        try {
            val status = fetchBody(client, "$CONTEXT_CANARY_BACKEND_URL/swiggy/status", token, "rank status", true)
            check(SwiggyMcpClient.parseStatus(status).state == SwiggyMcpClient.ConnectionState.READY)
            report.put("stage", "ADDRESS_PENDING"); persist()
            val addresses = SwiggyMcpClient.parseAddressesResponse(fetchBody(client,
                "$CONTEXT_CANARY_BACKEND_URL/swiggy/addresses", token, "rank addresses", true))
            val address = resolveRememberedSwiggyAddress(context, addresses.addresses).address
            require(address.id.isNotBlank())
            report.put("stage", "CATALOGUE_PENDING"); persist()
            val wire = SwiggyMcpClient.recommendationBatchWire(address.id, FRESH_RANK_QUERIES, FRESH_RANK_QUERIES, listOf(null, null))
            val results = wire.parse(postBody(client, "$CONTEXT_CANARY_BACKEND_URL/swiggy/recommendations/batch",
                token, wire.body, "rank catalogue", true, wire))
            assertResponseAlignment(results, FRESH_RANK_QUERIES)
            report.put("rows", JSONArray().apply { results.forEachIndexed { i, result ->
                val item = ParsedItem(FRESH_RANK_QUERIES[i], FRESH_RANK_QUERIES[i], strictMatchPhrase = FRESH_RANK_QUERIES[i])
                put(JSONObject().put("row", i + 1).put("candidateCount", result.candidates.size)
                    .put("requiresConfirmation", result.requiresConfirmation).put("emptyDisposition", result.emptyCatalogueDisposition)
                    .put("ordinals", JSONArray().apply { result.candidates.forEachIndexed { n, c ->
                        put(JSONObject().put("rank", n + 1).put("androidIdentityAllowed", isSwiggyCandidateAllowed(item, c))
                            .put("validSkuBoundRawQuantityFields", c.catalogueQuantity != null && c.catalogueQuantityIssue() == null))
                    } }))
            } }).put("stage", "COMPLETE").put("skuCorrectnessVerified", false).put("packCorrectnessVerified", false)
            assertEquals(expected, calls)
        } catch (_: Exception) { report.put("stage", "HELD"); throw AssertionError("Fixed read-only rank diagnostic held")
        } finally { report.put("httpCalls", calls.size); persist() }
    }

    @Test fun freshLexicalPackRankContractIsFixedAndNarrowOffline() {
        assertEquals(2, FRESH_RANK_QUERIES.size)
        assertEquals(2, FRESH_RANK_QUERIES.distinct().size)
        assertRequestAlignment(buildRecommendationBody("synthetic", FRESH_RANK_QUERIES, FRESH_RANK_QUERIES),
            FRESH_RANK_QUERIES, FRESH_RANK_QUERIES)
    }

    @Test fun displayOnlyPhysicalSizeCannotBuildOnInstalledAppWithoutNetwork() {
        val source = "500 ml lactose free milk"
        val draft = GroceryIntentItem("lactose free milk", null, "unspecified", 500.toBigDecimal(), "ml",
            emptyList(), emptyList(), source, false)
        val requested = GroceryIntentDraft("grocery-intent-v1", true, source, listOf(draft), false)
            .prepareForReview().items.single()
        val display = SwiggyMcpClient.RecommendationCandidate("probe", "Lactose Free Milk · 500 ml", variant = "500 ml", skuId = "one")
        val bound = display.copy(catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "probe", "one",
            CatalogueQuantityFields(packSize = "0.5 L")))
        fun review(c: SwiggyMcpClient.RecommendationCandidate) = SwiggyCartReviewRequest.build(listOf(
            assessSwiggyIntentQuantity(requested, SwiggyMcpClient.Recommendations(listOf(c)))), mapOf(0 to c), emptySet())
        assertTrue(review(display) == null)
        assertEquals(1, review(bound)?.requestedItems?.single()?.quantity)
        assertTrue(review(bound.copy(subtitle = "Contains lactose")) == null)
    }

    @Test fun spatialSpecificationsStayInTheirOriginalRowWithoutNetwork() {
        for (source in listOf("a 10 m ribbon", "दस मीटर cotton tape", "4 sq ft shelf liner")) {
            val text = "2 apples, $source, 500 g rice"
            val items = prepareSwiggyMcpItems(text) { null }
            assertEquals(3, items.size)
            assertEquals(source, items[1].rawText)
            assertTrue(items[1].quantitySignal != null && items[1].unprovenIdentityScope)
            assertEquals(com.example.beta.automation.Quantity.Default, items[1].quantity)
            assertEquals(com.example.beta.automation.Quantity.Count(2), items[0].quantity)
            assertEquals(com.example.beta.automation.Quantity.Weight(500), items[2].quantity)
            assertTrue(swiggyMcpItemValidationMessage(text, items) != null)
        }
    }

    @Test fun privateDiscoveryReadsOnlyOriginalSyntheticRowsWhenOptedIn() {
        val provider = InstrumentationRegistry.getArguments().getString("privateDiscoveryProvider")
        assumeTrue(provider in setOf("gemini", "deepseek", "openai"))
        require(BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
            AppConfig.backendBaseUrl == "https://units-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app")
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val requested = listOf("one 200 g dishwash bar", "two 250 ml handwash bottles")
        val src = "Please get ${requested.joinToString(" and ")}."
        check(ctx.getFileStreamPath("discovery-nov10-v1-$provider.attempt").createNewFile()) { "Private check already consumed" }
        val endpoint = "/swiggy/intent/discovery-preview"
        val calls = mutableListOf<String>()
        val client = okHttpClient(calls, setOf("POST $endpoint"), maxRequests = 1)
        val data = postBody(client, AppConfig.backendBaseUrl + endpoint, SwiggyInstallationIdentity.installationToken(ctx),
            JSONObject().put("instruction", src).put("provider", provider).toString(), "private_discovery", coarseErrorsOnly = true)
        val root = JSONObject(data)
        assertEquals(setOf("contract_version", "segments"), root.keys().asSequence().toSet())
        assertEquals("grocery-discovery-preview-v1", root.getString("contract_version"))
        val segments = root.getJSONArray("segments")
        val productQuotes = mutableListOf<String>()
        var cursor = 0
        for (n in 0 until segments.length()) {
            val segment = segments.getJSONObject(n)
            assertEquals(setOf("start_utf16", "end_utf16", "query", "kind"), segment.keys().asSequence().toSet())
            assertEquals(cursor, segment.getInt("start_utf16"))
            val end = segment.getInt("end_utf16")
            check(end > cursor && end <= src.length)
            if (segment.getString("kind") == "product") {
                assertTrue(segment.getString("query").isNotBlank())
                productQuotes.add(src.substring(cursor, end))
            } else {
                assertEquals("context", segment.getString("kind"))
                assertEquals("", segment.getString("query"))
            }
            cursor = end
        }
        assertEquals(src.length, cursor)
        assertEquals(requested.size, productQuotes.size)
        assertTrue(requested.zip(productQuotes).all { (original, observed) -> original in observed })
        assertEquals(listOf("POST $endpoint"), calls)
    }

    @Test fun privateDiscoveryStockProbeV48WhenOptedIn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(SCOPED_GOODS_V48_FLAG) == "true")
        require(BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
            !AppConfig.isLocalBackend && AppConfig.backendApiKey.isNotBlank() &&
            AppConfig.backendBaseUrl == PRIVATE_DISCOVERY_BACKEND_URL &&
            args.getString("betaIntentBaseUrl") == null && args.getString("betaMatchingHomePreview") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        require(context.packageName == "live.betaapp.android")
        val addressHelper = GroceryAddressIsolationOnceTest()
        val salt = args.getString("betaPreviewSalt").orEmpty()
        val anchors = args.getString("betaPreviewAnchors").orEmpty()
        require(Regex("[a-f0-9]{32}").matches(salt) && anchors.isNotBlank())
        require(!SwiggyPendingCartStore(context).isPending() && !SwiggyCheckoutStore(context).isPending() &&
            !SwiggyCartMutationGuard.isInFlight()) { "Pending user action must be reviewed first" }

        val spent = context.getFileStreamPath(SCOPED_GOODS_V48_SPENT_FILE)
        val reportFile = context.getFileStreamPath(SCOPED_GOODS_V48_REPORT_FILE)
        require(!reportFile.exists() && spent.createNewFile()) { "Private probe already consumed; do not retry" }
        val report = JSONObject().put("outcome", "PREFLIGHT_FAILED")
        fun persist() = savePrivateArtifact(context, SCOPED_GOODS_V48_REPORT_FILE, report.toString(2))
        persist()

        val instruction = "Please add one 1 kg bag of Sona masoori rice and one 1 kg salt pack."
        val expectedLines = listOf("one 1 kg bag of Sona masoori rice", "one 1 kg salt pack")
        val discoveryPath = "/swiggy/intent/discovery-preview"
        val addressPath = "/swiggy/addresses"
        val batchPath = "/swiggy/recommendations/batch"
        val routes = listOf("GET" to addressPath, "POST" to discoveryPath, "POST" to batchPath)
        val calls = mutableListOf<Pair<String, String>>()
        val helper = GroceryIntentCatalogReadOnlyTest()
        val token = runCatching { addressHelper.existingToken(context) }.getOrNull()
            ?: error("Existing installation identity unavailable")
        val client = helper.client(PRIVATE_DISCOVERY_BACKEND_URL, calls, 90, routes.toSet(), maxRequests = 3)
            .newBuilder().addNetworkInterceptor { chain ->
                require(routes.getOrNull(calls.lastIndex) ==
                    (chain.request().method to chain.request().url.encodedPath)) {
                    "Private probe route order changed"
                }
                chain.proceed(chain.request())
            }.build()
        var stage = "ADDRESS_READ_FAILED"
        try {
            val addressRaw = helper.requestJson(client, PRIVATE_DISCOVERY_BACKEND_URL, token, "GET", addressPath)
            val addressResponse = SwiggyMcpClient.parseAddressesResponse(addressRaw)
            val homes = addressHelper.ownerApprovedHomes(addressRaw, addressResponse, salt, anchors,
                uniqueMatchingHomePreview = true)
            require(homes.size == 1) { "Owner-approved matching Home is not unique" }
            val home = homes.single()

            stage = "DISCOVERY_FAILED"
            val discoveryBody = JSONObject().put("instruction", instruction).put("provider", "gemini")
            val discoveryRaw = helper.requestJson(client, PRIVATE_DISCOVERY_BACKEND_URL, token, "POST", discoveryPath,
                body = discoveryBody)
            val discovery = JSONObject(discoveryRaw)
            require(discovery.keys().asSequence().toSet() == setOf("contract_version", "segments") &&
                discovery.getString("contract_version") == "grocery-discovery-preview-v1") {
                "Unexpected discovery response contract"
            }
            val segments = discovery.getJSONArray("segments")
            val productRows = mutableListOf<Pair<String, String>>()
            val contextRows = mutableListOf<String>()
            var cursor = 0
            for (index in 0 until segments.length()) {
                val segment = segments.getJSONObject(index)
                require(segment.keys().asSequence().toSet() == setOf("start_utf16", "end_utf16", "query", "kind"))
                val start = segment.getInt("start_utf16")
                val end = segment.getInt("end_utf16")
                require(start == cursor && end > start && end <= instruction.length)
                val sourceText = instruction.substring(start, end)
                when (segment.getString("kind")) {
                    "product" -> {
                        val query = segment.getString("query")
                        require(query.isNotBlank())
                        productRows += sourceText to query
                    }
                    "context" -> {
                        require(segment.getString("query").isEmpty())
                        contextRows += sourceText.trim().lowercase(Locale.ROOT).trimEnd('.', ',', ';')
                    }
                    else -> error("Unclear discovery segment")
                }
                cursor = end
            }
            require(cursor == instruction.length && productRows.map { it.first } == expectedLines &&
                contextRows.all { it in setOf("", "please add", "and") }) {
                "Discovery did not bind exactly the two original synthetic rows"
            }

            val queries = productRows.map { it.second }
            require(queries.size == 2 && queries.all(String::isNotBlank) && queries.distinct().size == 2)

            stage = "STOCK_READ_FAILED"
            // Search authority only. Neither the generated query nor a source fragment is a cart item.
            val wire = SwiggyMcpClient.recommendationBatchWire(home.id, queries, List(queries.size) { null },
                List(queries.size) { null })
            val rawBatch = helper.requestJson(client, PRIVATE_DISCOVERY_BACKEND_URL, token, "POST", batchPath,
                postWire = wire)
            val parsedResults = wire.parse(rawBatch)
            assertResponseAlignment(parsedResults, queries)
            val rawResults = JSONObject(rawBatch).getJSONArray("results")
            require(rawResults.length() == expectedLines.size)
            val rowReports = JSONArray()
            parsedResults.forEachIndexed { index, result ->
                val rawCandidates = rawResults.getJSONObject(index).getJSONArray("candidates")
                require(rawCandidates.length() == result.candidates.size)
                var pricedCount = 0
                for (candidateIndex in 0 until rawCandidates.length()) {
                    val price = rawCandidates.getJSONObject(candidateIndex).opt("price") as? Number
                    if (price != null && price.toDouble().isFinite() && price.toDouble() > 0.0) pricedCount++
                }
                // String observations only: even matching tokens/weight cannot establish kind or cart units.
                val tokens = if (index == 0) listOf("sona", "rice") else listOf("salt")
                val identityCount = result.candidates.count { c ->
                    val titleWords = Regex("[a-z]+").findAll(c.label.lowercase(Locale.ROOT)).map { it.value }.toSet()
                    tokens.all { it in titleWords }
                }
                val packCount = result.candidates.count { c ->
                    c.catalogueQuantityFields().orEmpty().any { (_, v) ->
                        Regex("""(?i)^1\s*kg(?:\s+(?:bag|pack|pouch|packet))?$""").matches(v.trim())
                    }
                }
                rowReports.put(JSONObject().put("syntheticRow", index + 1)
                    .put("candidateCount", result.candidates.size).put("pricedCount", pricedCount)
                    .put("literalIdentityMatchCount", identityCount).put("packEvidenceMatchCount", packCount)
                    .put("category", if (result.candidates.isEmpty()) "valid_empty_results" else "read_completed"))
            }
            report.put("rows", rowReports)
                .put("outcome", if (parsedResults.any { it.candidates.isEmpty() })
                    "VALID_EMPTY_RESULTS" else "READ_COMPLETED_NONEMPTY")
            assertEquals(routes, calls)
            stage = "COMPLETE"
        } catch (_: Exception) {
            report.put("outcome", stage)
            throw AssertionError("Private discovery stock probe held at a coarse diagnostic stage")
        } finally {
            if (report.optString("outcome") == "PREFLIGHT_FAILED") report.put("outcome", stage)
            persist()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
        assertEquals(routes, calls)
    }

    @Test fun privateShelfPreviewPhysicalSmokeV49WhenOptedIn() {
        runPrivateShelfPreviewPhysicalSmokeV49(
            flag = SHELF_PREVIEW_V49_FLAG,
            spentFile = SHELF_PREVIEW_V49_SPENT_FILE,
            reportFileName = SHELF_PREVIEW_V49_REPORT_FILE,
            instruction = "Dinner ke liye ek 500 g pack thick poha, do 100 g packets cumin seeds aur ek 500 g besan pack add kar dena.",
            expectedRows = listOf("ek 500 g pack thick poha", "do 100 g packets cumin seeds", "ek 500 g besan pack"),
        )
    }

    @Test fun privateShelfPreviewToorDalSingleRowV49WhenOptedIn() {
        runPrivateShelfPreviewPhysicalSmokeV49(
            flag = SHELF_PREVIEW_TOOR_DAL_V49_FLAG,
            spentFile = SHELF_PREVIEW_TOOR_DAL_V49_SPENT_FILE,
            reportFileName = SHELF_PREVIEW_TOOR_DAL_V49_REPORT_FILE,
            instruction = "one 500 g packet of toor dal",
            expectedRows = listOf("one 500 g packet of toor dal"),
        )
    }

    @Test fun privateShelfPackPreviewV50WhenOptedIn() {
        val source = "two packets of toor dal, 500 g each"
        runPrivateShelfPreviewPhysicalSmokeV49("privateShelfPackV50", "nov10-private-shelf-pack-v50.spent",
            "nov10-private-shelf-pack-v50.json", source, listOf(source), listOf(ExpectedPack(2.0, "count", 500.0)))
    }

    private data class ExpectedPack(val quantity: Double, val unit: String, val eachGrams: Double? = null)

    @Test fun privateShelfPackTargetsV51WhenOptedIn() {
        val phrases = listOf("2 packs of chana dal, 500 g each", "3 individual limes")
        runPrivateShelfPreviewPhysicalSmokeV49("privateShelfTargetsV51", "nov10-private-shelf-targets-v51.spent",
            "nov10-private-shelf-targets-v51.json", phrases.joinToString("\n"), phrases,
            listOf(ExpectedPack(2.0, "count", 500.0), ExpectedPack(3.0, "piece")))
    }

    @Test fun privateShelfScalarSmokeV52WhenOptedIn() {
        val rows = listOf("2 packs of masoor dal, 500 g each", "3 individual lemons")
        runPrivateShelfPreviewPhysicalSmokeV49("privateShelfScalarV52", "nov11-shelf-scalar-smoke-v52.spent",
            "nov11-shelf-scalar-smoke-v52.json", rows.joinToString("\n"), rows,
            listOf(ExpectedPack(2.0, "count", 500.0), ExpectedPack(3.0, "piece")), checkRequestedScalars = true)
    }

    private fun runPrivateShelfPreviewPhysicalSmokeV49(
        flag: String,
        spentFile: String,
        reportFileName: String,
        instruction: String,
        expectedRows: List<String>,
        expectedPacks: List<ExpectedPack> = emptyList(),
        checkRequestedScalars: Boolean = false,
    ) {
        val packView = expectedPacks.isNotEmpty()
        require(!packView || expectedPacks.size == expectedRows.size)
        require(!checkRequestedScalars || packView)
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString(flag) == "true")
        require(BuildConfig.DEBUG && !BuildConfig.BETA_SWIGGY_CHECKOUT_ENABLED &&
            !AppConfig.isLocalBackend && AppConfig.backendApiKey.isNotBlank() &&
            AppConfig.backendBaseUrl == PRIVATE_DISCOVERY_BACKEND_URL &&
            args.getString("betaIntentBaseUrl") == null && args.getString("betaMatchingHomePreview") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        require(context.packageName == "live.betaapp.android")
        val addressHelper = GroceryAddressIsolationOnceTest()
        val salt = args.getString("betaPreviewSalt").orEmpty()
        val anchors = args.getString("betaPreviewAnchors").orEmpty()
        require(Regex("[a-f0-9]{32}").matches(salt) && anchors.isNotBlank())
        require(!SwiggyPendingCartStore(context).isPending() && !SwiggyCheckoutStore(context).isPending() &&
            !SwiggyCartMutationGuard.isInFlight()) { "Pending user action must be reviewed first" }

        val spent = context.getFileStreamPath(spentFile)
        val reportFile = context.getFileStreamPath(reportFileName)
        require(!reportFile.exists() && spent.createNewFile()) { "Private shelf-preview smoke already consumed; do not retry" }
        val report = JSONObject().put("outcome", "PREFLIGHT_FAILED").put("releaseScore", false)
            .put("cartMutation", false).put("quantityVerified", false).put("skuCorrectnessVerified", false)
            .put("usableBasket", false).put("modelObserverEvidenceOnly", true)
        fun persist() = savePrivateArtifact(context, reportFileName, report.toString(2))
        fun phase(value: String) {
            if (checkRequestedScalars) { report.put("phase", value); persist() }
        }
        persist()

        val addressPath = "/swiggy/addresses"
        val previewPath = ShelfPreviewTransport.PATH
        val routes = listOf("GET" to addressPath, "POST" to previewPath)
        val calls = mutableListOf<Pair<String, String>>()
        val helper = GroceryIntentCatalogReadOnlyTest()
        var stage = "ADDRESS_READ_FAILED"
        val client = helper.client(PRIVATE_DISCOVERY_BACKEND_URL, calls, 90, routes.toSet(), maxRequests = 2)
            .newBuilder().addNetworkInterceptor { chain ->
                require(routes.getOrNull(calls.lastIndex) ==
                    (chain.request().method to chain.request().url.encodedPath)) {
                    "Private smoke route order changed"
                }
                chain.proceed(chain.request())
            }.build()
        fun request(method: String, path: String, token: String, body: String? = null): String {
            val builder = Request.Builder().url(PRIVATE_DISCOVERY_BACKEND_URL + path)
                .header("x-beta-backend-key", AppConfig.backendApiKey)
                .header("x-beta-installation-token", token)
            if (method == "GET") builder.get() else {
                require(method == "POST" && body != null)
                builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
            }
            client.newCall(builder.build()).execute().use { response ->
                if (checkRequestedScalars) {
                    report.put(if (path == addressPath) "addressHttpStatus" else "previewHttpStatus", response.code)
                    persist()
                }
                require(response.isSuccessful) { "Private shelf-preview HTTP ${response.code}" }
                val source = requireNotNull(response.body).source()
                source.request(2_000_001L)
                require(source.buffer.size <= 2_000_000L) { "Private response exceeds bounded size" }
                return source.readUtf8().also { require(it.isNotBlank()) }
            }
        }
        try {
            phase("EXISTING_SESSION")
            val token = addressHelper.existingToken(context)
            phase("ADDRESS_HTTP")
            val addressRaw = request("GET", addressPath, token)
            phase("ADDRESS_PARSE")
            val addressResponse = SwiggyMcpClient.parseAddressesResponse(addressRaw)
            phase("UNIQUE_HOME")
            val homes = addressHelper.ownerApprovedHomes(addressRaw, addressResponse, salt, anchors,
                uniqueMatchingHomePreview = true)
            require(homes.size == 1) { "Owner-approved matching Home is not unique" }

            stage = "SHELF_PREVIEW_FAILED"
            phase("PREVIEW_REQUEST")
            val body = ShelfPreviewTransport.requestBody(
                ShelfPreviewTransport.Request(instruction, "gemini", homes.single().id, if (packView) "pack" else null)
            )
            phase("PREVIEW_HTTP")
            val raw = request("POST", previewPath, token, body)
            phase("PREVIEW_PARSE")
            val preview = if (packView) ShelfPreviewTransport.parsePack(raw, instruction) else ShelfPreviewTransport.parse(raw, instruction)
            phase("SOURCE_ROWS")
            val productSegments = preview.segments.filter { it.kind == "product" }
            require(productSegments.size == expectedRows.size) { "Synthetic product row count changed" }
            val cursorRows = productSegments.map { segment ->
                val quotedSource = instruction.substring(segment.startUtf16, segment.endUtf16)
                quotedSource
            }
            require(cursorRows == expectedRows) {
                "Synthetic source rows were not preserved"
            }
            phase("ROW_CHECKS")
            val rowReports = JSONArray()
            productSegments.forEachIndexed { index, segment ->
                val shelf = requireNotNull(segment.shelf)
                val observedSame = shelf.offers.count { it.kind == "same" && it.status == "observed" }
                val observedDifferent = shelf.offers.count { it.kind == "different" && it.status == "observed" }
                val observedUnknown = shelf.offers.count { it.kind == "unknown" && it.status == "observed" }
                val notObserved = shelf.offers.count { it.status == "not_observed" }
                val unverifiedOffer = shelf.offers.count { it.status == "unverified_offer" }
                val classifiedOfferCount = observedSame + observedDifferent + observedUnknown + notObserved + unverifiedOffer
                require(classifiedOfferCount == shelf.offers.size)
                if (shelf.candidateCount != null) require(classifiedOfferCount == shelf.candidateCount) {
                    "Shelf candidate count does not match status partition"
                }
                rowReports.put(JSONObject().put("row", index + 1)
                    .put("sourceStartUtf16", segment.startUtf16).put("sourceEndUtf16", segment.endUtf16)
                    .put("sourceLengthUtf16", segment.endUtf16 - segment.startUtf16)
                    .put("shelfStatus", shelf.status).put("candidateCount", shelf.candidateCount ?: JSONObject.NULL)
                    .put("offerCount", shelf.offers.size)
                    .put("observedSame", observedSame).put("observedDifferent", observedDifferent)
                    .put("observedUnknown", observedUnknown).put("notObserved", notObserved)
                    .put("unverifiedOffer", unverifiedOffer)
                    .put("hasObservedKind", observedSame + observedDifferent + observedUnknown > 0)
                    .also { if (packView) {
                        val requested = requireNotNull(segment.requested)
                        val exp = expectedPacks[index]
                        it.put("roleState", requested.state)
                            .put("expectedNumber", requested.quantity?.value == exp.quantity)
                            .put("expectedUnit", requested.quantity?.unit == exp.unit)
                            .put("expectedCount", requested.quantity?.let { q -> q.unit == exp.unit && q.value == exp.quantity } == true)
                            .put("expectedEach", if (exp.eachGrams == null) requested.perPack == null else
                                requested.perPack?.let { p -> p.unit == "g" && p.value == exp.eachGrams } == true)
                            .put("equalEdition", shelf.offers.count { o -> o.sizeRelation == "equal" })
                            .put("differentEdition", shelf.offers.count { o -> o.sizeRelation == "different" })
                            .put("unknownEdition", shelf.offers.count { o -> o.sizeRelation == "unknown" })
                    } })
            }
            val allCandidateRows = productSegments.all { segment ->
                segment.shelf?.let { it.status == "returned" && (it.candidateCount ?: 0) > 0 } == true
            }
            val allRowsHaveObservedKind = rowReports.length() == productSegments.size &&
                (0 until rowReports.length()).all { rowReports.getJSONObject(it).getBoolean("hasObservedKind") }
            report.put("rows", rowReports)
                .put("segmentCount", preview.segments.size)
                .put("productRowCount", productSegments.size)
                .put("contextSegmentCount", preview.segments.count { it.kind == "context" })
                .put("unclearSegmentCount", preview.segments.count { it.kind == "unclear" })
                .put("originalInstructionCoverageComplete", true)
                .put("allRowsReturnedCandidates", allCandidateRows)
                .put("allRowsHaveObservedKind", allRowsHaveObservedKind)
                .put("outcome", when {
                    allRowsHaveObservedKind -> "ALL_ROWS_HAVE_OBSERVED_KIND"
                    allCandidateRows -> "ALL_ROWS_HAVE_OFFERS_ONLY"
                    else -> "VALID_PARTIAL_OR_NONE"
                })
            if (checkRequestedScalars) {
                phase("ROW_SCALARS")
                val allExpected = (0 until rowReports.length()).all { i ->
                    val r = rowReports.getJSONObject(i)
                    r.getString("roleState") == "proposed" && r.getBoolean("expectedCount") && r.getBoolean("expectedEach")
                }
                report.put("allRequestedScalarsMatch", allExpected)
                require(allExpected) { "Synthetic quantity or per-pack evidence did not match its source row" }
                phase("ROUTE_CHECKS")
                require(calls == routes) { "Private smoke route count or order changed" }
            }
            assertEquals(routes, calls)
            stage = "COMPLETE"
            phase("COMPLETE")
        } catch (_: Exception) {
            report.put("outcome", stage)
            throw AssertionError("Private shelf-preview physical smoke held at a coarse diagnostic stage")
        } finally {
            if (report.optString("outcome") == "PREFLIGHT_FAILED") report.put("outcome", stage)
            report.put("httpCalls", calls.size)
            if (checkRequestedScalars) report.put("exactRoutesCompleted", calls == routes)
            persist()
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
        assertEquals(routes, calls)
    }

    @Test
    fun captureRememberedAddressForReadOnlyProbe() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(FLAG_NAME) == "true")
        assumeTrue(!AppConfig.isLocalBackend)
        assertTrue(
            "Hosted Swiggy backend key is required for the selected-address read-only probe",
            AppConfig.backendApiKey.isNotBlank(),
        )

        val backendBaseUrl = resolveAllowedBackendUrl(arguments.getString(BACKEND_URL_ARGUMENT))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse("Selected-address probe artifact already exists; refusing to overwrite it",
            context.getFileStreamPath(OUTPUT_REMEMBERED_ADDRESS_FILE).exists())
        val installationToken = SwiggyInstallationIdentity.installationToken(context)
        val requestLog = mutableListOf<String>()
        val client = okHttpClient(requestLog, setOf("GET /swiggy/addresses"))
        val addressBody = fetchBody(
            client = client,
            url = "$backendBaseUrl/swiggy/addresses",
            installationToken = installationToken,
            operationLabel = "saved addresses for read-only probe",
        )
        val addressResponse = SwiggyMcpClient.parseAddressesResponse(addressBody)
        val selectedAddress = resolveRememberedSwiggyAddress(context, addressResponse.addresses).address
        assertTrue("Expected a non-blank remembered saved Swiggy address", selectedAddress.id.isNotBlank())

        val report = JSONObject()
            .put("capturedAtMillis", System.currentTimeMillis())
            .put("installationId", opaqueInstallationId(installationToken))
            .put("selectedAddressId", selectedAddress.id)
        assertFalse("The selected-address probe attempted a mutation", requestLog.any(::isMutatingPath))
        assertEquals("The selected-address capture must issue only a fresh saved-address GET",
            listOf("GET /swiggy/addresses"), requestLog)
        savePrivateArtifact(context, OUTPUT_REMEMBERED_ADDRESS_FILE, report.toString(2))
    }

    @Test
    fun packagingProbeUsesFixedQueriesWithoutMutation() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(FLAG_NAME) == "true")
        assumeTrue(!AppConfig.isLocalBackend)
        assertTrue(
            "Hosted Swiggy backend key is required for the packaging read-only probe",
            AppConfig.backendApiKey.isNotBlank(),
        )

        val backendBaseUrl = resolveAllowedBackendUrl(arguments.getString(BACKEND_URL_ARGUMENT))
        val everyday = arguments.getString(EVERYDAY_ARGUMENT) == "true"
        val quantityFamily = arguments.getString(QUANTITY_FAMILY_ARGUMENT) == "true"
        val terminalPropertyFamily = arguments.getString(TERMINAL_PROPERTY_FAMILY_ARGUMENT) == "true"
        require(!(everyday && quantityFamily)) { "everyday and quantityFamily modes are mutually exclusive" }
        require(!terminalPropertyFamily || quantityFamily) {
            "terminalPropertyFamily requires quantityFamily=true"
        }
        require(!(everyday && terminalPropertyFamily)) {
            "terminalPropertyFamily is unavailable in everyday mode"
        }
        val probeItems = when {
            terminalPropertyFamily -> terminalPropertyFamilyProbeItems()
            quantityFamily -> quantityFamilyProbeItems()
            everyday -> everydayProbeItems()
            else -> FIXED_QUERIES.mapIndexed { index, query ->
                ParsedItem(
                    rawText = query,
                    query = query,
                    strictMatchPhrase = STRICT_MATCH_PHRASES[index],
                )
            }
        }
        val probeQueries = probeItems.map(::swiggyRecommendationQuery)
        val probeStrictMatchPhrases = probeItems.map { it.strictMatchPhrase }
        val probeRawCommands = if (everyday) EVERYDAY_RAW_COMMANDS else probeItems.map { it.rawText }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installationToken = SwiggyInstallationIdentity.installationToken(context)
        val requestLog = mutableListOf<String>()
        val client = okHttpClient(requestLog)

        val addressBody = fetchBody(
            client = client,
            url = "$backendBaseUrl/swiggy/addresses",
            installationToken = installationToken,
            operationLabel = "saved addresses",
        )
        val addressResponse = SwiggyMcpClient.parseAddressesResponse(addressBody)
        val selectedAddress = resolveRememberedSwiggyAddress(context, addressResponse.addresses).address
        assertTrue("Expected a non-blank last-used saved Swiggy address", selectedAddress.id.isNotBlank())

        val requestBody = buildRecommendationBody(
            addressId = selectedAddress.id,
            queries = probeQueries,
            strictMatchPhrases = probeStrictMatchPhrases,
        )
        assertRequestAlignment(requestBody, probeQueries, probeStrictMatchPhrases)
        val batchBody = postBody(
            client = client,
            url = "$backendBaseUrl/swiggy/recommendations/batch",
            installationToken = installationToken,
            body = requestBody,
            operationLabel = "packaging recommendations",
        )
        val recommendations = SwiggyMcpClient.parseRecommendationBatch(batchBody)
        assertResponseAlignment(recommendations, probeQueries)

        val observations = JSONArray()
        var candidateCountTotal = 0
        var matchedAndroidIdentityCountTotal = 0
        recommendations.forEachIndexed { index, result ->
            val item = probeItems[index]
            val matchedAndroidIdentityCount = result.candidates.count { candidate ->
                isSwiggyCandidateAllowed(item, candidate)
            }
            candidateCountTotal += result.candidates.size
            matchedAndroidIdentityCountTotal += matchedAndroidIdentityCount
            val countCompatibleCandidates = result.candidates.count { candidate ->
                isSwiggyCandidateCountCompatible(item, candidate)
            }
            val quantityDiagnostics = if (quantityFamily) JSONArray().apply {
                val assessed = assessSwiggyIntentQuantity(item, SwiggyMcpClient.Recommendations(result.candidates))
                result.candidates.forEachIndexed { candidateIndex, candidate ->
                    val resolution = resolveSwiggyCartQuantity(assessed, candidate)
                    val row = JSONObject()
                        .put("candidateIndex", candidateIndex + 1)
                        .put("resolution", when (resolution) {
                            is SwiggyCartQuantityResolution.Exact -> "exact"
                            is SwiggyCartQuantityResolution.RetailProposal -> "retail_proposal"
                            is SwiggyCartQuantityResolution.Held -> "held"
                        })
                    if (resolution is SwiggyCartQuantityResolution.Held) {
                        row.put("reason", resolution.reason)
                    }
                    put(row)
                }
            } else null
            val observation = JSONObject()
                .put("index", index + 1)
                .put("query", if (quantityFamily) JSONObject.NULL else result.query ?: probeQueries[index])
                .put("strictMatchPhrase", if (quantityFamily) JSONObject.NULL else item.strictMatchPhrase ?: JSONObject.NULL)
                .put("candidateCount", result.candidates.size)
                .put("matchedAndroidIdentityCount", matchedAndroidIdentityCount)
            if (!quantityFamily) observation.put("candidates", JSONArray().apply {
                    result.candidates.forEach { candidate ->
                        put(
                            JSONObject()
                                .put("spinId", candidate.spinId)
                                .put("skuId", candidate.skuId ?: JSONObject.NULL)
                                .put("label", candidate.label)
                                .put("variant", candidate.variant ?: JSONObject.NULL)
                                .put("subtitle", candidate.subtitle ?: JSONObject.NULL)
                                .put("suggested", candidate.suggested),
                        )
                    }
                })
            if (quantityFamily) {
                observation.put("quantityResolutionDiagnostics", quantityDiagnostics)
            } else {
                observation.put("suggested", result.suggested?.let(::candidateJson) ?: JSONObject.NULL)
            }
            observation
                .put("warnings", JSONArray().apply {
                    if (result.requiresConfirmation) put("requiresConfirmation")
                    if (result.usualProductUnavailable) put("usualProductUnavailable")
                })
            if (everyday) {
                val usableCandidates = result.candidates.filter { candidate ->
                    isSwiggyCandidateAllowed(item, candidate) &&
                        isSwiggyCandidateCountCompatible(item, candidate)
                }
                val finalSuggestion = if (usableCandidates.isEmpty()) {
                    null
                } else {
                    swiggyDefaultSuggestion(item, usableCandidates, preferred = result.suggested)
                }
                observation
                    .put("rawCommand", probeRawCommands[index])
                    .put("requestedQuantity", item.quantity.toString())
                    .put("allowedIdentityCandidateCount", matchedAndroidIdentityCount)
                    .put("countCompatibleCandidateCount", countCompatibleCandidates)
                    .put("finalAcceptableCandidateCount", usableCandidates.size)
                    .put("rawProviderSuggested", result.suggested?.let(::candidateJson) ?: JSONObject.NULL)
                    .put("finalSuggestion", finalSuggestion?.let(::candidateJson) ?: JSONObject.NULL)
            }
            observations.put(observation)

            // Public logging is deliberately limited to indexed aggregate counts.
            Log.i(
                TAG,
                "SWIGGY_PACKAGING index=${index + 1} candidateCount=${result.candidates.size} " +
                    "matchedAndroidIdentityCount=$matchedAndroidIdentityCount",
            )
        }

        val outputFile = when {
            quantityFamily -> OUTPUT_QUANTITY_FAMILY_FILE
            everyday -> OUTPUT_EVERYDAY_FILE
            else -> OUTPUT_FILE
        }
        val outputRawFile = when {
            quantityFamily -> OUTPUT_QUANTITY_FAMILY_RAW_FILE
            everyday -> OUTPUT_EVERYDAY_RAW_FILE
            else -> OUTPUT_RAW_FILE
        }
        val report = JSONObject()
            .put("capturedAtMillis", System.currentTimeMillis())
            .put("installationId", opaqueInstallationId(installationToken))
            .put("selectedAddressId", selectedAddress.id)
            .put("queryCount", probeQueries.size)
            .put("observations", observations)
        savePrivateArtifact(context, outputFile, report.toString(2))
        // This is the full provider response, retained privately for schema/warning diagnosis.
        savePrivateArtifact(context, outputRawFile, batchBody)

        recommendations.forEachIndexed { index, result ->
            val item = probeItems[index]
            if (!quantityFamily) assertTrue(
                "An incompatible identity candidate survived at query ${index + 1}",
                result.candidates.all { isSwiggyCandidateAllowed(item, it) },
            )
            if (everyday) {
                val usableCandidates = result.candidates.filter { candidate ->
                    isSwiggyCandidateAllowed(item, candidate) &&
                        isSwiggyCandidateCountCompatible(item, candidate)
                }
                val finalSuggestion = if (usableCandidates.isEmpty()) {
                    null
                } else {
                    swiggyDefaultSuggestion(item, usableCandidates, preferred = result.suggested)
                }
                assertTrue(
                    "The Android final suggestion is not count-compatible at query ${index + 1}",
                    finalSuggestion == null || (
                        isSwiggyCandidateAllowed(item, finalSuggestion) &&
                            isSwiggyCandidateCountCompatible(item, finalSuggestion)
                        ),
                )
            }
            // Stock is live, so absence is normally diagnostic, not a test
            // failure. This opt-in gate requires today's reported product
            // families to match, but never requires an unavailable 500 ml SKU.
            if (!everyday && !quantityFamily && arguments.getString("requireReportedProductMatches") == "true" && index > 0) {
                assertTrue("No current compatible candidate at query ${index + 1}", result.candidates.isNotEmpty())
            }
        }

        Log.i(
            TAG,
            "SWIGGY_PACKAGING_SUMMARY queryCount=${probeQueries.size} " +
                "candidateCountTotal=$candidateCountTotal " +
                "matchedAndroidIdentityCountTotal=$matchedAndroidIdentityCountTotal",
        )

        assertFalse(
            "The packaging probe unexpectedly attempted a cart, checkout, payment, order, or address mutation",
            requestLog.any(::isMutatingPath),
        )
        assertEquals(
            "Expected only the saved-address read and one recommendation batch call",
            listOf("GET /swiggy/addresses", "POST /swiggy/recommendations/batch"),
            requestLog,
        )
    }

    private fun resolveAllowedBackendUrl(argument: String?): String {
        val configuredDefault = AppConfig.backendBaseUrl.trim().trimEnd('/')
        require(configuredDefault in ALLOWED_BACKEND_URLS) {
            "The packaging probe requires the expected hosted Cloud Run backend"
        }
        val requested = argument?.trim()?.trimEnd('/') ?: configuredDefault
        require(requested in ALLOWED_BACKEND_URLS) {
            "backendUrl must be the ordinary hosted backend or the approved same-project canary"
        }
        return requested
    }

    private fun buildRecommendationBody(
        addressId: String,
        queries: List<String>,
        strictMatchPhrases: List<String?>,
    ): String {
        return JSONObject()
            .put("addressId", addressId)
            .put("queries", JSONArray().apply { queries.forEach(::put) })
            .put(
                "strictMatchPhrases",
                JSONArray().apply {
                    strictMatchPhrases.forEach { put(it ?: JSONObject.NULL) }
                },
            )
            .toString()
    }

    private fun assertRequestAlignment(
        body: String,
        expectedQueries: List<String>,
        expectedStrictMatchPhrases: List<String?>,
    ) {
        val root = JSONObject(body)
        val queries = root.optJSONArray("queries")
        val strictMatchPhrases = root.optJSONArray("strictMatchPhrases")
        assertTrue("Recommendation request query list is missing or mis-sized", queries?.length() == expectedQueries.size)
        assertTrue(
            "Recommendation request strict-match list is missing or mis-sized",
            strictMatchPhrases?.length() == expectedStrictMatchPhrases.size,
        )
        for (index in expectedQueries.indices) {
            assertTrue("Recommendation request query alignment failed at index ${index + 1}", queries?.optString(index) == expectedQueries[index])
            val strict = strictMatchPhrases?.opt(index)
            val expected = expectedStrictMatchPhrases[index]
            assertTrue(
                "Recommendation request strict-match alignment failed at index ${index + 1}",
                if (expected == null) strict == JSONObject.NULL || strict == null else strict == expected,
            )
        }
    }

    private fun assertResponseAlignment(recommendations: List<SwiggyMcpClient.Recommendations>, queries: List<String>) {
        assertTrue(
            "Expected one recommendation result per probe query",
            recommendations.size == queries.size,
        )
        recommendations.forEachIndexed { index, result ->
            assertTrue(
                "Recommendation response query alignment failed at index ${index + 1}",
                result.query == queries[index],
            )
        }
    }

    private fun everydayProbeItems(): List<ParsedItem> {
        return EVERYDAY_RAW_COMMANDS.mapIndexed { index, command ->
            val parsed = InstructionParser.parse(command)
            assertEquals("Expected one ParsedItem for everyday command ${index + 1}", 1, parsed.size)
            parsed.single()
        }
    }

    private fun quantityFamilyProbeItems(): List<ParsedItem> = QUANTITY_FAMILY_RAW_COMMANDS.mapIndexed { index, command ->
        val parsed = InstructionParser.parse(command)
        assertEquals("Expected one ParsedItem for quantity-family input ${index + 1}", 1, parsed.size)
        parsed.single()
    }

    /** Synthetic V1-prepared inputs assessed against today's live catalogue, not live LLM output. */
    private fun terminalPropertyFamilyProbeItems(): List<ParsedItem> = TERMINAL_PROPERTY_CASES.map { (source, name, excluded) ->
        GroceryIntentDraft(
            contractVersion = "grocery-intent-v1",
            requiresReview = true,
            instruction = source,
            items = listOf(
                GroceryIntentItem(
                    name = name,
                    quantity = java.math.BigDecimal.ONE,
                    quantityUnit = "count",
                    packValue = null,
                    packUnit = "unspecified",
                    required = emptyList(),
                    excluded = listOf(excluded),
                    sourceText = source,
                    needsClarification = false,
                ),
            ),
            modelNeedsClarification = false,
        ).prepareForReview().items.single()
    }

    private fun candidateJson(candidate: SwiggyMcpClient.RecommendationCandidate): JSONObject {
        return JSONObject()
            .put("spinId", candidate.spinId)
            .put("skuId", candidate.skuId ?: JSONObject.NULL)
            .put("label", candidate.label)
            .put("variant", candidate.variant ?: JSONObject.NULL)
            .put("subtitle", candidate.subtitle ?: JSONObject.NULL)
            .put("suggested", candidate.suggested)
    }

    private fun savePrivateArtifact(context: Context, fileName: String, contents: String) {
        context.openFileOutput(fileName, Context.MODE_PRIVATE).use { output ->
            output.write(contents.toByteArray(Charsets.UTF_8))
        }
    }

    private fun opaqueInstallationId(token: String): String {
        val digestInput = "beta-installation-v1\u0000".toByteArray(Charsets.UTF_8) + decodeBase64Url(token)
        return MessageDigest.getInstance("SHA-256")
            .digest(digestInput)
            .joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun decodeBase64Url(value: String): ByteArray {
        return android.util.Base64.decode(
            value,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
        )
    }

    private fun fetchBody(
        client: OkHttpClient,
        url: String,
        installationToken: String,
        operationLabel: String,
        coarseErrorsOnly: Boolean = false,
    ): String {
        val request = Request.Builder()
            .url(url)
            .header("x-beta-backend-key", AppConfig.backendApiKey)
            .header("x-beta-installation-token", installationToken)
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                logHttpError(operationLabel, response.code, if (coarseErrorsOnly) "{}" else body)
            }
            assertTrue(
                "Expected a successful GET for $operationLabel, got HTTP ${response.code} reason=${safeReason(if (coarseErrorsOnly) "{}" else body)}",
                response.isSuccessful,
            )
            assertTrue("Expected a non-empty JSON response for $operationLabel", body.isNotBlank())
            return body
        }
    }

    private fun postBody(
        client: OkHttpClient,
        url: String,
        installationToken: String,
        body: String,
        operationLabel: String,
        coarseErrorsOnly: Boolean = false,
        postWire: SwiggyMcpClient.ProfiledPost? = null,
    ): String {
        val request = Request.Builder()
            .url(url)
            .header("x-beta-backend-key", AppConfig.backendApiKey)
            .header("x-beta-installation-token", installationToken)
            .apply { if (postWire != null) postWire.applyTo(this) else post(body.toRequestBody(JSON_MEDIA_TYPE)) }
            .build()

        client.newCall(request).execute().use { response ->
            val responseBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                logHttpError(operationLabel, response.code, if (coarseErrorsOnly) "{}" else responseBody)
            }
            assertTrue(
                "Expected a successful POST for $operationLabel, got HTTP ${response.code} reason=${safeReason(if (coarseErrorsOnly) "{}" else responseBody)}",
                response.isSuccessful,
            )
            assertTrue("Expected a non-empty JSON response for $operationLabel", responseBody.isNotBlank())
            return responseBody
        }
    }

    private fun logHttpError(operationLabel: String, code: Int, body: String) {
        Log.e(TAG, "SWIGGY_PACKAGING_HTTP_ERROR operation=$operationLabel code=$code reason=${safeReason(body)}")
    }

    private fun safeReason(body: String): String {
        val raw = runCatching {
            val root = JSONObject(body)
            val detail = root.optJSONObject("detail")
            detail?.optString("reason")?.takeIf { it.isNotBlank() }
                ?: root.optString("reason").takeIf { it.isNotBlank() }
        }.getOrNull().orEmpty()
        return raw.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9_:-]"), "_")
            .take(64)
            .ifBlank { "unknown" }
    }

    private fun okHttpClient(
        requestLog: MutableList<String>,
        allowedRequests: Set<String> = ALLOWED_REQUESTS,
        maxRequests: Int = Int.MAX_VALUE,
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val request = chain.request()
                val signature = "${request.method.uppercase(Locale.US)} ${request.url.encodedPath}"
                check(signature in allowedRequests) {
                    "Unexpected network request route or method"
                }
                check(requestLog.size < maxRequests) { "Read-only request cap exceeded" }
                requestLog += signature
                chain.proceed(request)
            })
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
    }

    private fun isMutatingPath(request: String): Boolean {
        val signature = request.substringAfter(' ', request)
        return signature != "/swiggy/addresses" &&
            signature != "/swiggy/recommendations/batch" ||
            request.startsWith("POST /swiggy/cart/") ||
            request.contains("/checkout", ignoreCase = true) ||
            request.contains("/payment", ignoreCase = true) ||
            request.contains("/order", ignoreCase = true) ||
            request.contains("/address/", ignoreCase = true)
    }

    private companion object {
        const val SCOPED_GOODS_V48_FLAG = "privateDiscoveryStockProbeV48"
        const val SCOPED_GOODS_V48_SPENT_FILE = "nov10-private-discovery-stock-probe-v48.spent"
        const val SCOPED_GOODS_V48_REPORT_FILE = "nov10-private-discovery-stock-probe-v48.json"
        const val PRIVATE_DISCOVERY_BACKEND_URL = "https://units-qa---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        const val SHELF_PREVIEW_V49_FLAG = "privateShelfPreviewPhysicalSmokeV49"
        const val SHELF_PREVIEW_V49_SPENT_FILE = "nov10-private-shelf-preview-v49.spent"
        const val SHELF_PREVIEW_V49_REPORT_FILE = "nov10-private-shelf-preview-v49.json"
        const val SHELF_PREVIEW_TOOR_DAL_V49_FLAG = "privateShelfPreviewToorDalSingleRowV49"
        const val SHELF_PREVIEW_TOOR_DAL_V49_SPENT_FILE = "nov10-private-shelf-preview-toor-dal-v49.spent"
        const val SHELF_PREVIEW_TOOR_DAL_V49_REPORT_FILE = "nov10-private-shelf-preview-toor-dal-v49.json"
        const val FRESH_RANK_FLAG = "swiggyFreshLexicalPackRankReadOnly"
        const val FRESH_RANK_FILE = "swiggy-fresh-lexical-pack-rank-v23-first-attempt.json"
        const val CONTEXT_CANARY_BACKEND_URL = "https://context-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        val FRESH_RANK_QUERIES = listOf("100 g decaffeinated instant coffee jar", "750 ml glass cleaner spray bottle")
        const val FLAG_NAME = "swiggyPackagingProbe"
        const val BACKEND_URL_ARGUMENT = "backendUrl"
        const val EVERYDAY_ARGUMENT = "everyday"
        const val QUANTITY_FAMILY_ARGUMENT = "quantityFamily"
        const val TERMINAL_PROPERTY_FAMILY_ARGUMENT = "terminalPropertyFamily"
        const val DEFAULT_BACKEND_URL = "https://beta-backend-staging-kvuem5t7mq-el.a.run.app"
        const val CANARY_BACKEND_URL = "https://forms-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        const val OUTPUT_FILE = "swiggy-packaging-read-only-observations.json"
        const val OUTPUT_RAW_FILE = "swiggy-packaging-read-only-recommendations.json"
        const val OUTPUT_EVERYDAY_FILE = "swiggy-packaging-read-only-everyday-observations.json"
        const val OUTPUT_EVERYDAY_RAW_FILE = "swiggy-packaging-read-only-everyday-recommendations.json"
        const val OUTPUT_QUANTITY_FAMILY_FILE = "swiggy-packaging-read-only-quantity-family-observations.json"
        const val OUTPUT_QUANTITY_FAMILY_RAW_FILE = "swiggy-packaging-read-only-quantity-family-recommendations.json"
        const val OUTPUT_REMEMBERED_ADDRESS_FILE = "swiggy-selected-address-readonly-observations.json"
        const val TAG = "BetaAgent"
        val ALLOWED_BACKEND_URLS = setOf(DEFAULT_BACKEND_URL, CANARY_BACKEND_URL, CONTEXT_CANARY_BACKEND_URL)
        val ALLOWED_REQUESTS = setOf("GET /swiggy/addresses", "POST /swiggy/recommendations/batch")
        val FIXED_QUERIES = listOf(
            "500 ml milk tetra pack",
            "milk tetra pack",
            "popcorn butter ready made",
            "butter popcorn ready to eat",
            "dark chocolate",
            "potato chips",
            "keenwaa",
            "sesame paste",
        )
        val STRICT_MATCH_PHRASES = listOf<String?>(
            "500 ml milk tetra pack",
            null,
            null,
            null,
            null,
            null,
            null,
            null,
        )
        val EVERYDAY_RAW_COMMANDS = listOf(
            "Order one samosa",
            "Order one tetra pack milk",
            "I want one lean milk",
            "One milk with less cream",
            "sugar-free ready-made tea",
            "tea without sugar",
            "sugar free",
            "tea no added sugar",
            "one butter popcorn ready made",
            "two dark chocolate",
        )
        val QUANTITY_FAMILY_RAW_COMMANDS = listOf(
            "1 carton of toned milk",
            "500 grams tomatoes",
            "2 bars of bathing soap",
        )
        val TERMINAL_PROPERTY_CASES = listOf(
            Triple("one carton milk, not frozen", "milk", "frozen"),
            Triple("one bag peas, not dried", "peas", "dried"),
            Triple("one bottle juice, not frozen", "juice", "frozen"),
        )
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaTypeOrNull()
    }
}

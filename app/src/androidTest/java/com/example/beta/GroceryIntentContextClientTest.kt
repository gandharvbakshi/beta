package com.example.beta

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class GroceryIntentContextClientTest {
    @Test
    fun contextPreparationRequestUsesNegotiatedContextContractAndOnlySharedCapabilities() {
        val instruction = "if available, 2 milk"
        val wire = SwiggyMcpClient.intentPreparationWire(
            instruction, GroceryIntentProvider.GEMINI, GroceryIntentContract.CONTEXT,
        )
        val body = JSONObject(wire.body)
        assertEquals(instruction, body.getString("instruction"))
        assertEquals("gemini", body.getString("provider"))
        assertEquals(GROCERY_INTENT_CONTEXT_CONTRACT, body.getString("contract_version"))
        assertTrue(body.getBoolean("supports_source_piece_counts"))
        assertTrue(body.getBoolean("supports_generic_container_offers"))
        assertEquals(5, body.length())
        val originalBuilder = Request.Builder().url("https://example.invalid/swiggy/intent")
            .header("X-Existing", "preserved")
        val original = originalBuilder.build()
        val applied = wire.applyTo(original.newBuilder()).build()
        assertEquals("preserved", originalBuilder.build().header("X-Existing"))
        assertNull(applied.header("X-Beta-Intent-Profile"))
        assertNull(applied.header("X-Beta-Catalog-Profile"))
    }

    @Test
    fun intentPreparationWireProfilesOnlyV1AndPreservesExplicitProviderBodies() {
        val instruction = "some exact instruction"
        listOf(GroceryIntentProvider.GEMINI, GroceryIntentProvider.DEEPSEEK, GroceryIntentProvider.OPENAI)
            .forEach { provider ->
                val wire = SwiggyMcpClient.intentPreparationWire(
                    instruction, provider, GroceryIntentContract.V1,
                )
                val body = JSONObject(wire.body)
                assertEquals(instruction, body.getString("instruction"))
                assertEquals(provider.requestValue, body.getString("provider"))
                assertEquals(setOf("instruction", "provider"), body.keys().asSequence().toSet())

                val original = Request.Builder().url("https://example.invalid/swiggy/intent")
                    .header("X-Existing", "preserved")
                val before = original.build()
                val applied = wire.applyTo(before.newBuilder()).build()
                assertEquals("preserved", original.build().header("X-Existing"))
                assertEquals(before.url, applied.url)
                assertEquals("preserved", applied.header("X-Existing"))
                assertEquals("v1-source-offers-1", applied.header("X-Beta-Intent-Profile"))
                assertNull(applied.header("X-Beta-Catalog-Profile"))
            }

        listOf(GroceryIntentContract.V2, GroceryIntentContract.CONTEXT).forEach { contract ->
            val wire = SwiggyMcpClient.intentPreparationWire(
                instruction, GroceryIntentProvider.GEMINI, contract,
            )
            val body = JSONObject(wire.body)
            assertEquals(instruction, body.getString("instruction"))
            assertEquals("gemini", body.getString("provider"))
            assertEquals(contract.requestValue, body.getString("contract_version"))
            assertNull(wire.applyTo(Request.Builder().url("https://example.invalid/swiggy/intent"))
                .build().header("X-Beta-Intent-Profile"))
            assertNull(wire.applyTo(Request.Builder().url("https://example.invalid/swiggy/intent"))
                .build().header("X-Beta-Catalog-Profile"))
        }
    }

    @Test
    fun legacyPreparationApiRejectsContextContractBeforeNetworkAccess() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val result = runCatching {
            SwiggyMcpClient.fetchIntentPreparation(
                context, "2 milk", GroceryIntentProvider.GEMINI, GroceryIntentContract.CONTEXT,
            ) { }
        }
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun recommendationBatchWireKeepsPlainRowsAndUsesSharedParser() {
        val wire = SwiggyMcpClient.recommendationBatchWire(
            addressId = "address-test",
            queries = listOf("milk", "bread"),
            strictMatchPhrases = listOf(null, null),
            ingredientProofs = listOf(null, null),
        )
        val request = JSONObject(wire.body)
        assertEquals(2, request.getJSONArray("queries").length())
        assertEquals(2, request.getJSONArray("strictMatchPhrases").length())
        assertTrue(request.getJSONArray("strictMatchPhrases").isNull(0))
        assertTrue(request.getJSONArray("strictMatchPhrases").isNull(1))
        assertTrue(!request.has("ingredientPredicates"))
        assertCatalogueWireBuildsSingleProfiledPost(wire)

        val parsed = wire.parse(
            """{"results":[{"query":"milk","candidates":[]},{"query":"bread","candidates":[]}] }""",
        )
        assertEquals(2, parsed.size)
        assertEquals("milk", parsed[0].query)
        assertEquals("bread", parsed[1].query)
    }

    @Test
    fun recommendationBatchWireAlignsTypedIngredientProofAndRejectsBadEchoes() {
        val instruction = "one soap; no fragrance in soap"
        val relation = "no fragrance in soap"
        val relationStart = instruction.indexOf(relation)
        val predicate = IngredientPredicate(IngredientPredicateOperator.ABSENT, "fragrance")
        val item = com.example.beta.automation.ParsedItem(
            rawText = "one soap", query = "soap", avoidPhrases = listOf("fragrance"),
        )
        val proof = requireNotNull(IntentIngredientProvenance.fromProvenObligations(
            instruction = instruction,
            rowIndex = 1,
            item = item,
            proofs = listOf(GroceryIntentPropertyObligation(
                source = GroceryIntentReviewV2Quote(relation, relationStart, relationStart + relation.length),
                selector = "soap",
                memberIndices = listOf(1),
                required = emptyList(),
                excluded = listOf("fragrance"),
                ingredientPredicates = listOf(predicate),
            )),
        ))
        val wire = SwiggyMcpClient.recommendationBatchWire(
            addressId = "address-test",
            queries = listOf("milk", "soap"),
            strictMatchPhrases = listOf(null, "soap"),
            ingredientProofs = listOf(null, proof),
        )
        val sent = JSONObject(wire.body).getJSONArray("ingredientPredicates")
        assertEquals(2, sent.length())
        assertEquals(0, sent.getJSONArray(0).length())
        assertEquals(1, sent.getJSONArray(1).length())
        assertEquals("absent", sent.getJSONArray(1).getJSONObject(0).getString("operator"))
        assertEquals("fragrance", sent.getJSONArray(1).getJSONObject(0).getString("operand"))
        assertCatalogueWireBuildsSingleProfiledPost(wire)

        val correct = """{"ingredientPredicateVersion":1,"results":[{"query":"milk","ingredientPredicates":[],"candidates":[]},{"query":"soap","ingredientPredicates":[{"operator":"absent","operand":"fragrance"}],"candidates":[]}] }"""
        assertEquals(listOf("milk", "soap"), wire.parse(correct).map { it.query })
        val missingEcho = correct.replace("\"ingredientPredicates\":[],", "")
        val wrongEcho = correct.replace("\"operand\":\"fragrance\"", "\"operand\":\"salt\"")
        assertTrue(runCatching { wire.parse(missingEcho) }.isFailure)
        assertTrue(runCatching { wire.parse(wrongEcho) }.isFailure)
    }

    @Test
    fun ordinaryAndTypedRecommendationFetchesDispatchOneProfiledPostEach() {
        assumeTrue("Synthetic client dispatch test is emulator-only",
            Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
                Build.MODEL.contains("Emulator", ignoreCase = true) ||
                Build.MODEL.contains("Android SDK", ignoreCase = true) ||
                Build.HARDWARE in setOf("goldfish", "ranchu", "cutf"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val field = SwiggyMcpClient::class.java.getDeclaredField("cartMutationClient").apply { isAccessible = true }
        val original = field.get(SwiggyMcpClient) as OkHttpClient
        val requests = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val synthetic = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            requests += request.method to body
            assertEquals("/swiggy/recommendations/batch", request.url.encodedPath)
            assertEquals("validated-window-1", request.header("X-Beta-Catalog-Profile"))
            assertNull(request.header("X-Beta-Intent-Profile"))
            val responseBody = if (JSONObject(body).has("ingredientPredicates")) {
                """{"ingredientPredicateVersion":1,"results":[{"query":"soap","ingredientPredicates":[{"operator":"absent","operand":"fragrance"}],"candidates":[]}] }"""
            } else {
                """{"results":[{"query":"milk","candidates":[]}]}"""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("Synthetic catalogue response")
                .body(responseBody.toResponseBody("application/json".toMediaType())).build()
        }.build()
        field.set(SwiggyMcpClient, synthetic)
        try {
            val instruction = "one soap; no fragrance in soap"
            val relation = "no fragrance in soap"
            val relationStart = instruction.indexOf(relation)
            val item = com.example.beta.automation.ParsedItem(
                rawText = "one soap", query = "soap", avoidPhrases = listOf("fragrance"),
            )
            val proof = requireNotNull(IntentIngredientProvenance.fromProvenObligations(
                instruction = instruction,
                rowIndex = 0,
                item = item,
                proofs = listOf(GroceryIntentPropertyObligation(
                    source = GroceryIntentReviewV2Quote(relation, relationStart, relationStart + relation.length),
                    selector = "soap",
                    memberIndices = listOf(0),
                    required = emptyList(),
                    excluded = listOf("fragrance"),
                    ingredientPredicates = listOf(IngredientPredicate(IngredientPredicateOperator.ABSENT, "fragrance")),
                )),
            ))
            val completed = CountDownLatch(2)
            val ordinary = AtomicReference<SwiggyMcpClient.SwiggyMcpResult<List<SwiggyMcpClient.Recommendations>>>()
            val typed = AtomicReference<SwiggyMcpClient.SwiggyMcpResult<List<SwiggyMcpClient.Recommendations>>>()
            SwiggyMcpClient.fetchRecommendationBatch(
                context, "synthetic-address", listOf("milk"), listOf(null), listOf(null),
            ) { ordinary.set(it); completed.countDown() }
            SwiggyMcpClient.fetchRecommendationBatch(
                context, "synthetic-address", listOf("soap"), listOf("soap"), listOf(proof),
            ) { typed.set(it); completed.countDown() }
            assertTrue("Recommendation callbacks timed out", completed.await(5, TimeUnit.SECONDS))
            assertTrue(ordinary.get() is SwiggyMcpClient.SwiggyMcpResult.Success)
            assertTrue(typed.get() is SwiggyMcpClient.SwiggyMcpResult.Success)
            assertEquals(2, requests.size)
            assertTrue(requests.all { it.first == "POST" })
            val bodies = requests.map { JSONObject(it.second) }
            assertEquals(1, bodies.count { it.getJSONArray("queries").getString(0) == "milk" })
            assertEquals(1, bodies.count { it.getJSONArray("queries").getString(0) == "soap" })
            assertTrue(bodies.single { it.getJSONArray("queries").getString(0) == "milk" }
                .has("strictMatchPhrases"))
            assertTrue(bodies.single { it.getJSONArray("queries").getString(0) == "soap" }
                .has("ingredientPredicates"))
        } finally {
            field.set(SwiggyMcpClient, original)
            synthetic.dispatcher.cancelAll()
        }
    }

    @Test
    fun interceptedContextRequestReturnsSuccessHeldWithoutFallbackRequests() {
        assumeTrue("Synthetic client dispatch test is emulator-only",
            Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
                Build.MODEL.contains("Emulator", ignoreCase = true) ||
                Build.MODEL.contains("Android SDK", ignoreCase = true) ||
                Build.HARDWARE in setOf("goldfish", "ranchu", "cutf"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val field = SwiggyMcpClient::class.java.getDeclaredField("cartMutationClient").apply { isAccessible = true }
        val original = field.get(SwiggyMcpClient) as OkHttpClient
        val requestCount = AtomicInteger()
        val receivedProfile = AtomicReference<String?>()
        val receivedBody = AtomicReference<String>()
        val synthetic = OkHttpClient.Builder().addInterceptor { chain ->
            requestCount.incrementAndGet()
            val request = chain.request()
            assertEquals("/swiggy/intent", request.url.encodedPath)
            receivedProfile.set(request.header("X-Beta-Intent-Profile"))
            receivedBody.set(Buffer().also { request.body?.writeTo(it) }.readUtf8())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("Synthetic context held assessment")
                .body(contextHeldResponse.toResponseBody("application/json".toMediaType())).build()
        }.build()
        field.set(SwiggyMcpClient, synthetic)
        try {
            val completed = CountDownLatch(1)
            val result = AtomicReference<SwiggyMcpClient.SwiggyMcpResult<GroceryIntentContextAssessment>>()
            SwiggyMcpClient.fetchIntentContextPreparation(context, "2 milk", GroceryIntentProvider.GEMINI) {
                result.set(it)
                completed.countDown()
            }
            assertTrue("Context callback timed out", completed.await(5, TimeUnit.SECONDS))
            assertEquals(1, requestCount.get())
            assertNull(receivedProfile.get())
            assertEquals(GROCERY_INTENT_CONTEXT_CONTRACT, JSONObject(receivedBody.get()).getString("contract_version"))
            val received = result.get()
            assertNotNull(received)
            assertTrue(received is SwiggyMcpClient.SwiggyMcpResult.Success)
            val assessment = (received as SwiggyMcpClient.SwiggyMcpResult.Success).value
            assertTrue(assessment is GroceryIntentContextAssessment.Held)
            assertEquals(listOf("2 milk"), (assessment as GroceryIntentContextAssessment.Held).draft.items.map { it.sourceText })
        } finally {
            field.set(SwiggyMcpClient, original)
            synthetic.dispatcher.cancelAll()
        }
    }

    @Test
    fun interceptedV1IntentFailuresKeepProfileAndDoNotRetryOrDowngrade() {
        assumeTrue("Synthetic client dispatch test is emulator-only",
            Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
                Build.MODEL.contains("Emulator", ignoreCase = true) ||
                Build.MODEL.contains("Android SDK", ignoreCase = true) ||
                Build.HARDWARE in setOf("goldfish", "ranchu", "cutf"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val field = SwiggyMcpClient::class.java.getDeclaredField("cartMutationClient").apply { isAccessible = true }
        val original = field.get(SwiggyMcpClient) as OkHttpClient
        val requests = java.util.Collections.synchronizedList(mutableListOf<Pair<String?, String>>())
        val synthetic = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("POST", request.method)
            assertEquals("/swiggy/intent", request.url.encodedPath)
            requests += request.header("X-Beta-Intent-Profile") to
                Buffer().also { request.body?.writeTo(it) }.readUtf8()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(422)
                .message("Synthetic profile rejection")
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        field.set(SwiggyMcpClient, synthetic)
        try {
            val completed = CountDownLatch(2)
            val draftResult = AtomicReference<SwiggyMcpClient.SwiggyMcpResult<GroceryIntentResponse>>()
            val preparationResult = AtomicReference<SwiggyMcpClient.SwiggyMcpResult<GroceryIntentPreparation>>()
            SwiggyMcpClient.fetchIntentDraft(context, "one milk", GroceryIntentProvider.GEMINI) {
                draftResult.set(it)
                completed.countDown()
            }
            SwiggyMcpClient.fetchIntentPreparation(
                context, "one bread", GroceryIntentProvider.DEEPSEEK, GroceryIntentContract.V1,
            ) {
                preparationResult.set(it)
                completed.countDown()
            }
            assertTrue("V1 callbacks timed out", completed.await(5, TimeUnit.SECONDS))
            assertTrue(draftResult.get() is SwiggyMcpClient.SwiggyMcpResult.Failure)
            assertTrue(preparationResult.get() is SwiggyMcpClient.SwiggyMcpResult.Failure)
            assertEquals(2, requests.size)
            assertEquals(setOf("one milk", "one bread"), requests.map { JSONObject(it.second).getString("instruction") }.toSet())
            requests.forEach { (profile, body) ->
                assertEquals("v1-source-offers-1", profile)
                val json = JSONObject(body)
                assertEquals(setOf("instruction", "provider"), json.keys().asSequence().toSet())
                assertEquals(if (json.getString("instruction") == "one milk") "gemini" else "deepseek", json.getString("provider"))
            }
        } finally {
            field.set(SwiggyMcpClient, original)
            synthetic.dispatcher.cancelAll()
        }
    }

    private companion object {
        const val contextHeldResponse = """{"accepted":true,"draft":{"contract_version":"grocery-intent-v1-context","requires_review":true,"instruction":"2 milk","items":[{"name":"milk","quantity":2,"quantity_unit":"count","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"2 milk","needs_clarification":true}],"model_needs_clarification":true,"context":[]},"model":"model-x","promptVersion":"context-v1","latencyMs":1,"usage":{}}"""
    }

    private fun assertCatalogueWireBuildsSingleProfiledPost(wire: SwiggyMcpClient.RecommendationBatchWire) {
        val request = wire.applyTo(Request.Builder().url("https://example.invalid/swiggy/recommendations/batch")).build()
        assertEquals("POST", request.method)
        assertEquals("/swiggy/recommendations/batch", request.url.encodedPath)
        assertEquals("validated-window-1", request.header("X-Beta-Catalog-Profile"))
        assertNull(request.header("X-Beta-Intent-Profile"))
        assertEquals(wire.body, Buffer().also { request.body?.writeTo(it) }.readUtf8())
    }
}

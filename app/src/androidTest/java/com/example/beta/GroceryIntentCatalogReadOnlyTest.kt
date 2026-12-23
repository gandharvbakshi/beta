package com.example.beta

import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import com.example.beta.automation.ParsedItem
import java.math.BigDecimal
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Explicitly opted-in hosted intent-to-catalog diagnostic. It reads connection/address data and
 * recommendations only; it never reads or changes the cart, checks out, or mutates an address.
 * Results are aggregate-only and saved in app-private storage. A catalog candidate is not proof
 * that the requested product is correct; missing matches are reported as unresolved, not failed.
 */
@RunWith(AndroidJUnit4::class)
class GroceryIntentCatalogReadOnlyTest {
    /** Observe the installed release candidate's real handling of an explicitly cancelled
     * request. This probe has no address, catalogue, cart or order route in its allowlist. */
    @Test fun cancellationOnlyIntentAcrossProvidersOnCanaryWhenOptedIn() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("betaCancellationOnlyIntentReadOnly") == "true")
        require(!AppConfig.isLocalBackend && args.getString("betaIntentBaseUrl") == null)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val token = SwiggyInstallationIdentity.installationToken(instrumentation.targetContext)
        val log = mutableListOf<Pair<String, String>>()
        val http = client(CONTEXT_CANARY_URL, log, 35, setOf("GET" to STATUS_PATH, "POST" to INTENT_PATH), 4)
        val status = SwiggyMcpClient.parseStatus(requestJson(http, CONTEXT_CANARY_URL, token, "GET", STATUS_PATH))
        assertEquals(SwiggyMcpClient.ConnectionState.READY, status.state)
        val original = "दूध मत लेना।"
        for (provider in listOf(GroceryIntentProvider.GEMINI, GroceryIntentProvider.DEEPSEEK, GroceryIntentProvider.OPENAI)) {
            val wire = SwiggyMcpClient.intentPreparationWire(original, provider, GroceryIntentContract.V1)
            val response = GroceryIntentResponse.parse(requestJson(http, CONTEXT_CANARY_URL, token, "POST",
                INTENT_PATH, postWire = wire), original)
            val draft = response.draft
            val route = try {
                val p = draft.prepareForReview()
                groceryIntentPreparationRoute(p.inputRepair != null, true, p.recoverySnapshot != null,
                    p.unresolvedText.isNotEmpty(), swiggyMcpItemValidationMessage("", p.items) != null, p.items.isEmpty())
            } catch (_: IntentNeedsReviewException) { GroceryIntentPreparationRoute.EDITOR }
            instrumentation.sendStatus(0, Bundle().apply {
                putString("cancellation_read", provider.requestValue + ":" + route.name + ":rows=" + draft.items.size)
            })
            assertTrue("Cancelled request must not enter discovery", route != GroceryIntentPreparationRoute.DISCOVERY)
        }
        assertEquals(listOf("GET" to STATUS_PATH) + List(3) { "POST" to INTENT_PATH }, log)
    }

    @Test
    fun comparesFixedBilingualQueriesReadOnlyWhenExplicitlyOptedIn() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(BILINGUAL_COMPARISON_FLAG) == "true")
        require(arguments.getString("betaIntentBaseUrl") == null) { "Comparison backend is fixed" }
        require(!AppConfig.isLocalBackend && AppConfig.backendApiKey.isNotBlank())
        val baseUrl = CONTEXT_CANARY_URL
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val installationToken = SwiggyInstallationIdentity.installationToken(instrumentation.targetContext)
        val requestLog = mutableListOf<Pair<String, String>>()
        val allowed = setOf("GET" to STATUS_PATH, "GET" to ADDRESSES_PATH, "POST" to RECOMMENDATIONS_PATH)
        val http = client(baseUrl, requestLog, 90, allowed, 3)
        val status = SwiggyMcpClient.parseStatus(requestJson(http, baseUrl, installationToken, "GET", STATUS_PATH))
        assertEquals(SwiggyMcpClient.ConnectionState.READY, status.state)
        val addresses = SwiggyMcpClient.parseAddressesResponse(
            requestJson(http, baseUrl, installationToken, "GET", ADDRESSES_PATH))
        // Two different diagnostic questions. No automatic fallback after a failed
        // current-cart preflight; a saved-address search is never proof about a cart.
        val scope = arguments.getString("betaBilingualCatalogReadScope") ?: "current_cart"
        val address = when (scope) {
            "current_cart" -> selectUniqueCurrentCartAddress(addresses.addresses, addresses.currentCartAddressId)
            "remembered_saved" -> {
                val remembered = resolveRememberedSwiggyAddress(instrumentation.targetContext, addresses.addresses).address
                assertRememberedAddressMatchesCurrentCart(addresses.currentCartAddressId, remembered.id)
                remembered
            }
            else -> error("Unknown catalogue comparison scope")
        }
        val subjects = listOf("आलू", "आलू", "हरी मिर्च", "हरी मिर्च")
        val queries = listOf("आलू", "आलू Potato", "हरी मिर्च", "हरी मिर्च Green Chilli")
        // Retrieval queries alone vary. Identity predicates stay literal and unchanged.
        val wire = SwiggyMcpClient.recommendationBatchWire(address.id, queries, subjects, List(4) { null })
        val results = wire.parse(requestJson(http, baseUrl, installationToken, "POST",
            RECOMMENDATIONS_PATH, postWire = wire))
        assertEquals(4, results.size)
        assertTrue(areSwiggyRecommendationsOrdered(results, queries))
        assertEquals(listOf("GET" to STATUS_PATH, "GET" to ADDRESSES_PATH,
            "POST" to RECOMMENDATIONS_PATH), requestLog)
        results.forEachIndexed { index, row ->
            val literal = literalComparisonItem(subjects[index])
            val manualEnglish = literalComparisonItem(if (index < 2) "Potato" else "Green Chilli")
            val sourceMatches = row.candidates.count { swiggyMatchesProductIdentity(literal, it.label) }
            val referenceMatches = row.candidates.count { swiggyMatchesProductIdentity(manualEnglish, it.label) }
            instrumentation.sendStatus(0, Bundle().apply {
                putInt("comparison_row", index)
                putString("catalogue_address_scope", scope)
                putInt("candidate_count", row.candidates.size)
                putInt("literal_source_identity_matches", sourceMatches)
                putInt("manual_reference_diagnostic_matches", referenceMatches)
                putBoolean("hint_query", index % 2 == 1)
                putBoolean("action_authorized", false)
            })
        }
    }

    @Test
    fun bilingualRetrievalHitDoesNotReplaceLiteralIdentityWithoutNetwork() {
        assertTrue(swiggyMatchesProductIdentity(literalComparisonItem("Potato"), "Potato"))
        assertTrue(!swiggyMatchesProductIdentity(literalComparisonItem("आलू"), "Potato"))
        assertTrue(!swiggyMatchesProductIdentity(literalComparisonItem("हरी मिर्च"), "Potato"))
    }

    private fun literalComparisonItem(subject: String) = com.example.beta.automation.ParsedItem(
        rawText = subject, query = subject, strictMatchPhrase = subject)

    @Test
    fun nativeMeasuredSourceGateOnInstalledAppWithoutNetwork() {
        fun prepare(noun: String, proposed: String = noun): GroceryIntentPreparation {
            val source = "500 ग्राम $noun"
            val instruction = "please get $source"
            val start = instruction.indexOf(source)
            val item = JSONObject().put("name", proposed).put("quantity", 500).put("quantity_unit", "g")
                .put("pack_value", JSONObject.NULL).put("pack_unit", "unspecified")
                .put("packaging", JSONObject.NULL).put("required", JSONArray()).put("excluded", JSONArray())
                .put("source_text", source).put("supporting_text", JSONArray()).put("needs_clarification", false)
                .put("quantity_text", "500").put("pack_text", JSONObject.NULL)
            val primary = JSONObject().put("text", source).put("start_utf16", start)
                .put("end_utf16", start + source.length)
            val row = JSONObject().put("row_index", 0).put("item", item)
                .put("evidence", JSONObject().put("primary", primary).put("supporting", JSONArray()))
                .put("quantity_origin", "stated").put("amount_role_status", "matched")
            val draft = JSONObject().put("contract_version", "grocery-intent-v2").put("requires_review", true)
                .put("instruction", instruction).put("source_item_count", 1).put("ready_rows", JSONArray().put(row))
                .put("blocked_rows", JSONArray()).put("groups", JSONArray())
            val response = JSONObject().put("accepted", true).put("draft", draft).put("model", "offline")
                .put("promptVersion", "offline").put("latencyMs", 0).put("usage", JSONObject())
            val parsed = GroceryIntentReviewV2Response.parse(response.toString(), instruction).draft
            val parsedRow = parsed.readyRows.single()
            assertEquals(start, parsedRow.evidence.primary.startUtf16)
            assertEquals(start + source.length, parsedRow.evidence.primary.endUtf16)
            assertEquals(source, parsedRow.evidence.primary.text)
            assertEquals(source.length, parsedRow.identitySourceWithoutAmounts(true).length)
            return parsed.prepareForReview()
        }
        assertEquals(1, prepare("दूध").items.size)
        listOf("दूध नहीं", "मिल जाए तो दूध", "दूध extra", "मखाना").forEach { noun ->
            assertTrue(prepare(noun).items.isEmpty())
        }
        assertTrue(prepare("भिंडी", "भिंडा").items.isEmpty())
    }

    @Test
    fun hindiIdentityAndQuoteCoverageOnInstalledAppWithoutNetwork() {
        val source = "तिल"
        fun draft(name: String) = GroceryIntentDraft("grocery-intent-v1", true, source, listOf(
            GroceryIntentItem(name, null, "unspecified", null, "unspecified", emptyList(), emptyList(), source, false),
        ), false)
        assertThrows(IntentNeedsReviewException::class.java) { draft("तेल").prepareForReview() }
        val valid = draft(source).prepareForReview().items.single()
        assertTrue(swiggyMatchesProductIdentity(valid, source))
        assertTrue(!swiggyMatchesProductIdentity(valid, "तेल"))
        assertEquals(listOf(source), uncoveredGroceryIntentText(source, listOf("त")))
        assertEquals(intentEvidenceTokens("क़लम"), intentEvidenceTokens("क़लम"))
        val cancelled = "दो l दूध नहीं"
        val unsafe = GroceryIntentDraft("grocery-intent-v1", true, cancelled, listOf(
            GroceryIntentItem("दूध नहीं", BigDecimal(2), "l", null, "unspecified",
                emptyList(), emptyList(), cancelled, false),
        ), false)
        assertThrows(IntentNeedsReviewException::class.java) { unsafe.prepareForReview() }
        assertTrue(groceryIntentHasUncompiledNativeSourceScope(cancelled))
    }

    @Test
    fun splitMeasuredTotalStopsBeforeCatalogueOnInstalledApp() {
        val first = "Two 500 ml milk pouches"
        val total = "1 litre milk in total"
        val draft = GroceryIntentDraft("grocery-intent-v1", true, "$first; $total", listOf(
            GroceryIntentItem("milk pouch", BigDecimal(2), "count", BigDecimal(500), "ml",
                emptyList(), emptyList(), first, false),
            GroceryIntentItem("milk", BigDecimal.ONE, "l", null, "unspecified",
                emptyList(), emptyList(), total, false),
        ), false)
        val error = assertThrows(IntentNeedsReviewException::class.java) { draft.prepareForReview() }
        assertEquals(setOf(first, total), error.affectedSourceText.toSet())
    }

    @Test
    fun sourceOwnershipStopsDuplicatePurchasesWithoutNetwork() {
        fun row(name: String, source: String, count: Int?, grams: Int? = null) =
            GroceryIntentItem(name, count?.toBigDecimal(), if (count == null) "unspecified" else "count",
                grams?.toBigDecimal(), if (grams == null) "unspecified" else "g",
                emptyList(), emptyList(), source, false)
        fun draft(source: String, vararg rows: GroceryIntentItem) =
            GroceryIntentDraft("grocery-intent-v1", true, source, rows.toList(), false)
        val shared = "two bars of Vim and Surf, each 200 g"
        val duplicated = draft(shared, row("Vim bar", shared, 2, 200), row("Surf bar", shared, 2, 200))
        assertThrows(IntentNeedsReviewException::class.java) { duplicated.prepareForReview() }
        assertTrue(duplicated.assessForContextReview().preparation == null)
        val orphan = "har ek 200 gram ki"
        assertThrows(IntentNeedsReviewException::class.java) {
            draft(orphan, row("soap", orphan, 1, 200)).prepareForReview()
        }
        val distinct = draft("salt and unsalted butter", row("salt", "salt", null),
            row("unsalted butter", "unsalted butter", null))
        assertEquals(2, distinct.prepareForReview().items.size)
    }

    @Test
    fun v1CatalogueQuantityProofCannotBeReusedAfterQueryDriftWithoutNetwork() {
        val missingPackaging = GroceryIntentDraft("grocery-intent-v1", true, "two tetra packs milk", listOf(
            GroceryIntentItem("milk", BigDecimal(2), "pack", null, "unspecified",
                emptyList(), emptyList(), "two tetra packs milk", false),
        ), false)
        assertThrows(IntentNeedsReviewException::class.java) { missingPackaging.prepareForReview() }
        val item = GroceryIntentDraft("grocery-intent-v1", true, "2 dark chocolate", listOf(
            GroceryIntentItem("dark chocolate", BigDecimal(2), "count", null, "unspecified",
                emptyList(), emptyList(), "2 dark chocolate", false),
        ), false).prepareForReview().items.single()
        val candidate = SwiggyMcpClient.RecommendationCandidate("synthetic-chocolate", "Dark Chocolate")
        val recommendation = SwiggyMcpClient.Recommendations(listOf(candidate))
        assertTrue(item.requiresIntentQuantityProof)
        val assessed = assessSwiggyIntentQuantity(item, recommendation)
        assertNotNull(assessed.intentQuantityCatalogueCheck)
        assertTrue(swiggyIntentQuantityCandidateChecked(assessed, candidate))
        assertTrue(!swiggyIntentQuantityCandidateChecked(assessed.copy(query = "different product"), candidate))
    }

    @Test
    fun validatedRecommendationWindowCanSelectOnlyBoundOnePieceOfferBeyondEightBundles() {
        val item = com.example.beta.automation.InstructionParser.parse("one apple").single()
        fun evidence(spinId: String, skuId: String, fields: CatalogueQuantityFields) =
            CatalogueQuantityEvidence(1, "search_variation", spinId, skuId, fields)
        val incompatibleMultipacks = (0 until 8).map { index ->
            SwiggyMcpClient.RecommendationCandidate(
                spinId = "synthetic-apple-multipack-$index",
                skuId = "synthetic-apple-multipack-sku-$index",
                label = "Apple pack of 6 pieces",
            )
        }
        val impossibleRow = SwiggyMcpClient.Recommendations(incompatibleMultipacks)
        val impossibleAssessment = assessSwiggyIntentQuantity(item, impossibleRow)
        assertTrue(incompatibleMultipacks.all {
            resolveSwiggyCartQuantity(impossibleAssessment, it) is SwiggyCartQuantityResolution.Held
        })
        assertTrue(swiggyUsableCandidates(impossibleAssessment, impossibleRow).isEmpty())
        assertNull(SwiggyCartReviewRequest.build(listOf(impossibleAssessment), emptyMap(), emptySet()))

        val deepChoice = SwiggyMcpClient.RecommendationCandidate(
            spinId = "synthetic-apple-single-deep",
            skuId = "synthetic-apple-single-deep-sku",
            label = "Apple",
            catalogueQuantity = evidence("synthetic-apple-single-deep", "synthetic-apple-single-deep-sku",
                CatalogueQuantityFields(quantityDescription = "1 Piece")),
        )
        assertEquals(1, swiggyCatalogueSourcePieceCount(deepChoice))
        val fullWindow = SwiggyMcpClient.Recommendations(incompatibleMultipacks + deepChoice)
        val assessed = assessSwiggyIntentQuantity(item, fullWindow)
        val usable = swiggyUsableCandidates(assessed, fullWindow)
        assertEquals(listOf(deepChoice), usable)
        val chosen = swiggyDefaultSuggestion(assessed, usable, preferred = null)
        assertEquals(deepChoice, chosen)
        val resolution = resolveSwiggyCartQuantity(assessed, chosen)
        assertTrue(resolution is SwiggyCartQuantityResolution.RetailProposal)
        assertEquals(1, (resolution as SwiggyCartQuantityResolution.RetailProposal).cartUnits)
        val preview = swiggyPreviewItemFromParsedItem(chosen, assessed)
        assertEquals(1, preview.quantity)
        assertEquals(deepChoice.skuId, preview.skuId)
        val built = requireNotNull(SwiggyCartReviewRequest.build(listOf(assessed), mapOf(0 to chosen), emptySet()))
        assertEquals(1, built.requestedItems.single().quantity)
        assertEquals(deepChoice.skuId, built.requestedItems.single().skuId)
        assertEquals(1, built.quantityProposals.single().quantity)
        assertEquals(deepChoice.spinId, built.quantityProposals.single().spinId)
        assertEquals(deepChoice.skuId, built.quantityProposals.single().skuId)

        val differentProduct = deepChoice.copy(label = "Orange")
        val differentRow = SwiggyMcpClient.Recommendations(listOf(differentProduct))
        val differentAssessment = assessSwiggyIntentQuantity(item, differentRow)
        assertTrue(!isSwiggyCandidateAllowed(differentAssessment, differentProduct))
        assertTrue(swiggyUsableCandidates(differentAssessment, differentRow).isEmpty())
        assertNull(SwiggyCartReviewRequest.build(listOf(differentAssessment), mapOf(0 to differentProduct), emptySet()))

        val unsupported = deepChoice.copy(catalogueQuantity = evidence(
            deepChoice.spinId, requireNotNull(deepChoice.skuId),
            CatalogueQuantityFields(quantityDescription = "about 1 Piece"),
        ))
        val conflicting = deepChoice.copy(catalogueQuantity = evidence(
            deepChoice.spinId, requireNotNull(deepChoice.skuId),
            CatalogueQuantityFields(quantityDescription = "1 Piece", packSize = "2 pieces"),
        ))
        val absent = deepChoice.copy(catalogueQuantity = null)
        listOf(unsupported, conflicting, absent).forEach { candidate ->
            val row = SwiggyMcpClient.Recommendations(listOf(candidate))
            val rowItem = assessSwiggyIntentQuantity(item, row)
            assertTrue(resolveSwiggyCartQuantity(rowItem, candidate) !is SwiggyCartQuantityResolution.Exact)
            assertTrue(swiggyUsableCandidates(rowItem, row).isEmpty())
        }
        assertTrue(swiggyCatalogueQuantityConflict(conflicting))
    }

    @Test
    fun currentCartAddressSelectionUsesOnlyOneExactSavedAddressWithoutNetwork() {
        val address = SwiggyMcpClient.SwiggyAddress(id = "saved-address", label = "Home")
        assertEquals(address, selectUniqueCurrentCartAddress(listOf(address), "saved-address"))
    }

    @Test fun savedCatalogueScopeRequiresUniqueConfirmedSelectionWithoutNetwork() {
        val one = SwiggyMcpClient.SwiggyAddress(id = "synthetic-a", label = "Home")
        val two = one.copy(id = "synthetic-b")
        fun key(id: String) = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it) } + "_time"
        val used = mapOf(key(one.id) to 42L, key(two.id) to 21L)
        assertEquals(one, resolveRememberedSwiggyAddress(used, listOf(two, one)).address)
        assertThrows(IllegalStateException::class.java) { resolveRememberedSwiggyAddress(used, listOf(one, one)) }
        assertThrows(IllegalStateException::class.java) { resolveRememberedSwiggyAddress(used + (key(two.id) to 42L), listOf(one, two)) }
        assertThrows(IllegalStateException::class.java) { assertRememberedAddressMatchesCurrentCart(two.id, one.id) }
        assertThrows(IllegalArgumentException::class.java) { selectUniqueCurrentCartAddress(listOf(one), null) }
    }

    @Test
    fun currentCartAddressSelectionFailsClosedForBlankAbsentOrDuplicateIds() {
        val address = SwiggyMcpClient.SwiggyAddress(id = "saved-address", label = "Home")
        assertThrows(IllegalArgumentException::class.java) {
            selectUniqueCurrentCartAddress(listOf(address), "  ")
        }
        assertThrows(IllegalStateException::class.java) {
            selectUniqueCurrentCartAddress(listOf(address), "different-address")
        }
        assertThrows(IllegalStateException::class.java) {
            selectUniqueCurrentCartAddress(
                listOf(address, address.copy(label = "Duplicate")), "saved-address",
            )
        }
    }

    @Test
    fun checksOptedInIntentThroughReadOnlyCatalogWithoutMutation() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(FLAG) == "true")
        assertTrue("Use only the configured hosted Beta backend", !AppConfig.isLocalBackend)
        assertTrue("Hosted backend key is required", AppConfig.backendApiKey.isNotBlank())

        val configured = AppConfig.backendBaseUrl.trim().trimEnd('/')
        val baseUrl = arguments.getString("betaIntentBaseUrl")?.trim()?.trimEnd('/') ?: configured
        require(baseUrl in setOf(configured, INTENT_CANARY_URL, CONTEXT_CANARY_URL)) { "Unexpected intent catalogue backend" }
        require(URI(baseUrl).scheme == "https" && !URI(baseUrl).host.isNullOrBlank()) {
            "Intent catalogue diagnostic requires the configured HTTPS backend"
        }
        val selectedCase = arguments.getString(CASE_ID_ARGUMENT)
        val dietaryProbe = if (selectedCase == DietarySizeCanaryOracle.CASE) ProbeCase(
            DietarySizeCanaryOracle.CASE, DietarySizeCanaryOracle.INSTRUCTION,
            listOf(ExpectedItem("milk", 1), ExpectedItem("oats", 1)), requiredProvider = GroceryIntentProvider.GEMINI) else null
        if (arguments.getString(DietarySizeCanaryOracle.FLAG) == "true" || dietaryProbe != null)
            require(dietaryProbe != null && arguments.getString(DietarySizeCanaryOracle.FLAG) == "true") {
                "Select the fixed dietary-size DEV case with its separate explicit opt-in"
            }
        val stockPieceProbe = selectedCase?.let(::stockInformedPieceProbe)
        if (arguments.getString(STOCK_PIECE_CONTROL_FLAG) == "true") {
            require(stockPieceProbe != null) { "Select the fixed stock-informed synthetic-15 control" }
        }
        if (stockPieceProbe != null) require(arguments.getString(STOCK_PIECE_CONTROL_FLAG) == "true") {
            "Stock-informed piece control needs its separate explicit opt-in"
        }
        val prospectiveDev = selectedCase?.let(::prospectiveDevProbe)
        val attestedMeasuredDev = selectedCase in ProduceReferenceOracle.measuredDevSources
        if (arguments.getString(ProduceReferenceOracle.MEASURED_DEV_FLAG) == "true" || attestedMeasuredDev)
            require(attestedMeasuredDev && arguments.getString(ProduceReferenceOracle.MEASURED_DEV_FLAG) == "true") {
                "Select one of the two fixed attested measured DEV cases with its explicit opt-in"
            }
        val mixedPackProbe = selectedCase?.let(::mixedPackProbe)
        if (arguments.getString("betaMixedPackProspective") == "true") {
            require(mixedPackProbe != null) { "Select exactly one fixed mixed-pack prospective case" }
        }
        if (mixedPackProbe != null) require(arguments.getString("betaMixedPackProspective") == "true") {
            "Mixed-pack prospective requires separate explicit opt-in"
        }
        val nativeMeasuredProbe = selectedCase?.let(::nativeMeasuredProbe)
        val nativeMeasuredReference = nativeMeasuredProbe != null
        if (arguments.getString(NATIVE_MEASURED_REFERENCE_FLAG) == "true") {
            require(nativeMeasuredReference) { "Select one fixed native measured control for this opt-in" }
        }
        if (nativeMeasuredReference) {
            require(arguments.getString(NATIVE_MEASURED_REFERENCE_FLAG) == "true") {
                "Native measured reference needs its separate explicit opt-in"
            }
        }
        val oneShotCaseId = if (nativeMeasuredReference) selectedCase else stockPieceProbe?.caseId
            ?: prospectiveDev?.caseId ?: mixedPackProbe?.caseId ?: dietaryProbe?.caseId
        if (arguments.getString("betaProspectiveThreeBasketDevReadOnly") == "true") {
            require(prospectiveDev != null) { "Select exactly one predeclared prospective DEV case" }
        }
        if (prospectiveDev != null && !attestedMeasuredDev) {
            require(arguments.getString("betaProspectiveThreeBasketDevReadOnly") == "true") {
                "Prospective DEV needs its separate explicit opt-in"
            }
        }
        val provider = when (arguments.getString("betaIntentCatalogProvider") ?: "gemini") {
            "gemini" -> GroceryIntentProvider.GEMINI
            "deepseek" -> GroceryIntentProvider.DEEPSEEK
            "openai" -> GroceryIntentProvider.OPENAI
            else -> error("Explicit supported intent provider required")
        }
        nativeMeasuredProbe?.requiredProvider?.let { require(provider == it) { "Use the declared control provider" } }
        mixedPackProbe?.requiredProvider?.let { require(provider == it) { "Use the declared prospective provider" } }
        stockPieceProbe?.requiredProvider?.let { require(provider == it) { "Use the fixed Gemini V1 provider" } }
        if (attestedMeasuredDev) require(provider == GroceryIntentProvider.GEMINI) { "Use fixed Gemini for attested measured DEV" }
        dietaryProbe?.requiredProvider?.let { require(provider == it) { "Use the fixed Gemini dietary DEV provider" } }
        val availableCases = buildList {
            dietaryProbe?.let { add(it) }
            stockPieceProbe?.let { add(it) }
            prospectiveDev?.let { add(it) }
            mixedPackProbe?.let { add(it) }
            add(ProbeCase("everyday-3", EVERYDAY_INSTRUCTION, everydayExpected()))
            add(ProbeCase("synthetic-15", SYNTHETIC_15_INSTRUCTION, synthetic15Expected()))
            if (arguments.getString(INCLUDE_20_FLAG) == "true") {
                add(ProbeCase("synthetic-20", SYNTHETIC_20_INSTRUCTION, synthetic20Expected()))
            }
            if (selectedCase == MILK_TETTA_CASE_ID) {
                add(ProbeCase(MILK_TETTA_CASE_ID, MILK_TETTA_INSTRUCTION, milkTettaExpected()))
            }
            if (selectedCase == PACKAGE_EVIDENCE_CASE_ID) {
                add(ProbeCase(PACKAGE_EVIDENCE_CASE_ID, PACKAGE_EVIDENCE_INSTRUCTION, packageEvidenceExpected()))
            }
            if (selectedCase == ENGLISH_PRODUCE_CASE_ID) {
                add(ProbeCase(ENGLISH_PRODUCE_CASE_ID, ENGLISH_PRODUCE_INSTRUCTION, listOf(
                    ExpectedItem("potato", 1, setOf("kg")),
                    ExpectedItem("green chilli", 100, setOf("g")),
                )))
            }
            if (nativeMeasuredReference) {
                add(requireNotNull(nativeMeasuredProbe))
            }
        }
        // Run a long list on its own after a provider cooldown rather than
        // immediately following another basket and multiplying the same quota.
        require(selectedCase == null || availableCases.any { it.caseId == selectedCase })
        val cases = if (selectedCase == null) availableCases else availableCases.filter { it.caseId == selectedCase }
        require(cases.size in 1..3)

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val resultFile = when {
            dietaryProbe != null -> "grocery-intent-dietary-size-review-v22-first-attempt.json"
            stockPieceProbe != null -> STOCK_PIECE_RESULT_FILE
            mixedPackProbe != null -> "grocery-intent-${mixedPackProbe.caseId}-first-attempt.json"
            nativeMeasuredReference -> "grocery-intent-${nativeMeasuredProbe!!.caseId}-first-attempt.json"
            prospectiveDev != null -> "grocery-intent-nov04-${prospectiveDev.caseId}-first-attempt.json"
            selectedCase == ENGLISH_PRODUCE_CASE_ID -> "grocery-intent-english-produce-readonly-result.json"
            else -> RESULT_FILE
        }
        if (oneShotCaseId != null) {
            require(!context.getFileStreamPath(resultFile).exists()) { "Read-only control attempt already recorded; no retry or overwrite" }
            if (attestedMeasuredDev) check(context.getFileStreamPath(resultFile).createNewFile()) { "Attested measured DEV first attempt consumed" }
            // Consume the one-run slot before even the status/address preflights.
            savePrivate(context, resultFile, JSONObject().put("caseId", oneShotCaseId)
                .put("route", "PREFLIGHT_PENDING").put("attempt", 1).put("cartVerified", false).apply {
                    if (nativeMeasuredProbe?.stockInformed == true || stockPieceProbe != null) put("stockInformed", true)
                        .put("independentSample", false).put("releaseScore", false)
                    if (mixedPackProbe != null) put("independent", "UNKNOWN").put("goldFixtureSha256", MIXED_PACK_GOLD_SHA256)
                }.toString())
        }
        val installationToken = SwiggyInstallationIdentity.installationToken(context)
        val requestLog = mutableListOf<Pair<String, String>>()
        val boundedClient = client(baseUrl, requestLog, 15, maxRequests = if (oneShotCaseId != null) 4 else 8)
        val catalogueClient = client(baseUrl, requestLog, 90, maxRequests = if (oneShotCaseId != null) 4 else 8)

        val status = SwiggyMcpClient.parseStatus(
            requestJson(boundedClient, baseUrl, installationToken, "GET", STATUS_PATH),
        )
        assertEquals("Swiggy MCP must already be connected", SwiggyMcpClient.ConnectionState.READY, status.state)

        val addressResponse = SwiggyMcpClient.parseAddressesResponse(
            requestJson(catalogueClient, baseUrl, installationToken, "GET", ADDRESSES_PATH),
        )
        val useCurrentCartAddress = arguments.getString(USE_CURRENT_CART_ADDRESS_FLAG) == "true"
        val addressSelection = if (useCurrentCartAddress) {
            CatalogAddressSelection(
                address = selectUniqueCurrentCartAddress(addressResponse.addresses, addressResponse.currentCartAddressId),
                source = "provider_current_cart",
            )
        } else {
            val remembered = resolveRememberedSwiggyAddress(context, addressResponse.addresses)
            assertRememberedAddressMatchesCurrentCart(
                currentCartAddressId = addressResponse.currentCartAddressId,
                rememberedAddressId = remembered.address.id,
            )
            assertTrue("Remembered saved address must be present", remembered.address.id.isNotBlank())
            CatalogAddressSelection(remembered.address, "remembered_saved_address")
        }

        val privateObservations = JSONArray().apply {
            cases.forEach {
                val row = JSONObject().put("caseId", it.caseId).put("route", "NOT_ATTEMPTED")
                if (stockPieceProbe != null) row.put("stockInformed", true)
                    .put("independentSample", false).put("releaseScore", false)
                put(row)
            }
        }
        val expectedCalls = mutableListOf("GET" to STATUS_PATH, "GET" to ADDRESSES_PATH)
        savePrivate(context, resultFile, JSONObject().put("cases", privateObservations).toString())
        cases.forEachIndexed { caseIndex, probe ->
            val observation = JSONObject().put("caseId", probe.caseId)
                .put("addressSource", addressSelection.source).put("provider", provider.requestValue)
                .put("contract", GroceryIntentContract.V1.requestValue)
                .put("goldProductVerifiedCount", 0).put("cartVerified", false)
                .put("catalogueSuggestedCount", 0).put("catalogueRequestCount", 0)
            if (dietaryProbe != null) observation.put("dietarySizeEvidence", JSONObject()
                .put("verdict", "UNKNOWN_HELD").put("provenSelectedRows", 0).put("wrongSelectedRows", 0)
                .put("unknownOrHeldRows", 2).put("productionCompleteRequest", false))
                .put("attempt", 1).put("heldOutQualification", false).put("releaseScore", false)
            if (stockPieceProbe != null) observation.put("stockInformed", true)
                .put("independentSample", false).put("releaseScore", false)
                .put("probeScope", "synthetic_stock_informed_control_not_market_success_or_release_score")
            if (nativeMeasuredReference) {
                observation.put("independentProduceGoldVerdict", ProduceReferenceOracle.Verdict.UNKNOWN.name)
                    .put("independentProduceGoldReason", "not_adjudicated_or_upstream_held")
                    .put("independentProduceGoldScope", "predeclared_native_measured_dev_only")
                    .put("attempt", 1).put("heldOutQualification", false)
                    .put("intentFixtureIsDiagnosticOnly", true)
                if (nativeMeasuredProbe?.stockInformed == true) observation
                    .put("stockInformed", true).put("independentSample", false).put("releaseScore", false)
                    .put("independentProduceGoldScope", "stock_informed_availability_control_dev_only")
            }
            if (prospectiveDev != null) {
                observation.put("independentDevGoldVerdict", ProduceReferenceOracle.Verdict.UNKNOWN.name)
                    .put("independentDevGoldReason", "not_adjudicated_or_upstream_held")
                    .put("independentDevGoldScope", "preregistered_nov04_three_synthetic_dev_only")
                    .put("goldSourceRowCount", ProduceReferenceOracle.devGold.getValue(probe.caseId).size)
                    .put("selectedRowCount", 0).put("requestRowCount", 0)
                    .put("attempt", 1).put("heldOutQualification", false)
                if (attestedMeasuredDev) observation.put("independentDevGoldScope", "fixed_attested_measured_dev_metadata_only")
                    .put("previouslyExposedValidation", probe.caseId == "exposed-basic078-produce-4")
                    .put("compilerTriggered", false).put("releaseScore", false)
            }
            if (mixedPackProbe != null) observation
                .put("independent", "UNKNOWN").put("independentReason", "separate_offline_blind_review_required")
                .put("goldFixtureSha256", MIXED_PACK_GOLD_SHA256).put("attempt", 1)
                .put("heldOutQualification", false).put("sellerEvidenceRetained", false)
                .put("intentFixtureIsDiagnosticOnly", true).put("selectedRowCount", 0).put("previewRowCount", 0).put("requestRowCount", 0)
            privateObservations.put(caseIndex, observation)
            fun persist() = savePrivate(context, resultFile, JSONObject().put("cases", privateObservations).toString(2))
            // Persist first: even HTTP/parse/preparation holds must leave aggregate evidence.
            observation.put("route", "INTENT_REQUEST_PENDING")
            persist()
            val intentStart = System.nanoTime()
            expectedCalls += "POST" to INTENT_PATH
            val intentAttempt = runCatching { requestJson(
                boundedClient,
                baseUrl,
                installationToken,
                "POST",
                INTENT_PATH,
                postWire = SwiggyMcpClient.intentPreparationWire(probe.instruction, provider, GroceryIntentContract.V1),
            ) }
            val intentLatencyMs = elapsedMs(intentStart)
            observation.put("intentLatencyMs", intentLatencyMs)
            val body = intentAttempt.getOrElse { error ->
                observation.put("route", "INTENT_READ_FAILED").put("intentReadOrParseHeld", true)
                persist()
                throw error // no later case or catalogue call after a failed upstream read
            }
            val response = try { GroceryIntentResponse.parse(body, probe.instruction) } catch (error: Exception) {
                observation.put("route", "EDITOR").put("intentReadOrParseHeld", true)
                if (mixedPackProbe != null || dietaryProbe != null || attestedMeasuredDev) observation.put("v1ParseFailureClass",
                    if (error is IllegalArgumentException) "illegal_argument" else "other_failure")
                persist()
                return@forEachIndexed
            }
            observation.put("itemCount", response.draft.items.size)
                .put("intentFixtureVerified", if (mixedPackProbe != null) JSONObject.NULL
                    else runCatching { assertExpectedIntentItems(probe, response.draft.items) }.isSuccess)
            if (attestedMeasuredDev) observation.put("sourceEnvelopeEligible",
                compileMeasuredProduceList(probe.instruction, response.draft.items) != null)
            if (nativeMeasuredReference) {
                val shapes = response.draft.items.map { nativeDiagnosticNameShape(it.name) }
                observation.put("itemNameShapes", JSONArray(shapes))
                    .put("itemNeedsClarificationFlagCount", response.draft.items.count { it.needsClarification })
                    .put("modelNeedsClarification", response.draft.modelNeedsClarification)
                    .put("requiresReview", response.draft.requiresReview)
            }
            if (mixedPackProbe != null) observation
                .put("itemNeedsClarificationFlagCount", response.draft.items.count { it.needsClarification })
                .put("modelNeedsClarification", response.draft.modelNeedsClarification)
            val preparationAttempt = runCatching { response.draft.prepareForReview() }
            val preparation = preparationAttempt.getOrNull()
            if (preparation == null) {
                observation.put("route", "EDITOR")
                    .put("preparationHeld", true)
                if (nativeMeasuredReference || mixedPackProbe != null || dietaryProbe != null || attestedMeasuredDev) observation.put("v1PreparationFailureClass", when (preparationAttempt.exceptionOrNull()) {
                    is IntentNeedsReviewException -> "intent_needs_review"
                    is IllegalArgumentException -> "illegal_argument"
                    else -> "other_failure"
                })
                persist()
                return@forEachIndexed
            }
            val parsedItems = preparation.items
            if (attestedMeasuredDev) observation.put("compilerTriggered", parsedItems.isNotEmpty() && parsedItems.all { it.measuredProduceSubject != null })
            val route = groceryIntentPreparationRoute(
                inputRepairPresent = preparation.inputRepair != null,
                allowQuickRepair = true,
                recoverySnapshotPresent = preparation.recoverySnapshot != null,
                unresolvedTextPresent = preparation.unresolvedText.isNotEmpty(),
                validationMessagePresent = preparation.inputRepair == null && swiggyMcpItemValidationMessage("", parsedItems) != null,
                itemsEmpty = parsedItems.isEmpty(),
            )
            observation.put("route", route.name).put("unresolvedTextCount", preparation.unresolvedText.size)
            persist()
            if (route != GroceryIntentPreparationRoute.DISCOVERY) return@forEachIndexed

            val coverageResiduals = uncoveredGroceryIntentText(
                probe.instruction,
                response.draft.items.map { it.sourceText },
            )
            val queries = parsedItems.map(::swiggyRecommendationQuery)
            require(queries.size == parsedItems.size && queries.size in 1..20)
            if (attestedMeasuredDev) require(queries.size in 1..4 && queries.size <= SWIGGY_RECOMMENDATION_BATCH_SIZE) {
                "Attested measured DEV allows one batch of at most four original rows"
            } else if (stockPieceProbe != null) require(queries.size == 15 &&
                queries.size <= SWIGGY_RECOMMENDATION_BATCH_SIZE) {
                "Stock-informed synthetic-15 control must fit one catalogue batch"
            } else if (oneShotCaseId != null) require(queries.size <= 3 && SWIGGY_RECOMMENDATION_BATCH_SIZE >= 3) {
                "Other one-shot DEV probes allow at most one three-row catalogue request"
            }
            val batchStart = System.nanoTime()
            val recommendations = queries.indices.step(SWIGGY_RECOMMENDATION_BATCH_SIZE).flatMap { offset ->
                val end = minOf(offset + SWIGGY_RECOMMENDATION_BATCH_SIZE, queries.size)
                val batchItems = parsedItems.subList(offset, end)
                val batchQueries = queries.subList(offset, end)
                val wire = SwiggyMcpClient.recommendationBatchWire(addressSelection.address.id,
                    batchQueries, batchItems.map { it.strictMatchPhrase }, batchItems.map { it.ingredientProvenance })
                expectedCalls += "POST" to RECOMMENDATIONS_PATH
                observation.put("catalogueRequestCount", observation.getInt("catalogueRequestCount") + 1)
                    .put("catalogueReadOrValidationHeld", true)
                persist()
                val batchBody = requestJson(
                    catalogueClient,
                    baseUrl,
                    installationToken,
                    "POST",
                    RECOMMENDATIONS_PATH,
                    postWire = wire,
                )
                wire.parse(batchBody).also {
                    assertTrue("Catalogue results must retain production query order", areSwiggyRecommendationsOrdered(it, batchQueries))
                }
            }
            val catalogueLatencyMs = elapsedMs(batchStart)
            assertEquals("One catalogue result is required per generated query", queries.size, recommendations.size)
            assertTrue(areSwiggyRecommendationsOrdered(recommendations, queries))
            val assessedItems = parsedItems.mapIndexed { index, item -> assessSwiggyIntentQuantity(item, recommendations[index]) }
            val chosenCandidates = mutableMapOf<Int, SwiggyMcpClient.RecommendationCandidate>()
            val previews = mutableListOf<SwiggyMcpClient.RequestedItem>()

            val unresolvedIndices = mutableListOf<Int>()
            var matchedCount = 0
            var candidateCount = 0
            var identityPassCount = 0
            var quantityCompatibleCount = 0
            var identityRejectedCount = 0
            var quantityRejectedCount = 0
            val quantityRejectReasons = mutableMapOf<String, Int>()
            val holdFamilies = if (probe.caseId == oneShotCaseId || probe.caseId in setOf("synthetic-15", "synthetic-20"))
                mutableMapOf<String, Int>() else null
            val rowObservations = JSONArray()
            recommendations.forEachIndexed { index, result ->
                val item = assessedItems[index]
                candidateCount += result.candidates.size
                val identityCandidates = result.candidates.filter { isSwiggyCandidateAllowed(item, it) }
                identityPassCount += identityCandidates.size
                identityRejectedCount += result.candidates.size - identityCandidates.size
                val eligible = swiggyUsableCandidates(item, result)
                quantityCompatibleCount += eligible.size
                val quantityRejected = identityCandidates.mapNotNull { resolveSwiggyCartQuantity(item, it) as? SwiggyCartQuantityResolution.Held }
                quantityRejectedCount += quantityRejected.size
                quantityRejected.forEach { hold ->
                    val reason = "production_quantity_held"
                    quantityRejectReasons[reason] = (quantityRejectReasons[reason] ?: 0) + 1
                    holdFamilies?.let { counts ->
                        val family = diagnosticQuantityHoldFamily(hold.reason)
                        counts[family] = counts.getOrDefault(family, 0) + 1
                    }
                }
                val chosen = eligible.takeIf { it.isNotEmpty() }?.let { candidates ->
                    swiggyDefaultSuggestion(item, candidates,
                        preferred = result.suggested?.takeIf { preferred -> candidates.any { it.spinId == preferred.spinId } })
                }
                assertTrue(
                    "Android-selected suggestion must satisfy identity and quantity filters at index ${index + 1}",
                    chosen == null || (
                        eligible.any { it.spinId == chosen.spinId } &&
                            isSwiggyCandidateAllowed(item, chosen) &&
                            resolveSwiggyCartQuantity(item, chosen) !is SwiggyCartQuantityResolution.Held
                        ),
                )
                val preview = chosen?.let { runCatching { swiggyPreviewItemFromParsedItem(it, item) }.getOrNull() }
                if (chosen == null || preview == null) {
                    unresolvedIndices += index + 1
                } else {
                    matchedCount += 1
                    chosenCandidates[index] = chosen
                    previews += preview
                }
                rowObservations.put(
                    JSONObject()
                        .put("rowIndex", index + 1)
                        .put("candidateCount", result.candidates.size)
                        .put("identityPassCount", identityCandidates.size)
                        .put("usableCandidateCount", eligible.size)
                        .put("chosen", chosen != null)
                        .put("usualProductUnavailable", result.usualProductUnavailable)
                        .put("catalogueMatchUnverified", result.catalogueMatchUnverified)
                        .put("searchProductsUnavailable", result.searchProductsUnavailable)
                        .put("emptyCatalogueDisposition", result.emptyCatalogueDisposition)
                        .put("retailPackCount", item.retailPackCount)
                        .put("quantityProofRequired", item.requiresIntentQuantityProof),
                )
                if (probe.caseId == "synthetic-15" && probe.instruction == SYNTHETIC_15_INSTRUCTION &&
                    (chosen == null || preview == null)) {
                    rowObservations.getJSONObject(rowObservations.length() - 1).put("syntheticHeldQuantityDiagnostics",
                        synthetic15HeldQuantityDiagnostics(probe.caseId, probe.instruction, response.draft.items,
                            parsedItems, index, identityCandidates))
                }
                if (probe.caseId == PACKAGE_EVIDENCE_CASE_ID || probe.caseId == "synthetic-15") {
                    // A counterfactual on THIS response, not a second search or cart request.
                    // Reassess the source item: evidence bound to the wider set cannot be reused.
                    val prefix = result.copy(candidates = result.candidates.take(8))
                    val prefixUsable = swiggyUsableCandidates(
                        assessSwiggyIntentQuantity(parsedItems[index], prefix), prefix,
                    )
                    var quantityPresent = 0
                    var quantityValid = 0
                    var productFormAllowed = 0
                    var quantityConflict = 0
                    val holdBuckets = mutableMapOf<String, Int>()
                    result.candidates.forEach { candidate ->
                        if (candidate.catalogueQuantity != null) quantityPresent++
                        if (candidate.catalogueQuantityFields() != null) quantityValid++
                        if (swiggyProductFormsAllowed(
                                listOf(item.query, item.strictMatchPhrase.orEmpty()), item.avoidPhrases,
                                swiggyRawCatalogueFields(candidate),
                            )) productFormAllowed++
                        if (swiggyCatalogueQuantityConflict(candidate)) quantityConflict++
                        val resolution = resolveSwiggyCartQuantity(item, candidate)
                        if (resolution is SwiggyCartQuantityResolution.Held) {
                            val bucket = quantityHoldBucket(resolution.reason)
                            holdBuckets[bucket] = (holdBuckets[bucket] ?: 0) + 1
                        }
                    }
                    rowObservations.getJSONObject(rowObservations.length() - 1)
                        .put("catalogueQuantityPresentCount", quantityPresent)
                        .put("catalogueQuantityValidCount", quantityValid)
                        .put("productFormAllowedCount", productFormAllowed)
                        .put("catalogueQuantityConflictCount", quantityConflict)
                        .put("rawQuantityProofIssuePresent",
                            item.untypedSourceNumericIssue() != null ||
                                (item.requiresIntentQuantityProof && item.intentQuantityProvenance == null))
                        .put("healthProductHold", swiggyNeedsExactHealthProduct(item))
                        .put("quantityHoldReasonBuckets", JSONObject().apply {
                            listOf("catalogue_or_source_proof", "physical_or_package", "other").forEach { key ->
                                put(key, holdBuckets[key] ?: 0)
                            }
                        })
                    val selectedCheck = when {
                        chosen == null -> "no_selection"
                        else -> {
                            val resolved = resolveSwiggyCartQuantity(item, chosen)
                            val boundEvidence = chosen.catalogueQuantity?.takeIf { evidence ->
                                !chosen.catalogueQuantityInvalid && chosen.skuId?.isNotBlank() == true &&
                                    evidence.spinId == chosen.spinId && evidence.skuId == chosen.skuId &&
                                    chosen.catalogueQuantityFields() != null &&
                                    !swiggyCatalogueQuantityConflict(chosen)
                            }
                            val exactOnePieceDescription = boundEvidence?.fields?.quantityDescription?.trim()
                                ?.matches(Regex("1[ \\t]+(?:piece|pc)", RegexOption.IGNORE_CASE)) == true
                            val physicalPackProposal = (resolved as? SwiggyCartQuantityResolution.RetailProposal)?.let { proposal ->
                                val measure = when (val contents = proposal.contents) {
                                    is SwiggyRetailOfferContents.DisplayOnly -> groceryPackMeasures(contents.display)
                                        .singleOrNull()
                                    is SwiggyRetailOfferContents.Proven -> setOf(contents.measure).singleOrNull()
                                    is SwiggyRetailOfferContents.ProvenComposite, is SwiggyRetailOfferContents.NamedUnits,
                                    is SwiggyRetailOfferContents.SellingSizeLabel -> null
                                }
                                measure?.dimension == GroceryPackDimension.WEIGHT ||
                                    measure?.dimension == GroceryPackDimension.VOLUME
                            } == true
                            when {
                                exactOnePieceDescription -> "bound_variation_quantity_description_exactly_one_piece"
                                physicalPackProposal -> "physical_weight_or_volume_pack_proposal"
                                else -> "no_independent_one_piece_evidence"
                            }
                        }
                    }
                    val selectedOrdinal = chosen?.let { candidate -> result.candidates.indexOfFirst { it === candidate } } ?: -1
                    val selectedResolution = chosen?.let { resolveSwiggyCartQuantity(item, it) }
                    val selectedCartUnits = when (selectedResolution) {
                        is SwiggyCartQuantityResolution.Exact -> selectedResolution.cartUnits
                        is SwiggyCartQuantityResolution.RetailProposal -> selectedResolution.cartUnits
                        is SwiggyCartQuantityResolution.Held, null -> 0
                    }
                    rowObservations.getJSONObject(rowObservations.length() - 1)
                        .put("selectedCandidateOrdinal", selectedOrdinal)
                        .put("sameReplyFirstEightUsable", prefixUsable.size)
                        .put("selectedCartUnits", selectedCartUnits)
                        .put("selectedCatalogueCheck", selectedCheck)
                }
            }
            Log.i(
                "BetaAgent",
                "intent_catalog_readonly case=${probe.caseId} items=${parsedItems.size} candidates=$candidateCount " +
                    "identity_pass=$identityPassCount identity_rejected=$identityRejectedCount " +
                    "usable_candidates=$quantityCompatibleCount quantity_rejected=$quantityRejectedCount " +
                    "quantity_reject_reasons=$quantityRejectReasons unresolved=${unresolvedIndices.size}",
            )

            // The coordinator already applied the preparation's unresolved-text gate.
            // Raw residuals are a diagnostic, not a second router.
            val wholeRequest = if (unresolvedIndices.isEmpty())
                SwiggyCartReviewRequest.build(assessedItems, chosenCandidates, emptySet()) else null
            if (dietaryProbe != null) observation.put("dietarySizeEvidence", DietarySizeCanaryOracle.report(
                response.draft.items, assessedItems, chosenCandidates, previews, wholeRequest)
                .put("productionCatalogueConfirmationRequired", recommendations.any { it.requiresConfirmation })
                .put("productionQuantityProposalCount", wholeRequest?.quantityProposals?.size ?: 0))
            if (stockPieceProbe != null) observation.put("stockPieceControlBindings",
                stockPieceBindings(probe, response.draft.items, assessedItems, chosenCandidates, wholeRequest))
            if (mixedPackProbe != null) {
                val complete = wholeRequest != null && wholeRequest.requestedItems == consolidateSwiggyRequestedItems(previews)
                val evidence = mixedPackSellerEvidence(probe.caseId, parsedItems.size, chosenCandidates,
                    wholeRequest?.requestedItems, complete)
                observation.put("selectedRowCount", chosenCandidates.size).put("previewRowCount", previews.size)
                    .put("requestRowCount", wholeRequest?.requestedItems?.size ?: 0)
                    .put("sellerEvidenceRetained", evidence != null)
                if (evidence != null) observation.put("privateSelectedSellerEvidence", evidence)
            }
            if (probe.caseId == ENGLISH_PRODUCE_CASE_ID || nativeMeasuredReference) {
                val independent = if (nativeMeasuredReference) ProduceReferenceOracle.judgeNativeMeasured(
                    probe.caseId, parsedItems.size, chosenCandidates, wholeRequest?.requestedItems)
                    else ProduceReferenceOracle.judge(parsedItems.size, chosenCandidates, wholeRequest?.requestedItems)
                observation.put("independentProduceGoldVerdict", independent.verdict.name)
                    .put("independentProduceGoldReason", independent.reason)
                    .put("independentProduceGoldScope", if (nativeMeasuredReference)
                        if (nativeMeasuredProbe?.stockInformed == true) "stock_informed_availability_control_dev_only"
                        else "predeclared_native_measured_dev_only" else "predeclared_two_plain_english_produce_rows_only")
                if (nativeMeasuredReference) observation
                    .put("catalogueMatchUnverifiedRowCount", recommendations.count { it.catalogueMatchUnverified })
                    .put("searchProductsUnavailableRowCount", recommendations.count { it.searchProductsUnavailable })
                    .put("usualProductUnavailableRowCount", recommendations.count { it.usualProductUnavailable })
            }
            if (probe.caseId in ProduceReferenceOracle.devGold) {
                val independent = if (attestedMeasuredDev) ProduceReferenceOracle.judgeMeasuredDev(probe.caseId,
                    response.draft.items, assessedItems, chosenCandidates, wholeRequest?.requestedItems)
                    else ProduceReferenceOracle.judgeDev(probe.caseId, parsedItems.size, chosenCandidates, wholeRequest?.requestedItems)
                observation.put("independentDevGoldVerdict", independent.verdict.name)
                    .put("independentDevGoldReason", independent.reason)
                    .put("independentDevGoldScope", if (attestedMeasuredDev) "fixed_attested_measured_dev_metadata_only" else "preregistered_nov04_three_synthetic_dev_only")
                    .put("goldSourceRowCount", ProduceReferenceOracle.devGold.getValue(probe.caseId).size)
                    .put("selectedRowCount", chosenCandidates.size)
                    .put("requestRowCount", wholeRequest?.requestedItems?.size ?: 0)
                    .put("attempt", 1).put("heldOutQualification", false)
            }
            observation
                    .put("catalogueReadOrValidationHeld", false)
                    .put("caseId", probe.caseId)
                    .put("addressSource", addressSelection.source)
                    .put("rows", rowObservations)
                    .put("itemCount", parsedItems.size)
                    .put("catalogueSuggestedCount", matchedCount)
                    .put("localWholeBasketPreviewNoCart", wholeRequest != null &&
                        wholeRequest.requestedItems == consolidateSwiggyRequestedItems(previews))
                    .put("quantityProposalCount", wholeRequest?.quantityProposals?.size ?: 0)
                    .put("unresolvedIndices", JSONArray(unresolvedIndices))
                    .put("candidateCount", candidateCount)
                    .put("identityPassCount", identityPassCount)
                    .put("identityRejectedCount", identityRejectedCount)
                    .put("usableCandidateCount", quantityCompatibleCount)
                    .put("quantityRejectedCount", quantityRejectedCount)
                    .put("quantityRejectReasons", JSONObject().apply {
                        quantityRejectReasons.forEach { (reason, count) -> put(reason, count) }
                    })
                    .put("coverageResidualCount", coverageResiduals.size)
                    .put("intentLatencyMs", intentLatencyMs)
                    .put("catalogueLatencyMs", catalogueLatencyMs)
            holdFamilies?.let {
                assertEquals(quantityRejectedCount, it.values.sum())
                observation.put("quantityHoldFamilyCounts", JSONObject().apply { it.forEach { (key, count) -> put(key, count) } })
            }
            savePrivate(context, resultFile, JSONObject().put("cases", privateObservations).toString(2))
        }

        savePrivate(context, resultFile, JSONObject().put("cases", privateObservations).toString(2))
        if ((stockPieceProbe != null || dietaryProbe != null || attestedMeasuredDev) && expectedCalls.any { it == ("POST" to RECOMMENDATIONS_PATH) }) {
            assertEquals(listOf("GET" to STATUS_PATH, "GET" to ADDRESSES_PATH,
                "POST" to INTENT_PATH, "POST" to RECOMMENDATIONS_PATH), expectedCalls)
            assertEquals("One batched first-page catalogue read only", 1,
                privateObservations.getJSONObject(0).getInt("catalogueRequestCount"))
        }
        assertEquals("Only bounded status, address, intent, and recommendation calls are allowed", expectedCalls, requestLog)
    }

    @Test fun dietarySizeCanaryEvidenceOfflineFailsClosed() {
        fun offer(row: Int, fields: CatalogueQuantityFields? = null): SwiggyMcpClient.RecommendationCandidate {
            val size = if (row == 0) "1 L" else "500 g"
            val title = if (row == 0) "Lactose-free Milk Carton" else "Plain Oats Packet"
            return SwiggyMcpClient.RecommendationCandidate(spinId = "diet-spin-$row", skuId = "diet-sku-$row",
                label = "$title · $size", variant = size,
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "diet-spin-$row", "diet-sku-$row",
                    fields ?: CatalogueQuantityFields(variant = size, quantityDescription = "$title $size")))
        }
        for (row in 0..1) {
            val good = offer(row)
            assertEquals("PROVEN", DietarySizeCanaryOracle.seller(row, good))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, good.copy(catalogueQuantity = null)))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, good.copy(catalogueQuantity = good.catalogueQuantity!!.copy(skuId = "other"))))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, offer(row, CatalogueQuantityFields(variant = good.variant))))
            assertEquals("WRONG", DietarySizeCanaryOracle.seller(row, good.copy(subtitle = if (row == 0) "Contains lactose" else "Vanilla")))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, good.copy(subtitle = "Buy one get one free gift")))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, good.copy(subtitle = "2 x 500 g total")))
            assertEquals("WRONG", DietarySizeCanaryOracle.seller(row, offer(row, CatalogueQuantityFields(
                variant = good.variant, quantityDescription = if (row == 0) "Lactose-free Milk Carton 500 ml" else "Plain Oats Packet 250 g"))))
            val wrapperless = if (row == 0) "Lactose-free Milk" else "Plain Oats"
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, offer(row, CatalogueQuantityFields(
                variant = good.variant, quantityDescription = wrapperless))))
        }
        assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(0, offer(0, CatalogueQuantityFields(
            variant = "1 L", variantName = "Lactose", subTitle = "free Milk Carton"))))
        assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(0, offer(0).copy(subtitle = "Reduced lactose")))
        for (processing in listOf("Instant", "Quick")) {
            val plain = offer(1)
            assertEquals("PROVEN", DietarySizeCanaryOracle.seller(1, plain.copy(
                label = "$processing Plain Oats Packet · 500 g",
                catalogueQuantity = plain.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(
                    variant = "500 g", quantityDescription = "$processing Plain Oats Packet 500 g")))))
        }
        for (row in 0..1) {
            val plain = offer(row)
            val brand = SwiggyMcpClient.CatalogueBrandEvidence("Synthetica", plain.spinId, plain.skuId!!, "search_variation")
            val branded = plain.copy(label = "Synthetica ${plain.label}", catalogueBrand = brand,
                catalogueQuantity = plain.catalogueQuantity!!.copy(fields = plain.catalogueQuantity!!.fields.copy(
                    quantityDescription = "Synthetica ${plain.catalogueQuantity!!.fields.quantityDescription}")))
            assertEquals("PROVEN", DietarySizeCanaryOracle.seller(row, branded))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, branded.copy(catalogueBrand = brand.copy(skuId = "other"))))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, branded.copy(catalogueBrand = brand.copy(source = "untrusted"))))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, branded.copy(catalogueBrand = brand.copy(name = "Synthetica 500"))))
            assertEquals("WRONG", DietarySizeCanaryOracle.seller(row, branded.copy(subtitle = "Vanilla")))
            assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(row, branded.copy(catalogueBrand = null)))
        }
        assertEquals("UNKNOWN", DietarySizeCanaryOracle.seller(0, offer(0).copy(label = "Placebo · 1 L")))
        val sources = DietarySizeCanaryOracle.spans.mapIndexed { row, span -> GroceryIntentItem(
            if (row == 0) "lactose-free milk" else "plain oats", BigDecimal.ONE, "pack",
            (if (row == 0) 1 else 500).toBigDecimal(), if (row == 0) "l" else "g", emptyList(), emptyList(), span, false) }
        val parsed = sources.map { ParsedItem(it.sourceText, it.name) }
        val chosen = mapOf(0 to offer(0), 1 to offer(1))
        val previews = chosen.values.map { SwiggyMcpClient.RequestedItem(it.spinId, 1, "synthetic", it.skuId) }
        fun grade(items: List<GroceryIntentItem>, requests: List<SwiggyMcpClient.RequestedItem> = previews) =
            DietarySizeCanaryOracle.report(items, parsed, chosen, requests, null)
        assertEquals(2, grade(sources).getInt("provenSelectedRows"))
        assertEquals("UNKNOWN_HELD", grade(sources).getString("verdict")) // No production complete request.
        assertEquals(1, grade(sources.mapIndexed { i, item -> if (i == 0) item.copy(sourceText = "lactose-free milk") else item }).getInt("provenSelectedRows"))
        assertEquals(1, grade(sources.mapIndexed { i, item -> if (i == 0) item.copy(quantity = BigDecimal(2)) else item }).getInt("provenSelectedRows"))
        assertEquals("WRONG", grade(sources, previews.map { it.copy(quantity = 2) }).getString("verdict"))
        val safe = grade(sources).toString()
        assertFalse(safe.contains("diet-spin")); assertFalse(safe.contains("diet-sku")); assertFalse(safe.contains("Lactose"))
    }

    // App-private DEV report only; never serialize a resolver detail. A generic hold can
    // mean missing evidence, non-divisibility or the unit cap; it proves none in isolation.
    internal fun diagnosticQuantityHoldFamily(reason: String): String = when (reason) {
        "quantity_not_proven" -> "unresolved_conversion"
        "measured_produce_offer_unproven" -> "measured_offer_guard"
        "catalogue_evidence_not_proven" -> "catalogue_evidence"
        "seller_limit_invalid", "seller_limit_exceeded" -> "seller_purchase_limit"
        "named_retail_provenance_missing", "source_contents_not_proven", "generic_wrapper_not_proven",
        "composite_retail_source_not_proven", "source_pieces_not_proven", "packet_offer_source_not_proven",
        "default_source_quantity_not_proven", "retail_count_source_not_proven" -> "source_evidence"
        "source_retail_identity_not_proven", "named_retail_identity_not_proven", "generic_wrapper_identity_not_proven",
        "piece_identity_not_proven", "packet_offer_identity_not_proven", "default_identity_not_proven",
        "contents_identity_not_proven", "generic_wrapper_form_not_proven", "prepared_piece_not_proven" -> "identity_or_form"
        "named_retail_seller_size_unproven", "default_physical_size_not_proven" -> "seller_physical_size"
        "default_bundle_not_proven", "bundle_not_proven", "composite_named_unit_not_proven",
        "composite_retail_offer_not_proven", "composite_retail_offer_mismatch", "retail_container_not_proven",
        "catalogue_piece_contents_not_proven", "packet_offer_contents_not_proven", "generic_wrapper_offer_not_proven",
        "contents_offer_not_proven", "retail_offer_not_proven" -> "seller_pack_or_contents"
        else -> "unclassified"
    }

    @Test fun diagnosticQuantityHoldFamiliesAreBoundedOffline() {
        val sample = listOf("quantity_not_proven", "measured_produce_offer_unproven", "catalogue_evidence_not_proven",
            "source_contents_not_proven", "default_identity_not_proven", "default_physical_size_not_proven",
            "bundle_not_proven", "retail_offer_not_proven", "unexpected private text", "quantity_not_proven: private")
        assertEquals(mapOf("unresolved_conversion" to 1, "measured_offer_guard" to 1, "catalogue_evidence" to 1,
            "source_evidence" to 1, "identity_or_form" to 1, "seller_physical_size" to 1,
            "seller_pack_or_contents" to 2, "unclassified" to 2),
            sample.groupingBy(::diagnosticQuantityHoldFamily).eachCount())
    }

    @Test fun attestedMeasuredDevGoldUsesOriginalSpansAndIndependentSelectedMassOffline() {
        for ((caseId, spans) in ProduceReferenceOracle.measuredDevSources) {
            val gold = ProduceReferenceOracle.devGold.getValue(caseId)
            val sources = spans.mapIndexed { i, span -> GroceryIntentItem(gold[i].subject.replace('_', ' '),
                BigDecimal(gold[i].total), "g", null, "unspecified", emptyList(), emptyList(), span, false) }
            val parsed = sources.map { ParsedItem(it.sourceText, it.name) }
            fun offer(i: Int, title: String = gold[i].subject.replace('_', ' '), pack: Int = gold[i].total) =
                SwiggyMcpClient.RecommendationCandidate("attested-dev-$i", "$title · $pack g", variant = "$pack g", skuId = "attested-dev-sku-$i",
                    catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "attested-dev-$i", "attested-dev-sku-$i",
                        CatalogueQuantityFields(packSize = "$pack g")))
            val chosen = gold.indices.associateWith { offer(it) }
            val requests = chosen.values.map { SwiggyMcpClient.RequestedItem(it.spinId, 1, "synthetic", it.skuId) }
            fun grade(c: Map<Int, SwiggyMcpClient.RecommendationCandidate> = chosen,
                s: List<GroceryIntentItem> = sources, p: List<ParsedItem> = parsed,
                r: List<SwiggyMcpClient.RequestedItem>? = requests) = ProduceReferenceOracle.judgeMeasuredDev(caseId, s, p, c, r).verdict
            assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, grade())
            assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, grade(c = chosen + (0 to offer(0, pack = gold[0].total / 2)),
                r = requests.mapIndexed { i, r -> if (i == 0) r.copy(quantity = 2) else r }))
            assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(r = requests.mapIndexed { i, r -> if (i == 0) r.copy(quantity = 2) else r }))
            assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, grade(r = null))
            assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, grade(c = chosen - 0))
            assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, grade(c = chosen + (0 to chosen.getValue(0).copy(catalogueQuantity = null))))
            assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(c = chosen + (0 to offer(0, pack = gold[0].total + 1))))
            assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(c = chosen + (0 to offer(0, title = "tomato"))))
            assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, grade(s = sources.mapIndexed { i, s -> if (i == 0) s.copy(sourceText = "cropped") else s }))
            assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, grade(p = parsed.mapIndexed { i, p -> if (i == 0) p.copy(rawText = "cropped") else p }))
            // Gold order is independent of a provider's array ordering, without editing actual rows.
            val order = gold.indices.reversed().toList()
            assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, grade(
                c = order.mapIndexed { new, old -> new to chosen.getValue(old) }.toMap(),
                s = order.map(sources::get), p = order.map(parsed::get)))
            if (caseId == "exposed-basic078-produce-4") {
                assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(c = chosen + (0 to offer(0, "sweet potato"))))
                assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(c = chosen + (1 to offer(1, "potato"))))
                assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(c = chosen + (1 to offer(1, "sweet potato chips"))))
            }
        }
    }

    @Test fun independentProduceGoldAdversarialOffline() {
        fun offer(id: String, label: String, weight: String) = SwiggyMcpClient.RecommendationCandidate(
            spinId = id, skuId = "$id-sku", label = label,
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", id, "$id-sku",
                CatalogueQuantityFields(packSize = weight)),
        )
        val potato = offer("synthetic-potato", "Potato", "500 g")
        val chilli = offer("synthetic-chilli", "Green Chillies", "100 g")
        fun request(c: SwiggyMcpClient.RecommendationCandidate, units: Int) =
            SwiggyMcpClient.RequestedItem(c.spinId, units, "synthetic", c.skuId)
        fun judge(p: SwiggyMcpClient.RecommendationCandidate = potato, units: Int = 2,
                  c: SwiggyMcpClient.RecommendationCandidate = chilli) =
            ProduceReferenceOracle.judge(2, mapOf(0 to p, 1 to c), listOf(request(p, units), request(c, 1))).verdict
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, judge())
        val joined = potato.copy(label = "Potato · 500 g", variant = "500 g")
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, judge(joined))
        val wireJoined = SwiggyMcpClient.parseRecommendations(JSONObject().put("candidates", JSONArray().put(
            JSONObject().put("spinId", potato.spinId).put("skuId", potato.skuId).put("name", "Potato")
                .put("label", "Potato · 500 g").put("variant", "500 g")
                .put("catalogueQuantity", JSONObject().put("version", 1).put("source", "search_variation")
                    .put("spinId", potato.spinId).put("skuId", potato.skuId)
                    .put("fields", JSONObject().put("packSize", "500 g"))))).toString()).candidates.single()
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, judge(wireJoined))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(joined.copy(variant = "100 g")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(joined.copy(variant = "")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(joined.copy(label = "Potato · 500 g · 500 g")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(joined.copy(label = "Potato · ")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(joined.copy(
            catalogueQuantity = potato.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(packSize = "0.5 kg")))))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(joined.copy(subtitle = "Green Chilli")))
        // Aggregate basket contents cannot repair a choice attached to the wrong source row.
        assertEquals(ProduceReferenceOracle.Result(ProduceReferenceOracle.Verdict.WRONG,
            "selected_source_row_identity"), ProduceReferenceOracle.judge(2,
            mapOf(0 to chilli, 1 to potato), listOf(request(potato, 2), request(chilli, 1))))
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, judge(potato.copy(
            catalogueQuantity = potato.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(
                packSize = "500 g", quantityDescription = "0.5 kg")))))
        // Matching retrieved alternatives are irrelevant: only the supplied actual choice is graded.
        val retrieved = listOf(potato, potato.copy(label = "Potato Chips"))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge(retrieved[1]))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge(units = 1))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge(offer("synthetic-third", "Potato", "333 g"), 3))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge(c = potato))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge(c = offer("synthetic-other-potato", "Potato", "100 g")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, ProduceReferenceOracle.judge(2,
            mapOf(0 to potato), listOf(request(potato, 2))).verdict)
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(
            catalogueQuantity = potato.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(
                packSize = "500 g", quantityDescription = "1 kg")))))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(label = "आलू")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(variant = "Premium")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(subtitle = "Green Chilli")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(variant = "2 x 500 g")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(label = "500 g Potato")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(label = "Potato 500 g")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(catalogueQuantity = null)))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(variant = "Baby")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(variant = "Organic")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(variant = "Red")))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(variant = "500 g",
            catalogueQuantity = potato.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(variantName = "Potato")))))
        val reusedSku = chilli.copy(skuId = potato.skuId,
            catalogueQuantity = chilli.catalogueQuantity!!.copy(skuId = potato.skuId!!))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge(c = reusedSku))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge(potato.copy(
            catalogueQuantity = potato.catalogueQuantity!!.copy(skuId = "other"))))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, ProduceReferenceOracle.judge(2,
            mapOf(0 to potato, 1 to chilli), listOf(request(potato, 2), request(chilli, 1), request(chilli, 1))).verdict)
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, ProduceReferenceOracle.judge(2,
            mapOf(0 to potato, 1 to chilli), listOf(request(potato, 2).copy(skuId = "other"), request(chilli, 1))).verdict)
    }

    @Test fun prospectiveDevOracleSyntheticControlsWithoutNetwork() {
        fun offer(id: String, title: String, amount: String, extra: String? = null) =
            SwiggyMcpClient.RecommendationCandidate(id, title, skuId = "$id-sku",
                catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", id, "$id-sku",
                    CatalogueQuantityFields(variantName = title, packSize = amount, subTitle = extra)))
        fun judge(id: String, offers: List<SwiggyMcpClient.RecommendationCandidate>, quantities: List<Int>) =
            ProduceReferenceOracle.judgeDev(id, offers.size, offers.mapIndexed { i, c -> i to c }.toMap(),
                offers.mapIndexed { i, c -> SwiggyMcpClient.RequestedItem(c.spinId, quantities[i], "synthetic", c.skuId) }).verdict
        val english = listOf(offer("dev-okra", "Fresh Okra", "500 g"),
            offer("dev-onion", "Fresh Red Onion", "1 kg"), offer("dev-cucumber", "Whole Fresh Cucumber", "1 piece"))
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, judge("new-en-produce-3", english, listOf(1, 1, 2)))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge("new-en-produce-3",
            english.toMutableList().apply { set(1, offer("dev-onion", "Fresh Onion", "1 kg")) }, listOf(1, 1, 2)))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge("new-en-produce-3",
            english.toMutableList().apply { set(1, offer("dev-onion", "Fresh White Onion", "1 kg")) }, listOf(1, 1, 2)))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge("new-en-produce-3",
            english.toMutableList().apply { set(2, offer("dev-cucumber", "Whole Fresh Cucumber", "500 g")) }, listOf(1, 1, 2)))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge("new-en-produce-3",
            english.toMutableList().apply { set(2, offer("dev-cucumber", "Fresh Cucumber", "1 piece")) }, listOf(1, 1, 2)))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge("new-en-produce-3",
            english.toMutableList().apply { set(2, offer("dev-cucumber", "Whole Fresh Cucumber", "0.5 piece")) }, listOf(1, 1, 4)))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge("new-en-produce-3", english, listOf(1, 1, 1)))
        var milk = offer("dev-milk", "Amul Taaza Toned Milk", "1 L", "tetra pack")
        milk = milk.copy(catalogueBrand = SwiggyMcpClient.CatalogueBrandEvidence("Amul", milk.spinId, milk.skuId!!, "search_variation"))
        val tomato = offer("dev-tomato", "Fresh Tomato", "500 g")
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, judge("new-roman-pack-2", listOf(milk, tomato), listOf(1, 1)))
        val halfLitre = milk.copy(catalogueQuantity = milk.catalogueQuantity!!.copy(
            fields = milk.catalogueQuantity!!.fields.copy(packSize = "500 ml")))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge("new-roman-pack-2", listOf(halfLitre, tomato), listOf(2, 1)))
        val noTetra = milk.copy(catalogueQuantity = milk.catalogueQuantity!!.copy(
            fields = milk.catalogueQuantity!!.fields.copy(subTitle = null)))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge("new-roman-pack-2", listOf(noTetra, tomato), listOf(1, 1)))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge("new-roman-pack-2", listOf(milk.copy(catalogueBrand = null), tomato), listOf(1, 1)))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge("new-roman-pack-2", listOf(milk.copy(subtitle = "Full cream"), tomato), listOf(1, 1)))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge("new-roman-pack-2", listOf(milk.copy(subtitle = "Pouch"), tomato), listOf(1, 1)))
        val hindi = listOf(offer("dev-potato", "Fresh Potato", "500 g"),
            offer("dev-chilli", "Fresh Green Chilli", "250 g"), offer("dev-lemon", "Whole Fresh Lemon", "1 piece"))
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, judge("new-hi-produce-3", hindi, listOf(2, 1, 4)))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge("new-hi-produce-3",
            hindi.toMutableList().apply { set(2, offer("dev-lemon", "Whole Fresh Lime", "1 piece")) }, listOf(2, 1, 4)))
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, judge("new-hi-produce-3",
            hindi.toMutableList().apply { set(2, offer("dev-lemon", "Whole Fresh Regional Lemon", "1 piece")) }, listOf(2, 1, 4)))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, judge("new-hi-produce-3",
            hindi.toMutableList().apply { set(0, offer("dev-potato", "Potato Chips", "500 g")) }, listOf(2, 1, 4)))
    }

    private fun prospectiveDevProbe(caseId: String): ProbeCase? = when (caseId) {
        "fresh-hi-okra-carrot-2" -> ProbeCase(caseId, "बेटा, आधा किलो भिंडी और ढाई सौ ग्राम गाजर मंगा दो।",
            listOf(ExpectedItem("okra", 500, setOf("g", "kg")), ExpectedItem("carrot", 250, setOf("g", "kg"))),
            requiredProvider = GroceryIntentProvider.GEMINI)
        "exposed-basic078-produce-4" -> ProbeCase(caseId, "दो किलो आलू, एक किलो शकरकंद, लहसुन सौ ग्राम और हरी मिर्च पचास ग्राम भेज देना।",
            listOf(ExpectedItem("potato", 2000), ExpectedItem("sweet potato", 1000), ExpectedItem("garlic", 100), ExpectedItem("green chilli", 50)),
            requiredProvider = GroceryIntentProvider.GEMINI)
        "new-en-produce-3" -> ProbeCase(caseId,
            "Please get 500 g okra, 1 kg red onions, and two whole cucumbers.", listOf(
                ExpectedItem("okra", 500, setOf("g")), ExpectedItem("red onion", 1, setOf("kg")),
                ExpectedItem("cucumber", 2, setOf("count"))))
        "new-roman-pack-2" -> ProbeCase(caseId,
            "Amul Taaza toned milk ka 1 litre tetra pack aur 500 gram tamatar bhejna.", listOf(
                ExpectedItem("milk", 1, setOf("l", "pack")), ExpectedItem("tomato", 500, setOf("g"))))
        "new-hi-produce-3" -> ProbeCase(caseId,
            "एक किलो आलू, 250 ग्राम हरी मिर्च और चार नींबू चाहिए।", listOf(
                ExpectedItem("potato", 1, setOf("kg")), ExpectedItem("green chilli", 250, setOf("g")),
                ExpectedItem("lemon", 4, setOf("count"))))
        else -> null
    }

    @Test fun nativeMeasuredReferenceFixtureIsOnlyDiagnosticWithoutNetwork() {
        val probe = requireNotNull(nativeMeasuredProbe(NATIVE_MEASURED_REFERENCE_CASE_ID))
        fun row(name: String, quantity: Int, unit: String) = GroceryIntentItem(name, BigDecimal(quantity), unit,
            null, "unspecified", emptyList(), emptyList(), name, false)
        assertExpectedIntentItems(probe, listOf(row("आलू", 1, "kg"), row("हरी मिर्च", 100, "g")))
        assertExpectedIntentItems(probe, listOf(row("potatoes", 1, "kg"), row("green chillies", 100, "g")))
        assertThrows(AssertionError::class.java) {
            assertExpectedIntentItems(probe, listOf(row("potato chips", 1, "kg"), row("हरी मिर्च", 100, "g")))
        }
        assertThrows(AssertionError::class.java) {
            assertExpectedIntentItems(probe, listOf(row("आलू", 1, "kg"), row("हरी मिर्च", 250, "g")))
        }
    }

    @Test fun nativeMeasuredBasic042SyntheticControlsWithoutNetwork() {
        val probe = requireNotNull(nativeMeasuredProbe("native-measured-basic042-3"))
        fun row(name: String, quantity: String, unit: String) = GroceryIntentItem(name, BigDecimal(quantity), unit,
            null, "unspecified", emptyList(), emptyList(), name, false)
        assertExpectedIntentItems(probe, listOf(row("आलू", "1", "kg"), row("टमाटर", "0.5", "kg"), row("हरी मिर्च", "50", "g")))
        assertEquals(GroceryIntentProvider.DEEPSEEK, probe.requiredProvider)
        assertEquals(listOf("native", "exactEnglish", "other"), listOf("आलू", "tomato", "tomato surprise").map(::nativeDiagnosticNameShape))
        fun offer(id: String, title: String, weight: String) = SwiggyMcpClient.RecommendationCandidate(id, title, skuId = "$id-sku",
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", id, "$id-sku", CatalogueQuantityFields(packSize = weight)))
        val offers = listOf(offer("basic-potato", "Potato", "1 kg"), offer("basic-tomato", "Tomato", "500 g"),
            offer("basic-chilli", "Green Chilli", "50 g"))
        val requests = offers.map { SwiggyMcpClient.RequestedItem(it.spinId, 1, "synthetic", it.skuId) }
        fun grade(chosen: List<SwiggyMcpClient.RecommendationCandidate>, requested: List<SwiggyMcpClient.RequestedItem> = requests) =
            ProduceReferenceOracle.judgeNativeMeasured(probe.caseId, 3, chosen.mapIndexed { i, c -> i to c }.toMap(), requested).verdict
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, grade(offers))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(listOf(offers[1], offers[0], offers[2])))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(offers, requests.mapIndexed { i, r -> if (i == 2) r.copy(quantity = 2) else r }))
    }

    @Test fun stockInformedMarketLegendControlDoesNotExpandEarlierGoldWithoutNetwork() {
        val id = "market-legend-availability-control-2"
        val probe = requireNotNull(nativeMeasuredProbe(id))
        assertTrue(probe.stockInformed)
        assertEquals(GroceryIntentProvider.DEEPSEEK, probe.requiredProvider)
        fun offer(key: String, title: String, weight: String) = SwiggyMcpClient.RecommendationCandidate(key,
            "$title · $weight", variant = weight, skuId = "$key-sku", catalogueQuantity =
                CatalogueQuantityEvidence(1, "search_variation", key, "$key-sku", CatalogueQuantityFields(packSize = weight)))
        val potato = offer("stock-potato", "Potato (Aloo Gadde)", "1 kg")
        val chilli = offer("stock-chilli", "Green Chilli (Hasiru Menasinakaayi)", "100 g")
        fun requests(p: SwiggyMcpClient.RecommendationCandidate, c: SwiggyMcpClient.RecommendationCandidate) =
            listOf(p, c).map { SwiggyMcpClient.RequestedItem(it.spinId, 2, "synthetic", it.skuId) }
        fun grade(p: SwiggyMcpClient.RecommendationCandidate = potato, c: SwiggyMcpClient.RecommendationCandidate = chilli) =
            ProduceReferenceOracle.judgeNativeMeasured(id, 2, mapOf(0 to p, 1 to c), requests(p, c)).verdict
        assertEquals(ProduceReferenceOracle.Verdict.VERIFIED, grade())
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, ProduceReferenceOracle.judge(2,
            mapOf(0 to potato, 1 to chilli), requests(potato, chilli)).verdict)
        assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, ProduceReferenceOracle.judgeNativeMeasured(
            NATIVE_MEASURED_REFERENCE_CASE_ID, 2, mapOf(0 to potato, 1 to chilli), requests(potato, chilli)).verdict)
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(chilli, potato))
        assertEquals(ProduceReferenceOracle.Verdict.WRONG, grade(c = offer("stock-chilli", "Green Chilli (Hasiru Menasinakaayi)", "50 g")))
        listOf(potato.copy(label = "Potato (Aloo Gadde)"), potato.copy(label = "Potato (Aloo Gadd) · 1 kg"),
            potato.copy(label = "Organic Potato (Aloo Gadde) · 1 kg"), potato.copy(variant = "500 g"),
            potato.copy(skuId = "different"), potato.copy(catalogueQuantity = null),
            offer("stock-potato", "Potato (Aloo Gadde)", "2 x 1 kg"),
            potato.copy(subtitle = "Tomato"), potato.copy(catalogueQuantity = potato.catalogueQuantity!!.copy(
                fields = CatalogueQuantityFields(packSize = "1 kg", quantityDescription = "500 g"))))
            .forEach { assertEquals(ProduceReferenceOracle.Verdict.UNKNOWN, grade(it)) }
    }

    private fun synthetic15DiagnosticFixture(): List<Pair<String, Int>> = listOf(
        "1 milk" to 1, "2 bread" to 2, "3 eggs" to 3, "1 rice" to 1, "2 bananas" to 2,
        "1 apple" to 1, "2 tomatoes" to 2, "3 onions" to 3, "1 potato" to 1, "2 biscuits" to 2,
        "1 curd" to 1, "2 oranges" to 2, "1 soap" to 1, "2 tea" to 2, "1 sugar" to 1,
    ).also { fixture ->
        check(fixture.size == 15 && fixture.map { it.first }.distinct().size == 15)
        check(fixture.joinToString(", ") { it.first } == SYNTHETIC_15_INSTRUCTION)
    }

    /** Numeric seller facts only. Identity eligibility/resolution remain production decisions;
     * fixture-source alignment is independent of model order, never proof of product correctness. */
    private fun synthetic15HeldQuantityDiagnostics(caseId: String, instruction: String,
        draftRows: List<GroceryIntentItem>, parsedRows: List<com.example.beta.automation.ParsedItem>, rowIndex: Int,
        identityEligible: List<SwiggyMcpClient.RecommendationCandidate>): JSONObject {
        val result = JSONObject().put("sourceBinding", "unbound").put("diagnosticOnly", true)
            .put("independentSkuCorrectness", false).put("productionResolutionAuthoritative", true)
        if (caseId != "synthetic-15" || instruction != SYNTHETIC_15_INSTRUCTION) return result
        val fixture = synthetic15DiagnosticFixture()
        val phrases = fixture.map { it.first }.toSet()
        if (draftRows.size != 15 || parsedRows.size != 15 || rowIndex !in parsedRows.indices ||
            draftRows.map { it.sourceText }.toSet() != phrases || parsedRows.map { it.rawText }.toSet() != phrases ||
            identityEligible.size > 24) return result
        val parsed = parsedRows[rowIndex]
        val ordinal = fixture.indexOfFirst { it.first == parsed.rawText }.takeIf { it >= 0 } ?: return result
        val (source, goldCount) = fixture[ordinal]
        val start = instruction.indexOf(source)
        if (start < 0 || instruction.indexOf(source, start + 1) >= 0 ||
            start != fixture.take(ordinal).sumOf { it.first.length + 2 }) return result
        val draft = draftRows.singleOrNull { it.sourceText == source } ?: return result
        if (draft.quantityUnit != "count" || draft.quantity?.compareTo(BigDecimal(goldCount)) != 0 ||
            (parsed.quantity as? com.example.beta.automation.Quantity.Count)?.n != goldCount || parsed.retailPackCount) return result
        var divides = 0; var nonDivisible = 0; var exceeds = 0; var physicalOnly = 0; var unknown = 0
        val pieces = sortedMapOf<Int, Int>()
        val physical = mutableMapOf<String, MutableList<BigDecimal>>()
        identityEligible.forEach { candidate ->
            if (candidate.catalogueQuantity == null || candidate.catalogueQuantityIssue() != null ||
                swiggyCatalogueQuantityConflict(candidate)) { unknown++; return@forEach }
            val count = swiggyCatalogueSourcePieceCount(candidate, parsed.strictMatchPhrase)
            val measure = swiggyCatalogueSourcePhysicalMeasure(candidate)
            when {
                count != null && measure == null -> {
                    pieces[count] = (pieces[count] ?: 0) + 1
                    when { count > goldCount -> exceeds++; goldCount % count == 0 -> divides++; else -> nonDivisible++ }
                }
                count == null && measure != null && measure.baseValue.signum() > 0 &&
                    measure.baseValue <= BigDecimal(1_000_000) -> {
                    val unit = when (measure.dimension) { GroceryPackDimension.WEIGHT -> "g"; GroceryPackDimension.VOLUME -> "ml"; else -> null }
                    if (unit == null) unknown++ else { physicalOnly++; physical.getOrPut(unit) { mutableListOf() }.add(measure.baseValue) }
                }
                else -> unknown++
            }
        }
        return result.put("sourceBinding", "bound").put("originalFixtureRow1Based", ordinal + 1)
            .put("requestedGoldCount", goldCount).put("typedQuantityUnit", "count")
            .put("identityEligibleCandidateCount", identityEligible.size).put("pieceCountDivides", divides)
            .put("pieceCountNonDivisible", nonDivisible).put("pieceCountExceeds", exceeds)
            .put("physicalMeasureOnly", physicalOnly).put("unknownOrConflicting", unknown)
            .put("sellerPieceCountHistogram", JSONObject().apply { pieces.forEach { (count, total) -> put(count.toString(), total) } })
            .put("sellerPhysicalMeasures", JSONObject().apply { physical.forEach { (unit, values) ->
                put(unit, JSONObject().put("count", values.size).put("min", values.minOrNull()).put("max", values.maxOrNull()))
            } })
    }

    @Test fun synthetic15HeldDiagnosticsBindOriginalQuotesWithoutRawDataOrIndexAssumptions() {
        val fixture = synthetic15DiagnosticFixture()
        val draft = fixture.map { (source, count) -> GroceryIntentItem(source.substringAfter(' '), BigDecimal(count),
            "count", null, "unspecified", emptyList(), emptyList(), source, false) }
        val parsed = fixture.map { (source, count) -> com.example.beta.automation.ParsedItem(source, source.substringAfter(' '),
            quantity = com.example.beta.automation.Quantity.Count(count), strictMatchPhrase = source.substringAfter(' ')) }
        fun offer(key: String, size: String) = SwiggyMcpClient.RecommendationCandidate(key, "Egg · $size", variant = size,
            skuId = "$key-sku", catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", key, "$key-sku",
                CatalogueQuantityFields(quantityDescription = size)))
        val one = offer("PRIVATE-one", "1 piece")
        val candidates = listOf(one, offer("PRIVATE-two", "2 pieces"), offer("PRIVATE-six", "6 pieces"),
            offer("PRIVATE-physical", "250 g"), one.copy(skuId = "PRIVATE-unbound"),
            one.copy(catalogueQuantity = one.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(
                quantityDescription = "1 piece", packSize = "2 pieces"))))
        fun inspect(rows: List<GroceryIntentItem> = draft, items: List<com.example.beta.automation.ParsedItem> = parsed,
                    index: Int = 2, eligible: List<SwiggyMcpClient.RecommendationCandidate> = candidates,
                    case: String = "synthetic-15", instruction: String = SYNTHETIC_15_INSTRUCTION) =
            synthetic15HeldQuantityDiagnostics(case, instruction, rows, items, index, eligible)
        val report = inspect(rows = draft.reversed(), items = parsed.reversed(), index = 12)
        assertEquals("bound", report.getString("sourceBinding"))
        assertEquals(3, report.getInt("originalFixtureRow1Based"))
        assertEquals(3, report.getInt("requestedGoldCount"))
        listOf("pieceCountDivides", "pieceCountNonDivisible", "pieceCountExceeds", "physicalMeasureOnly")
            .forEach { assertEquals(1, report.getInt(it)) }
        assertEquals(2, report.getInt("unknownOrConflicting"))
        assertEquals(1, report.getJSONObject("sellerPieceCountHistogram").getInt("6"))
        assertEquals(250.0, report.getJSONObject("sellerPhysicalMeasures").getJSONObject("g").getDouble("min"), 0.0)
        listOf(inspect(rows = draft.dropLast(1)), inspect(items = parsed.dropLast(1)),
            inspect(rows = draft.toMutableList().apply { set(2, draft[2].copy(sourceText = "eggs")) }),
            inspect(rows = draft.toMutableList().apply { set(2, draft[2].copy(sourceText = "3 eggs please")) }),
            inspect(rows = draft.toMutableList().apply { set(14, draft[0]) }),
            inspect(rows = draft.toMutableList().apply { set(2, draft[2].copy(quantity = BigDecimal(4))) }),
            inspect(rows = draft.toMutableList().apply { set(2, draft[2].copy(quantityUnit = "pack")) }),
            inspect(items = parsed.toMutableList().apply { set(2, parsed[2].copy(quantity = com.example.beta.automation.Quantity.Count(4))) }),
            inspect(case = "everyday-3"), inspect(instruction = "$SYNTHETIC_15_INSTRUCTION please"))
            .forEach { assertEquals("unbound", it.getString("sourceBinding")); assertTrue(!it.has("sellerPieceCountHistogram")) }
        val unboundSku = inspect(eligible = listOf(one.copy(skuId = "PRIVATE-changed")))
        assertEquals(1, unboundSku.getInt("unknownOrConflicting"))
        assertEquals(0, unboundSku.getJSONObject("sellerPieceCountHistogram").length())
        (fixture.map { it.first } + listOf("PRIVATE", "Egg", "1 piece", "250 g", "quantityDescription"))
            .forEach { assertTrue(!report.toString().contains(it)) }
    }

    @Test fun mixedPackProspectiveProjectionGuardsSyntheticCaseBindingAndPrivacyWithoutNetwork() {
        val id = "mixed-pack-new-en-2"
        val ids = listOf(id, "mixed-pack-new-roman-2", "mixed-pack-new-hi-2")
        ids.forEach { assertEquals(GroceryIntentProvider.GEMINI, mixedPackProbe(it)?.requiredProvider) }
        assertNull(mixedPackProbe("mixed-pack-arbitrary"))
        fun offer(key: String, title: String, size: String) = SwiggyMcpClient.RecommendationCandidate(key, title,
            skuId = "$key-sku", catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", key, "$key-sku",
                CatalogueQuantityFields(packSize = size)))
        val first = offer("123456789", "Synthetic Dates", "250 g")
        val second = offer("987654321", "Synthetic Brush", "1 piece")
        val chosen = mapOf(0 to first, 1 to second)
        val requested = listOf(SwiggyMcpClient.RequestedItem(first.spinId, 2, "must-not-project-prompt", first.skuId),
            SwiggyMcpClient.RequestedItem(second.spinId, 1, "must-not-project-prompt", second.skuId))
        fun project(c: Map<Int, SwiggyMcpClient.RecommendationCandidate> = chosen,
                    r: List<SwiggyMcpClient.RequestedItem>? = requested, complete: Boolean = true,
                    case: String = id) = mixedPackSellerEvidence(case, 2, c, r, complete)
        val evidence = requireNotNull(project())
        assertEquals(2, evidence.length())
        assertEquals(2, evidence.getJSONObject(0).getInt("requestedUnits"))
        assertTrue(evidence.getJSONObject(0).getBoolean("selectedRequestExactBinding"))
        val branded = first.copy(catalogueBrand = SwiggyMcpClient.CatalogueBrandEvidence(
            "Synthetic Brand", first.spinId, first.skuId!!, "search_variation"))
        assertEquals("Synthetic Brand", requireNotNull(project(c = mapOf(0 to branded, 1 to second)))
            .getJSONObject(0).getString("sellerBrand"))
        listOf(first.spinId, first.skuId!!, second.spinId, second.skuId!!, "must-not-project-prompt")
            .forEach { assertTrue(!evidence.toString().contains(it)) }
        assertNull(project(complete = false)); assertNull(project(case = ENGLISH_PRODUCE_CASE_ID))
        assertNull(project(c = mapOf(0 to first))); assertNull(project(r = null))
        assertNull(project(r = requested + requested[0]))
        assertNull(project(r = requested.mapIndexed { i, r -> if (i == 0) r.copy(skuId = "other") else r }))
        val badFirst = listOf(first.copy(skuId = second.skuId), first.copy(catalogueQuantityInvalid = true),
            first.copy(catalogueQuantity = first.catalogueQuantity!!.copy(skuId = "other")),
            first.copy(label = "x".repeat(241)), first.copy(subtitle = "https://private.invalid"),
            first.copy(catalogueBrand = SwiggyMcpClient.CatalogueBrandEvidence("Synthetic", "other", first.skuId!!, "search_variation")),
            first.copy(catalogueQuantity = first.catalogueQuantity!!.copy(fields = CatalogueQuantityFields(packSize = ""))))
        badFirst.forEach { assertNull(project(c = mapOf(0 to it, 1 to second))) }
    }

    private fun mixedPackProbe(caseId: String): ProbeCase? = listOf(
        ProbeCase("mixed-pack-new-en-2", "Could you get me two 250 gram packets of seedless dates and one soft toothbrush? The hard ones hurt my gums.",
            emptyList(), requiredProvider = GroceryIntentProvider.GEMINI),
        ProbeCase("mixed-pack-new-roman-2", "Mota poha, 500 gram ka ek packet le lena, aur bartan dhone ke liye Vim ki do tikki, har ek 200 gram ki.",
            emptyList(), requiredProvider = GroceryIntentProvider.GEMINI),
        ProbeCase("mixed-pack-new-hi-2", "सरसों के तेल की एक लीटर वाली एक बोतल और रसोई के लिए छोटी माचिस की तीन डिब्बियाँ ले आना।",
            emptyList(), requiredProvider = GroceryIntentProvider.GEMINI),
    ).singleOrNull { it.caseId == caseId }

    private fun stockInformedPieceProbe(caseId: String): ProbeCase? {
        if (caseId != STOCK_PIECE_CASE_ID) return null
        val instruction = SYNTHETIC_15_INSTRUCTION
            .replace("3 eggs", STOCK_EGG_PIECE_SOURCE)
            .replace("1 apple", STOCK_APPLE_PIECE_SOURCE)
        require(instruction.countSubstring(STOCK_EGG_PIECE_SOURCE) == 1 &&
            instruction.countSubstring(STOCK_APPLE_PIECE_SOURCE) == 1)
        val expected = synthetic15Expected().map { item -> when (item.identity) {
            "egg" -> ExpectedItem("egg", 10, setOf("count", "piece"))
            "apple" -> ExpectedItem("apple", 2, setOf("count", "piece"))
            else -> item
        } }
        return ProbeCase(caseId, instruction, expected, requiredProvider = GroceryIntentProvider.GEMINI,
            stockInformed = true)
    }

    private fun String.countSubstring(needle: String): Int = windowed(needle.length).count { it == needle }

    /** Evidence projection only, never adjudication. Atomic two-row projection after a complete preview.
     * Only fixed synthetic cases may retain selected seller fields for separate offline blind review. */
    private fun mixedPackSellerEvidence(caseId: String, sourceRows: Int,
        chosen: Map<Int, SwiggyMcpClient.RecommendationCandidate>, requests: List<SwiggyMcpClient.RequestedItem>?,
        completePreview: Boolean): JSONArray? {
        val probe = mixedPackProbe(caseId) ?: return null
        val requested = requests ?: return null
        if (!completePreview || sourceRows != 2 || chosen.keys != setOf(0, 1) || requested.size != 2) return null
        fun safe(value: String, cap: Int): Boolean = value.isNotBlank() && value.length <= cap && value == value.trim() &&
            value.none { it.isISOControl() || it.category in setOf(CharCategory.FORMAT, CharCategory.SURROGATE) } &&
            !Regex("://|www\\.|@|[₹$£€]|[0-9]{8,}|bearer|authorization|access.token", RegexOption.IGNORE_CASE)
                .containsMatchIn(value) && !value.contains(probe.instruction)
        if (chosen.values.map { it.skuId }.distinct().size != 2 || chosen.values.map { it.spinId }.distinct().size != 2) return null
        val projected = JSONArray()
        for (index in 0..1) {
            val candidate = chosen.getValue(index)
            val sku = candidate.skuId ?: return null
            if (listOf(candidate.spinId, sku).any { it.isBlank() || it.length > 128 || it != it.trim() || it.any(Char::isISOControl) }) return null
            val bound = requested.filter { it.spinId == candidate.spinId && it.skuId == sku }.singleOrNull() ?: return null
            if (bound.quantity !in 1..100 || !safe(candidate.label, 240) ||
                listOfNotNull(candidate.variant, candidate.subtitle).any { !safe(it, 160) }) return null
            val quantity = candidate.catalogueQuantity ?: return null
            if (candidate.catalogueQuantityInvalid || quantity.version != 1 || quantity.source != "search_variation" ||
                quantity.spinId != candidate.spinId || quantity.skuId != sku) return null
            val raw = listOf("variantName" to quantity.fields.variantName, "variant" to quantity.fields.variant,
                "packSize" to quantity.fields.packSize, "quantityDescription" to quantity.fields.quantityDescription,
                "subTitle" to quantity.fields.subTitle).filter { it.second != null }
            if (raw.isEmpty() || raw.any { !safe(requireNotNull(it.second), 160) }) return null
            val brand = candidate.catalogueBrand
            if (brand != null && (brand.spinId != candidate.spinId || brand.skuId != sku ||
                    brand.source != "search_variation" || !safe(brand.name, 120))) return null
            val fields = JSONObject().apply { raw.forEach { (key, value) -> put(key, value) } }
            projected.put(JSONObject().put("rowOrdinal", index).put("selectedRequestExactBinding", true)
                .put("sellerQuantityExactBinding", true).put("sellerBrandExactBinding", brand != null)
                .put("sellerTitle", candidate.label).put("sellerVariant", candidate.variant ?: JSONObject.NULL)
                .put("sellerSubtitle", candidate.subtitle ?: JSONObject.NULL).put("sellerQuantityFields", fields)
                .put("brandEvidencePresent", brand != null).put("sellerBrand", brand?.name ?: JSONObject.NULL)
                .put("requestedUnits", bound.quantity).put("quantityMode", bound.quantityMode.name))
        }
        return projected
    }

    private fun nativeMeasuredProbe(caseId: String): ProbeCase? = listOf(
        ProbeCase(NATIVE_MEASURED_REFERENCE_CASE_ID, NATIVE_MEASURED_REFERENCE_INSTRUCTION, listOf(
            ExpectedItem("potato", 1000, setOf("g", "kg")), ExpectedItem("green chilli", 100, setOf("g", "kg")))),
        ProbeCase("native-measured-basic042-3", "एक किलो आलू, आधा किलो टमाटर और हरी मिर्च पचास ग्राम ले आना।", listOf(
            ExpectedItem("potato", 1000, setOf("g", "kg")), ExpectedItem("tomato", 500, setOf("g", "kg")),
            ExpectedItem("green chilli", 50, setOf("g", "kg"))), requiredProvider = GroceryIntentProvider.DEEPSEEK),
        ProbeCase("market-legend-availability-control-2", "दो किलो आलू और 200 ग्राम हरी मिर्च चाहिए।", listOf(
            ExpectedItem("potato", 2000, setOf("g", "kg")), ExpectedItem("green chilli", 200, setOf("g", "kg"))),
            requiredProvider = GroceryIntentProvider.DEEPSEEK, stockInformed = true),
    ).singleOrNull { it.caseId == caseId }

    private val nativeDiagnosticNames = mapOf(
        "potato" to setOf("आलू", "potato", "potatoes"),
        "tomato" to setOf("टमाटर", "tomato", "tomatoes"),
        "green chilli" to setOf("हरी मिर्च", "green chilli", "green chillies", "green chili", "green chilies"),
    )

    private fun nativeDiagnosticNameShape(name: String): String {
        val normalized = name.trim().lowercase(java.util.Locale.ROOT)
        return when {
            Regex("[\\p{IsDevanagari}]").containsMatchIn(normalized) && !Regex("[a-z]").containsMatchIn(normalized) -> "native"
            nativeDiagnosticNames.values.flatten().filter { Regex("[a-z]").containsMatchIn(it) }.contains(normalized) -> "exactEnglish"
            else -> "other"
        }
    }

    private fun assertExpectedIntentItems(probe: ProbeCase, actual: List<GroceryIntentItem>) {
        assertEquals("${probe.caseId} item count", probe.expected.size, actual.size)
        if (probe.caseId in ProduceReferenceOracle.measuredDevSources) {
            assertTrue("Fixed original source and independently frozen amounts", ProduceReferenceOracle.measuredDevIntentMatches(probe.caseId, actual))
            return
        }
        if (nativeMeasuredProbe(probe.caseId) != null) {
            // This translation-control shape check is not a product/SKU correctness oracle.
            actual.forEachIndexed { index, item ->
                val expected = probe.expected[index]
                assertTrue("Native reference diagnostic row identity", item.name.trim().lowercase(java.util.Locale.ROOT) in nativeDiagnosticNames.getValue(expected.identity))
                val grams = item.quantity?.let { if (item.quantityUnit == "kg") it.multiply(BigDecimal(1000)) else it }
                assertTrue("Native reference diagnostic amount", grams?.compareTo(BigDecimal(expected.quantity)) == 0)
                assertTrue("Native reference diagnostic unit", item.quantityUnit in probe.expected[index].acceptableUnits)
            }
            return
        }
        probe.expected.forEach { expected ->
            val item = actual.singleOrNull { it.name.contains(expected.identity, ignoreCase = true) }
            assertNotNull("${probe.caseId} must retain typed ${expected.identity} intent", item)
            requireNotNull(item)
            assertTrue(
                "${probe.caseId} ${expected.identity} quantity",
                item.quantity?.compareTo(BigDecimal(expected.quantity)) == 0,
            )
            assertTrue(
                "${probe.caseId} ${expected.identity} quantity unit must match the fixed reference",
                item.quantityUnit in expected.acceptableUnits,
            )
        }
    }

    private fun stockPieceBindingValid(
        instruction: String, source: String, expectedPieces: Int, draftItem: GroceryIntentItem,
        item: ParsedItem, candidate: SwiggyMcpClient.RecommendationCandidate,
        preview: SwiggyMcpClient.RequestedItem,
    ): Boolean {
        if (instruction.countSubstring(source) != 1 || draftItem.sourceText != source || item.rawText != source ||
            draftItem.quantity?.compareTo(BigDecimal(expectedPieces)) != 0 ||
            draftItem.quantityUnit !in setOf("count", "piece") || draftItem.packValue != null ||
            draftItem.needsClarification || draftItem.required.isNotEmpty() ||
            draftItem.excluded.isNotEmpty() || draftItem.legacySourcePieceReceipt()?.amount?.value
                ?.compareTo(BigDecimal(expectedPieces)) != 0 ||
            item.quantity != com.example.beta.automation.Quantity.Count(expectedPieces) || !item.logicalPieceCount ||
            item.retailPackCount || item.validSourcePieceAmount()?.value?.compareTo(BigDecimal(expectedPieces)) != 0 ||
            candidate.spinId.isBlank() || candidate.skuId.isNullOrBlank() || !isSwiggyCandidateAllowed(item, candidate)) return false
        val evidence = candidate.catalogueQuantity ?: return false
        val skuId = requireNotNull(candidate.skuId)
        if (candidate.catalogueQuantityInvalid || evidence.version != 1 || evidence.source != "search_variation" ||
            evidence.spinId != candidate.spinId || evidence.skuId != skuId || candidate.catalogueQuantityFields() == null) return false
        val sellerPieces = swiggyCatalogueSourcePieceCount(candidate) ?: return false
        val resolution = resolveSwiggyCartQuantity(item, candidate) as? SwiggyCartQuantityResolution.Exact ?: return false
        if (resolution.cartUnits !in 1..20 || sellerPieces * resolution.cartUnits != expectedPieces ||
            preview.spinId != candidate.spinId || preview.skuId != skuId || preview.quantity != resolution.cartUnits) return false
        val request = SwiggyCartReviewRequest.build(listOf(item), mapOf(0 to candidate), emptySet()) ?: return false
        return (request.origin as SwiggyCartReviewOrigin.Parsed).items.single().rawText == source &&
            request.requestedItems.singleOrNull()?.let {
                it.skuId == skuId && it.spinId == candidate.spinId && it.quantity == resolution.cartUnits
            } == true
    }

    @Test
    fun stockInformedPieceBindingsRequireOriginalSourceAndSkuBoundConservationOffline() {
        fun fixture(name: String, source: String, pieces: Int): Pair<GroceryIntentItem, ParsedItem> {
            val draftItem = GroceryIntentItem(name, BigDecimal(pieces), "piece", null, "unspecified",
                emptyList(), emptyList(), source, false)
            val prepared = GroceryIntentDraft("grocery-intent-v1", true, source, listOf(draftItem), false)
                .prepareForReview().items.single()
            return draftItem to prepared
        }

        fun candidate(name: String, pieceCount: Int, id: String = "sku") = SwiggyMcpClient.RecommendationCandidate(
            spinId = id, skuId = "$id-bound", label = name, variant = "$pieceCount pieces",
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", id, "$id-bound",
                CatalogueQuantityFields(quantityDescription = "$pieceCount pieces")),
        )
        listOf(Triple("eggs", STOCK_EGG_PIECE_SOURCE, 10), Triple("apple", STOCK_APPLE_PIECE_SOURCE, 2))
            .forEachIndexed { index, (name, source, pieces) ->
                val (draftItem, prepared) = fixture(name, source, pieces)
                val offer = candidate(if (name == "eggs") "Eggs" else "Apple", pieces, "positive-$index")
                val item = assessSwiggyIntentQuantity(prepared, SwiggyMcpClient.Recommendations(listOf(offer)))
                assertFalse("A prepared item is not yet bound to its catalogue row",
                    swiggyIntentQuantityCandidateChecked(prepared, offer))
                val resolution = resolveSwiggyCartQuantity(item, offer) as? SwiggyCartQuantityResolution.Exact
                assertNotNull("Exact stock-informed piece control", resolution)
                val preview = swiggyPreviewItemFromParsedItem(offer, item)
                val instruction = "${source}, ${if (name == "eggs") STOCK_APPLE_PIECE_SOURCE else STOCK_EGG_PIECE_SOURCE}"
                assertTrue(stockPieceBindingValid(instruction, source, pieces, draftItem, item, offer, preview))
                assertFalse(stockPieceBindingValid(instruction, source, pieces, draftItem.copy(sourceText = "other"), item, offer, preview))
                assertFalse(stockPieceBindingValid(instruction, source, pieces, draftItem.copy(quantity = BigDecimal(pieces - 1)), item, offer, preview))
                assertFalse(stockPieceBindingValid(instruction, source, pieces, draftItem, item,
                    offer.copy(catalogueQuantity = offer.catalogueQuantity!!.copy(skuId = "unbound")), preview))
                assertFalse(stockPieceBindingValid(instruction, source, pieces, draftItem, item,
                    candidate(if (name == "eggs") "Eggs" else "Apple", pieces + 1, "wrong-size-$index"), preview))
                assertFalse(stockPieceBindingValid(instruction, source, pieces, draftItem, item,
                    candidate(if (name == "eggs") "Apple" else "Pineapple", pieces, "wrong-product-$index"), preview))
                assertFalse(stockPieceBindingValid(instruction, source, pieces, draftItem, item, offer, preview.copy(quantity = preview.quantity + 1)))
            }
    }

    private fun stockPieceBindings(
        probe: ProbeCase, sourceItems: List<GroceryIntentItem>, parsedItems: List<ParsedItem>,
        chosen: Map<Int, SwiggyMcpClient.RecommendationCandidate>, wholeRequest: SwiggyCartReviewRequest?,
    ): JSONObject {
        val controls = listOf(Triple("egg", STOCK_EGG_PIECE_SOURCE, 10),
            Triple("apple", STOCK_APPLE_PIECE_SOURCE, 2))
        val selected = mutableListOf<SwiggyMcpClient.RecommendationCandidate>()
        val report = JSONObject()
        controls.forEach { (identity, source, pieces) ->
            val matching = sourceItems.indices.filter { sourceItems[it].name.contains(identity, ignoreCase = true) }
            val row = JSONObject().put("uniqueSourceRow", matching.size == 1)
                .put("sourceQuoteUniqueInInstruction", probe.instruction.countSubstring(source) == 1)
            if (matching.size == 1) {
                val index = matching.single()
                val original = sourceItems[index]
                val item = parsedItems[index]
                val sourceBound = original.sourceText == source && item.rawText == source
                row.put("sourceQuoteBound", sourceBound)
                    .put("sourcePieceReceiptValid", original.legacySourcePieceReceipt()?.amount?.value
                        ?.compareTo(BigDecimal(pieces)) == 0 && item.validSourcePieceAmount()?.value
                        ?.compareTo(BigDecimal(pieces)) == 0)
                    .put("logicalPieceCount", item.logicalPieceCount)
                val candidate = chosen[index]
                if (candidate != null) {
                    require(sourceBound) { "Chosen stock-informed row did not retain its exact original source quote" }
                    val preview = swiggyPreviewItemFromParsedItem(candidate, item)
                    require(stockPieceBindingValid(probe.instruction, source, pieces, original, item, candidate, preview)) {
                        "Chosen stock-informed preview lacks unique SKU-bound piece conservation"
                    }
                    val evidence = requireNotNull(candidate.catalogueQuantity)
                    val sellerPieces = requireNotNull(swiggyCatalogueSourcePieceCount(candidate))
                    val cartUnits = (resolveSwiggyCartQuantity(item, candidate) as SwiggyCartQuantityResolution.Exact).cartUnits
                    selected += candidate
                    if (wholeRequest != null) {
                        require((wholeRequest.origin as SwiggyCartReviewOrigin.Parsed).items[index].rawText == source &&
                            wholeRequest.requestedItems.count { it.skuId == candidate.skuId } == 1) {
                            "Whole-basket request lost the stock-control source/SKU binding"
                        }
                        val requested = wholeRequest.requestedItems.singleOrNull { it.skuId == candidate.skuId }
                        require(requested != null && requested.quantity == preview.quantity && requested.spinId == candidate.spinId) {
                            "Whole-basket request changed the conserved stock-control quantity"
                        }
                    }
                    row.put("chosen", true).put("boundSkuEvidence", evidence.spinId == candidate.spinId &&
                        evidence.skuId == candidate.skuId).put("sellerPieceCount", sellerPieces)
                        .put("cartUnits", cartUnits).put("sourcePieces", pieces)
                        .put("quantityConserved", sellerPieces * cartUnits == pieces)
                        .put("previewSkuBound", preview.skuId == candidate.skuId)
                        .put("wholeBasketRequestBound", wholeRequest != null)
                } else row.put("chosen", false).put("wholeBasketRequestBound", false)
            } else row.put("sourceQuoteBound", false).put("sourcePieceReceiptValid", false)
            report.put(identity, row)
        }
        require(selected.map { it.spinId }.distinct().size == selected.size &&
            selected.map { it.skuId }.distinct().size == selected.size) {
            "Stock-informed control rows must use unique chosen SKU identities"
        }
        return report.put("independentSample", false).put("releaseScore", false)
    }

    private fun selectUniqueCurrentCartAddress(
        addresses: List<SwiggyMcpClient.SwiggyAddress>,
        currentCartAddressId: String?,
    ): SwiggyMcpClient.SwiggyAddress {
        require(!currentCartAddressId.isNullOrBlank()) { "Provider current cart address ID is missing" }
        val matches = addresses.filter { it.id == currentCartAddressId }
        check(matches.size == 1) { "Provider current cart address must match exactly one saved address" }
        return matches.single()
    }

    internal fun client(
        baseUrl: String,
        requestLog: MutableList<Pair<String, String>>,
        timeoutSeconds: Long,
        allowedRequests: Set<Pair<String, String>>? = null,
        maxRequests: Int = 8,
    ): OkHttpClient {
        val configuredUri = URI(baseUrl)
        val host = configuredUri.host
        val port = configuredUri.port.takeIf { it >= 0 } ?: 443
        val allowed = allowedRequests ?: setOf(
            "GET" to STATUS_PATH,
            "GET" to ADDRESSES_PATH,
            "POST" to INTENT_PATH,
            "POST" to RECOMMENDATIONS_PATH,
        )
        val guard = Interceptor { chain ->
            val request = chain.request()
            val methodAndPath = request.method to request.url.encodedPath
            require(methodAndPath in allowed) { "Intent catalogue request outside explicit allowlist" }
            require(
                request.url.isHttps && request.url.host == host && request.url.port == port &&
                    request.url.encodedQuery == null,
            ) { "Intent catalogue host/path must be configured HTTPS backend without query parameters" }
            synchronized(requestLog) {
                require(requestLog.size < maxRequests) { "Read-only diagnostic request budget exhausted" }
                requestLog += methodAndPath
            }
            chain.proceed(request)
        }
        return OkHttpClient.Builder()
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addNetworkInterceptor(guard)
            .build()
    }

    internal fun requestJson(
        client: OkHttpClient,
        baseUrl: String,
        installationToken: String,
        method: String,
        path: String,
        body: JSONObject? = null,
        postWire: SwiggyMcpClient.ProfiledPost? = null,
    ): String {
        require((path == INTENT_PATH || path == RECOMMENDATIONS_PATH) == (postWire != null))
        val builder = Request.Builder()
            .url("$baseUrl$path")
            .header(HEADER_BACKEND_KEY, AppConfig.backendApiKey)
            .header(HEADER_INSTALLATION_TOKEN, installationToken)
        if (postWire != null) {
            require(method == "POST" && body == null && postWire.path == path)
            postWire.applyTo(builder)
            val profiledRequest = builder.build()
            if (path == INTENT_PATH) {
                require(profiledRequest.header("X-Beta-Catalog-Profile") == null)
            } else {
                require(profiledRequest.header("X-Beta-Catalog-Profile") == "validated-window-1" &&
                    profiledRequest.header("X-Beta-Intent-Profile") == null)
            }
        } else if (method == "GET") builder.get() else {
            require(body != null)
            builder.post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        }
        client.newCall(builder.build()).execute().use { response ->
            require(response.isSuccessful) {
                val retryAfter = response.header("Retry-After")?.toIntOrNull()?.takeIf { it in 1..1_000_000 }
                "Read-only intent catalogue HTTP ${response.code}; endpoint=$path; retry_after_seconds=$retryAfter"
            }
            val source = requireNotNull(response.body) { "Empty read-only response" }.source()
            source.request(2_000_001L)
            require(source.buffer.size <= 2_000_000L) { "Read-only response exceeds bounded diagnostic size" }
            return source.readUtf8().also { require(it.isNotBlank()) { "Empty read-only response" } }
        }
    }

    private fun elapsedMs(startNanos: Long): Long = (System.nanoTime() - startNanos) / 1_000_000L

    private fun quantityHoldBucket(reason: String): String = when (reason) {
        "catalogue_evidence_not_proven", "catalogue_piece_contents_not_proven",
        "source_retail_identity_not_proven", "source_contents_not_proven", "source_pieces_not_proven",
        "retail_container_not_proven", "retail_count_source_not_proven", "quantity_not_proven",
        "packet_offer_source_not_proven", "packet_offer_identity_not_proven" -> "catalogue_or_source_proof"
        "generic_wrapper_not_proven", "generic_wrapper_offer_not_proven", "generic_wrapper_identity_not_proven",
        "composite_retail_source_not_proven", "composite_named_unit_not_proven",
        "composite_retail_offer_not_proven", "composite_retail_offer_mismatch",
        "packet_offer_contents_not_proven", "default_bundle_not_proven", "bundle_not_proven",
        "retail_offer_not_proven" -> "physical_or_package"
        else -> "other"
    }

    private fun savePrivate(context: Context, name: String, contents: String) {
        context.openFileOutput(name, Context.MODE_PRIVATE).use { it.write(contents.toByteArray(Charsets.UTF_8)) }
    }

    private data class ProbeCase(val caseId: String, val instruction: String, val expected: List<ExpectedItem>,
        val requiredProvider: GroceryIntentProvider? = null, val stockInformed: Boolean = false)
    private data class CatalogAddressSelection(
        val address: SwiggyMcpClient.SwiggyAddress,
        val source: String,
    )
    private data class ExpectedItem(
        val identity: String,
        val quantity: Int,
        val acceptableUnits: Set<String> = setOf("count", "pack"),
    )

    private fun everydayExpected() = listOf(
        ExpectedItem("milk", 1, setOf("pack")),
        ExpectedItem("chocolate", 2, setOf("count")),
        ExpectedItem("popcorn", 1, setOf("count")),
    )

    private fun synthetic15Expected() = listOf(
        ExpectedItem("milk", 1), ExpectedItem("bread", 2), ExpectedItem("egg", 3),
        ExpectedItem("rice", 1), ExpectedItem("banana", 2), ExpectedItem("apple", 1),
        ExpectedItem("tomato", 2), ExpectedItem("onion", 3), ExpectedItem("potato", 1),
        ExpectedItem("biscuit", 2), ExpectedItem("curd", 1), ExpectedItem("orange", 2),
        ExpectedItem("soap", 1), ExpectedItem("tea", 2), ExpectedItem("sugar", 1),
    )

    private fun synthetic20Expected() = synthetic15Expected() + listOf(
        ExpectedItem("oil", 2), ExpectedItem("salt", 1), ExpectedItem("toothpaste", 2),
        ExpectedItem("lentil", 1), ExpectedItem("cucumber", 2),
    )

    private fun milkTettaExpected() = listOf(
        ExpectedItem("milk", 5, setOf("pack")),
        ExpectedItem("chocolate", 2, setOf("count")),
    )

    private fun packageEvidenceExpected() = listOf(
        ExpectedItem("milk", 1, setOf("pack")),
        ExpectedItem("egg", 3, setOf("count")),
        ExpectedItem("apple", 1, setOf("count")),
    )

    private companion object {
        const val BILINGUAL_COMPARISON_FLAG = "betaBilingualCatalogComparisonReadOnly"
        const val FLAG = "betaIntentCatalogReadOnly"
        const val INCLUDE_20_FLAG = "betaIntentCatalog20Item"
        const val CASE_ID_ARGUMENT = "betaIntentCatalogCaseId"
        const val USE_CURRENT_CART_ADDRESS_FLAG = "betaIntentCatalogUseCurrentCartAddress"
        const val MILK_TETTA_CASE_ID = "milk-tetta-2"
        const val MILK_TETTA_INSTRUCTION = "5 milk tetta packs and 2 dark chocolate"
        const val PACKAGE_EVIDENCE_CASE_ID = "package-evidence-3"
        const val PACKAGE_EVIDENCE_INSTRUCTION = "one tetra pack milk and 3 eggs and 1 apple"
        const val ENGLISH_PRODUCE_CASE_ID = "english-produce-reference-2"
        const val ENGLISH_PRODUCE_INSTRUCTION = "Please get 1 kg of potatoes and 100 g of green chillies."
        const val NATIVE_MEASURED_REFERENCE_CASE_ID = "native-measured-reference-2"
        const val NATIVE_MEASURED_REFERENCE_FLAG = "betaNativeMeasuredReferenceReadOnly"
        const val NATIVE_MEASURED_REFERENCE_INSTRUCTION = "एक किलो आलू और 100 ग्राम हरी मिर्च भेज देना।"
        const val STOCK_PIECE_CASE_ID = "synthetic-15-stock-informed-pieces"
        const val STOCK_PIECE_CONTROL_FLAG = "betaStockInformedPieceControl"
        const val STOCK_PIECE_RESULT_FILE = "grocery-intent-synthetic-15-stock-informed-pieces-first-attempt.json"
        const val STOCK_EGG_PIECE_SOURCE = "10 pieces of eggs"
        const val STOCK_APPLE_PIECE_SOURCE = "2 pieces of apple"
        const val MIXED_PACK_GOLD_SHA256 = "82980B6B1C2C17153D58E867DCAA60AFDC22183505ADE268B89391271E1C33DF"
        const val RESULT_FILE = "grocery-intent-catalog-readonly-result.json"
        const val INTENT_CANARY_URL = "https://intent-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        const val CONTEXT_CANARY_URL = "https://context-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        const val STATUS_PATH = "/swiggy/status"
        const val ADDRESSES_PATH = "/swiggy/addresses"
        const val INTENT_PATH = "/swiggy/intent"
        const val RECOMMENDATIONS_PATH = "/swiggy/recommendations/batch"
        const val HEADER_BACKEND_KEY = "x-beta-backend-key"
        const val HEADER_INSTALLATION_TOKEN = "x-beta-installation-token"
        const val EVERYDAY_INSTRUCTION = "one tetra pack milk and two dark chocolate and one ready-made butter popcorn"
        const val SYNTHETIC_15_INSTRUCTION =
            "1 milk, 2 bread, 3 eggs, 1 rice, 2 bananas, 1 apple, 2 tomatoes, 3 onions, 1 potato, " +
                "2 biscuits, 1 curd, 2 oranges, 1 soap, 2 tea, 1 sugar"
        const val SYNTHETIC_20_INSTRUCTION =
            "1 milk, 2 bread, 3 eggs, 1 rice, 2 bananas, 1 apple, 2 tomatoes, 3 onions, 1 potato, " +
                "2 biscuits, 1 curd, 2 oranges, 1 soap, 2 tea, 1 sugar, 2 oil, 1 salt, " +
                "2 toothpaste, 1 lentil, 2 cucumber"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

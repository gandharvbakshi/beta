package com.example.beta

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.IntentCartQuantityMode
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matcher
import android.view.View
import org.hamcrest.Matchers.allOf
import java.math.BigDecimal
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Opt-in hosted intent diagnostic. It checks status and draft generation only; no cart APIs. */
@RunWith(AndroidJUnit4::class)
class GroceryIntentReadOnlyTest {
    @Test fun spokenAndTypedPackCountDoNotPutTheGreetingInTheBasket() {
        for (count in listOf("2", "do", "two", "ek")) {
            val phrase = "$count packets of flour aur ek bottle of oil"
            for (end in listOf("chahiye.", "le aana.")) {
                val text = "Didi, $phrase $end"
                assertEquals(phrase, standardGroceryRequestBody(text))
                val rows = prepareSwiggyMcpItems(text) { null }
                assertEquals(2, rows.size)
                assertTrue(rows.none { "didi" in it.rawText.lowercase() })
            }
        }
        assertTrue(standardGroceryRequestBody("Didi Tea, do packets chahiye.").startsWith("Didi Tea,"))
    }
    @Test
    fun interpretedNumericInventoryBindsWholeOfflineAmountsAndRejectsCroppedOrDuplicateEvidence() {
        fun assertBound(source: String, number: String, unit: String, atomText: String) {
            val amount = GroceryIntentInterpretedAmounts(source).bind(BigDecimal(number), unit)
            assertTrue("Expected exact source amount '$atomText' in synthetic input", amount != null)
            val bound = requireNotNull(amount)
            val start = source.indexOf(atomText)
            assertEquals(source, bound.source)
            assertEquals(atomText, bound.atom)
            assertEquals(start, bound.startUtf16)
            assertEquals(start + atomText.length, bound.endUtf16)
            assertEquals(atomText, source.substring(bound.startUtf16, bound.endUtf16))
            assertEquals(0, bound.value.compareTo(BigDecimal(number)))
            assertEquals(unit, bound.unit)
        }

        assertBound("a 250 g Haldiram's bhujia", "1", "count", "a")
        assertBound("a 250 g Haldiram's bhujia", "250", "g", "250")
        assertBound("एक २०० ग्राम मक्खन का पैक", "1", "count", "एक")
        assertBound("एक २०० ग्राम मक्खन का पैक", "200", "g", "२००")
        val combiningName = "one 200 g cafe\u0301 crème pack"
        assertBound(combiningName, "1", "count", "one")
        assertBound(combiningName, "200", "g", "200")
        assertBound("one and a half litre milk", "1.5", "l", "one and a half")
        assertBound("a dozen eggs", "12", "count", "a dozen")
        assertBound("𝟙L milk", "1", "l", "𝟙")

        assertNull(GroceryIntentInterpretedAmounts("one and a half litre milk").bind(BigDecimal.ONE, "count"))
        // An isolated count atom is not a ready row; the ambiguous second
        // amount must fail so both fields cannot consume the whole expression.
        assertNull(GroceryIntentInterpretedAmounts("one half litre milk").bind(BigDecimal("0.5"), "l"))
        assertNull(GroceryIntentInterpretedAmounts("x𝟙L milk").bind(BigDecimal.ONE, "l"))
        assertNull(GroceryIntentInterpretedAmounts("500 g rice and 0.5 kg rice").bind(BigDecimal("0.5"), "kg"))
        assertNull(GroceryIntentInterpretedAmounts("500 g rice and 500 g rice").bind(BigDecimal(500), "g"))
    }

    @Test
    fun repeatedNumericRolesAndNativeUnitBoundariesStayExactOffline() {
        for (source in listOf("1 bottle 1 litre milk", "🧺 1 bottle 1L milk", "१ बोतल १ लीटर दूध")) {
            val amounts = GroceryIntentInterpretedAmounts(source)
            val count = requireNotNull(amounts.bind(BigDecimal.ONE, "count"))
            val size = requireNotNull(amounts.bind(BigDecimal.ONE, "l"))
            assertTrue(count.startUtf16 < size.startUtf16)
            assertEquals(count.atom, source.substring(count.startUtf16, count.endUtf16))
            assertEquals(size.atom, source.substring(size.startUtf16, size.endUtf16))
        }
        assertEquals("ml", GroceryIntentInterpretedAmounts("२०० मिली पानी")
            .bind(BigDecimal(200), "ml")?.unit)
        assertNull(GroceryIntentInterpretedAmounts("२०० मिली पानी").bind(BigDecimal(200), "piece"))
        assertNull(GroceryIntentInterpretedAmounts("२०० मिली\u0301 पानी").bind(BigDecimal(200), "ml"))
        assertNull(GroceryIntentInterpretedAmounts("500g or 0.5kg rice").bind(BigDecimal(500), "g"))
        assertNull(GroceryIntentInterpretedAmounts("2 packs of 2 eggs").bind(BigDecimal(2), "count"))
        assertNull(GroceryIntentInterpretedAmounts("1a litre milk").bind(BigDecimal.ONE, "l"))
        for (prefix in listOf("हजार", "हज़ार", "लाख", "करोड़", "दर्जन")) {
            assertNull(GroceryIntentInterpretedAmounts("$prefix एक किलो चावल").bind(BigDecimal.ONE, "kg"))
        }
    }

    @Test
    fun liveSwiggyConnectionLifecyclePreservesReadyAndComposerDraftWhenExplicitlyOptedIn() {
        assumeTrue("Opt in with liveSwiggyConnectionLifecycle=true",
            InstrumentationRegistry.getArguments().getString(LIVE_LIFECYCLE_ARGUMENT) == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val savedDraft = SwiggyDraftStore(context).load()
        assumeTrue("A readable nonempty saved grocery draft is required; diagnostic will not overwrite it",
            !savedDraft.isNullOrEmpty())
        assumeTrue("A pending cart write requires user review; lifecycle diagnostic skipped",
            !SwiggyPendingCartStore(context).isPending())
        assumeTrue("A pending checkout attempt requires user review; lifecycle diagnostic skipped",
            !SwiggyCheckoutStore(context).isPending())
        assumeTrue("A cart mutation is in flight; lifecycle diagnostic skipped", !SwiggyCartMutationGuard.isInFlight())
        assumeTrue("Analytics consent choice must already exist; diagnostic will not change it",
            (context.applicationContext as MyApplication).analyticsConsentManager.hasSeenChoice())
        val feedbackPreferences = context.getSharedPreferences("feedback_prompt_preferences", Context.MODE_PRIVATE)
        assumeTrue("Feedback is due or pending; lifecycle diagnostic skipped without changing the answer",
            !feedbackPreferences.getBoolean("feedback_success_pending", false) &&
                BetaTelemetry.instance?.dueFeedbackMilestone() == null)
        val connectionPreferences = context.getSharedPreferences("swiggy_connection_preferences", Context.MODE_PRIVATE)
        assumeTrue("A pending connection attempt requires recovery; lifecycle diagnostic skipped",
            !connectionPreferences.getBoolean("connection_attempt_pending", false))

        val originalClients = listOf("safeRequestClient", "cartMutationClient").map { fieldName ->
            val field = SwiggyMcpClient::class.java.getDeclaredField(fieldName).apply { isAccessible = true }
            field to field.get(SwiggyMcpClient)
        }
        val lifecycleStage = java.util.concurrent.atomic.AtomicReference("initial")
        val forbiddenRequests = java.util.concurrent.atomic.AtomicInteger()
        val statusRequestAttempts = java.util.concurrent.atomic.AtomicInteger()
        val completedReadyByStage = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>()
        val cancelledClient = lifecycleStatusOnlyClient(
            AppConfig.backendBaseUrl.trim().trimEnd('/'), lifecycleStage, forbiddenRequests, statusRequestAttempts,
            completedReadyByStage,
        )
        val stateFiles = listOf("swiggy-cart-review-v1.bin", "swiggy-cart-review-v1.bin.bak",
            "swiggy-cart-review-v1.bin.new", "swiggy-cart-pending-v1", "swiggy-cart-pending-v1.bak",
            "swiggy-cart-pending-v1.new",
            "swiggy-checkout-attempt-v1", "swiggy-checkout-attempt-v1.bak", "swiggy-checkout-attempt-v1-opened",
            "swiggy-checkout-attempt-v1-opened.bak", "swiggy-checkout-attempt-v1.new",
            "swiggy-checkout-attempt-v1-opened.new")
        val noBackup = context.noBackupFilesDir
        val fileSnapshots = stateFiles.associateWith { name -> FileSnapshot.capture(java.io.File(noBackup, name)) }
        val addressPreferencesFile = java.io.File(context.applicationInfo.dataDir,
            "shared_prefs/swiggy_address_intelligence.xml")
        val addressPreferencesSnapshot = FileSnapshot.capture(addressPreferencesFile)
        val connectionPreferencesFile = java.io.File(context.applicationInfo.dataDir,
            "shared_prefs/swiggy_connection_preferences.xml")
        val connectionPreferencesSnapshot = FileSnapshot.capture(connectionPreferencesFile)
        val locationPreferencesFile = java.io.File(context.applicationInfo.dataDir,
            "shared_prefs/swiggy_location_preferences.xml")
        val locationPreferencesSnapshot = FileSnapshot.capture(locationPreferencesFile)
        var scenario: ActivityScenario<MainActivity>? = null
        try {
            originalClients.forEach { (field, _) -> field.set(SwiggyMcpClient, cancelledClient) }
            val activityScenario = ActivityScenario.launch(MainActivity::class.java)
            scenario = activityScenario
            assertLifecycleStageReady(activityScenario, "initial", lifecycleStage, completedReadyByStage)
            val initialDraft = readComposerDraft(activityScenario)
            assertTrue("Initial composer must match the pre-read saved draft", initialDraft == savedDraft)

            lifecycleStage.set("created_resumed")
            activityScenario.moveToState(Lifecycle.State.CREATED)
            activityScenario.moveToState(Lifecycle.State.RESUMED)
            assertLifecycleStageReady(activityScenario, "created_resumed", lifecycleStage, completedReadyByStage)
            assertTrue("Composer draft changed across CREATED/RESUMED", initialDraft == readComposerDraft(activityScenario))

            lifecycleStage.set("recreated")
            activityScenario.recreate()
            assertLifecycleStageReady(activityScenario, "recreated", lifecycleStage, completedReadyByStage)
            assertTrue("Composer draft changed across recreation", initialDraft == readComposerDraft(activityScenario))
            assertEquals("Forbidden Swiggy requests were blocked before network access", 0, forbiddenRequests.get())
            assertEquals("Exactly one fresh status request is allowed per lifecycle stage", 3, statusRequestAttempts.get())
        } catch (_: Exception) {
            throw AssertionError("Lifecycle diagnostic failed; request or composer data was not logged")
        } finally {
            try {
                scenario?.close()
            } finally {
                try {
                    cancelledClient.dispatcher.cancelAll()
                } finally {
                    try {
                        cancelledClient.dispatcher.executorService.shutdown()
                    } finally {
                        try {
                            cancelledClient.connectionPool.evictAll()
                        } finally {
                            originalClients.forEach { (field, value) -> field.set(SwiggyMcpClient, value) }
                        }
                    }
                }
            }
        }
        assertTrue("Saved draft content must remain unchanged after activity closure",
            SwiggyDraftStore(context).load() == savedDraft)
        assertTrue("Cart-review, pending-cart and checkout state must remain byte-identical",
            stateFiles.all { fileSnapshots.getValue(it).unchanged(java.io.File(noBackup, it)) })
        assertTrue("Remembered-address state must remain byte-identical",
            addressPreferencesSnapshot.unchanged(addressPreferencesFile))
        assertTrue("Connection preferences must remain byte-identical",
            connectionPreferencesSnapshot.unchanged(connectionPreferencesFile))
        assertTrue("Location preferences must remain byte-identical",
            locationPreferencesSnapshot.unchanged(locationPreferencesFile))
        assertEquals("Forbidden Swiggy requests were blocked before network access", 0, forbiddenRequests.get())
    }

    @Test
    fun contextTetraPackQuantityProjectionRequiresExactSourceAndKeepsPhysicalTotalDistinct() {
        assumeTrue("Synthetic Context basket regression is emulator-only",
            Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
                Build.MODEL.contains("Emulator", ignoreCase = true) ||
                Build.MODEL.contains("Android SDK", ignoreCase = true) ||
                Build.HARDWARE in setOf("goldfish", "ranchu", "cutf"))

        data class Row(val source: String, val name: String, val quantity: Int, val unit: String,
                       val required: List<String> = emptyList())
        fun draft(instruction: String, rows: List<Row>): String {
            val itemJson = rows.map { row ->
                JSONObject()
                    .put("name", row.name)
                    .put("quantity", row.quantity)
                    .put("quantity_unit", row.unit)
                    .put("pack_value", JSONObject.NULL)
                    .put("pack_unit", "unspecified")
                    .put("required", JSONArray(row.required))
                    .put("excluded", JSONArray())
                    .put("source_text", row.source)
                    .put("needs_clarification", false)
            }
            return JSONObject()
                .put("accepted", true)
                .put("draft", JSONObject()
                    .put("contract_version", GROCERY_INTENT_CONTEXT_CONTRACT)
                    .put("requires_review", true)
                    .put("instruction", instruction)
                    .put("items", JSONArray(itemJson))
                    .put("model_needs_clarification", false)
                    .put("context", JSONArray()))
                .put("model", "synthetic")
                .put("promptVersion", "context-offer-regression")
                .put("latencyMs", 1)
                .put("usage", JSONObject())
                .toString()
        }
        fun tetraOffer(id: String) = SwiggyMcpClient.RecommendationCandidate(
            spinId = id,
            skuId = "sku-$id",
            label = "Milk Tetra Pack 1 L",
            catalogueQuantity = CatalogueQuantityEvidence(
                version = 1,
                source = "search_variation",
                spinId = id,
                skuId = "sku-$id",
                fields = CatalogueQuantityFields(packSize = "1 l"),
            ),
        )
        data class Attempt(
            val assessment: GroceryIntentContextAssessment,
            val basket: GroceryIntentContextBasket?,
            val request: SwiggyCartReviewRequest?,
        )
        fun attempt(instruction: String, rows: List<Row>, candidates: List<SwiggyMcpClient.RecommendationCandidate>): Attempt {
            val assessment = GroceryIntentContextResponse.parse(draft(instruction, rows), instruction).assessForReview()
            val preparation = (assessment as? GroceryIntentContextAssessment.Prepared)?.preparation
                ?.takeIf { it.blockingIssues.isEmpty() }
            if (preparation == null) return Attempt(assessment, null, null)
            val recommendations = preparation.legacyPreparation.items.mapIndexed { index, item ->
                val candidate = candidates[index]
                SwiggyMcpClient.Recommendations(
                    candidates = listOf(candidate),
                    suggested = candidate,
                    query = swiggyRecommendationQuery(item),
                )
            }
            val basket = GroceryIntentContextBasket.create(preparation, recommendations)
            val request = basket?.let { value ->
                SwiggyCartReviewRequest.buildContext(value, candidates.indices.associateWith { candidates[it] }, emptySet())
            }
            return Attempt(assessment, basket, request)
        }

        val singleInstruction = "one tetra pack milk"
        val singleRows = listOf(Row("one tetra pack milk", "milk", 1, "count", listOf("tetrapack")))
        val singleCandidate = tetraOffer("tetra-single")
        val singleExpected = listOf(SwiggyMcpClient.RequestedItem(
            "tetra-single", 1, "Milk Tetra Pack 1 L", "sku-tetra-single", IntentCartQuantityMode.TARGET,
        ))
        val singleProjection = listOf("pack", "count").map { unit ->
            attempt(singleInstruction, singleRows.map { it.copy(unit = unit) }, listOf(singleCandidate))
        }
        singleProjection.forEachIndexed { index, result ->
            assertTrue("single tetra Context should prepare for ${listOf("pack", "count")[index]} projection: ${result.assessment}",
                result.assessment is GroceryIntentContextAssessment.Prepared)
            assertTrue("independent one-litre catalogue offer should resolve", result.basket != null)
            assertEquals(singleExpected, result.request?.requestedItems)
            assertEquals(listOf("one tetra pack milk"), result.request?.let { (it.origin as SwiggyCartReviewOrigin.Parsed).items }?.map { it.rawText })
            assertEquals(false, result.basket?.items?.single()?.logicalPieceCount)
            val wireItems = GroceryIntentContextResponse.parse(draft(singleInstruction,
                singleRows.map { it.copy(unit = listOf("pack", "count")[index]) }), singleInstruction)
                .validatedDraftSnapshot().items
            val preparation = (result.assessment as GroceryIntentContextAssessment.Prepared).preparation
            assertTrue("live Context diagnostic must use the verified source-bound offer path",
                validateCase("one_tetra_pack_milk", wireItems, preparation).isEmpty())
            assertEquals("legacy V1 diagnostic retains its original raw unit requirement", index == 0,
                validateCase("one_tetra_pack_milk", wireItems).isEmpty())
            assertTrue("wrong expected count must not pass the diagnostic",
                !contextRetailPackQuantityMatches(preparation, wireItems.single(), 2))
            assertTrue("a source quote from another request must not pass the diagnostic",
                !contextRetailPackQuantityMatches(preparation,
                    wireItems.single().copy(sourceText = "1 litre milk total"), 1))
        }
        assertEquals("pack/count projection retains identical cart mode and SKU vector",
            singleProjection[0].request?.requestedItems, singleProjection[1].request?.requestedItems)

        val mixedInstruction = "5 milk tetta packs and 2 dark chocolate"
        val mixedRows = listOf(
            Row("5 milk tetta packs", "milk", 5, "count", listOf("tetrapack")),
            Row("2 dark chocolate", "dark chocolate", 2, "count"),
        )
        val milkCandidate = tetraOffer("tetra-five")
        val chocolateCandidate = SwiggyMcpClient.RecommendationCandidate(
            spinId = "dark-chocolate-two", skuId = "sku-dark-chocolate-two", label = "Dark Chocolate 100 g",
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "dark-chocolate-two",
                "sku-dark-chocolate-two", CatalogueQuantityFields(packSize = "100 g")),
        )
        val mixedExpected = listOf(
            SwiggyMcpClient.RequestedItem("tetra-five", 5, "Milk Tetra Pack 1 L", "sku-tetra-five", IntentCartQuantityMode.TARGET),
            SwiggyMcpClient.RequestedItem("dark-chocolate-two", 2, "Dark Chocolate 100 g", "sku-dark-chocolate-two", IntentCartQuantityMode.TARGET),
        )
        val mixedProjection = listOf("pack", "count").map { milkUnit ->
            attempt(mixedInstruction, mixedRows.mapIndexed { index, row ->
                if (index == 0) row.copy(unit = milkUnit) else row
            }, listOf(milkCandidate, chocolateCandidate))
        }
        mixedProjection.forEachIndexed { index, result ->
            assertTrue("mixed Context should prepare for ${listOf("pack", "count")[index]} projection: ${result.assessment}",
                result.assessment is GroceryIntentContextAssessment.Prepared)
            assertTrue("both independently specified rows should resolve", result.basket != null)
            assertEquals("mixed row resolutions: ${listOf(milkCandidate, chocolateCandidate).mapIndexed { row, candidate -> result.basket?.resolution(row, candidate) }}",
                mixedExpected, result.request?.requestedItems)
            assertEquals(mixedRows.map { it.source }, result.request?.let { (it.origin as SwiggyCartReviewOrigin.Parsed).items }?.map { it.rawText })
            val wireItems = GroceryIntentContextResponse.parse(draft(mixedInstruction,
                mixedRows.mapIndexed { row, item -> if (row == 0) item.copy(unit = listOf("pack", "count")[index]) else item }),
                mixedInstruction).validatedDraftSnapshot().items
            assertTrue("mixed hosted diagnostic must verify retail quantity without changing other checks",
                validateCase("milk_tetta_and_dark_chocolate", wireItems,
                    (result.assessment as GroceryIntentContextAssessment.Prepared).preparation).isEmpty())
        }
        assertEquals("pack/count projection preserves the entire mixed cart vector",
            mixedProjection[0].request?.requestedItems, mixedProjection[1].request?.requestedItems)
        assertNull("title-only chocolate is not authoritative retail-quantity evidence",
            attempt(mixedInstruction, mixedRows, listOf(milkCandidate,
                chocolateCandidate.copy(label = "Dark Chocolate", catalogueQuantity = null))).request)

        val wrongOuterCount = attempt(singleInstruction,
            singleRows.map { it.copy(quantity = 2, unit = "count") }, listOf(singleCandidate))
        assertTrue("model count cannot exceed the source's one outer tetra pack",
            wrongOuterCount.assessment !is GroceryIntentContextAssessment.Prepared ||
                wrongOuterCount.assessment.preparation.blockingIssues.isNotEmpty())
        assertNull(wrongOuterCount.request)

        val physicalTotalInstruction = "1 litre milk total"
        val wrongPhysicalRole = attempt(physicalTotalInstruction,
            listOf(Row(physicalTotalInstruction, "milk", 1, "count")), listOf(tetraOffer("physical-total")))
        assertTrue("a physical total cannot be retyped as one retail pack/count",
            wrongPhysicalRole.assessment !is GroceryIntentContextAssessment.Prepared ||
                wrongPhysicalRole.assessment.preparation.blockingIssues.isNotEmpty())
        assertNull(wrongPhysicalRole.request)
    }

    @Test
    fun explicitRetailPackCountSurvivesConversionOnInstalledBuildWithoutNetwork() {
        val item = GroceryIntentItem(
            name = "milk tetra pack", quantity = BigDecimal(5), quantityUnit = "pack",
            packValue = null, packUnit = "unspecified", required = emptyList(),
            excluded = emptyList(), sourceText = "5 milk tetra packs", needsClarification = false,
        )
        val parsed = item.toParsedItem()
        assertTrue("Installed production conversion must preserve an explicit retail-pack count", parsed.retailPackCount)
        assertEquals(com.example.beta.automation.Quantity.Count(5), parsed.quantity)
    }

    @Test
    fun opensSwiggySignInOnceWhenExplicitlyOptedIn() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(OPEN_SWIGGY_SIGN_IN_ARGUMENT) == "true")

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val allowedLabels = setOf(
            context.getString(R.string.swiggy_connection_action),
            context.getString(R.string.swiggy_connection_reconnect_action),
        )

        var clickedLabel: String? = null
        onView(withId(R.id.swiggyConnectionAction)).perform(scrollTo(), object : ViewAction {
            override fun getConstraints(): Matcher<View> = isAssignableFrom(Button::class.java)
            override fun getDescription(): String = "click only Connect Swiggy or Reconnect Swiggy once"
            override fun perform(uiController: UiController, view: View) {
                val action = view as Button
                val deadline = android.os.SystemClock.elapsedRealtime() + 15_000L
                while ((!action.isEnabled || action.text?.toString() !in allowedLabels) &&
                    android.os.SystemClock.elapsedRealtime() < deadline) {
                    uiController.loopMainThreadForAtLeast(50)
                }
                val label = action.text?.toString().orEmpty()
                assertTrue("Only the Connect/Reconnect Swiggy action is permitted", label in allowedLabels)
                assertTrue("Swiggy connection action must be enabled", action.isEnabled)
                clickedLabel = label
                // Label check and click run in Espresso's UI-thread action, leaving
                // no gap for a state change into Disconnect or another action.
                action.performClick()
            }
        })
        // Never retry or interact with the browser; the user completes OTP/sign-in.
        println("Swiggy sign-in handoff: clicked=${if (clickedLabel in allowedLabels) "connect_action" else "unknown"}")
        // Keep the instrumentation alive until the asynchronous connect callback
        // opens the browser. Do not log its authorization URL or page contents.
        val device = androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        assertTrue("Swiggy browser handoff not observed; connection was not retried", device.wait(
            androidx.test.uiautomator.Until.hasObject(androidx.test.uiautomator.By.pkg("com.android.chrome")),
            15_000L,
        ))

        // Do not explicitly close the activity during browser handoff. The
        // runner may still terminate this process: OAuth must restore from
        // durable state, not rely on this ActivityScenario staying alive.
        @Suppress("UNUSED_VARIABLE")
        val retainedScenario = scenario
    }

    @Test
    fun reportsCoarseSwiggyConnectionStatusWhenExplicitlyOptedIn() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(LIVE_CONNECTION_STATUS_ARGUMENT) == "true")

        val backendBaseUrl = resolveConfiguredBackendBaseUrl()
        assertTrue("Hosted backend key is required for the opted-in status diagnostic", AppConfig.backendApiKey.isNotBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installationToken = SwiggyInstallationIdentity.installationToken(context)
        val recordedRequests = mutableListOf<Pair<String, String>>()
        val client = connectionStatusOnlyClient(backendBaseUrl, recordedRequests)

        try {
            val response = requestConnectionStatus(client, backendBaseUrl, installationToken)
            val reason = allowlistedBackendReason(response.body)
            val connectionState = allowlistedConnectionState(response.body)
            println("Swiggy connection diagnostic: http=${response.code} reason=${reason ?: "none"} state=${connectionState ?: "unknown"}")
            assertEquals("Only GET /swiggy/status may be requested", listOf("GET" to STATUS_PATH), recordedRequests)
            if (response.code !in 200..299 || connectionState != "READY") {
                throw AssertionError("Swiggy status diagnostic not READY; http=${response.code} reason=${reason ?: "none"} state=${connectionState ?: "unknown"}")
            }
        } catch (error: AssertionError) {
            throw error
        } catch (_: Exception) {
            // Do not echo exception messages: URL/request exceptions can contain
            // sensitive configuration or server-provided text.
            throw AssertionError("Swiggy status diagnostic failed; no response body or request data was logged")
        }
    }

    @Test
    fun validatesSyntheticIntentDraftsWithoutCartMutation() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(READ_ONLY_ARGUMENT) == "true")

        val backendBaseUrl = resolveBackendBaseUrl(arguments.getString(BASE_URL_ARGUMENT))
        val providerAlias = arguments.getString(PROVIDER_ARGUMENT)?.trim()?.takeIf { it.isNotEmpty() }
        require(providerAlias == null || GroceryIntentProvider.entries.any { it.requestValue == providerAlias }) {
            "Unsupported grocery-intent provider alias"
        }
        assertTrue("Hosted backend key is required for the opted-in intent pilot", AppConfig.backendApiKey.isNotBlank())

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installationToken = SwiggyInstallationIdentity.installationToken(context)
        val recordedRequests = mutableListOf<Pair<String, String>>()
        val client = readOnlyClient(backendBaseUrl, recordedRequests)
        val observations = JSONArray()
        val failedCaseIds = mutableListOf<String>()
        var completedIntentRequests = 0

        try {
            val statusBody = requestJson(
                client = client,
                baseUrl = backendBaseUrl,
                installationToken = installationToken,
                method = "GET",
                path = STATUS_PATH,
            )
            val status = SwiggyMcpClient.parseStatus(statusBody)
            assertEquals("The opted-in canary must already be connected", SwiggyMcpClient.ConnectionState.READY, status.state)

            syntheticCases().forEach { case ->
                val startNanos = System.nanoTime()
                val requestBody = JSONObject().put("instruction", case.instruction)
                providerAlias?.let { requestBody.put("provider", it) }
                val responseBody = requestJson(
                    client = client,
                    baseUrl = backendBaseUrl,
                    installationToken = installationToken,
                    method = "POST",
                    path = INTENT_PATH,
                    body = requestBody,
                )
                completedIntentRequests += 1
                val wallLatencyMs = (System.nanoTime() - startNanos) / 1_000_000.0

                var response: GroceryIntentResponse? = null
                var parsedItems: List<ParsedItem> = emptyList()
                val caseFailures = mutableListOf<String>()
                try {
                    response = GroceryIntentResponse.parse(responseBody, case.instruction)
                    parsedItems = response.draft.toParsedItems()
                    caseFailures += validateCase(case.id, response.draft.items)
                    if (swiggyMcpItemValidationMessage("", parsedItems) != null) {
                        caseFailures += "app_item_validation"
                    }
                } catch (_: Exception) {
                    caseFailures += "typed_response_or_item_conversion"
                }
                val passed = caseFailures.isEmpty()
                if (!passed) failedCaseIds += case.id
                observations.put(caseObservation(case, response, wallLatencyMs, passed, caseFailures))
            }

            assertEquals("Expected exactly one bounded intent request per synthetic utterance", 6, completedIntentRequests)
            assertTrue("Synthetic intent cases failed: ${failedCaseIds.joinToString()}", failedCaseIds.isEmpty())
        } finally {
            savePrivateArtifact(context, RESULT_FILE, JSONObject().put("cases", observations).toString())
        }
        assertBoundedCalls(recordedRequests, completedIntentRequests)
    }

    @Test
    fun validatesSyntheticContextDraftsWithoutCartMutation() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(CONTEXT_READ_ONLY_ARGUMENT) == "true")
        assertTrue("Context diagnostics require the context-enabled build", BuildConfig.BETA_INTENT_CONTEXT_ENABLED)
        val baseUrl = arguments.getString(BASE_URL_ARGUMENT)?.trim()?.trimEnd('/') ?: CONTEXT_CANARY_BASE_URL
        require(baseUrl == CONTEXT_CANARY_BASE_URL || baseUrl == resolveConfiguredBackendBaseUrl()) {
            "Context diagnostic must use its fixed canary or configured backend"
        }
        val provider = GroceryIntentProvider.entries.singleOrNull {
            it.requestValue == (arguments.getString(PROVIDER_ARGUMENT) ?: "gemini")
        } ?: error("Unsupported context provider")
        assertTrue("Hosted backend key is required", AppConfig.backendApiKey.isNotBlank())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val token = SwiggyInstallationIdentity.installationToken(context)
        val requests = mutableListOf<Pair<String, String>>()
        val client = readOnlyClient(baseUrl, requests)
        val cases = syntheticCases()
        // Retain unattempted cases after an upstream/auth failure in the original denominator.
        val observations = JSONArray().apply {
            cases.forEach { put(JSONObject().put("caseId", it.id).put("status", "not_attempted")) }
        }
        var attempted = 0
        var prepared = 0
        try {
            val status = SwiggyMcpClient.parseStatus(requestJson(
                client, baseUrl, token, "GET", STATUS_PATH,
            ))
            assertEquals("The context canary must already be connected", SwiggyMcpClient.ConnectionState.READY, status.state)
            cases.forEachIndexed { index, case ->
                val observation = JSONObject().put("caseId", case.id).put("status", "upstream_error")
                observations.put(index, observation)
                attempted++
                val start = System.nanoTime()
                val body = requestJson(
                    client, baseUrl, token, "POST", INTENT_PATH,
                    JSONObject(SwiggyMcpClient.intentPreparationWire(
                        case.instruction, provider, GroceryIntentContract.CONTEXT,
                    ).body),
                )
                observation.put("latencyMs", (System.nanoTime() - start) / 1_000_000.0)
                val failures = recordSyntheticContextObservation(case, body, observation)
                if (failures.isEmpty()) prepared++
                observation.put("status", if (failures.isEmpty()) "prepared_not_cart_verified" else "held")
                    .put("failureCategories", JSONArray(failures))
            }
            assertEquals("All original context cases must be attempted", cases.size, attempted)
            assertEquals("Context preparation smoke failures; see private aggregate evidence", cases.size, prepared)
        } catch (error: AssertionError) {
            throw error
        } catch (_: Exception) {
            throw AssertionError("Hosted context diagnostic stopped after an upstream failure; no request was retried")
        } finally {
            savePrivateArtifact(context, CONTEXT_RESULT_FILE, JSONObject()
                .put("claim", "Exposed synthetic preparation only; NOT whole-basket or cart qualification")
                .put("contract", GROCERY_INTENT_CONTEXT_CONTRACT)
                .put("provider", provider.requestValue)
                .put("denominator", cases.size).put("attempted", attempted).put("prepared", prepared)
                .put("cases", observations).toString())
            println("Context hosted diagnostic: denominator=${cases.size} attempted=$attempted prepared=$prepared")
            assertTrue("Only bounded read-only calls are allowed", requests.size <= cases.size + 1 &&
                requests.count { it == ("GET" to STATUS_PATH) } <= 1 &&
                requests.count { it == ("POST" to INTENT_PATH) } <= cases.size)
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    /** Diagnostic only: retain failed synthetic drafts, never clear a production hold. */
    private fun recordSyntheticContextObservation(case: SyntheticCase, body: String, observation: JSONObject): List<String> {
        val failures = mutableListOf<String>()
        try {
            // Retain before assessment so a held response can be replayed offline.
            // This method is used only with the six fixed synthetic utterances.
            observation.put("response", JSONObject(body))
            val response = GroceryIntentContextResponse.parse(body, case.instruction)
            when (val assessment = response.assessForReview()) {
                is GroceryIntentContextAssessment.Held -> {
                    failures += "context_review_required"
                    observation.put("blockingIssueKinds", JSONArray(assessment.blockingIssues.map { it.kind.name }))
                }
                is GroceryIntentContextAssessment.Prepared -> {
                    val preparation = assessment.preparation
                    failures += validateCase(case.id, response.validatedDraftSnapshot().items, preparation)
                    if (preparation.blockingIssues.isNotEmpty()) failures += "context_review_required"
                    if (swiggyMcpItemValidationMessage("", preparation.legacyPreparation.items) != null) {
                        failures += "app_item_validation"
                    }
                    observation.put("pendingCountRows", preparation.pendingCounts.size)
                    observation.put("contextEntryCount", preparation.proposals.size)
                    observation.put("blockingIssueKinds", JSONArray(preparation.blockingIssues.map { it.kind.name }))
                }
            }
        } catch (_: Exception) {
            failures += "typed_context_or_preparation_rejected"
        }
        return failures
    }

    @Test
    fun heldSyntheticContextEvidenceIsRetainedWithoutCountingAsPrepared() {
        val case = syntheticCases().first()
        val body = JSONObject().put("accepted", true).put("model", "synthetic")
            .put("promptVersion", "held-evidence-regression").put("latencyMs", 1).put("usage", JSONObject())
            .put("draft", JSONObject().put("contract_version", GROCERY_INTENT_CONTEXT_CONTRACT)
                .put("requires_review", true).put("instruction", case.instruction)
                .put("model_needs_clarification", true).put("context", JSONArray())
                .put("items", JSONArray().put(JSONObject().put("name", "samosa").put("quantity", 1)
                    .put("quantity_unit", "count").put("pack_value", JSONObject.NULL).put("pack_unit", "unspecified")
                    .put("required", JSONArray()).put("excluded", JSONArray())
                    .put("source_text", case.instruction).put("needs_clarification", true))))
            .toString()
        val observation = JSONObject()
        val failures = recordSyntheticContextObservation(case, body, observation)
        assertEquals(listOf("context_review_required"), failures)
        assertEquals(JSONObject(body).toString(), observation.getJSONObject("response").toString())
        assertTrue(observation.getJSONArray("blockingIssueKinds").length() > 0)
        assertTrue(!observation.has("pendingCountRows"))
    }

    @Test
    fun exportsOnlyDerivedInstallationIdentityWhenExplicitlyOptedIn() {
        val arguments = InstrumentationRegistry.getArguments()
        assumeTrue(arguments.getString(IDENTITY_EXPORT_ARGUMENT) == "true")

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val token = SwiggyInstallationIdentity.installationToken(context)
        val identity = MessageDigest.getInstance("SHA-256")
            .digest(INSTALLATION_ID_PREFIX.toByteArray(Charsets.UTF_8) + decodeBase64Url(token))
            .joinToString("") { byte -> "%02x".format(byte) }
        savePrivateArtifact(context, IDENTITY_FILE, identity)
        assertEquals(64, identity.length)
        assertTrue(identity.all { it in '0'..'9' || it in 'a'..'f' })
    }

    private fun validateCase(
        caseId: String,
        items: List<GroceryIntentItem>,
        contextPreparation: GroceryIntentContextPreparation? = null,
    ): List<String> {
        val failures = mutableListOf<String>()
        fun expect(label: String, condition: Boolean) {
            if (!condition) failures += "$caseId:$label"
        }
        fun hasQuantity(item: GroceryIntentItem?, value: Int, unit: String): Boolean = when {
            item == null -> false
            // Context's generated count subtype is not a retail-unit verdict.
            // These two fixed pack fixtures must resolve an independently specified
            // synthetic offer through the real source-bound basket pipeline.
            contextPreparation != null && unit == "pack" ->
                contextRetailPackQuantityMatches(contextPreparation, item, value)
            else -> item.quantity?.compareTo(BigDecimal(value)) == 0 && item.quantityUnit == unit
        }
        fun oneItem(): GroceryIntentItem? {
            expect("item_count", items.size == 1)
            return items.singleOrNull()
        }

        when (caseId) {
            "one_samosa" -> {
                val item = oneItem()
                expect("samosa_identity", item?.name?.contains("samosa", ignoreCase = true) == true)
                expect("quantity_one", hasQuantity(item, 1, "count"))
            }
            "one_tetra_pack_milk" -> {
                val item = oneItem()
                expect("milk_identity", item?.name?.contains("milk", ignoreCase = true) == true)
                expect("quantity_one_pack", hasQuantity(item, 1, "pack"))
                expect("tetra_pack_constraint", preservesTetraPackConstraint(item))
            }
            "one_lean_milk" -> {
                val item = oneItem()
                expect("milk_identity", item?.name?.contains("milk", ignoreCase = true) == true)
                expect("quantity_one", hasQuantity(item, 1, "count"))
                expect("low_fat_constraint", item?.required?.contains("low_fat") == true)
            }
            "milk_less_cream" -> {
                val item = oneItem()
                expect("milk_identity", item?.name?.contains("milk", ignoreCase = true) == true)
                expect("quantity_unspecified", item != null && item.quantity == null && item.quantityUnit == "unspecified")
                expect("low_fat_constraint", item?.required?.contains("low_fat") == true)
            }
            "sugar_free_ready_made_tea" -> {
                val item = oneItem()
                expect("tea_identity", item?.name?.contains("tea", ignoreCase = true) == true)
                expect("quantity_unspecified", item != null && item.quantity == null && item.quantityUnit == "unspecified")
                expect("sugar_free_constraint", item?.required?.contains("sugar_free") == true)
                // Evidence in the enforced name is equivalent to a duplicated tag.
                // Conversion and catalogue-safety regression tests cover both representations.
                expect("ready_to_drink_constraint", item != null &&
                    "readytodrink" in swiggyIdentityTokens(item.toParsedItem().strictMatchPhrase.orEmpty()))
            }
            "milk_tetta_and_dark_chocolate" -> {
                expect("item_count", items.size == 2)
                val milk = items.singleOrNull { it.name.contains("milk", ignoreCase = true) }
                val chocolate = items.singleOrNull { it.name.contains("chocolate", ignoreCase = true) }
                expect("milk_quantity_five_packs", hasQuantity(milk, 5, "pack"))
                expect("tetra_pack_constraint", preservesTetraPackConstraint(milk))
                expect("chocolate_quantity_two", hasQuantity(chocolate, 2, "count"))
            }
            else -> failures += "$caseId:unknown_case"
        }
        return failures
    }

    /** Diagnostic only: synthetic offer evidence, not live catalogue/cart success.
     * Keep the old V1 wire checks separate; never equate arbitrary count and pack. */
    private fun contextRetailPackQuantityMatches(
        preparation: GroceryIntentContextPreparation, item: GroceryIntentItem, expected: Int,
    ): Boolean {
        if (item.quantityUnit !in setOf("pack", "count") ||
            item.quantity?.compareTo(BigDecimal(expected)) != 0) return false
        val index = preparation.itemSources.indexOfFirst { it.text == item.sourceText }
        if (index < 0) return false
        val candidate = SwiggyMcpClient.RecommendationCandidate(
            spinId = "synthetic-tetra", skuId = "synthetic-tetra-sku", label = "Milk Tetra Pack 1 L",
            catalogueQuantity = CatalogueQuantityEvidence(1, "search_variation", "synthetic-tetra",
                "synthetic-tetra-sku", CatalogueQuantityFields(packSize = "1 l")),
        )
        val catalogue = preparation.legacyPreparation.items.mapIndexed { row, parsed ->
            SwiggyMcpClient.Recommendations(if (row == index) listOf(candidate) else emptyList(),
                query = swiggyRecommendationQuery(parsed))
        }
        val basket = GroceryIntentContextBasket.create(preparation, catalogue) ?: return false
        val preview = basket.preview(index, candidate) ?: return false
        return basket.items[index].rawText == item.sourceText && !basket.items[index].logicalPieceCount &&
            basket.items[index].quantity == com.example.beta.automation.Quantity.Count(expected) &&
            preview.spinId == candidate.spinId && preview.skuId == candidate.skuId &&
            preview.quantity == expected && preview.quantityMode == IntentCartQuantityMode.TARGET
    }

    private fun preservesTetraPackConstraint(item: GroceryIntentItem?): Boolean {
        // Form may live in the enforced name OR a required tag. Validate the
        // product matcher that uses it, rather than requiring duplicated JSON.
        val parsed = item?.toParsedItem() ?: return false
        return "tetrapack" in swiggyIdentityTokens(parsed.strictMatchPhrase.orEmpty()) &&
            listOf("Milk Pouch 500 ml", "Milk Bottle 500 ml", "UHT Milk 500 ml").none {
                swiggyMatchesProductIdentity(parsed, it)
            }
    }

    private fun caseObservation(
        case: SyntheticCase,
        response: GroceryIntentResponse?,
        wallLatencyMs: Double,
        passed: Boolean,
        failureCategories: List<String>,
    ): JSONObject = JSONObject()
        .put("caseId", case.id)
        .put("latencyMs", wallLatencyMs)
        .put("passed", passed)
        .put("failureCategories", JSONArray(failureCategories))
        .put("model", response?.model ?: JSONObject.NULL)
        .put("promptVersion", response?.promptVersion ?: JSONObject.NULL)
        .put("items", JSONArray().apply {
            response?.draft?.items.orEmpty().forEach { item ->
                put(
                    JSONObject()
                        .put("name", item.name)
                        .put("quantity", item.quantity?.toDouble() ?: JSONObject.NULL)
                        .put("quantityUnit", item.quantityUnit)
                        .put("packValue", item.packValue?.toDouble() ?: JSONObject.NULL)
                        .put("packUnit", item.packUnit)
                        .put("required", JSONArray(item.required))
                        .put("excluded", JSONArray(item.excluded))
                        .put("needsClarification", item.needsClarification),
                )
            }
        })

    private fun resolveBackendBaseUrl(requested: String?): String {
        val configured = AppConfig.backendBaseUrl.trim().trimEnd('/')
        val resolved = requested?.trim()?.trimEnd('/') ?: configured
        require(resolved == configured || resolved == INTENT_CANARY_BASE_URL) {
            "Intent pilot backend must be the configured backend or the fixed intent canary"
        }
        require(URI(resolved).scheme == "https") { "Intent pilot backend must use HTTPS" }
        return resolved
    }

    private fun resolveConfiguredBackendBaseUrl(): String {
        val configured = AppConfig.backendBaseUrl.trim().trimEnd('/')
        require(URI(configured).scheme == "https") { "Status diagnostic backend must use HTTPS" }
        require(!URI(configured).host.isNullOrBlank()) { "Status diagnostic backend host is required" }
        return configured
    }

    private data class FileSnapshot(val existed: Boolean, val bytes: ByteArray?) {
        fun unchanged(file: java.io.File): Boolean = file.exists() == existed &&
            (!existed || bytes?.contentEquals(file.readBytes()) == true)

        companion object {
            fun capture(file: java.io.File) = FileSnapshot(file.exists(), if (file.exists()) file.readBytes() else null)
        }
    }

    private fun lifecycleStatusOnlyClient(
        baseUrl: String,
        stage: java.util.concurrent.atomic.AtomicReference<String>,
        forbidden: java.util.concurrent.atomic.AtomicInteger,
        statusRequestAttempts: java.util.concurrent.atomic.AtomicInteger,
        completedReadyByStage: java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>,
    ): OkHttpClient {
        val configured = URI(baseUrl)
        require(configured.scheme == "https" && !configured.host.isNullOrBlank())
        val allowedPort = if (configured.port == -1) 443 else configured.port
        return OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addInterceptor { chain ->
                val request = chain.request()
                val attempt = statusRequestAttempts.incrementAndGet()
                if (attempt > 3) {
                    forbidden.incrementAndGet()
                    throw java.io.IOException("Lifecycle diagnostic request limit exceeded")
                }
                val allowed = request.method == "GET" && request.url.encodedPath == STATUS_PATH &&
                    request.url.encodedQuery == null && request.url.isHttps && request.url.host == configured.host &&
                    request.url.port == allowedPort
                if (!allowed) {
                    forbidden.incrementAndGet()
                    throw java.io.IOException("Lifecycle diagnostic request blocked")
                }
                val requestStage = stage.get()
                val response = chain.proceed(request)
                val ready = response.code in 200..299 && allowlistedConnectionState(
                    response.peekBody(64 * 1024).string(),
                ) == "READY"
                if (ready) completedReadyByStage.computeIfAbsent(requestStage) {
                    java.util.concurrent.atomic.AtomicInteger()
                }.incrementAndGet()
                response
            }
            .build()
    }

    private fun assertLifecycleStageReady(
        scenario: ActivityScenario<MainActivity>,
        stageName: String,
        stage: java.util.concurrent.atomic.AtomicReference<String>,
        completedReadyByStage: java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>,
    ) {
        val expectedStatus = InstrumentationRegistry.getInstrumentation().targetContext
            .getString(R.string.swiggy_connection_ready)
        onView(allOf(withId(R.id.swiggyConnectionStatus), isAssignableFrom(android.widget.TextView::class.java)))
            .perform(object : ViewAction {
                override fun getConstraints(): Matcher<View> = allOf(
                    withId(R.id.swiggyConnectionStatus), isAssignableFrom(android.widget.TextView::class.java),
                )

                override fun getDescription(): String = "wait for a fresh READY status and visible composer at $stageName"

                override fun perform(uiController: UiController, view: View) {
                    val deadline = SystemClock.uptimeMillis() + 12_000L
                    var ready = false
                    while (SystemClock.uptimeMillis() < deadline) {
                        val composerVisible = view.rootView
                            .findViewById<android.widget.EditText>(R.id.orderCommandInput)?.isShown == true
                        val hasFreshReadyStatus = (completedReadyByStage[stageName]?.get() ?: 0) > 0
                        ready = stage.get() == stageName && hasFreshReadyStatus &&
                            (view as android.widget.TextView).text.toString() == expectedStatus && composerVisible
                        if (ready) break
                        uiController.loopMainThreadForAtLeast(50)
                    }
                    assertTrue("A fresh READY status request and visible READY composer were not observed for stage $stageName", ready)
                }
            })
    }

    private fun readComposerDraft(scenario: ActivityScenario<MainActivity>): String {
        val result = java.util.concurrent.atomic.AtomicReference("")
        scenario.onActivity { activity ->
            result.set(activity.findViewById<android.widget.EditText>(R.id.orderCommandInput).text?.toString().orEmpty())
        }
        return result.get()
    }

    private fun connectionStatusOnlyClient(
        baseUrl: String,
        recordedRequests: MutableList<Pair<String, String>>,
    ): OkHttpClient {
        val configured = URI(baseUrl)
        val allowedHost = configured.host
        val allowedPort = configured.port
        val guard = Interceptor { chain ->
            val request = chain.request()
            require(request.method == "GET" && request.url.encodedPath == STATUS_PATH && request.url.encodedQuery == null) {
                "Status diagnostic request is outside its GET-only allowlist"
            }
            require(request.url.isHttps && request.url.host == allowedHost && request.url.port ==
                (if (allowedPort == -1) 443 else allowedPort)) {
                "Status diagnostic request host is not configured backend"
            }
            synchronized(recordedRequests) { recordedRequests += request.method to request.url.encodedPath }
            chain.proceed(request)
        }
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addNetworkInterceptor(guard)
            .build()
    }

    private fun requestConnectionStatus(
        client: OkHttpClient,
        baseUrl: String,
        installationToken: String,
    ): CoarseStatusResponse {
        val request = Request.Builder()
            .url("$baseUrl$STATUS_PATH")
            .header(HEADER_BACKEND_KEY, AppConfig.backendApiKey)
            .header(HEADER_INSTALLATION_TOKEN, installationToken)
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            return CoarseStatusResponse(response.code, body)
        }
    }

    private fun allowlistedBackendReason(body: String): String? = runCatching {
        val root = JSONObject(body)
        sequenceOf(root.optString("reason"), root.optJSONObject("detail")?.optString("reason"))
            .firstOrNull { it in ALLOWED_STATUS_REASONS }
    }.getOrNull()

    private fun allowlistedConnectionState(body: String): String? = runCatching {
        val root = JSONObject(body)
        val raw = sequenceOf("connectionState", "connection_state", "state", "status")
            .mapNotNull { key -> root.optString(key).takeIf { it.isNotBlank() } }
            .firstOrNull()
            ?: if (root.optBoolean("ready", root.optBoolean("isReady", false)) ||
                root.optBoolean("connected", root.optBoolean("isConnected", false))) "READY" else null
        raw?.uppercase()?.takeIf { it in ALLOWED_CONNECTION_STATES }
    }.getOrNull()

    private fun readOnlyClient(baseUrl: String, recordedRequests: MutableList<Pair<String, String>>): OkHttpClient {
        val configuredHost = URI(baseUrl).host
        val canaryHost = URI(INTENT_CANARY_BASE_URL).host
        val guard = Interceptor { chain ->
            val request = chain.request()
            val methodAndPath = request.method to request.url.encodedPath
            require(
                methodAndPath == ("GET" to STATUS_PATH) || methodAndPath == ("POST" to INTENT_PATH),
            ) { "Intent pilot request is outside the read-only allowlist" }
            require(request.url.isHttps && request.url.host in setOf(configuredHost, canaryHost)) {
                "Intent pilot request host is not allowed"
            }
            synchronized(recordedRequests) { recordedRequests += methodAndPath }
            chain.proceed(request)
        }
        return OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .addNetworkInterceptor(guard)
            .build()
    }

    private fun requestJson(
        client: OkHttpClient,
        baseUrl: String,
        installationToken: String,
        method: String,
        path: String,
        body: JSONObject? = null,
    ): String {
        require((method == "GET" && path == STATUS_PATH) || (method == "POST" && path == INTENT_PATH))
        val builder = Request.Builder()
            .url("$baseUrl$path")
            .header(HEADER_BACKEND_KEY, AppConfig.backendApiKey)
            .header(HEADER_INSTALLATION_TOKEN, installationToken)
        if (method == "GET") {
            builder.get()
        } else {
            require(body != null)
            builder.post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
        }
        client.newCall(builder.build()).execute().use { response ->
            require(response.isSuccessful) { "Intent pilot HTTP ${response.code}" }
            return response.body?.string().orEmpty()
        }
    }

    private fun assertBoundedCalls(requests: List<Pair<String, String>>, completedIntentRequests: Int) {
        val intentCalls = requests.count { it == ("POST" to INTENT_PATH) }
        val statusCalls = requests.count { it == ("GET" to STATUS_PATH) }
        assertTrue("Intent requests must not exceed the six synthetic cases", intentCalls in 0..6)
        assertEquals("Connected status must be read exactly once", 1, statusCalls)
        assertEquals(completedIntentRequests, intentCalls)
        assertEquals(requests.size, intentCalls + statusCalls)
    }

    private fun savePrivateArtifact(context: Context, fileName: String, contents: String) {
        context.openFileOutput(fileName, Context.MODE_PRIVATE).use { output ->
            output.write(contents.toByteArray(Charsets.UTF_8))
        }
    }

    private fun decodeBase64Url(value: String): ByteArray = Base64.decode(
        value,
        Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
    )

    private fun syntheticCases() = listOf(
        SyntheticCase("one_samosa", "one samosa"),
        SyntheticCase("one_tetra_pack_milk", "one tetra pack milk"),
        SyntheticCase("one_lean_milk", "one lean milk"),
        SyntheticCase("milk_less_cream", "milk with less cream"),
        SyntheticCase("sugar_free_ready_made_tea", "sugar-free ready-made tea"),
        SyntheticCase("milk_tetta_and_dark_chocolate", "5 milk tetta packs and 2 dark chocolate"),
    )

    private data class SyntheticCase(val id: String, val instruction: String)

    private data class CoarseStatusResponse(val code: Int, val body: String)

    private companion object {
        const val READ_ONLY_ARGUMENT = "betaIntentReadOnly"
        const val CONTEXT_READ_ONLY_ARGUMENT = "betaIntentContextReadOnly"
        const val IDENTITY_EXPORT_ARGUMENT = "betaIntentIdentityExport"
        const val LIVE_CONNECTION_STATUS_ARGUMENT = "liveSwiggyConnectionStatus"
        const val LIVE_LIFECYCLE_ARGUMENT = "liveSwiggyConnectionLifecycle"
        const val OPEN_SWIGGY_SIGN_IN_ARGUMENT = "betaOpenSwiggySignIn"
        const val BASE_URL_ARGUMENT = "betaIntentBaseUrl"
        const val PROVIDER_ARGUMENT = "betaIntentProvider"
        const val RESULT_FILE = "grocery-intent-readonly-result.json"
        const val CONTEXT_RESULT_FILE = "grocery-intent-context-readonly-result.json"
        const val IDENTITY_FILE = "grocery-intent-pilot-id.txt"
        const val INTENT_CANARY_BASE_URL = "https://intent-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        const val CONTEXT_CANARY_BASE_URL = "https://context-canary---beta-backend-staging-kvuem5t7mq-el.a.run.app"
        const val STATUS_PATH = "/swiggy/status"
        const val INTENT_PATH = "/swiggy/intent"
        const val HEADER_BACKEND_KEY = "x-beta-backend-key"
        const val HEADER_INSTALLATION_TOKEN = "x-beta-installation-token"
        val ALLOWED_STATUS_REASONS = setOf(
            "swiggy_not_connected", "swiggy_reconnect_required", "swiggy_connection_unavailable",
            "unauthorized", "installation_token_missing", "installation_identity_missing", "installation_identity_invalid",
        )
        val ALLOWED_CONNECTION_STATES = setOf("READY", "DISCONNECTED", "RECONNECT_REQUIRED")
        const val INSTALLATION_ID_PREFIX = "beta-installation-v1\u0000"
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

package com.example.beta

import android.os.Build
import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.hasSibling
import androidx.test.espresso.matcher.ViewMatchers.hasDescendant
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import com.example.beta.SwiggyMcpClient.CartPlan
import com.example.beta.SwiggyMcpClient.CartPlanChange
import com.example.beta.SwiggyMcpClient.RecommendationCandidate
import com.example.beta.SwiggyMcpClient.RequestedItem
import com.example.beta.SwiggyMcpClient.SwiggyAddress
import com.example.beta.SwiggyMcpClient.SwiggyMcpResult
import com.example.beta.automation.ParsedItem
import com.example.beta.automation.Quantity
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matchers.allOf
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.hamcrest.CoreMatchers.containsString
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okio.Buffer

/** Coordinator integration coverage with emulator-only state protection and synthetic HTTP only. */
@RunWith(AndroidJUnit4::class)
class SwiggyQuantityProposalCoordinatorTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val stateNames = listOf(
        "swiggy-cart-pending-v1", "swiggy-cart-pending-v1.bak",
        "swiggy-cart-review-v1.bin", "swiggy-cart-review-v1.bin.bak", "swiggy-cart-review-v1.bin.new",
        "grocery-intent-constraints-v1.bin", "grocery-intent-constraints-v1.bin.bak",
        "grocery-intent-constraints-v1.bin.new",
    )
    private lateinit var originalClients: Map<String, OkHttpClient>
    private lateinit var originalFiles: Map<String, ByteArray?>
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private val beforeApplyCalls = AtomicInteger(0)
    private val announcements = CopyOnWriteArrayList<String>()
    private val editCalls = AtomicInteger(0)
    private val syntheticResponseBodies = ConcurrentHashMap<String, String>()
    private val syntheticResponseLatches = ConcurrentHashMap<String, CountDownLatch>()
    private val syntheticRequestLatches = ConcurrentHashMap<String, CountDownLatch>()
    private val syntheticResponseGates = ConcurrentHashMap<String, CountDownLatch>()
    private val syntheticAfterTransportGates = ConcurrentHashMap<String, CountDownLatch>()
    private val syntheticIntentBodies = CopyOnWriteArrayList<String>()

    @Before
    fun preserveLocalStateAndInstallSyntheticNetwork() {
        assumeTrue("Instrumentation must run on an emulator, never a physical phone", isEmulator())
        assertFalse("Do not run while a real cart mutation is active", SwiggyCartMutationGuard.isInFlight())
        originalFiles = stateNames.associateWith { name ->
            File(context.noBackupFilesDir, name).takeIf { it.isFile }?.readBytes()
        }
        originalClients = listOf("safeRequestClient", "cartMutationClient").associateWith { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .get(SwiggyMcpClient) as OkHttpClient
        }
        installSyntheticClients()
        syntheticResponseBodies.clear()
        syntheticResponseLatches.clear()
        syntheticRequestLatches.clear()
        syntheticResponseGates.clear()
        syntheticAfterTransportGates.clear()
        syntheticIntentBodies.clear()
        // This is an isolated offline emulator. Restore these exact records in
        // @After; never clear app data or touch the owner's physical-phone state.
        stateNames.forEach { name ->
            val file = File(context.noBackupFilesDir, name)
            check(!file.exists() || file.delete()) { "Unable to isolate emulator test state" }
        }
    }

    @After
    fun restoreOriginalClientsAndFiles() {
        if (!::originalClients.isInitialized) return
        originalClients.forEach { (name, client) ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, client)
        }
        originalFiles.forEach { (name, bytes) ->
            val file = File(context.noBackupFilesDir, name)
            if (bytes == null) file.delete() else file.writeBytes(bytes)
        }
    }

    @Test
    fun unacknowledgedProposalCannotReachBeforeApplyOrAnyCartRequest() {
        val fixture = launchReview(proposal = true)
        try {
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
            assertFalse(SwiggyPendingCartStore(context).isPending())
            assertEquals(null, SwiggyCartReviewStore(context).load())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun unacknowledgedContextProposalStopsBeforeBeforeApplyOrCartRequest() {
        val fixture = launchReview(proposal = true, context = true)
        try {
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
            assertFalse(SwiggyPendingCartStore(context).isPending())
            assertEquals(null, SwiggyCartReviewStore(context).load())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun matchingAcknowledgementCallsBeforeApplyExactlyOnceAndStopsBeforeNetworkWrite() {
        val fixture = launchReview(proposal = true)
        try {
            if (InstrumentationRegistry.getArguments().getString("captureQuantityReview") == "true") {
                onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                    .check(matches(isDisplayed()))
                    .check(matches(withText("Please check these cart changes")))
                awaitReviewFrame(fixture)
                androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    .takeScreenshot(File(context.getExternalFilesDir(null), "quantity-review-title-synthetic.png"))
                onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                    .perform(scrollTo())
                    .check(matches(isDisplayed()))
                    .check(matches(withText("I checked the 1 suggested pack amount(s) marked above.")))
                awaitReviewFrame(fixture)
                androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    .takeScreenshot(File(context.getExternalFilesDir(null), "quantity-review-synthetic.png"))
                onView(withId(R.id.swiggyStepQuantityAcknowledgementHelper)).inRoot(isDialog())
                    .perform(scrollTo())
                    .check(matches(isDisplayed()))
                    .check(matches(withText("Beta only adds the suggested amounts if you tick this box.")))
                awaitReviewFrame(fixture)
                androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    .takeScreenshot(File(context.getExternalFilesDir(null), "quantity-review-helper-synthetic.png"))
            }
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
                .check(matches(isChecked()))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(1, beforeApplyCalls.get())
            assertNoCartRequests()
            assertFalse("The beforeApply=false path must clear its pending marker", SwiggyPendingCartStore(context).isPending())
            assertEquals(null, SwiggyCartReviewStore(context).load())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun acknowledgedContextProposalReachesBeforeApplyExactlyOnceWithoutWriting() {
        val fixture = launchReview(proposal = true, context = true)
        try {
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
                .check(matches(isChecked()))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(1, beforeApplyCalls.get())
            assertNoCartRequests()
            assertFalse(SwiggyPendingCartStore(context).isPending())
            assertEquals(null, SwiggyCartReviewStore(context).load())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun rebuildingContextBasketWithSameSelectedItemsInvalidatesTheOldReview() {
        val fixture = launchReview(proposal = true, context = true)
        try {
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
                .check(matches(isChecked()))
            fixture.scenario.onActivity {
                val preparation = requireNotNull(fixture.contextPreparation)
                val replacement = requireNotNull(GroceryIntentContextBasket.create(
                    preparation, listOf(requireNotNull(fixture.contextRecommendations)),
                ))
                assertEquals(fixture.selected, listOf(requireNotNull(replacement.preview(0, fixture.candidate))))
                setField(fixture.owner, "contextBasket", replacement)
                invokeApplyPlan(fixture.owner, fixture.operationId, fixture.token, fixture.address,
                    fixture.items, fixture.selected)
                assertFalse(fixture.owner.isActive())
            }
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun thisMattersInvalidatesTheStaleAddAndShowsTheContextQuestion() {
        val fixture = launchReview(proposal = true, context = true)
        try {
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
                .check(matches(isChecked()))
            onView(contextRowAction("This matters")).inRoot(isDialog()).perform(scrollTo(), click())
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(isDisplayed()))
                .check(matches(withText("Does this change an item?")))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .check(matches(withText("Change this item")))
            onView(withId(R.id.swiggyStepSecondary)).inRoot(isDialog())
                .check(matches(withText("It's fine as background")))
            fixture.scenario.onActivity {
                assertEquals(null, getNullableField(fixture.owner, "reviewedRequest"))
                invokeApplyPlan(fixture.owner, fixture.operationId, fixture.token, fixture.address,
                    fixture.items, fixture.selected)
            }
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun zeroProposalContextDefaultRowUsesNormalApplyPathWithoutAcknowledgement() {
        val fixture = launchReview(proposal = false, context = true)
        try {
            assertTrue(fixture.items.single().quantity is Quantity.Default)
            fixture.scenario.onActivity {
                val request = getField(fixture.owner, "reviewedRequest") as SwiggyCartReviewRequest
                assertTrue(request.quantityProposals.isEmpty())
            }
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .check(doesNotExist())
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(1, beforeApplyCalls.get())
            fixture.scenario.onActivity {
                invokeApplyPlan(fixture.owner, fixture.operationId, fixture.token, fixture.address,
                    fixture.items, fixture.selected)
            }
            assertEquals("a stale second attempt cannot invoke beforeApply again", 1, beforeApplyCalls.get())
            assertNoCartRequests()
            assertFalse(SwiggyPendingCartStore(context).isPending())
            assertEquals(null, SwiggyCartReviewStore(context).load())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun changedSourceSkuAddressOrPlanCannotReuseAcknowledgement() {
        listOf("source", "sku", "address", "plan").forEach { change ->
            val fixture = launchReview(proposal = true)
            try {
                onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                    .perform(scrollTo(), click())
                    .check(matches(isChecked()))
                fixture.scenario.onActivity {
                    val (items, selected, address, token) = when (change) {
                        "source" -> Quad(
                            fixture.items.map { it.copy(rawText = "2 synthetic milk, changed") },
                            fixture.selected, fixture.address, fixture.token,
                        )
                        "sku" -> {
                            val changed = fixture.candidate.copy(skuId = "synthetic-other-sku")
                            setDraftCandidate(fixture.owner, changed)
                            val selectedChanged = listOf(swiggyPreviewItemFromParsedItem(changed, fixture.items.single()))
                            Quad(fixture.items, selectedChanged, fixture.address, fixture.token)
                        }
                        "address" -> Quad(fixture.items, fixture.selected,
                            fixture.address.copy(id = "synthetic-other-address"), fixture.token)
                        else -> Quad(fixture.items, fixture.selected, fixture.address, "synthetic-other-plan")
                    }
                    invokeApplyPlan(fixture.owner, fixture.operationId, token, address, items, selected)
                    assertGateNoLongerPrepared(fixture)
                }
                assertEquals("$change change must stop before the phone-write boundary", 0, beforeApplyCalls.get())
                assertNoCartRequests()
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun hostPauseClearsAcknowledgementAndCannotReachBeforeApply() {
        assertHostPauseInvalidatesReview(contextMode = false)
        assertHostPauseInvalidatesReview(contextMode = true)
    }

    @Test
    fun contextContractRunsFullPreparationAddressDiscoveryAndStopsAtBeforeApply() {
        assumeTrue("This instrumentation build must explicitly enable the context contract",
            BuildConfig.BETA_INTENT_CONTEXT_ENABLED)
        assumeTrue("Preserve the existing encrypted installation identity; do not create one for this test",
            hasExistingInstallationIdentity())

        val instruction = "For the meeting get 2 milk"
        val responseBodies = mapOf(
            "/swiggy/intent" to contextResponse(instruction, proposal = true),
            "/swiggy/addresses" to """{"addresses":[{"id":"synthetic-context-address","label":"Synthetic Home"}]}""",
            "/swiggy/orders" to """{"orders":[]}""",
            "/swiggy/recommendations/batch" to """{"results":[{"query":"milk","candidates":[{"spinId":"synthetic-context-milk","skuId":"synthetic-context-milk-sku","label":"Amul Milk 500 ml"}],"suggested":{"spinId":"synthetic-context-milk","skuId":"synthetic-context-milk-sku","label":"Amul Milk 500 ml"}}]}""",
        )
        syntheticResponseBodies.putAll(responseBodies)
        responseBodies.keys.forEach { syntheticResponseLatches[it] = CountDownLatch(1) }

        val sharedPreferenceSnapshots = listOf(
            "swiggy_installation_identity",
            "swiggy_address_intelligence",
        ).map(::snapshotSharedPreferences)
        val planCalls = AtomicInteger(0)
        val plannedAddress = AtomicReference<String>()
        val plannedItems = AtomicReference<List<RequestedItem>>()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var owner: SwiggyVoiceOrderCoordinator
        try {
            scenario.onActivity { activity ->
                owner = SwiggyVoiceOrderCoordinator(
                    activity,
                    announce = { announcements += it },
                    onReconnectRequired = {},
                    beforeApply = { beforeApplyCalls.incrementAndGet(); false },
                    planCartRequest = { addressId, items, callback ->
                        plannedAddress.set(addressId)
                        plannedItems.set(items)
                        planCalls.incrementAndGet()
                        callback(SwiggyMcpResult.Success(CartPlan(
                            changes = listOf(CartPlanChange(
                                "synthetic-context-milk", "add", "Amul Milk 500 ml", 0, 2,
                            )),
                            existingItemCount = 0,
                            confirmationToken = "synthetic-context-plan-token",
                            cartMutationEnabled = true,
                        )))
                    },
                )
                setField(owner, "hostResumed", true)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                    "startIntentPreparation", String::class.java, GroceryIntentProvider::class.java,
                    Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }.invoke(owner, instruction, GroceryIntentProvider.GEMINI, true)
            }

            awaitSyntheticResponse("/swiggy/intent")
            awaitSyntheticResponse("/swiggy/addresses")
            awaitSyntheticResponse("/swiggy/orders")
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .check(matches(withText("Deliver here")))
                .perform(scrollTo(), click())
            awaitSyntheticResponse("/swiggy/recommendations/batch")

            assertEquals(1, planCalls.get())
            assertEquals("synthetic-context-address", plannedAddress.get())
            assertEquals(2, plannedItems.get().single().quantity)
            onView(withText("For the meeting get")).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            onView(contextRowAction("This matters")).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
            if (InstrumentationRegistry.getArguments().getString("captureContextReview") == "true") {
                awaitReviewFrame(scenario, owner)
                androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    .takeScreenshot(File(context.getExternalFilesDir(null), "context-review-synthetic.png"))
            }
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo())
                .check(matches(isDisplayed()))
                .check(matches(withText("I checked the 1 suggested pack amount(s) marked above.")))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .check(matches(withText(containsString("Add"))))
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
                .check(matches(isChecked()))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())

            assertEquals(1, beforeApplyCalls.get())
            assertEquals("synthetic context request body only", 1, syntheticIntentBodies.size)
            val request = org.json.JSONObject(syntheticIntentBodies.single())
            assertEquals(instruction, request.getString("instruction"))
            assertEquals("gemini", request.getString("provider"))
            assertEquals(GROCERY_INTENT_CONTEXT_CONTRACT, request.getString("contract_version"))
            assertTrue(request.getBoolean("supports_source_piece_counts"))
            assertTrue(request.getBoolean("supports_generic_container_offers"))
            assertEquals(5, request.length())
            responseBodies.keys.forEach { path ->
                assertEquals("one bounded synthetic $path request", 1, requests.count { it.second == path })
            }
            // MainActivity independently checks connection status on launch.
            // It is intercepted too and is not another interpretation/discovery call.
            assertEquals(responseBodies.keys, requests.map { it.second }.toSet() - "/swiggy/status")
            assertTrue(requests.count { it.second == "/swiggy/status" } <= 1)
            assertTrue(requests.filter { it.second == "/swiggy/status" }.all { it.first == "GET" })
            assertNoCartRequests()
            assertFalse(SwiggyPendingCartStore(context).isPending())
            assertEquals(null, SwiggyCartReviewStore(context).load())
        } finally {
            runCatching { scenario.onActivity { owner.cancel() } }
            scenario.close()
            sharedPreferenceSnapshots.forEach(::restoreSharedPreferences)
            syntheticResponseBodies.clear()
            syntheticResponseLatches.clear()
            syntheticIntentBodies.clear()
        }
    }

    @Test
    fun injectedInterpretedV2TwoItemSelectionShowsReadOnlyReviewAndRejectsWrongSize() {
        val instruction = "1 kg basmati rice in 250 g packs and 500 g white sugar in 250 g packs"
        val itemSources = listOf(
            "1 kg basmati rice in 250 g packs",
            "500 g white sugar in 250 g packs",
        )
        val responseBodies = mapOf(
            "/swiggy/intent" to interpretedTwoItemResponse(instruction, itemSources),
            "/swiggy/addresses" to """{"addresses":[{"id":"synthetic-preview-address","label":"Synthetic Home"}]}""",
            "/swiggy/recommendations/batch" to interpretedTwoItemRecommendations(),
        )
        syntheticResponseBodies.putAll(responseBodies)
        responseBodies.keys.forEach { syntheticResponseLatches[it] = CountDownLatch(1) }

        val planCalls = AtomicInteger(0)
        val plannedAddress = AtomicReference<String>()
        val plannedItems = AtomicReference<List<RequestedItem>>()
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var owner: SwiggyVoiceOrderCoordinator
        try {
            scenario.onActivity { activity ->
                owner = SwiggyVoiceOrderCoordinator(
                    activity,
                    announce = { announcements += it },
                    onReconnectRequired = {},
                    planCartRequest = { addressId, items, callback ->
                        plannedAddress.set(addressId)
                        plannedItems.set(items)
                        planCalls.incrementAndGet()
                        callback(SwiggyMcpResult.Success(CartPlan(
                            changes = listOf(
                                CartPlanChange("synthetic-rice-spin", "add", "Basmati Rice 250 g", 0, 4),
                                CartPlanChange("synthetic-sugar-spin", "add", "White Sugar 250 g", 0, 2),
                            ),
                            existingItemCount = 0,
                            confirmationToken = "synthetic-read-only-preview",
                            cartMutationEnabled = false,
                        )))
                    },
                    readIntentSelection = {
                        GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED)
                    },
                )
                setField(owner, "hostResumed", true)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                    "startIntentPreparation", String::class.java, Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }.invoke(owner, instruction, true)
            }

            awaitSyntheticResponse("/swiggy/intent")
            awaitSyntheticResponse("/swiggy/addresses")
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .check(matches(withText("Deliver here")))
                .perform(scrollTo(), click())
            awaitSyntheticResponse("/swiggy/recommendations/batch")

            assertEquals(1, planCalls.get())
            assertEquals("synthetic-preview-address", plannedAddress.get())
            val planned = requireNotNull(plannedItems.get())
            assertEquals(listOf("synthetic-rice-spin", "synthetic-sugar-spin"), planned.map { it.spinId })
            assertEquals(listOf("synthetic-rice-sku", "synthetic-sugar-sku"), planned.map { it.skuId })
            assertEquals(listOf(4, 2), planned.map { it.quantity })
            assertEquals(listOf("Basmati Rice 250 g", "White Sugar 250 g"), planned.map { it.displayName })

            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText("Check these cart changes")))
            onView(withText(containsString("Basmati Rice 250 g"))).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withText(containsString("White Sugar 250 g"))).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .check(matches(withText("Done"))).perform(scrollTo(), click())

            assertNoCartRequests()
            assertEquals(0, beforeApplyCalls.get())
            assertFalse(SwiggyPendingCartStore(context).isPending())
            assertEquals(null, SwiggyCartReviewStore(context).load())
            assertEquals(responseBodies.keys, requests.map { it.second }.toSet() - "/swiggy/status")
            assertTrue(requests.none { it.second.contains("checkout", ignoreCase = true) })

            // The test injects the already-selected contract; it does not exercise the
            // consent UI or claim that selection itself is a consent receipt.
            scenario.onActivity { owner.cancel() }
            scenario.close()

            requests.clear()
            syntheticResponseBodies.clear()
            val wrongSizeBodies = mapOf(
                "/swiggy/intent" to interpretedTwoItemResponse(instruction, itemSources),
                "/swiggy/addresses" to """{"addresses":[{"id":"synthetic-preview-address","label":"Synthetic Home"}]}""",
                "/swiggy/recommendations/batch" to interpretedTwoItemRecommendations(wrongSize = true),
            )
            syntheticResponseBodies.putAll(wrongSizeBodies)
            wrongSizeBodies.keys.forEach { syntheticResponseLatches[it] = CountDownLatch(1) }
            val rejectedPlanCalls = AtomicInteger(0)
            lateinit var rejectedOwner: SwiggyVoiceOrderCoordinator
            val rejectedScenario = ActivityScenario.launch(MainActivity::class.java)
            try {
                rejectedScenario.onActivity { activity ->
                    rejectedOwner = SwiggyVoiceOrderCoordinator(
                        activity,
                        announce = { announcements += it },
                        onReconnectRequired = {},
                        planCartRequest = { _, _, _ -> rejectedPlanCalls.incrementAndGet() },
                        readIntentSelection = {
                            GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED)
                        },
                    )
                    setField(rejectedOwner, "hostResumed", true)
                    SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                        "startIntentPreparation", String::class.java, Boolean::class.javaPrimitiveType,
                    ).apply { isAccessible = true }.invoke(rejectedOwner, instruction, true)
                }
                awaitSyntheticResponse("/swiggy/intent")
                awaitSyntheticResponse("/swiggy/addresses")
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                    .check(matches(withText("Deliver here"))).perform(scrollTo(), click())
                awaitSyntheticResponse("/swiggy/recommendations/batch")
                onView(withText("Check these cart changes")).inRoot(isDialog()).check(doesNotExist())
                assertEquals("a size-mismatched catalogue row cannot reach a plan read", 0, rejectedPlanCalls.get())
                assertNoCartRequests()
            } finally {
                runCatching { rejectedScenario.onActivity { rejectedOwner.cancel() } }
                rejectedScenario.close()
            }
        } finally {
            runCatching { scenario.onActivity { owner.cancel() } }
            runCatching { scenario.close() }
            syntheticResponseBodies.clear()
            syntheticResponseLatches.clear()
        }
    }

    @Test
    fun contextHeldRowsShowExactIssueScreenClearStaleReviewAndIgnoreLateAddressResponse() {
        assumeTrue("This instrumentation build must explicitly enable the context contract",
            BuildConfig.BETA_INTENT_CONTEXT_ENABLED)
        assumeTrue("Preserve the existing encrypted installation identity; do not create one for this test",
            hasExistingInstallationIdentity())

        val instruction = "2 biskits; 5 eggs; garlic"
        val addressGate = CountDownLatch(1)
        val interpretationGate = CountDownLatch(1)
        val heldScreenShown = CountDownLatch(1)
        syntheticResponseBodies.putAll(mapOf(
            "/swiggy/intent" to heldContextResponse(instruction),
            "/swiggy/addresses" to """{"addresses":[{"id":"synthetic-late-address","label":"Synthetic Home"}]}""",
        ))
        listOf("/swiggy/intent", "/swiggy/addresses").forEach {
            syntheticResponseLatches[it] = CountDownLatch(1)
            syntheticRequestLatches[it] = CountDownLatch(1)
        }
        syntheticResponseGates["/swiggy/addresses"] = addressGate
        syntheticAfterTransportGates["/swiggy/intent"] = interpretationGate
        val sharedPreferenceSnapshots = listOf(
            "swiggy_installation_identity",
            "swiggy_address_intelligence",
        ).map(::snapshotSharedPreferences)
        val fixture = launchReview(proposal = true, onAnnouncement = {
            if (it == "Please check the highlighted parts of your list. Nothing has been added.") {
                heldScreenShown.countDown()
            }
        })
        try {
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
                .check(matches(isChecked()))
            assertTrue("Seed review should hold prior consent", getNullableField(fixture.owner, "reviewedRequest") != null)

            fixture.scenario.onActivity {
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                    "startIntentPreparation", String::class.java, GroceryIntentProvider::class.java,
                    Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }.invoke(fixture.owner, instruction, GroceryIntentProvider.GEMINI, true)
            }
            awaitSyntheticRequest("/swiggy/addresses")
            awaitSyntheticResponse("/swiggy/intent")

            // HTTP completion is earlier than parsing and the coordinator's UI callback.
            // Hold that boundary explicitly so a transport-only wait cannot mask the race.
            fixture.scenario.onActivity {
                assertEquals(null, getNullableField(fixture.owner, "contextHeldDraft"))
            }
            interpretationGate.countDown()
            assertTrue("Held review screen did not finish within 10 seconds",
                heldScreenShown.await(10, TimeUnit.SECONDS))
            fixture.scenario.onActivity {
                assertEquals(null, getNullableField(fixture.owner, "reviewedRequest"))
                assertGateNoLongerPrepared(fixture)
                assertEquals(null, getNullableField(fixture.owner, "contextPreparation"))
                assertEquals(null, getNullableField(fixture.owner, "contextBasket"))
                val held = getField(fixture.owner, "contextHeldDraft") as GroceryIntentContextAssessment.Held
                assertEquals(listOf("2 biskits", "5 eggs", "garlic"), held.draft.items.map { it.sourceText })
                assertEquals(setOf(0, 1, 2), held.unevaluatedItemRows)
            }

            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(isDisplayed()))
                .check(matches(withText("Please check these parts of your list")))
            listOf("2 biskits", "5 eggs", "garlic").forEach { source ->
                onView(withText(containsString(source))).inRoot(isDialog())
                    .perform(scrollTo()).check(matches(isDisplayed()))
            }
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog()).check(doesNotExist())
            onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog()).check(doesNotExist())
            assertEquals(setOf("/swiggy/intent", "/swiggy/addresses"), requests.map { it.second }
                .filter { it != "/swiggy/status" }.toSet())

            addressGate.countDown()
            awaitSyntheticResponse("/swiggy/addresses")
            awaitSyntheticCallbacks()
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText("Please check these parts of your list")))
            assertEquals("Late address completion must not reopen routing", setOf("/swiggy/intent", "/swiggy/addresses"),
                requests.map { it.second }.filter { it != "/swiggy/status" }.toSet())
            assertTrue(requests.none { it.second in setOf("/swiggy/orders", "/swiggy/recommendations/batch") })
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            interpretationGate.countDown()
            addressGate.countDown()
            fixture.close()
            sharedPreferenceSnapshots.forEach(::restoreSharedPreferences)
            syntheticResponseBodies.clear()
            syntheticResponseLatches.clear()
            syntheticRequestLatches.clear()
            syntheticResponseGates.clear()
            syntheticAfterTransportGates.clear()
            syntheticIntentBodies.clear()
        }
    }

    private fun assertHostPauseInvalidatesReview(contextMode: Boolean) {
        val fixture = launchReview(proposal = true, context = contextMode)
        try {
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
                .check(matches(isChecked()))
            fixture.scenario.onActivity {
                fixture.owner.onHostPaused()
                assertGateNoLongerPrepared(fixture)
                assertEquals(null, getNullableField(fixture.owner, "contextPreparation"))
                assertEquals(null, getNullableField(fixture.owner, "contextBasket"))
                assertEquals(null, getNullableField(fixture.owner, "contextProvider"))
                invokeApplyPlan(fixture.owner, fixture.operationId, fixture.token, fixture.address,
                    fixture.items, fixture.selected)
            }
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun noOpProposalRequestsEditingRatherThanClaimingAlreadyFulfilled() {
        val fixture = launchReview(proposal = true, noOp = true)
        try {
            assertEquals(1, editCalls.get())
            assertTrue(announcements.any { it.contains("has not confirmed that your request is already in the cart") })
            assertFalse(announcements.any { it.contains("already in your cart", ignoreCase = true) })
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun allSkippedSelectionStopsBeforeCartPlanningWithDedicatedMessage() {
        val fixture = launchReview(proposal = false)
        try {
            fixture.scenario.onActivity {
                @Suppress("UNCHECKED_CAST")
                (getField(fixture.owner, "draftSkipped") as MutableSet<Int>).add(0)
                invokePlanCart(fixture.owner, fixture.operationId, fixture.address, fixture.items, emptyList())
            }
            assertTrue(announcements.any { it == "No items are selected. Nothing was changed." })
            assertFalse(announcements.any { it.contains("reduce or clarify the combined quantity") })
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun typedUnchangedPlanFailureRequestsEditingAndClearsQuantityAcknowledgement() {
        val fixture = launchReview(proposal = true)
        try {
            fixture.scenario.onActivity {
                invokeFail(fixture.owner, fixture.operationId, SwiggyMcpResult.Failure(
                    userMessage = "Your Swiggy cart already has those quantities.",
                    httpCode = 409,
                    cartPlanUnchanged = true,
                ))
                assertGateNoLongerPrepared(fixture)
            }
            assertEquals(1, editCalls.get())
            assertTrue(announcements.any {
                it == "Beta could not verify this cart review. Please review your list again. Nothing was changed."
            })
            assertFalse(announcements.any { it.contains("already has those quantities", ignoreCase = true) })
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun exactRowsCannotApplyAfterSourceOrCandidateChangesEvenWhenCartLinesMatch() {
        listOf("source", "candidate").forEach { change ->
            val fixture = launchReview(proposal = false)
            try {
                fixture.scenario.onActivity {
                    val items = if (change == "source") fixture.items.map { it.copy(rawText = "please milk") }
                        else fixture.items
                    val candidate = if (change == "candidate") fixture.candidate.copy(suggested = !fixture.candidate.suggested)
                        else fixture.candidate
                    setDraftCandidate(fixture.owner, candidate)
                    // Prove the negative is the source/evidence binding, not a
                    // rejected replacement or a changed requested quantity.
                    val changed = requireNotNull(SwiggyCartReviewRequest.build(items, mapOf(0 to candidate), emptySet()))
                    assertEquals(fixture.selected, changed.requestedItems)
                    invokeApplyPlan(fixture.owner, fixture.operationId, fixture.token, fixture.address,
                        items, fixture.selected)
                }
                assertEquals("$change must invalidate the rendered review", 0, beforeApplyCalls.get())
                assertNoCartRequests()
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun exactLegacyPlanKeepsTheExistingNoQuantityAcknowledgementPath() {
        val fixture = launchReview(proposal = false)
        try {
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(1, beforeApplyCalls.get())
            assertNoCartRequests()
            assertFalse(SwiggyPendingCartStore(context).isPending())
            assertEquals(null, SwiggyCartReviewStore(context).load())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun keepingTheSuggestionAfterAnAlternateSelectionReplansTheBadgedSku() {
        val reads = mutableListOf<SyntheticPlanRead>()
        val fixture = launchReview(proposal = false, planRequest = { address, items, callback ->
            reads += SyntheticPlanRead(address, items, callback)
        })
        try {
            val preferred = fixture.candidate
            val alternate = preferred.copy(skuId = "synthetic-small-sku", label = "Amul Milk 250 ml")
            fixture.scenario.onActivity {
                setField(fixture.owner, "draftRecommendations", listOf(SwiggyMcpClient.Recommendations(
                    candidates = listOf(alternate, preferred), suggested = preferred,
                )))
            }
            fun reopenChoices() =
                onView(contextRowAction("Change milk")).inRoot(isDialog()).perform(scrollTo(), click())
            reopenChoices()
            onView(withText(containsString(alternate.label))).inRoot(isDialog()).perform(scrollTo(), click())
            fixture.scenario.onActivity {
                val selected = reads.single().items.single()
                assertEquals(alternate.skuId, selected.skuId)
                reads.single().callback(SwiggyMcpResult.Success(CartPlan(
                    listOf(CartPlanChange(selected.spinId, "add", selected.displayName, 0, selected.quantity)),
                    existingItemCount = 0, confirmationToken = "synthetic-preview", cartMutationEnabled = false,
                )))
            }
            reopenChoices()
            onView(withText(containsString(preferred.label))).inRoot(isDialog())
                .check(matches(withText(containsString("Suggested"))))
            onView(withText("Keep the suggestion")).inRoot(isDialog()).perform(scrollTo(), click())
            fixture.scenario.onActivity {
                assertEquals(2, reads.size)
                assertEquals(preferred.skuId, reads.last().items.single().skuId)
                assertEquals(1, reads.last().items.single().quantity)
            }
            assertEquals(0, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun rapidPlanChangesUseOnlyLatestReadAndIgnoreOldFailuresAndDuplicates() {
        val reads = mutableListOf<SyntheticPlanRead>()
        val fixture = launchReview(proposal = false, planRequest = { address, items, callback ->
            reads += SyntheticPlanRead(address, items, callback)
        })
        try {
            fixture.scenario.onActivity {
                invokePlanCart(fixture.owner, fixture.operationId, fixture.address, fixture.items, fixture.selected)
                repeat(5) { index ->
                    setDraftCandidate(fixture.owner, fixture.candidate.copy(suggested = index % 2 == 0))
                    invokePlanCart(fixture.owner, fixture.operationId,
                        fixture.address.copy(id = "synthetic-latest-$index"), fixture.items, fixture.selected)
                }
                assertEquals(1, reads.size)
                reads.first().callback(SwiggyMcpResult.Failure("synthetic stale error", reconnectRequired = true))
                assertEquals(2, reads.size)
                assertEquals("synthetic-latest-4", reads.last().addressId)
                assertEquals(fixture.selected, reads.last().items)
                reads.last().callback(SwiggyMcpResult.Success(syntheticPlan(fixture)))
                reads.first().callback(SwiggyMcpResult.Failure("synthetic stale duplicate"))
                assertEquals(2, reads.size)
                assertTrue(fixture.owner.isActive())
            }
            assertFalse(announcements.any { it.contains("synthetic stale") })
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(1, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    @Test
    fun refreshRevokesOldApplyAndLateOldOperationReleasesTheNextRead() {
        val reads = mutableListOf<SyntheticPlanRead>()
        val fixture = launchReview(proposal = false, planRequest = { address, items, callback ->
            reads += SyntheticPlanRead(address, items, callback)
        })
        try {
            fixture.scenario.onActivity {
                invokePlanCart(fixture.owner, fixture.operationId, fixture.address, fixture.items, fixture.selected)
                invokeApplyPlan(fixture.owner, fixture.operationId, fixture.token, fixture.address,
                    fixture.items, fixture.selected)
                assertEquals(0, beforeApplyCalls.get())
                assertFalse(fixture.owner.isActive())
                val nextOperation = fixture.operationId + 1
                setField(fixture.owner, "running", true)
                setField(fixture.owner, "operationGeneration", nextOperation)
                setDraftCandidate(fixture.owner, fixture.candidate)
                (getField(fixture.owner, "intentReviewGate") as GroceryIntentReviewGate).prepare(emptyList())
                invokePlanCart(fixture.owner, nextOperation, fixture.address, fixture.items, fixture.selected)
                assertEquals(1, reads.size)
                reads.first().callback(SwiggyMcpResult.Failure("synthetic obsolete operation"))
                assertEquals(2, reads.size)
                reads.last().callback(SwiggyMcpResult.Success(syntheticPlan(fixture)))
                assertTrue(fixture.owner.isActive())
            }
            assertFalse(announcements.any { it.contains("synthetic obsolete") })
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(1, beforeApplyCalls.get())
            assertNoCartRequests()
        } finally {
            fixture.close()
        }
    }

    private data class SyntheticPlanRead(
        val addressId: String,
        val items: List<RequestedItem>,
        val callback: SwiggyCallback<CartPlan>,
    )

    private fun syntheticPlan(fixture: Fixture) = CartPlan(
        listOf(CartPlanChange(fixture.candidate.spinId, "add", fixture.candidate.label, 0, fixture.selected.single().quantity)),
        existingItemCount = 0, confirmationToken = "synthetic-refreshed-token", cartMutationEnabled = true,
    )

    private data class Fixture(
        val scenario: ActivityScenario<MainActivity>,
        val owner: SwiggyVoiceOrderCoordinator,
        val operationId: Long,
        val token: String,
        val address: SwiggyAddress,
        val items: List<ParsedItem>,
        val candidate: RecommendationCandidate,
        val selected: List<RequestedItem>,
        val contextPreparation: GroceryIntentContextPreparation? = null,
        val contextBasket: GroceryIntentContextBasket? = null,
        val contextRecommendations: com.example.beta.SwiggyMcpClient.Recommendations? = null,
    ) {
        fun close() {
            scenario.onActivity {
                runCatching {
                    SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("stepDialog")
                        .apply { isAccessible = true }.get(owner)?.let { dialog ->
                            dialog.javaClass.getMethod("dismiss").invoke(dialog)
                        }
                }
                owner.cancel()
            }
            scenario.close()
        }
    }

    private fun launchReview(
        proposal: Boolean,
        noOp: Boolean = false,
        context: Boolean = false,
        onAnnouncement: (String) -> Unit = {},
        planRequest: (String, List<RequestedItem>, SwiggyCallback<CartPlan>) -> Unit = { _, _, _ ->
            error("Unexpected plan read in this offline fixture")
        },
    ): Fixture {
        beforeApplyCalls.set(0)
        announcements.clear()
        editCalls.set(0)
        requests.clear()
        val operationId = 71L
        val token = "synthetic-plan-token"
        val address = SwiggyAddress("synthetic-address", "Synthetic Home")
        val item = if (proposal) ParsedItem("2 synthetic milk", "milk", Quantity.Count(2))
            else ParsedItem("synthetic milk", "milk", Quantity.Default)
        val candidate = RecommendationCandidate("synthetic-milk-spin", "Amul Milk 500 ml",
            skuId = "synthetic-milk-sku")
        val contextInstruction = if (proposal) "For the meeting get 2 milk" else "milk"
        val contextPreparation = if (context) GroceryIntentContextResponse.parse(
            contextResponse(contextInstruction, proposal), contextInstruction,
        ).prepareForReview() else null
        if (context) {
            requireNotNull(contextPreparation).also { preparation ->
                check(preparation.blockingIssues.isEmpty())
                if (proposal) {
                    check(preparation.pendingCounts[0] != null)
                    check(preparation.legacyPreparation.items.single().intentQuantityProvenance == null)
                } else {
                    check(preparation.pendingCounts.isEmpty())
                }
            }
        }
        val contextRecommendations = if (context) com.example.beta.SwiggyMcpClient.Recommendations(
            candidates = listOf(candidate), suggested = candidate, query = "milk",
        ) else null
        val contextBasket = if (context) requireNotNull(GroceryIntentContextBasket.create(
            requireNotNull(contextPreparation), listOf(requireNotNull(contextRecommendations)),
        )) else null
        val items = contextBasket?.items ?: listOf(item)
        val selected = if (contextBasket != null) listOf(requireNotNull(contextBasket.preview(0, candidate)))
            else listOf(swiggyPreviewItemFromParsedItem(candidate, item))
        val changes = if (noOp) emptyList() else listOf(
            CartPlanChange(candidate.spinId, "add", candidate.label, 0, selected.single().quantity),
        )
        val plan = CartPlan(changes, existingItemCount = 0, confirmationToken = token, cartMutationEnabled = true)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var owner: SwiggyVoiceOrderCoordinator
        scenario.onActivity { activity ->
            owner = SwiggyVoiceOrderCoordinator(
                activity,
                announce = { announcements += it; onAnnouncement(it) },
                onReconnectRequired = {},
                onEditRequest = { editCalls.incrementAndGet() },
                beforeApply = { beforeApplyCalls.incrementAndGet(); false },
                planCartRequest = planRequest,
            )
            setField(owner, "running", true)
            setField(owner, "operationGeneration", operationId)
            setField(owner, "hostResumed", true)
            setDraftCandidate(owner, candidate)
            if (context) {
                setField(owner, "contextPreparation", contextPreparation!!)
                setField(owner, "contextBasket", contextBasket!!)
                setField(owner, "contextProvider", GroceryIntentProvider.GEMINI)
                setField(owner, "draftRecommendations", listOf(contextRecommendations!!))
            }
            val intentGate = getField(owner, "intentReviewGate") as GroceryIntentReviewGate
            intentGate.prepare(emptyList())
            val request = requireNotNull(if (contextBasket != null)
                SwiggyCartReviewRequest.buildContext(contextBasket, mapOf(0 to candidate), emptySet())
            else SwiggyCartReviewRequest.build(items, mapOf(0 to candidate), emptySet()))
            if (context && !proposal) check(request.quantityProposals.isEmpty())
            val refresh = getField(owner, "cartPlanRefresh") as SwiggyCartPlanRefresh
            val read = requireNotNull(refresh.select(SwiggyCartPlanRefresh.Input.Plan(operationId, address, request)))
            require(refresh.complete(read).current === read)
            invokeReviewPlan(owner, operationId, address, items, selected, plan)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        return Fixture(scenario, owner, operationId, token, address, items, candidate, selected,
            contextPreparation, contextBasket, contextRecommendations)
    }

    private fun contextResponse(instruction: String, proposal: Boolean): String {
        val source = if (proposal) "2 milk" else "milk"
        val quantity = if (proposal) "2" else "null"
        val quantityUnit = if (proposal) "count" else "unspecified"
        val background = if (proposal) "For the meeting get" else null
        val contextJson = background?.let {
            val start = instruction.indexOf(it)
            """{"kind":"background","source":{"text":"$it","start_utf16":$start,"end_utf16":${start + it.length}}}"""
        } ?: ""
        return """{"accepted":true,"draft":{"contract_version":"grocery-intent-v1-context","requires_review":true,"instruction":"$instruction","items":[{"name":"milk","quantity":$quantity,"quantity_unit":"$quantityUnit","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"$source","needs_clarification":false}],"model_needs_clarification":false,"context":[$contextJson]},"model":"test","promptVersion":"context-v1","latencyMs":1,"usage":{}}"""
    }

    private fun heldContextResponse(instruction: String): String =
        """{"accepted":true,"draft":{"contract_version":"grocery-intent-v1-context","requires_review":true,"instruction":"$instruction","items":[{"name":"biscuits","quantity":2,"quantity_unit":"count","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"2 biskits","needs_clarification":false},{"name":"eggs","quantity":2,"quantity_unit":"count","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"5 eggs","needs_clarification":false},{"name":"garlic","quantity":null,"quantity_unit":"unspecified","pack_value":null,"pack_unit":"unspecified","required":[],"excluded":[],"source_text":"garlic","needs_clarification":true}],"model_needs_clarification":true,"context":[]},"model":"test","promptVersion":"context-v1","latencyMs":1,"usage":{}}"""

    private fun invokeReviewPlan(
        owner: SwiggyVoiceOrderCoordinator,
        operationId: Long,
        address: SwiggyAddress,
        items: List<ParsedItem>,
        selected: List<RequestedItem>,
        plan: CartPlan,
    ) {
        SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
            "reviewPlan", Long::class.javaPrimitiveType, SwiggyAddress::class.java,
            List::class.java, List::class.java, CartPlan::class.java,
        ).apply { isAccessible = true }.invoke(owner, operationId, address, items, selected, plan)
    }

    private fun invokeApplyPlan(
        owner: SwiggyVoiceOrderCoordinator,
        operationId: Long,
        token: String,
        address: SwiggyAddress,
        items: List<ParsedItem>,
        selected: List<RequestedItem>,
    ) {
        SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
            "applyPlan", Long::class.javaPrimitiveType, String::class.java, SwiggyAddress::class.java,
            List::class.java, List::class.java,
        ).apply { isAccessible = true }.invoke(owner, operationId, token, address, items, selected)
    }

    private fun invokePlanCart(
        owner: SwiggyVoiceOrderCoordinator,
        operationId: Long,
        address: SwiggyAddress,
        items: List<ParsedItem>,
        selected: List<RequestedItem>,
    ) {
        SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
            "planCart", Long::class.javaPrimitiveType, SwiggyAddress::class.java,
            List::class.java, List::class.java,
        ).apply { isAccessible = true }.invoke(owner, operationId, address, items, selected)
    }

    private fun invokeFail(
        owner: SwiggyVoiceOrderCoordinator,
        operationId: Long,
        failure: SwiggyMcpResult.Failure,
    ) {
        SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
            "fail", Long::class.javaPrimitiveType, SwiggyMcpResult.Failure::class.java,
        ).apply { isAccessible = true }.invoke(owner, operationId, failure)
    }

    private fun setDraftCandidate(owner: SwiggyVoiceOrderCoordinator, candidate: RecommendationCandidate) {
        @Suppress("UNCHECKED_CAST")
        val candidates = getField(owner, "draftCandidates") as MutableMap<Int, RecommendationCandidate>
        candidates[0] = candidate
    }

    private fun setField(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun getField(target: Any, name: String): Any =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun getNullableField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun awaitReviewFrame(fixture: Fixture) {
        awaitReviewFrame(fixture.scenario, fixture.owner)
    }

    private fun awaitReviewFrame(scenario: ActivityScenario<MainActivity>, owner: SwiggyVoiceOrderCoordinator) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            return
        }
        val committed = CountDownLatch(1)
        scenario.onActivity {
            val stepDialog = getField(owner, "stepDialog")
            val dialog = stepDialog.javaClass.getDeclaredField("dialog").apply { isAccessible = true }
                .get(stepDialog) as android.app.Dialog
            val decor = checkNotNull(dialog.window?.decorView) { "Review dialog window is unavailable" }
            decor.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
            decor.invalidate()
        }
        assertTrue("Review dialog frame was not committed within 5 seconds",
            committed.await(5, TimeUnit.SECONDS))
    }

    private fun assertGateNoLongerPrepared(fixture: Fixture) {
        val gate = getField(fixture.owner, "quantityProposalGate") as SwiggyQuantityProposalGate
        val proposal = if (fixture.contextBasket != null) fixture.contextBasket.binding(0, fixture.candidate)
            else swiggyQuantityProposalBinding(0, fixture.items.single(), fixture.candidate)
        assertTrue("Expected this integration fixture to contain a quantity proposal", proposal != null)
        assertFalse(gate.canApply(fixture.operationId, fixture.address.id, fixture.token, listOf(proposal!!)))
    }

    private fun assertNoCartRequests() {
        assertTrue("No intercepted request may be forwarded or target cart mutation: $requests",
            requests.none { (_, path) -> path.contains("/cart/", ignoreCase = true) || path.contains("apply", ignoreCase = true) })
    }

    private fun contextRowAction(title: String) = allOf(
        withId(R.id.swiggyStepRowAction),
        withText(title),
    )

    private data class SharedPreferenceSnapshot(
        val name: String,
        val values: Map<String, *>,
        val file: File,
        val fileBytes: ByteArray?,
    )

    private fun snapshotSharedPreferences(name: String): SharedPreferenceSnapshot {
        val file = File(File(context.applicationInfo.dataDir, "shared_prefs"), "$name.xml")
        val fileBytes = file.takeIf { it.isFile }?.readBytes()
        val values = context.getSharedPreferences(name, Context.MODE_PRIVATE).all.toMap()
        return SharedPreferenceSnapshot(name, values, file, fileBytes)
    }

    private fun restoreSharedPreferences(snapshot: SharedPreferenceSnapshot) {
        val preferences = context.getSharedPreferences(snapshot.name, Context.MODE_PRIVATE)
        val editor = preferences.edit().clear()
        snapshot.values.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                null -> Unit
                else -> error("Unsupported preference value type in synthetic test snapshot")
            }
        }
        check(editor.commit()) { "Unable to restore synthetic test preferences" }
        if (snapshot.fileBytes == null) snapshot.file.delete()
        else {
            snapshot.file.parentFile?.mkdirs()
            snapshot.file.writeBytes(snapshot.fileBytes)
        }
    }

    private fun hasExistingInstallationIdentity(): Boolean = runCatching {
        val preferences = context.getSharedPreferences("swiggy_installation_identity", Context.MODE_PRIVATE)
        if (!preferences.contains("encrypted_installation_token_v1")) return@runCatching false
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            .containsAlias("beta_swiggy_installation_identity_v1")
    }.getOrDefault(false)

    private fun interpretedTwoItemResponse(instruction: String, sources: List<String>): String {
        data class Row(val name: String, val quantity: String, val quantityValue: String, val quantityUnit: String)
        val rows = listOf(
            Row("basmati rice", "1 kg", "1", "kg"),
            Row("white sugar", "500 g", "500", "g"),
        )
        require(sources.size == rows.size)
        fun quote(text: String, start: Int) =
            """{"text":${org.json.JSONObject.quote(text)},"start_utf16":$start,"end_utf16":${start + text.length}}"""
        val rowWire = rows.mapIndexed { index, row ->
            val source = sources[index]
            val start = instruction.indexOf(source).also { require(it >= 0) }
            val quantity = quote(row.quantity, start + source.indexOf(row.quantity))
            val pack = quote("250 g", start + source.lastIndexOf("250 g"))
            val primary = quote(source, start)
            val item = """{"name":${org.json.JSONObject.quote(row.name)},"quantity":${row.quantityValue},"quantity_unit":"${row.quantityUnit}","pack_value":250,"pack_unit":"g","packaging":null,"required":[],"excluded":[],"source_text":${org.json.JSONObject.quote(source)},"supporting_text":[],"needs_clarification":false,"quantity_text":${org.json.JSONObject.quote(row.quantity)},"pack_text":"250 g"}"""
            """{"row_index":$index,"item":$item,"evidence":{"primary":$primary,"supporting":[]},"quantity_atom":$quantity,"pack_atom":$pack,"unassigned_numeric":[],"requirements":[]}"""
        }
        val claimWire = rows.mapIndexed { index, row ->
            val source = sources[index]
            """{"name":${org.json.JSONObject.quote(row.name)},"quantity":${row.quantityValue},"quantity_unit":"${row.quantityUnit}","pack_value":250,"pack_unit":"g","required":[],"excluded":[],"source_text":${org.json.JSONObject.quote(source)},"needs_clarification":false}"""
        }
        val firstStart = instruction.indexOf(sources.first())
        val secondStart = instruction.indexOf(sources.last())
        val sourceAudit = listOf(
            """{"source":${quote(sources.first(), firstStart)},"role":"item","row_indices":[0]}""",
            """{"source":${quote(" and ", firstStart + sources.first().length)},"role":"background","row_indices":[]}""",
            """{"source":${quote(sources.last(), secondStart)},"role":"item","row_indices":[1]}""",
        )
        val auditRequirements = rows.mapIndexed { index, _ -> """{"row_index":$index,"issues":[],"quantity_role":"physical_total","package_size_role":"per_unit_mass","packaging":null,"requirements":[]}""" }
        return """{"contract_version":"grocery-intent-interpreted-v2","requires_review":true,"instruction":${org.json.JSONObject.quote(instruction)},"source_item_count":2,"claims":[${claimWire.joinToString()}],"requirements":[[],[]],"rows":[${rowWire.joinToString()}],"blocked_rows":[],"context":[],"audit":{"version":"value-audit-v3","request_fingerprint":"${"a".repeat(64)}","rows":[${auditRequirements.joinToString()}],"source":[${sourceAudit.joinToString()}]}}"""
    }

    private fun interpretedTwoItemRecommendations(wrongSize: Boolean = false): String {
        fun candidate(spin: String, sku: String, name: String) =
            """{"spinId":"$spin","skuId":"$sku","label":"$name ${if (wrongSize) "100 g" else "250 g"}","catalogueQuantity":{"version":1,"source":"search_variation","spinId":"$spin","skuId":"$sku","fields":{"quantityDescription":"${if (wrongSize) "100 g" else "250 g"}"}}}"""
        val rice = candidate("synthetic-rice-spin", "synthetic-rice-sku", "Basmati Rice")
        val sugar = candidate("synthetic-sugar-spin", "synthetic-sugar-sku", "White Sugar")
        fun result(row: String) =
            """{"ingredientPredicates":[],"sellerProperties":null,"candidates":[$row],"suggested":$row}"""
        return """{"ingredientPredicateVersion":1,"sellerPropertyVersion":2,"sellerAssessmentPolicy":"seller-assessment-v3","results":[${result(rice)},${result(sugar)}]}"""
    }

    private fun awaitSyntheticResponse(path: String) {
        val latch = checkNotNull(syntheticResponseLatches[path]) { "No bounded response wait configured for $path" }
        assertTrue("Synthetic $path response did not finish within 10 seconds",
            latch.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    /** Only after all response gates are released: callbacks finish before UI state is inspected. */
    private fun awaitSyntheticCallbacks() {
        val client = SwiggyMcpClient::class.java.getDeclaredField("safeRequestClient")
            .apply { isAccessible = true }.get(SwiggyMcpClient) as OkHttpClient
        val dispatcher = client.dispatcher
        val previous = dispatcher.idleCallback
        val idle = CountDownLatch(1)
        dispatcher.idleCallback = Runnable { idle.countDown() }
        try {
            if (dispatcher.runningCallsCount() == 0 && dispatcher.queuedCallsCount() == 0) idle.countDown()
            assertTrue("Synthetic callbacks did not finish within 10 seconds", idle.await(10, TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        } finally {
            dispatcher.idleCallback = previous
        }
    }

    private fun awaitSyntheticRequest(path: String) {
        val latch = checkNotNull(syntheticRequestLatches[path]) { "No bounded request wait configured for $path" }
        assertTrue("Synthetic $path request did not start within 10 seconds", latch.await(10, TimeUnit.SECONDS))
    }

    private fun installSyntheticClients() {
        val synthetic = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests += request.method to path
            syntheticRequestLatches[path]?.countDown()
            syntheticResponseGates[path]?.let { gate ->
                check(gate.await(15, TimeUnit.SECONDS)) { "Synthetic response gate timed out for $path" }
            }
            if (path == "/swiggy/intent") {
                val buffer = Buffer()
                request.body?.writeTo(buffer)
                syntheticIntentBodies += buffer.readUtf8()
            }
            val body = syntheticResponseBodies[path]
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (body == null) 599 else 200)
                .message(if (body == null) "Synthetic offline response" else "Synthetic success")
                .body((body ?: "{}").toResponseBody("application/json".toMediaType())).build()
        }.eventListenerFactory { call ->
            object : EventListener() {
                override fun callEnd(call: Call) {
                    val path = call.request().url.encodedPath
                    syntheticResponseLatches[path]?.countDown()
                    syntheticAfterTransportGates[path]?.let { gate ->
                        check(gate.await(10, TimeUnit.SECONDS)) { "Synthetic callback gate timed out for $path" }
                    }
                }

                override fun callFailed(call: Call, ioe: IOException) {
                    syntheticResponseLatches[call.request().url.encodedPath]?.countDown()
                }
            }
        }.build()
        listOf("safeRequestClient", "cartMutationClient").forEach { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, synthetic)
        }
    }

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
            Build.MODEL.contains("Emulator", ignoreCase = true) || Build.MODEL.contains("Android SDK", ignoreCase = true) ||
            Build.HARDWARE in setOf("goldfish", "ranchu", "cutf")

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}

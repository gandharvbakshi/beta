package com.example.beta

import android.os.Build
import android.content.Intent
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.SocketTimeoutException
import org.hamcrest.CoreMatchers.containsString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Exercises the real intent callback with synthetic HTTP only; never calls chain.proceed. */
@RunWith(AndroidJUnit4::class)
class SwiggyIntentRecoveryUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val draftName = "swiggy-draft-v1.bin"
    private lateinit var originalMode: GroceryIntentPreferences.Mode
    private lateinit var originalFiles: Map<String, ByteArray?>
    private lateinit var originalClients: Map<String, OkHttpClient>

    @Before
    fun preserveStateAndRequireEmulator() {
        assumeTrue("Instrumentation must run on an emulator, never a physical phone", isEmulator())
        assertFalse("Do not run while a real cart mutation is active", SwiggyCartMutationGuard.isInFlight())
        originalMode = GroceryIntentPreferences.getMode(context)
        val draftNames = listOf(draftName, "$draftName.bak", "$draftName.new")
        originalFiles = draftNames.associateWith { name -> File(context.noBackupFilesDir, name).takeIf { it.exists() }?.readBytes() }
        originalClients = listOf("safeRequestClient", "cartMutationClient").associateWith { field ->
            SwiggyMcpClient::class.java.getDeclaredField(field).apply { isAccessible = true }
                .get(SwiggyMcpClient) as OkHttpClient
        }
    }

    @After
    fun restoreState() {
        if (!::originalClients.isInitialized) return
        originalClients.forEach { (name, client) ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, client)
        }
        GroceryIntentPreferences.setMode(context, originalMode)
        originalFiles.forEach { (name, bytes) ->
            val file = File(context.noBackupFilesDir, name)
            if (bytes == null) file.delete() else file.writeBytes(bytes)
        }
    }

    @Test
    fun http422ShowsAmbiguousRecoveryAndLateAddressCannotReplaceIt() {
        checkIntentFailureRecovery(IntentFailure.Http(422), ambiguous = true)
    }

    @Test
    fun provider503OffersButDoesNotChooseStandardMatchingAndLateAddressCannotReplaceRecovery() {
        checkIntentFailureRecovery(IntentFailure.Http(503), ambiguous = false)
    }

    @Test
    fun gemini503ExplicitStandardTapRestartsAddressCheckWithoutChangingSavedModeOrDraft() {
        checkIntentFailureRecovery(IntentFailure.Http(503), ambiguous = false, tapStandard = true)
    }

    @Test
    fun socketTimeoutOffersButDoesNotChooseStandardMatchingAndLateAddressCannotReplaceRecovery() {
        checkIntentFailureRecovery(IntentFailure.Timeout, ambiguous = false)
    }

    private fun checkIntentFailureRecovery(failure: IntentFailure, ambiguous: Boolean, tapStandard: Boolean = false) {
        val paths = CopyOnWriteArrayList<String>()
        val unexpected = CopyOnWriteArrayList<String>()
        val addressEntered = CountDownLatch(1)
        val releaseAddress = CountDownLatch(1)
        val standardAddressEntered = CountDownLatch(1)
        val releaseStandardAddress = CountDownLatch(1)
        val recoveryAnnounced = CountDownLatch(1)
        val addressCallDrained = CountDownLatch(1)
        val standardAddressDrained = CountDownLatch(1)
        val intentCalls = AtomicInteger(0)
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths += path
            val (code, message, body) = when (path) {
                "/swiggy/status" -> Triple(200, "Synthetic status", """{"connected":true}""")
                "/swiggy/addresses" -> {
                    if (tapStandard && paths.count { it == path } > 1) {
                        standardAddressEntered.countDown()
                        check(releaseStandardAddress.await(10, TimeUnit.SECONDS)) { "Standard address response was not released" }
                    } else {
                        addressEntered.countDown()
                        check(releaseAddress.await(10, TimeUnit.SECONDS)) { "Synthetic address response was not released" }
                    }
                    Triple(200, "Synthetic addresses", """{"addresses":[{"id":"test-address","label":"Home"}]}""")
                }
                "/swiggy/intent" -> {
                    intentCalls.incrementAndGet()
                    when (failure) {
                        IntentFailure.Timeout -> throw SocketTimeoutException("Synthetic timeout")
                        is IntentFailure.Http -> Triple(
                            failure.code,
                            "Synthetic intent response",
                            if (failure.code == 422) """{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
                            else """{"detail":"synthetic temporary failure"}""",
                        )
                    }
                }
                else -> {
                    unexpected += "${request.method} $path"
                    Triple(599, "Unexpected synthetic request", "{}")
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message(message)
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        listOf("safeRequestClient", "cartMutationClient").forEach { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, syntheticClient)
        }
        GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.GEMINI)
        val savedSelection = GroceryIntentPreferences.getSelection(context)

        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        var idleCallbackInstalled = false
        val instruction = "Synthetic test list: milk and bread"
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
                MainActivity::class.java.getDeclaredMethod("persistGroceryDraft").apply { isAccessible = true }
                    .invoke(activity)
                val owner = SwiggyVoiceOrderCoordinator(
                    activity,
                    announce = { message ->
                        if (if (ambiguous) message.contains("couldn't be sure") else message.contains("Your list is saved")) {
                            recoveryAnnounced.countDown()
                        }
                    },
                    onReconnectRequired = {},
                    standardCartPlanEnabled = tapStandard || BuildConfig.BETA_STANDARD_CART_PLAN_ENABLED,
                    standardServerReviewEnabled = !tapStandard && BuildConfig.BETA_STANDARD_SERVER_REVIEW,
                    serverBasketReviewEnabled = !tapStandard && BuildConfig.BETA_SERVER_BASKET_REVIEW,
                )
                coordinator = owner
                if (tapStandard) owner.onHostResumed(suppressCartReview = true)
                owner.start(instruction)
            }
            assertTrue("Address read was not intercepted", addressEntered.await(5, TimeUnit.SECONDS))
            assertTrue("Intent recovery callback was not announced", recoveryAnnounced.await(5, TimeUnit.SECONDS))
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText(if (ambiguous) "Please check your list" else "Try standard matching?")))
            if (ambiguous) {
                onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog())
                    .check(matches(withText(containsString("couldn't be sure"))))
                    .check(matches(withText(containsString("nothing has been added"))))
                onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog())
                    .check(matches(withText("Check my list again")))
                onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                    .check(matches(withText(instruction)))
            } else {
                onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog())
                    .check(matches(withText(containsString("Your list is saved"))))
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                    .check(matches(withText("Edit your list")))
                onView(withId(R.id.swiggyStepSecondary)).inRoot(isDialog())
                    .check(matches(withText("Try standard matching")))
                    .check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            }

            syntheticClient.dispatcher.idleCallback = Runnable { addressCallDrained.countDown() }
            idleCallbackInstalled = true
            releaseAddress.countDown()
            assertTrue("Synthetic address call did not drain", addressCallDrained.await(5, TimeUnit.SECONDS))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText(if (ambiguous) "Please check your list" else "Try standard matching?")))
            if (ambiguous) {
                onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog())
                    .check(matches(withText("Check my list again")))
                onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                    .check(matches(withText(instruction)))
            }
            assertEquals("Recovery must not start standard preparation automatically", 1,
                paths.count { it == "/swiggy/addresses" })
            if (tapStandard) {
                syntheticClient.dispatcher.idleCallback = Runnable {
                    if (standardAddressEntered.count == 0L) standardAddressDrained.countDown()
                }
                onView(withId(R.id.swiggyStepSecondary)).inRoot(isDialog()).perform(click())
                assertTrue("Standard did not request saved addresses", standardAddressEntered.await(5, TimeUnit.SECONDS))
                onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                    .check(matches(withText("Checking your delivery address")))
                // Stop before ranking or confirming an address, then drain the now-stale callback.
                scenario.onActivity { assertTrue(requireNotNull(coordinator).cancel()) }
                releaseStandardAddress.countDown()
                assertTrue("Standard address call did not drain", standardAddressDrained.await(5, TimeUnit.SECONDS))
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals(2, paths.count { it == "/swiggy/addresses" })
            }
            scenario.onActivity { activity ->
                assertEquals(instruction, activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
                assertEquals(instruction, SwiggyDraftStore(activity).load())
                assertEquals(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentPreferences.getMode(activity))
                if (tapStandard) assertEquals(savedSelection, GroceryIntentPreferences.getSelection(activity))
            }
            assertEquals("The failing intent request must not be retried", 1, intentCalls.get())
            assertTrue("Unexpected or mutating HTTP requests: $unexpected", unexpected.isEmpty())
            assertFalse(paths.any { it.contains("recommendations") || it.contains("cart/") })
            assertTrue("Only status, address and one intent call are allowed: $paths", paths.all {
                it in setOf("/swiggy/status", "/swiggy/addresses", "/swiggy/intent")
            })
        } finally {
            if (tapStandard && releaseStandardAddress.count != 0L) {
                runCatching { scenario.onActivity { coordinator?.cancel() } }
            }
            if (!idleCallbackInstalled) {
                syntheticClient.dispatcher.idleCallback = Runnable { addressCallDrained.countDown() }
            }
            releaseAddress.countDown()
            releaseStandardAddress.countDown()
            val drained = if (standardAddressEntered.count == 0L) standardAddressDrained else addressCallDrained
            if (syntheticClient.dispatcher.runningCallsCount() == 0) drained.countDown()
            if (!drained.await(5, TimeUnit.SECONDS)) syntheticClient.dispatcher.cancelAll()
            runCatching { drained.await(5, TimeUnit.SECONDS) }
            syntheticClient.dispatcher.idleCallback = null
            runCatching {
                scenario.onActivity {
                    coordinator?.let { owner ->
                        SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("stepDialog")
                            .apply { isAccessible = true }.get(owner).let { dialog ->
                                dialog.javaClass.getMethod("dismiss").invoke(dialog)
                            }
                    }
                }
            }
            scenario.close()
        }
    }

    private sealed class IntentFailure {
        data class Http(val code: Int) : IntentFailure()
        object Timeout : IntentFailure()
    }

    @Test
    fun quantityRepairTapSavesComposerAndRechecksWithoutCartRequests() {
        val instruction = "one rice, two milk, no sorry, yes two."
        val edited = "one rice, two milk, make rice two."
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val intentBodies = CopyOnWriteArrayList<String>()
        val recovered = CountDownLatch(1)
        val persistenceCalls = AtomicInteger(0)
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests += request.method to path
            val (code, body) = when (path) {
                "/swiggy/status" -> 200 to """{"connected":true}"""
                "/swiggy/addresses" -> 200 to """{"addresses":[{"id":"test-address","label":"Home"}]}"""
                "/swiggy/intent" -> {
                    val buffer = okio.Buffer()
                    request.body!!.writeTo(buffer)
                    intentBodies += org.json.JSONObject(buffer.readUtf8()).getString("instruction")
                    422 to """{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
                }
                else -> 599 to "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic response only")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        listOf("safeRequestClient", "cartMutationClient").forEach { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, syntheticClient)
        }
        fun quote(text: String, last: Boolean = false): GroceryIntentReviewV2Quote {
            val start = if (last) instruction.lastIndexOf(text) else instruction.indexOf(text)
            return GroceryIntentReviewV2Quote(text, start, start + text.length)
        }
        val repair = GroceryIntentInputRepair(
            quote("no sorry, yes two."), quote("two", last = true),
            listOf(
                GroceryIntentInputRepair.Option(0, quote("one rice"), quote("one"), quote("rice")),
                GroceryIntentInputRepair.Option(1, quote("two milk"), quote("two"), quote("milk")),
            ), instruction,
        )
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
                MainActivity::class.java.getDeclaredMethod("persistGroceryDraft")
                    .apply { isAccessible = true }.invoke(activity)
                val owner = SwiggyVoiceOrderCoordinator(
                    activity,
                    announce = { if (it.contains("couldn't be sure")) recovered.countDown() },
                    onReconnectRequired = {},
                    onInstructionEdited = { before, after ->
                        if (persistenceCalls.incrementAndGet() == 1) false
                        else MainActivity::class.java.getDeclaredMethod(
                                "saveConfirmedInstructionEdit", String::class.java, String::class.java,
                            ).apply { isAccessible = true }.invoke(activity, before, after) as Boolean
                    },
                )
                coordinator = owner
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("running")
                    .apply { isAccessible = true }.setBoolean(owner, true)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("operationGeneration")
                    .apply { isAccessible = true }.setLong(owner, 10L)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                    "showIntentInputRepair", Long::class.javaPrimitiveType, String::class.java,
                    GroceryIntentProvider::class.java, GroceryIntentInputRepair::class.java,
                ).apply { isAccessible = true }.invoke(owner, 10L, instruction, GroceryIntentProvider.GEMINI, repair)
            }
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText("Which item did you mean?")))
            assertTrue("Presentation must not recheck or choose automatically", intentBodies.isEmpty())
            onView(withText("rice\nRequested: one. Use: two.")).inRoot(isDialog()).perform(click())
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText("Which item did you mean?")))
            onView(withId(R.id.groceryIntentRecoveryWarning)).inRoot(isDialog())
                .check(matches(withText(GroceryIntentRecoverySession.FAILED_SAVE)))
            assertTrue("A failed choice must not recheck", intentBodies.isEmpty())
            scenario.onActivity { activity ->
                assertEquals(instruction, activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
            }
            onView(withText("rice\nRequested: one. Use: two.")).inRoot(isDialog()).perform(click())
            assertTrue("Full preparation was not rerun", recovered.await(5, TimeUnit.SECONDS))
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText("Please check your list")))
            onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog())
                .check(matches(withText(containsString("couldn't be sure"))))
                .check(matches(withText(containsString("nothing has been added"))))
            onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog())
                .check(matches(withText("Check my list again")))
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .check(matches(withText(edited)))
            scenario.onActivity { activity ->
                assertEquals(edited, activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
                assertEquals(edited, SwiggyDraftStore(activity).load())
                val staleEdit = MainActivity::class.java.getDeclaredMethod(
                    "saveConfirmedInstructionEdit", String::class.java, String::class.java,
                ).apply { isAccessible = true }.invoke(activity, instruction, "stale replacement") as Boolean
                assertFalse(staleEdit)
                assertEquals(edited, SwiggyDraftStore(activity).load())
            }
            assertEquals(listOf(edited), intentBodies.toList())
            assertEquals(2, persistenceCalls.get())
            assertTrue("Unexpected HTTP request", requests.all { (method, path) ->
                (method == "GET" && path in setOf("/swiggy/status", "/swiggy/addresses")) ||
                    (method == "POST" && path == "/swiggy/intent")
            })
        } finally {
            scenario.onActivity { coordinator?.cancel() }
            scenario.close()
            syntheticClient.dispatcher.cancelAll()
        }
    }

    @Test
    fun addressFailureBeforeHeldIntentStillOpensRecoveryEditor() {
        val requests = CopyOnWriteArrayList<String>()
        val addressFailed = CountDownLatch(1)
        val recoveryShown = CountDownLatch(1)
        val intentCalls = AtomicInteger(0)
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests += path
            val (code, body) = when (path) {
                "/swiggy/status" -> 200 to """{"connected":true}"""
                "/swiggy/addresses" -> {
                    addressFailed.countDown()
                    503 to """{"detail":"synthetic address failure"}"""
                }
                "/swiggy/intent" -> {
                    check(addressFailed.await(5, TimeUnit.SECONDS)) { "Address failure did not arrive first" }
                    intentCalls.incrementAndGet()
                    422 to """{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
                }
                else -> 599 to "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic response only")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        installSyntheticClient(syntheticClient)
        GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.GEMINI)
        val instruction = "Synthetic list: tea and rice"
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
                MainActivity::class.java.getDeclaredMethod("persistGroceryDraft")
                    .apply { isAccessible = true }.invoke(activity)
                val owner = SwiggyVoiceOrderCoordinator(
                    activity,
                    announce = { if (it.contains("couldn't be sure")) recoveryShown.countDown() },
                    onReconnectRequired = {},
                )
                coordinator = owner
                owner.start(instruction)
            }
            assertTrue("Address failure was not observed", addressFailed.await(5, TimeUnit.SECONDS))
            assertTrue("Held intent must still render recovery", recoveryShown.await(5, TimeUnit.SECONDS))
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .check(matches(withText(instruction)))
            onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog())
                .check(matches(withText("Check my list again")))
            assertEquals(1, intentCalls.get())
            assertTrue("Only synthetic read-only endpoints are allowed", requests.all {
                it in setOf("/swiggy/status", "/swiggy/addresses", "/swiggy/intent")
            })
        } finally {
            scenario.onActivity { coordinator?.cancel() }
            scenario.close()
            syntheticClient.dispatcher.cancelAll()
        }
    }

    @Test
    fun unchangedRecoveryRecheckSendsNoRequestAndEditedRecheckSendsTheFullTextOnce() {
        val instruction = "Synthetic request: one tea and two rice"
        val edited = "Synthetic revised request: one tea and two rice"
        val paths = CopyOnWriteArrayList<Pair<String, String>>()
        val intentInstructions = CopyOnWriteArrayList<String>()
        val recoveryAnnouncements = AtomicInteger(0)
        val firstRecovery = CountDownLatch(1)
        val secondRecovery = CountDownLatch(1)
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths += request.method to path
            val (code, body) = when (path) {
                "/swiggy/status" -> 200 to """{"connected":true}"""
                "/swiggy/addresses" -> 200 to """{"addresses":[{"id":"synthetic-address","label":"Home"}]}"""
                "/swiggy/intent" -> {
                    val buffer = okio.Buffer()
                    request.body!!.writeTo(buffer)
                    intentInstructions += org.json.JSONObject(buffer.readUtf8()).getString("instruction")
                    422 to """{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
                }
                else -> 599 to "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic response only")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        installSyntheticClient(syntheticClient)
        GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.GEMINI)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
                MainActivity::class.java.getDeclaredMethod("persistGroceryDraft")
                    .apply { isAccessible = true }.invoke(activity)
                val owner = SwiggyVoiceOrderCoordinator(
                    activity,
                    announce = {
                        if (it.contains("couldn't be sure")) {
                            if (recoveryAnnouncements.getAndIncrement() == 0) firstRecovery.countDown()
                            else secondRecovery.countDown()
                        }
                    },
                    onReconnectRequired = {},
                    onInstructionEdited = { before, after ->
                        MainActivity::class.java.getDeclaredMethod(
                            "saveConfirmedInstructionEdit", String::class.java, String::class.java,
                        ).apply { isAccessible = true }.invoke(activity, before, after) as Boolean
                    },
                )
                coordinator = owner
                owner.start(instruction)
            }
            assertTrue("Initial recovery editor did not appear", firstRecovery.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(instruction), intentInstructions.toList())

            onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog())
                .perform(scrollTo(), click())
            onView(withId(R.id.groceryIntentRecoveryWarning)).inRoot(isDialog())
                .check(matches(withText(containsString("hasn't changed yet"))))
            assertEquals("An unchanged check must not re-run interpretation", listOf(instruction), intentInstructions.toList())
            onView(withId(R.id.groceryIntentRecoveryOriginalWords)).inRoot(isDialog())
                .check(matches(withText(instruction)))

            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .perform(scrollTo(), replaceText(edited))
            onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog())
                .perform(scrollTo(), click())
            assertTrue("Edited full-text recheck did not return to recovery", secondRecovery.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(instruction, edited), intentInstructions.toList())
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .check(matches(withText(edited)))
            onView(withId(R.id.groceryIntentRecoveryOriginalWords)).inRoot(isDialog())
                .check(matches(withText(edited)))
            assertTrue("Only status, address, and interpretation requests are allowed", paths.all { (method, path) ->
                (method == "GET" && path in setOf("/swiggy/status", "/swiggy/addresses")) ||
                    (method == "POST" && path == "/swiggy/intent")
            })
        } finally {
            scenario.onActivity { coordinator?.cancel() }
            scenario.close()
            syntheticClient.dispatcher.cancelAll()
        }
    }

    @Test
    fun failedBackSaveStaysOpenAndOffersExplicitDiscardAfterSecondFailure() {
        val instruction = "Synthetic held request: tea and rice"
        val paths = CopyOnWriteArrayList<String>()
        val recoveryShown = CountDownLatch(1)
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths += path
            val (code, body) = when (path) {
                "/swiggy/status" -> 200 to """{"connected":true}"""
                "/swiggy/addresses" -> 200 to """{"addresses":[{"id":"synthetic-address","label":"Home"}]}"""
                "/swiggy/intent" -> 422 to """{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
                else -> 599 to "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic response only")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        installSyntheticClient(syntheticClient)
        GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.GEMINI)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
                MainActivity::class.java.getDeclaredMethod("persistGroceryDraft")
                    .apply { isAccessible = true }.invoke(activity)
                val owner = SwiggyVoiceOrderCoordinator(
                    activity,
                    announce = { if (it.contains("couldn't be sure")) recoveryShown.countDown() },
                    onReconnectRequired = {},
                    onInstructionEdited = { _, _ -> false },
                )
                coordinator = owner
                owner.start(instruction)
            }
            assertTrue("Recovery editor did not appear", recoveryShown.await(5, TimeUnit.SECONDS))
            pressBack()
            onView(withId(R.id.groceryIntentRecoveryWarning)).inRoot(isDialog())
                .check(matches(withText(GroceryIntentRecoverySession.FAILED_SAVE)))
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .check(matches(withText(instruction)))
            onView(withId(R.id.groceryIntentRecoveryCancel)).inRoot(isDialog())
                .perform(scrollTo(), click())
            onView(withId(R.id.groceryIntentRecoveryWarning)).inRoot(isDialog())
                .check(matches(withText(containsString("If you leave now"))))
            onView(withId(R.id.groceryIntentRecoveryLeave)).inRoot(isDialog())
                .check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
                .perform(scrollTo(), click())
            onView(withId(R.id.swiggyStepTitle)).check(doesNotExist())
            assertEquals("Only the original held request should have been sent", 1, paths.count { it == "/swiggy/intent" })
            assertTrue("No cart mutation may be attempted", paths.none { it.contains("cart/") })
        } finally {
            scenario.onActivity { coordinator?.cancel() }
            scenario.close()
            syntheticClient.dispatcher.cancelAll()
        }
    }

    @Test
    fun failedPausePersistenceRestoresExactEditorAndOriginalWordsWithoutRequests() {
        val instruction = "Synthetic original list: tea and rice"
        val edited = "Synthetic edited list: tea, rice, and milk"
        val paths = CopyOnWriteArrayList<Pair<String, String>>()
        val intentInstructions = CopyOnWriteArrayList<String>()
        val recoveryAnnouncements = AtomicInteger(0)
        val firstRecovery = CountDownLatch(1)
        val resumedRecovery = CountDownLatch(1)
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths += request.method to path
            val (code, body) = when (path) {
                "/swiggy/status" -> 200 to """{"connected":true}"""
                "/swiggy/addresses" -> 200 to """{"addresses":[{"id":"synthetic-address","label":"Home"}]}"""
                "/swiggy/intent" -> {
                    val buffer = okio.Buffer()
                    request.body!!.writeTo(buffer)
                    intentInstructions += org.json.JSONObject(buffer.readUtf8()).getString("instruction")
                    422 to """{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
                }
                else -> 599 to "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic response only")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        installSyntheticClient(syntheticClient)
        GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.GEMINI)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
                MainActivity::class.java.getDeclaredMethod("persistGroceryDraft")
                    .apply { isAccessible = true }.invoke(activity)
                val owner = SwiggyVoiceOrderCoordinator(
                    activity,
                    announce = {
                        if (it.contains("couldn't be sure") || it == GroceryIntentRecoverySession.FAILED_SAVE) {
                            if (recoveryAnnouncements.getAndIncrement() == 0) firstRecovery.countDown()
                            else resumedRecovery.countDown()
                        }
                    },
                    onReconnectRequired = {},
                    onInstructionEdited = { _, _ -> false },
                )
                coordinator = owner
                owner.start(instruction)
            }
            assertTrue("Initial recovery editor did not appear", firstRecovery.await(5, TimeUnit.SECONDS))
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .perform(scrollTo(), replaceText(edited))
            assertEquals(listOf(instruction), intentInstructions.toList())
            val requestCountBeforePause = paths.size

            scenario.onActivity { activity ->
                val owner = coordinator ?: error("Coordinator was not installed")
                owner.onHostPaused()
                assertTrue("Recovery should be restored after returning to the host", owner.onHostResumed())
            }
            assertTrue("Paused recovery editor was not restored", resumedRecovery.await(5, TimeUnit.SECONDS))
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .check(matches(withText(edited)))
            onView(withId(R.id.groceryIntentRecoveryOriginalWords)).inRoot(isDialog())
                .check(matches(withText(instruction)))
            onView(withId(R.id.groceryIntentRecoveryWarning)).inRoot(isDialog())
                .check(matches(withText(GroceryIntentRecoverySession.FAILED_SAVE)))
            onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog())
                .check(matches(withText("Check my list again")))
            assertEquals("Pause/resume must not issue a second interpretation", listOf(instruction), intentInstructions.toList())
            assertEquals("Pause/resume must not issue any HTTP request", requestCountBeforePause, paths.size)
            assertTrue("No cart mutation is permitted", paths.none { (_, path) -> path.contains("cart/") })
        } finally {
            scenario.onActivity { coordinator?.cancel() }
            scenario.close()
            syntheticClient.dispatcher.cancelAll()
        }
    }

    @Test
    fun newHandoffClearsFailedPauseCheckpointBeforePostedComposerUpdate() {
        val original = "Synthetic request A: tea and rice"
        val edited = "Synthetic edited request A: tea, rice, and milk"
        val replacement = "Synthetic request B: bread and apples"
        val paths = CopyOnWriteArrayList<String>()
        val intentInstructions = CopyOnWriteArrayList<String>()
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths += path
            val (code, body) = when (path) {
                "/swiggy/status" -> 599 to "{}"
                "/swiggy/addresses" -> 599 to "{}"
                "/swiggy/intent" -> {
                    val buffer = okio.Buffer()
                    request.body?.writeTo(buffer)
                    intentInstructions += org.json.JSONObject(buffer.readUtf8()).getString("instruction")
                    599 to "{}"
                }
                else -> 599 to "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic handoff response only")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        installSyntheticClient(syntheticClient)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val composer = activity.findViewById<EditText>(R.id.orderCommandInput)
                composer.setText(original)
                MainActivity::class.java.getDeclaredMethod("persistGroceryDraft")
                    .apply { isAccessible = true }.invoke(activity)
                val owner = MainActivity::class.java.getDeclaredField("swiggyOrderCoordinator")
                    .apply { isAccessible = true }.get(activity) as SwiggyVoiceOrderCoordinator
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("running")
                    .apply { isAccessible = true }.setBoolean(owner, true)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("operationGeneration")
                    .apply { isAccessible = true }.setLong(owner, 41L)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                    "showIntentEditor", Long::class.javaPrimitiveType, String::class.java,
                    GroceryIntentProvider::class.java, GroceryIntentRecoverySnapshot::class.java,
                    String::class.java, String::class.java,
                ).apply { isAccessible = true }
                    .invoke(owner, 41L, original, GroceryIntentProvider.GEMINI, null, edited, original)
                assertTrue("The failed-save checkpoint must exist before replacement",
                    SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("activeRecovery")
                        .apply { isAccessible = true }.get(owner) != null)

                MainActivity::class.java.getDeclaredField("draftPersistenceBlocked")
                    .apply { isAccessible = true }.setBoolean(activity, true)
                owner.onHostPaused()
                val checkpoint = SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("pausedRecovery")
                    .apply { isAccessible = true }
                assertTrue("Failed pause save should retain the editor checkpoint", checkpoint.get(owner) != null)
                MainActivity::class.java.getDeclaredField("draftPersistenceBlocked")
                    .apply { isAccessible = true }.setBoolean(activity, false)

                val handoff = Intent(activity, MainActivity::class.java)
                    .putExtra(SwiggyOrderHandoff.EXTRA_TOKEN, SwiggyOrderHandoff.issue(replacement))
                MainActivity::class.java.getDeclaredMethod("handleSwiggyOrderIntent", Intent::class.java)
                    .apply { isAccessible = true }.invoke(activity, handoff)
                assertNull("A new handoff must synchronously clear A's checkpoint", checkpoint.get(owner))
                assertFalse("Resume before the posted B update must not reopen A", owner.onHostResumed())
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(replacement, activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
                val owner = MainActivity::class.java.getDeclaredField("swiggyOrderCoordinator")
                    .apply { isAccessible = true }.get(activity) as SwiggyVoiceOrderCoordinator
                assertNull("The previous basket must remain discarded", SwiggyVoiceOrderCoordinator::class.java
                    .getDeclaredField("pausedRecovery").apply { isAccessible = true }.get(owner))
            }
            assertTrue("A's held wording must never be restarted", intentInstructions.none { it == original || it == edited })
            assertTrue("No cart mutation may be attempted", paths.none { it.contains("cart/") })
        } finally {
            scenario.close()
            syntheticClient.dispatcher.cancelAll()
        }
    }

    @Test
    fun failedRecoverySurvivesActivityRecreationAndCanRetry() {
        val original = "Synthetic original words: tea and rice"
        val edited = "Synthetic retained edit: tea, rice, and milk"
        val paths = CopyOnWriteArrayList<String>()
        val intentInstructions = CopyOnWriteArrayList<String>()
        val intentReceived = CountDownLatch(1)
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            paths += path
            val (code, body) = when (path) {
                "/swiggy/status" -> 599 to "{}"
                "/swiggy/addresses" -> 200 to """{"addresses":[{"id":"synthetic-address","label":"Home"}]}"""
                "/swiggy/intent" -> {
                    val buffer = okio.Buffer()
                    request.body?.writeTo(buffer)
                    intentInstructions += org.json.JSONObject(buffer.readUtf8()).getString("instruction")
                    intentReceived.countDown()
                    422 to """{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
                }
                else -> 599 to "{}"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic configuration-recreation response")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        installSyntheticClient(syntheticClient)
        GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.GEMINI)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(original)
                MainActivity::class.java.getDeclaredMethod("persistGroceryDraft")
                    .apply { isAccessible = true }.invoke(activity)
                val owner = MainActivity::class.java.getDeclaredField("swiggyOrderCoordinator")
                    .apply { isAccessible = true }.get(activity) as SwiggyVoiceOrderCoordinator
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("running")
                    .apply { isAccessible = true }.setBoolean(owner, true)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("operationGeneration")
                    .apply { isAccessible = true }.setLong(owner, 51L)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                    "showIntentEditor", Long::class.javaPrimitiveType, String::class.java,
                    GroceryIntentProvider::class.java, GroceryIntentRecoverySnapshot::class.java,
                    String::class.java, String::class.java,
                ).apply { isAccessible = true }
                    .invoke(owner, 51L, original, GroceryIntentProvider.GEMINI, null, original, original)
                activity.javaClass.getDeclaredField("draftPersistenceBlocked")
                    .apply { isAccessible = true }.setBoolean(activity, true)
                coordinator = owner
            }
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .perform(scrollTo(), replaceText(edited))

            // ActivityScenario.recreate exercises the real Activity/ViewModel retention path.
            scenario.recreate()
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity ->
                coordinator = MainActivity::class.java.getDeclaredField("swiggyOrderCoordinator")
                    .apply { isAccessible = true }.get(activity) as SwiggyVoiceOrderCoordinator
            }
            onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog())
                .check(matches(withText(edited)))
            onView(withId(R.id.groceryIntentRecoveryOriginalWords)).inRoot(isDialog())
                .check(matches(withText(original)))
            onView(withId(R.id.groceryIntentRecoveryWarning)).inRoot(isDialog())
                .check(matches(withText(GroceryIntentRecoverySession.FAILED_SAVE)))
            assertTrue("Configuration recreation must not issue address or interpretation requests", paths.all {
                it == "/swiggy/status"
            })

            onView(withId(R.id.groceryIntentRecoveryCheck)).inRoot(isDialog())
                .perform(scrollTo(), click())
            assertTrue("The restored edit could not be retried", intentReceived.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(edited), intentInstructions.toList())
            assertTrue("Retry may only use synthetic read-only preparation endpoints", paths.all {
                it in setOf("/swiggy/status", "/swiggy/addresses", "/swiggy/intent")
            })
            assertTrue("No cart mutation may be attempted", paths.none { it.contains("cart/") })
        } finally {
            scenario.onActivity { coordinator?.cancel() }
            scenario.close()
            syntheticClient.dispatcher.cancelAll()
        }
    }

    @Test
    fun backendRejectedCatalogueResultsExplainUnverifiedMatchWithoutCartRequests() =
        checkUnverifiedCatalogueResults(
            """{"candidates":[],"suggested":null,"warnings":["catalogue_match_unverified"]}""",
        )

    @Test
    fun locallyRejectedCatalogueResultsExplainUnverifiedMatchWithoutCartRequests() =
        checkUnverifiedCatalogueResults(
            """{"candidates":[{"spinId":"synthetic-milk","label":"BrandA UHT Milk 1 L"}],"warnings":[]}""",
        )

    private fun checkUnverifiedCatalogueResults(json: String) {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        val syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.method to request.url.encodedPath
            // Never forward any request; even a regression cannot write a cart.
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (request.method == "GET" && request.url.encodedPath == "/swiggy/status") 200 else 599)
                .message("Synthetic response only")
                .body("""{"connected":true}""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        listOf("safeRequestClient", "cartMutationClient").forEach { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, syntheticClient)
        }
        val instruction = "one tetra pack milk"
        val item = com.example.beta.automation.ParsedItem(
            instruction, "milk tetra pack", com.example.beta.automation.Quantity.Count(1),
            strictMatchPhrase = "milk tetra pack", retailPackCount = true,
        )
        val recommendations = SwiggyMcpClient.parseRecommendations(json)
        assertTrue(recommendations.candidates.none { isSwiggyCandidateAllowed(item, it) })
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        val editCalls = AtomicInteger(0)
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
                val owner = SwiggyVoiceOrderCoordinator(
                    activity, announce = {}, onReconnectRequired = {}, onEditRequest = { editCalls.incrementAndGet() },
                )
                coordinator = owner
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("running")
                    .apply { isAccessible = true }.setBoolean(owner, true)
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                    "showNoSubstitution", Long::class.javaPrimitiveType, SwiggyMcpClient.SwiggyAddress::class.java,
                    List::class.java, List::class.java,
                ).apply { isAccessible = true }.invoke(
                    owner, 0L, SwiggyMcpClient.SwiggyAddress("synthetic-address", "Home"),
                    listOf(item), listOf(recommendations),
                )
            }
            onView(withText("Beta could not confirm the product or pack you asked for from Swiggy's results. Edit this item or leave it out. Nothing was added."))
                .inRoot(isDialog()).check(matches(withEffectiveVisibility(Visibility.VISIBLE)))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            assertEquals(1, editCalls.get())
            scenario.onActivity { activity ->
                assertEquals(instruction, activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
            }
            assertTrue("Unverified match must not make discovery or cart requests", requests.all {
                it == ("GET" to "/swiggy/status")
            })
        } finally {
            scenario.onActivity { coordinator?.cancel() }
            scenario.close()
            syntheticClient.dispatcher.cancelAll()
        }
    }

    private fun installSyntheticClient(client: OkHttpClient) {
        listOf("safeRequestClient", "cartMutationClient").forEach { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, client)
        }
    }

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
            Build.MODEL.contains("Emulator", ignoreCase = true) || Build.MODEL.contains("Android SDK", ignoreCase = true) ||
            Build.HARDWARE in setOf("goldfish", "ranchu", "cutf")
}

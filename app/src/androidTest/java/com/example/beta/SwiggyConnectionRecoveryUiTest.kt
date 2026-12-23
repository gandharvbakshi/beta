package com.example.beta

import android.content.Intent
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.view.View
import android.view.View.MeasureSpec
import android.view.ViewTreeObserver
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.hamcrest.Matchers.startsWith
import java.util.concurrent.CopyOnWriteArrayList
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Injected outcomes only: never starts OAuth, searches or changes a cart. */
@RunWith(AndroidJUnit4::class)
class SwiggyConnectionRecoveryUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var originalClients: Map<String, OkHttpClient>
    private lateinit var originalAnalyticsPreferences: Map<String, Boolean>
    private var originalConnectionPending = false
    private lateinit var originalDraftFiles: Map<String, ByteArray?>
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var syntheticClient: OkHttpClient
    private lateinit var startupRequestIdle: CountDownLatch
    private val gateNextStatusResponse = AtomicBoolean(false)
    @Volatile private var statusResponseGate: StatusResponseGate? = null

    @Before fun interceptAllSwiggyHttpAndSuppressConsentDialog() {
        originalClients = listOf("safeRequestClient", "cartMutationClient").associateWith { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .get(SwiggyMcpClient) as OkHttpClient
        }
        originalAnalyticsPreferences = mapOf(
            "analytics_allowed" to context.getSharedPreferences("analytics_consent", Context.MODE_PRIVATE).getBoolean("analytics_allowed", false),
            "analytics_choice_seen" to context.getSharedPreferences("analytics_consent", Context.MODE_PRIVATE).getBoolean("analytics_choice_seen", false),
        )
        context.getSharedPreferences("analytics_consent", Context.MODE_PRIVATE).edit()
            .putBoolean("analytics_allowed", false).putBoolean("analytics_choice_seen", true).commit()
        val connectionPrefs = context.getSharedPreferences("swiggy_connection_preferences", Context.MODE_PRIVATE)
        originalConnectionPending = connectionPrefs.getBoolean("connection_attempt_pending", false)
        connectionPrefs.edit().putBoolean("connection_attempt_pending", false).commit()
        originalDraftFiles = listOf("swiggy-draft-v1.bin", "swiggy-draft-v1.bin.bak", "swiggy-draft-v1.bin.new")
            .associateWith { name -> File(context.noBackupFilesDir, name).takeIf { it.exists() }?.readBytes() }

        syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests += "${request.method} $path"
            val code = if (request.method == "GET" && path == "/swiggy/status") 200 else 599
            val callbackGate = if (code == 200 && gateNextStatusResponse.compareAndSet(true, false)) statusResponseGate else null
            if (callbackGate != null) {
                callbackGate.entered.countDown()
                check(callbackGate.release.await(10, TimeUnit.SECONDS)) { "Connected OAuth status response was not released" }
            }
            val body = if (callbackGate != null) """{"connected":true}"""
                else if (code == 200) """{"connected":false}""" else "{}"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic response only")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        replaceHttpClients(syntheticClient)
    }

    @After fun restoreHttpAndPreferenceState() {
        if (!::originalClients.isInitialized) return
        if (::syntheticClient.isInitialized) syntheticClient.dispatcher.idleCallback = null
        syntheticClient.dispatcher.cancelAll()
        originalClients.forEach { (name, client) ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, client)
        }
        context.getSharedPreferences("analytics_consent", Context.MODE_PRIVATE).edit()
            .putBoolean("analytics_allowed", originalAnalyticsPreferences.getValue("analytics_allowed"))
            .putBoolean("analytics_choice_seen", originalAnalyticsPreferences.getValue("analytics_choice_seen"))
            .commit()
        context.getSharedPreferences("swiggy_connection_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean("connection_attempt_pending", originalConnectionPending).commit()
        originalDraftFiles.forEach { (name, bytes) ->
            val file = File(context.noBackupFilesDir, name)
            if (bytes == null) file.delete() else file.writeBytes(bytes)
        }
    }

    @Test fun transientStatusFailureKeepsDraftAndAddressWhileOfferingRetry() {
        launchSettledActivity().use { scenario ->
            scenario.onActivity { activity ->
                val input = activity.findViewById<EditText>(R.id.orderCommandInput)
                input.setText("milk tetra pack, dark chocolate")
                setPrivateField(activity, "selectedSwiggyAddressLabel", "Home")
                seedRememberedAddress(activity)
                (getPrivateField(activity, "connectionSession") as SwiggyConnectionSession)
                    .confirm(SwiggyMcpClient.ConnectionState.READY)
                invoke(activity, "configurePrimaryExperience")
                invoke(
                    activity,
                    "showSwiggyConnectionFailure",
                    SwiggyMcpClient.SwiggyMcpResult.Failure("Temporary test failure", httpCode = 503),
                )

                assertEquals(View.GONE, activity.findViewById<View>(R.id.orderComposerCard).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.text_agent_status).visibility)
                assertEquals("Try again", activity.findViewById<TextView>(R.id.swiggyConnectionAction).text.toString())
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.swiggyKeptNote).visibility)
                assertTrue(activity.findViewById<TextView>(R.id.swiggyKeptNote).text.contains("Your grocery list"))
                assertTrue(activity.findViewById<TextView>(R.id.swiggyKeptNote).text.contains("Home"))
                assertRememberedAddressRetainedButRequiresRevalidation(activity)
                assertEquals("milk tetra pack, dark chocolate", input.text.toString())
                assertFalse((getPrivateField(activity, "connectionSession") as SwiggyConnectionSession).canUseConnection)
                assertNull(getPrivateField(activity, "pendingSwiggyInstruction"))
            }
        }
    }

    @Test fun explicitAuthFailureKeepsDraftAndAddressButShowsReconnect() {
        launchSettledActivity().use { scenario ->
            scenario.onActivity { activity ->
                val input = activity.findViewById<EditText>(R.id.orderCommandInput)
                input.setText("two bananas")
                setPrivateField(activity, "selectedSwiggyAddressLabel", "Office")
                seedRememberedAddress(activity)
                (getPrivateField(activity, "connectionSession") as SwiggyConnectionSession)
                    .confirm(SwiggyMcpClient.ConnectionState.READY)
                invoke(activity, "configurePrimaryExperience")
                activity.getSharedPreferences("swiggy_connection_preferences", 0).edit()
                    .putBoolean("connection_attempt_pending", true).commit()
                invoke(
                    activity,
                    "showSwiggyConnectionFailure",
                    SwiggyMcpClient.SwiggyMcpResult.Failure("Expired test session", reconnectRequired = true),
                )

                assertEquals(View.GONE, activity.findViewById<View>(R.id.orderComposerCard).visibility)
                assertEquals("Reconnect Swiggy", activity.findViewById<TextView>(R.id.swiggyConnectionAction).text.toString())
                assertTrue(activity.findViewById<TextView>(R.id.swiggyKeptNote).text.contains("Your grocery list"))
                assertTrue(activity.findViewById<TextView>(R.id.swiggyKeptNote).text.contains("Office"))
                assertRememberedAddressRetainedButRequiresRevalidation(activity)
                assertEquals("two bananas", input.text.toString())
                assertNull(getPrivateField(activity, "pendingSwiggyInstruction"))
                assertFalse(activity.getSharedPreferences("swiggy_connection_preferences", 0)
                    .getBoolean("connection_attempt_pending", false))
            }
        }
    }

    @Test fun pendingSignInShowsBrowserReturnInstructionsAndAction() {
        launchSettledActivity().use { scenario ->
            scenario.onActivity { activity ->
                val session = getPrivateField(activity, "connectionSession") as SwiggyConnectionSession
                session.fail(reconnectRequired = true)
                seedRememberedAddress(activity)
                activity.getSharedPreferences("swiggy_connection_preferences", 0).edit()
                    .putBoolean("connection_attempt_pending", true).commit()
                invoke(activity, "configurePrimaryExperience")

                assertEquals(activity.getString(R.string.swiggy_connection_design_pending_title),
                    activity.findViewById<TextView>(R.id.swiggyConnectionStatus).text.toString())
                assertEquals(activity.getString(R.string.swiggy_connection_design_pending_action),
                    activity.findViewById<Button>(R.id.swiggyConnectionAction).text.toString())
                assertTrue(activity.findViewById<TextView>(R.id.swiggyConnectionDetail).text.contains("OTP"))
                assertEquals(View.GONE, activity.findViewById<View>(R.id.orderComposerCard).visibility)
            }
        }
    }

    @Test fun checkingHidesActionAndShowsProgressThenReadyUsesPlainVisibleStatus() {
        launchSettledActivity().use { scenario ->
            scenario.onActivity { activity ->
                val session = getPrivateField(activity, "connectionSession") as SwiggyConnectionSession
                session.invalidate()
                invoke(activity, "configurePrimaryExperience")
                assertEquals(View.GONE, activity.findViewById<View>(R.id.swiggyConnectionAction).visibility)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.swiggyConnectionProgress).visibility)

                (getPrivateField(activity, "connectionSession") as SwiggyConnectionSession)
                    .confirm(SwiggyMcpClient.ConnectionState.READY)
                invoke(activity, "configurePrimaryExperience")
                val status = activity.findViewById<TextView>(R.id.text_agent_status)
                assertEquals(View.VISIBLE, status.visibility)
                assertNull(status.contentDescription)
                assertNull(status.background)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.swiggyConnectionProgress).visibility)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.swiggyConnectionAction).visibility)
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.orderComposerCard).visibility)
            }
        }
    }

    @Test fun failedOauthReturnClearsQueuedInstructionWithoutStartingCartWork() {
        launchSettledActivity().use { scenario ->
            scenario.onActivity { activity ->
                setPrivateField(activity, "pendingSwiggyInstruction", "one test item")
                seedRememberedAddress(activity)
                val callback = Intent().setData(Uri.parse("beta://swiggy/oauth?status=failed"))
                invoke(activity, "handleSwiggyOAuthIntent", callback)
                assertNull(getPrivateField(activity, "pendingSwiggyInstruction"))
                assertFalse((getPrivateField(activity, "connectionSession") as SwiggyConnectionSession).canUseConnection)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.orderComposerCard).visibility)
                assertRememberedAddressRetainedButRequiresRevalidation(activity)
            }
            assertTrue("only the synthetic startup status read is expected: $requests",
                requests.all { it == "GET /swiggy/status" })
            assertTrue("OAuth callback must not plan or inspect a cart: $requests",
                requests.none { it.contains("/intent") || it.contains("/cart/") || it.contains("/addresses") })
        }
    }

    @Test fun connectedOauthReturnWaitsForReadyStatusAndKeepsDraftWithoutPlanning() {
        launchSettledActivity().use { scenario ->
            val gate = StatusResponseGate(CountDownLatch(1), CountDownLatch(1))
            val callbackRequestIdle = CountDownLatch(1)
            val composerRevealed = CountDownLatch(1)
            statusResponseGate = gate
            gateNextStatusResponse.set(true)
            try {
                scenario.onActivity { activity ->
                    val input = activity.findViewById<EditText>(R.id.orderCommandInput)
                    input.setText("two bananas and a bag of rice")
                    setPrivateField(activity, "selectedSwiggyAddressLabel", "Home")
                    seedRememberedAddress(activity)
                    setPrivateField(activity, "pendingSwiggyInstruction", "queued but must not run")
                    setPrivateField(activity, "resumeSwiggyOrderAfterStatus", true)
                    activity.getSharedPreferences("swiggy_connection_preferences", Context.MODE_PRIVATE).edit()
                        .putBoolean("connection_attempt_pending", true).commit()

                    val scroll = activity.findViewById<android.widget.ScrollView>(R.id.mainScroll)
                    scroll.fullScroll(View.FOCUS_DOWN)
                    val card = activity.findViewById<View>(R.id.orderComposerCard)
                    scroll.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            val top = topWithin(scroll, card) - scroll.scrollY
                            if (card.visibility == View.VISIBLE && !input.hasFocus() &&
                                kotlin.math.abs(top - 16 * activity.resources.displayMetrics.density) <= 2) {
                                scroll.viewTreeObserver.removeOnPreDrawListener(this)
                                composerRevealed.countDown()
                            }
                            return true
                        }
                    })

                    val callback = Intent().setData(Uri.parse("beta://swiggy/oauth?status=connected"))
                    invoke(activity, "handleSwiggyOAuthIntent", callback)
                }

                assertTrue("OAuth callback status request did not start", gate.entered.await(5, TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.orderComposerCard).visibility)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.swiggyConnectionProgress).visibility)
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.swiggyConnectionAction).visibility)
                    assertEquals(activity.getString(R.string.swiggy_connection_checking),
                        activity.findViewById<TextView>(R.id.swiggyConnectionStatus).text.toString())
                    assertEquals("two bananas and a bag of rice",
                        activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
                    assertNull(getPrivateField(activity, "pendingSwiggyInstruction"))
                    assertFalse(getPrivateField(activity, "resumeSwiggyOrderAfterStatus") as Boolean)
                    assertRememberedAddressRetainedButRequiresRevalidation(activity)
                }

                syntheticClient.dispatcher.idleCallback = Runnable { callbackRequestIdle.countDown() }
                gate.release.countDown()
                assertTrue("connected status response did not finish", callbackRequestIdle.await(5, TimeUnit.SECONDS))
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertTrue("restored list must scroll into view without focusing the editor", composerRevealed.await(5, TimeUnit.SECONDS))

                scenario.onActivity { activity ->
                    assertTrue((getPrivateField(activity, "connectionSession") as SwiggyConnectionSession).canUseConnection)
                    assertEquals(activity.getString(R.string.swiggy_connection_ready),
                        activity.findViewById<TextView>(R.id.swiggyConnectionStatus).text.toString())
                    assertEquals(activity.getString(R.string.swiggy_connection_disconnect),
                        activity.findViewById<Button>(R.id.swiggyConnectionAction).text.toString())
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.orderComposerCard).visibility)
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.swiggyConnectionProgress).visibility)
                    assertEquals("two bananas and a bag of rice",
                        activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
                    assertNull(getPrivateField(activity, "pendingSwiggyInstruction"))
                    assertFalse(getPrivateField(activity, "resumeSwiggyOrderAfterStatus") as Boolean)
                    assertFalse(activity.getSharedPreferences("swiggy_connection_preferences", Context.MODE_PRIVATE)
                        .getBoolean("connection_attempt_pending", false))
                    assertRememberedAddressRetainedButRequiresRevalidation(activity)
                }
                assertEquals(listOf("GET /swiggy/status", "GET /swiggy/status"), requests.toList())
                assertTrue("no planning, address or cart endpoint may follow OAuth: $requests",
                    requests.none { it.contains("/intent") || it.contains("/addresses") || it.contains("/cart/") })
            } finally {
                gate.release.countDown()
                syntheticClient.dispatcher.idleCallback = null
                statusResponseGate = null
                gateNextStatusResponse.set(false)
            }
        }
    }

    @Test fun revalidatedAddressRequiresConfirmationEvenAfterLocalConfirmationExpires() {
        launchSettledActivity().use { scenario ->
            scenario.onActivity { activity ->
                seedRememberedAddress(activity)
                val coordinator = getPrivateField(activity, "swiggyOrderCoordinator") as SwiggyVoiceOrderCoordinator
                SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("selectedAddressAtElapsedRealtime")
                    .apply { isAccessible = true }.setLong(coordinator, 0L)
                coordinator.requireRememberedAddressRevalidation()
                SwiggyVoiceOrderCoordinator::class.java.declaredMethods.first {
                    it.name == "chooseAddress" && it.parameterTypes.size == 6
                }.apply { isAccessible = true }.invoke(
                    coordinator, 0L,
                    listOf(SwiggyMcpClient.SwiggyAddress("synthetic-test-id", "Home", shortLabel = "Home")),
                    emptyList<com.example.beta.automation.ParsedItem>(), 0, true, false,
                )
            }
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText(startsWith("Still delivering to Home"))))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .check(matches(withText("Deliver here")))
            assertEquals(listOf("GET /swiggy/status"), requests.toList())
            // Deliberately do not confirm: there must be no search or commerce request.
        }
    }

    @Test fun narrowLargeTextReconnectLayoutKeepsActionAboveDetailInFirstViewport() {
        launchSettledActivity().use { scenario ->
            scenario.onActivity { activity ->
                val configuration = Configuration(activity.resources.configuration).apply { fontScale = 2f }
                val localContext = activity.createConfigurationContext(configuration)
                val root = android.view.LayoutInflater.from(localContext)
                    .inflate(R.layout.activity_main, null, false)
                root.findViewById<View>(R.id.orderComposerCard).visibility = View.VISIBLE
                val hiddenDraft = "milk and rice ".repeat(21) + "123456"
                root.findViewById<EditText>(R.id.orderCommandInput).setText(hiddenDraft)
                assertEquals(300, hiddenDraft.length)
                root.findViewById<TextView>(R.id.swiggyConnectionStatus)
                    .setText(R.string.swiggy_connection_design_expired_title)
                assertEquals(activity.getString(R.string.swiggy_connection_design_expired_title),
                    root.findViewById<TextView>(R.id.swiggyConnectionStatus).text.toString())
                root.findViewById<View>(R.id.orderComposerCard).visibility = View.GONE
                root.findViewById<View>(R.id.mainPrimaryNote).visibility = View.GONE
                root.findViewById<View>(R.id.text_agent_status).visibility = View.GONE
                val action = root.findViewById<Button>(R.id.swiggyConnectionAction)
                action.text = activity.getString(R.string.swiggy_connection_reconnect_action)
                val detail = root.findViewById<TextView>(R.id.swiggyConnectionDetail)
                detail.setText(R.string.swiggy_connection_design_expired_detail)
                val keptNote = root.findViewById<TextView>(R.id.swiggyKeptNote)
                keptNote.text = activity.getString(R.string.swiggy_connection_design_kept_draft_address, "Home")
                keptNote.visibility = View.VISIBLE
                root.findViewById<View>(R.id.swiggyOfflineDemoAction).visibility = View.GONE

                val density = localContext.resources.displayMetrics.density
                val width = (320 * density).toInt()
                val viewportHeight = (640 * density).toInt()
                root.measure(
                    MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(viewportHeight, MeasureSpec.EXACTLY),
                )
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                val panel = root.findViewById<View>(R.id.swiggyConnectionPanel)
                root.scrollTo(0, (topWithin(root, panel) - (16 * density).toInt()).coerceAtLeast(0))

                assertTrue("reconnect button should meet 64dp minimum", action.measuredHeight >= (64 * density).toInt())
                val actionTop = topWithin(root, action) - root.scrollY
                val actionBottom = actionTop + action.height
                val detailTop = topWithin(root, detail) - root.scrollY
                val textLayout = checkNotNull(action.layout) { "reconnect action text layout is missing" }
                val contentHeight = action.height - action.paddingTop - action.paddingBottom
                assertTrue("entire reconnect label must fit inside button", textLayout.height <= contentHeight)
                assertTrue("reconnect label must not be ellipsized",
                    (0 until textLayout.lineCount).all { textLayout.getEllipsisCount(it) == 0 } &&
                        textLayout.getLineEnd(textLayout.lineCount - 1) == action.text.length)
                assertTrue("panel should be scrolled to 16dp from the top",
                    kotlin.math.abs(topWithin(root, panel) - root.scrollY - (16 * density).toInt()) <= 1)
                assertTrue("whole reconnect button should fit in the first viewport", actionTop >= 0 && actionBottom <= root.height)
                assertTrue("reconnect action must appear before its explanation", actionBottom <= detailTop)
                val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bitmap)
                canvas.drawColor(activity.getColor(R.color.beta_background))
                // View.draw expects its parent's canvas to apply the root scroll offset.
                canvas.translate(0f, -root.scrollY.toFloat())
                root.draw(canvas)
                File(context.getExternalFilesDir(null), "reconnect-320dp-font2.png").outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
            }
        }
    }

    private fun invoke(activity: MainActivity, name: String, vararg args: Any?) {
        val method = MainActivity::class.java.declaredMethods.first {
            it.name == name && it.parameterTypes.size == args.size
        }.apply { isAccessible = true }
        method.invoke(activity, *args)
    }

    private fun getPrivateField(activity: MainActivity, name: String): Any? =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    private fun setPrivateField(activity: MainActivity, name: String, value: Any?) {
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }

    private fun topWithin(root: View, view: View): Int {
        var top = 0
        var current: View = view
        while (current !== root) {
            top += current.top
            current = current.parent as View
        }
        return top
    }

    private fun replaceHttpClients(client: OkHttpClient) {
        listOf("safeRequestClient", "cartMutationClient").forEach { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, client)
        }
    }

    private fun launchSettledActivity(): ActivityScenario<MainActivity> {
        startupRequestIdle = CountDownLatch(1)
        syntheticClient.dispatcher.idleCallback = Runnable { startupRequestIdle.countDown() }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        assertTrue("synthetic startup status request did not finish", startupRequestIdle.await(5, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        syntheticClient.dispatcher.idleCallback = null
        return scenario
    }

    private fun seedRememberedAddress(activity: MainActivity) {
        val coordinator = getPrivateField(activity, "swiggyOrderCoordinator")
            ?: error("Swiggy coordinator was not initialized")
        SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("selectedAddressId")
            .apply { isAccessible = true }.set(coordinator, "synthetic-test-id")
        SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("selectedAddressAtElapsedRealtime")
            .apply { isAccessible = true }.setLong(coordinator, android.os.SystemClock.elapsedRealtime())
        SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("selectedAddressNeedsRevalidation")
            .apply { isAccessible = true }.setBoolean(coordinator, false)
    }

    private fun assertRememberedAddressRetainedButRequiresRevalidation(activity: MainActivity) {
        val coordinator = getPrivateField(activity, "swiggyOrderCoordinator")!!
        assertEquals("synthetic-test-id", SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("selectedAddressId")
            .apply { isAccessible = true }.get(coordinator))
        assertTrue(SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("selectedAddressNeedsRevalidation")
            .apply { isAccessible = true }.getBoolean(coordinator))
    }

    private data class StatusResponseGate(
        val entered: CountDownLatch,
        val release: CountDownLatch,
    )
}

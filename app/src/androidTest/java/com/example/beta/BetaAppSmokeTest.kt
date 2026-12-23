package com.example.beta

import android.content.Context
import android.view.View
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Smoke UI with all Swiggy HTTP intercepted; never contacts a live backend. */
@RunWith(AndroidJUnit4::class)
class BetaAppSmokeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var originalClients: Map<String, OkHttpClient>
    private lateinit var syntheticClient: OkHttpClient
    private lateinit var originalAnalyticsPreferences: Map<String, Boolean>
    private var originalConnectionPending = false
    private val requests = CopyOnWriteArrayList<String>()
    private var scenario: ActivityScenario<MainActivity>? = null
    private lateinit var startupRequestIdle: CountDownLatch

    @Before fun interceptSwiggyHttpAndSuppressConsentDialog() {
        originalClients = listOf("safeRequestClient", "cartMutationClient").associateWith { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .get(SwiggyMcpClient) as OkHttpClient
        }
        val analytics = context.getSharedPreferences("analytics_consent", Context.MODE_PRIVATE)
        originalAnalyticsPreferences = mapOf(
            "analytics_allowed" to analytics.getBoolean("analytics_allowed", false),
            "analytics_choice_seen" to analytics.getBoolean("analytics_choice_seen", false),
        )
        analytics.edit().putBoolean("analytics_allowed", false).putBoolean("analytics_choice_seen", true).commit()
        val connectionPrefs = context.getSharedPreferences("swiggy_connection_preferences", Context.MODE_PRIVATE)
        originalConnectionPending = connectionPrefs.getBoolean("connection_attempt_pending", false)
        connectionPrefs.edit().putBoolean("connection_attempt_pending", false).commit()
        syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            requests += "${request.method} $path"
            val statusRead = request.method == "GET" && path == "/swiggy/status"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (statusRead) 200 else 599).message("Synthetic response only")
                .body((if (statusRead) """{"connected":false}""" else "{}")
                    .toResponseBody("application/json".toMediaType())).build()
        }.build()
        replaceHttpClients(syntheticClient)
    }

    @After fun restoreSwiggyHttpAndPreferences() {
        if (!::originalClients.isInitialized) return
        scenario?.close()
        syntheticClient.dispatcher.idleCallback = null
        syntheticClient.dispatcher.cancelAll()
        originalClients.forEach { (name, client) ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, client)
        }
        context.getSharedPreferences("analytics_consent", Context.MODE_PRIVATE).edit()
            .putBoolean("analytics_allowed", originalAnalyticsPreferences.getValue("analytics_allowed"))
            .putBoolean("analytics_choice_seen", originalAnalyticsPreferences.getValue("analytics_choice_seen")).commit()
        context.getSharedPreferences("swiggy_connection_preferences", Context.MODE_PRIVATE).edit()
            .putBoolean("connection_attempt_pending", originalConnectionPending).commit()
    }

    @Test fun homeShowsOnlyTheExpectedSwiggyPathForCurrentConnectionState() {
        startupRequestIdle = CountDownLatch(1)
        syntheticClient.dispatcher.idleCallback = Runnable { startupRequestIdle.countDown() }
        val activeScenario = ActivityScenario.launch(MainActivity::class.java)
        scenario = activeScenario
        assertTrue("synthetic startup status request did not finish", startupRequestIdle.await(5, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        syntheticClient.dispatcher.idleCallback = null
        val actionText = currentConnectionAction(activeScenario)
        onView(withId(R.id.swiggyConnectionAction)).check(matches(isDisplayed()))
        var expectedActions = emptySet<String>()
        var ready = false
        activeScenario.onActivity { activity ->
            expectedActions = setOf(
                activity.getString(R.string.swiggy_connection_action),
                activity.getString(R.string.swiggy_connection_reconnect_action),
                activity.getString(R.string.swiggy_connection_disconnect),
                activity.getString(R.string.swiggy_connection_design_pending_action),
                "Try again",
            )
            ready = activity.findViewById<View>(R.id.text_agent_status).visibility == View.VISIBLE
        }
        assertTrue("Unexpected Swiggy connection action: $actionText", actionText in expectedActions)

        onView(withId(R.id.orderComposerCard)).check(
            matches(withEffectiveVisibility(if (ready) androidx.test.espresso.matcher.ViewMatchers.Visibility.VISIBLE else androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE)),
        )
        onView(withText(containsString("Blinkit"))).check(doesNotExist())
        onView(withText(containsString("AccessibilityService"))).check(doesNotExist())
        onView(withText(containsString("screen capture"))).check(doesNotExist())
        assertTrue("Unexpected/non-status HTTP requests: $requests", requests.all { it == "GET /swiggy/status" })
    }

    private fun currentConnectionAction(activeScenario: ActivityScenario<MainActivity>): String {
        var actionText = ""
        activeScenario.onActivity { activity ->
            assertTrue("recovery screen must settle after synthetic status", activity.findViewById<View>(R.id.swiggyConnectionProgress).visibility == View.GONE)
            actionText = activity.findViewById<Button>(R.id.swiggyConnectionAction).text.toString()
        }
        return actionText
    }

    private fun replaceHttpClients(client: OkHttpClient) {
        listOf("safeRequestClient", "cartMutationClient").forEach { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, client)
        }
    }
}

package com.example.beta

import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.beta.SwiggyMcpClient.SwiggyMcpResult
import org.hamcrest.CoreMatchers.containsString
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Injects failures into the real renderer; never sends a cart, reconnect or microphone request. */
@RunWith(AndroidJUnit4::class)
class SwiggyCoordinatorFailureUiTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val draftFile get() = File(context.noBackupFilesDir, "swiggy-draft-v1.bin")
    private var originalDraft: ByteArray? = null
    private var draftCaptured = false

    @Before fun preserveDraft() {
        originalDraft = draftFile.takeIf { it.exists() }?.readBytes()
        draftCaptured = true
        assertFalse("Do not run while a real mutation is active", SwiggyCartMutationGuard.isInFlight())
    }

    @After fun restoreDraft() {
        if (!draftCaptured) return
        originalDraft?.let { draftFile.writeBytes(it) } ?: draftFile.delete()
    }

    @Test fun rateLimitShowsWaitAndPreservesComposer() = checkFailure(
        SwiggyMcpResult.Failure(
            userMessage = SwiggyMcpClient.swiggyUserMessageForHttpCode(
                "/swiggy/recommendations/batch", 429,
                """{"detail":{"reason":"swiggy_rate_limited","retryAfterSeconds":70}}""",
            ),
            httpCode = 429,
        ),
        expectedMessagePart = "2 minutes",
    )

    @Test fun expiredConnectionNotifiesReconnectOnce() = checkFailure(
        SwiggyMcpResult.Failure("Swiggy connection needs to be reconnected.", 401, reconnectRequired = true),
        expectedMessagePart = "reconnected",
    )

    @Test fun uncertainApplyRequiresCartReviewAndDoesNotRetry() = checkFailure(
        SwiggyMcpResult.Failure(SwiggyMcpClient.swiggyNetworkFailureMessage("/swiggy/cart/apply")),
        expectedMessagePart = "review the cart",
        afterMutation = true,
    )

    @Test fun standardPreparationRejectionsKeepStatusAcrossVoiceStatesUntilTextChanges() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val composer = activity.findViewById<EditText>(R.id.orderCommandInput)
                composer.setText("Original grocery list")
                val announcements = mutableListOf<String>()
                var terminalCalls = 0
                val owner = SwiggyVoiceOrderCoordinator(
                    activity = activity,
                    announce = { message ->
                        announcements += message
                        activity.findViewById<TextView>(R.id.orderInputStatus).text = message
                    },
                    onReconnectRequired = {},
                    onTerminal = { retainStatus ->
                        terminalCalls++
                        MainActivity::class.java.getDeclaredMethod(
                            "resetSwiggyOrderInputStatus", Boolean::class.javaPrimitiveType,
                        ).apply { isAccessible = true }.invoke(activity, retainStatus)
                    },
                )
                val blocked = MainActivity::class.java.getDeclaredField("draftPersistenceBlocked")
                    .apply { isAccessible = true }
                blocked.setBoolean(activity, true)
                val prepare = owner.javaClass.getDeclaredMethod("startStandardPreparation", String::class.java)
                    .apply { isAccessible = true }
                val failures = listOf(
                    "replace milk with oat milk" to "This list includes a product replacement. Standard matching cannot safely preserve which item replaces which, so edit the list or use enhanced understanding. Nothing was added.",
                    "" to "I could not find a grocery item in that request. Please try again.",
                    "21 bananas" to "Swiggy supports up to quantity 20 per item. Please reduce the quantity for bananas; nothing was changed.",
                )

                failures.forEachIndexed { index, (instruction, expected) ->
                    prepare.invoke(owner, instruction)
                    assertEquals(index + 1, terminalCalls)
                    assertEquals(expected, announcements.last())
                    assertEquals(expected, activity.findViewById<TextView>(R.id.orderInputStatus).text.toString())
                    assertFalse(blocked.getBoolean(activity))
                }
                assertEquals(failures.map { it.second }, announcements)

                val status = activity.findViewById<TextView>(R.id.orderInputStatus)
                val retained = MainActivity::class.java.getDeclaredField("retainedSwiggyOrderStatus")
                    .apply { isAccessible = true }
                val renderVoiceState = MainActivity::class.java.getDeclaredMethod(
                    "renderVoiceInputState", OrderVoiceInputController.State::class.java,
                ).apply { isAccessible = true }
                val exactFailure = failures.last().second
                composer.setText(composer.text.toString()) // Same content is not an edit.
                composer.setSelection(0) // Cursor movement is not an edit either.
                assertTrue(retained.getBoolean(activity))
                listOf(
                    OrderVoiceInputController.State.IDLE,
                    OrderVoiceInputController.State.LISTENING,
                    OrderVoiceInputController.State.PROCESSING,
                    OrderVoiceInputController.State.IDLE, // Late IDLE after mic shutdown.
                ).forEach { state ->
                    renderVoiceState.invoke(activity, state)
                    assertEquals(exactFailure, status.text.toString())
                    assertTrue(retained.getBoolean(activity))
                }
                MainActivity::class.java.getDeclaredMethod(
                    "handleVoiceInputError", OrderVoiceInputController.Error::class.java,
                ).apply { isAccessible = true }.invoke(activity, OrderVoiceInputController.Error.NO_MATCH)
                assertEquals(exactFailure, status.text.toString())
                renderVoiceState.invoke(activity, OrderVoiceInputController.State.IDLE)
                assertEquals(exactFailure, status.text.toString())
                assertTrue(retained.getBoolean(activity))

                composer.setText("Edited grocery list")
                assertFalse(retained.getBoolean(activity))
                assertEquals(context.getString(R.string.order_input_help), status.text.toString())
            }
        } finally {
            scenario.close()
        }
    }

    @Test fun retainedFailureAndComposerSurviveActivityRecreationUntilEdited() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val instruction = "Synthetic grocery list retained for rotation"
        val failure = "Synthetic preparation failure. Nothing was added."
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
                activity.findViewById<TextView>(R.id.orderInputStatus).text = failure
                MainActivity::class.java.getDeclaredMethod(
                    "resetSwiggyOrderInputStatus", Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }.invoke(activity, true)
            }

            scenario.recreate()

            scenario.onActivity { activity ->
                val composer = activity.findViewById<EditText>(R.id.orderCommandInput)
                val status = activity.findViewById<TextView>(R.id.orderInputStatus)
                val retained = MainActivity::class.java.getDeclaredField("retainedSwiggyOrderStatus")
                    .apply { isAccessible = true }
                assertEquals(instruction, composer.text.toString())
                assertEquals(failure, status.text.toString())
                assertTrue(retained.getBoolean(activity))

                composer.setText("Edited after rotation")
                assertFalse(retained.getBoolean(activity))
                assertEquals(context.getString(R.string.order_input_help), status.text.toString())
            }
        } finally {
            scenario.close()
        }
    }

    private fun checkFailure(failure: SwiggyMcpResult.Failure, expectedMessagePart: String, afterMutation: Boolean = false) {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        var coordinator: SwiggyVoiceOrderCoordinator? = null
        var terminalCalls = 0
        var reconnectCalls = 0
        val announcements = mutableListOf<String>()
        try {
            scenario.onActivity { activity ->
                activity.findViewById<EditText>(R.id.orderCommandInput).setText("Synthetic grocery list")
                val owner = SwiggyVoiceOrderCoordinator(
                    activity = activity, announce = {
                        announcements += it
                        activity.findViewById<TextView>(R.id.orderInputStatus).text = it
                    },
                    onReconnectRequired = { reconnectCalls++ }, onTerminal = { retainStatus ->
                        terminalCalls++
                        MainActivity::class.java.getDeclaredMethod(
                            "resetSwiggyOrderInputStatus", Boolean::class.javaPrimitiveType,
                        ).apply { isAccessible = true }.invoke(activity, retainStatus)
                    },
                )
                coordinator = owner
                field("running").setBoolean(owner, true)
                // Simulates the callback state only; no apply or global begin() is invoked.
                field("mutationInFlight").setBoolean(owner, afterMutation)
                val fail = owner.javaClass.getDeclaredMethod("fail", Long::class.javaPrimitiveType, SwiggyMcpResult.Failure::class.java)
                    .apply { isAccessible = true }
                fail.invoke(owner, 0L, failure)
                fail.invoke(owner, 0L, failure)
                assertEquals(1, terminalCalls)
                assertEquals(if (failure.reconnectRequired) 1 else 0, reconnectCalls)
                assertEquals(listOf(failure.userMessage), announcements)
                assertEquals(failure.userMessage,
                    activity.findViewById<TextView>(R.id.orderInputStatus).text.toString())
                assertFalse(field("running").getBoolean(owner))
                assertFalse(field("mutationInFlight").getBoolean(owner))
                val composer = activity.findViewById<EditText>(R.id.orderCommandInput)
                assertEquals("Synthetic grocery list", composer.text.toString())
                assertTrue(composer.isEnabled)
                val statusReset = MainActivity::class.java.getDeclaredMethod(
                    "resetSwiggyOrderInputStatus", Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }
                activity.findViewById<TextView>(R.id.orderInputStatus).text = "Temporary status"
                statusReset.invoke(activity, false)
                assertEquals(context.getString(R.string.order_input_help),
                    activity.findViewById<TextView>(R.id.orderInputStatus).text.toString())
                activity.findViewById<TextView>(R.id.orderInputStatus).text = failure.userMessage
                val retained = MainActivity::class.java.getDeclaredField("retainedSwiggyOrderStatus")
                    .apply { isAccessible = true }
                retained.setBoolean(activity, true)
                composer.setText("Edited grocery list")
                assertFalse(retained.getBoolean(activity))
                assertEquals(context.getString(R.string.order_input_help),
                    activity.findViewById<TextView>(R.id.orderInputStatus).text.toString())
            }
            onView(withId(R.id.swiggyStepTitle)).inRoot(isDialog())
                .check(matches(withText(if (afterMutation) "Please check your Swiggy cart" else "Beta stopped safely")))
            onView(withId(R.id.swiggyStepMessage)).inRoot(isDialog())
                .check(matches(withText(containsString(expectedMessagePart))))
            if (afterMutation) {
                onView(withId(R.id.swiggyStepSafetyNote)).inRoot(isDialog())
                    .check(matches(withText(containsString("will not retry"))))
                onView(withId(R.id.swiggyStepSecondary)).inRoot(isDialog()).perform(scrollTo())
                    .check(matches(withText("Close"))).check(matches(isDisplayed()))
            } else {
                onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo())
                    .check(matches(withText("Done"))).check(matches(isDisplayed()))
            }
        } finally {
            try {
                scenario.onActivity {
                    coordinator?.let { owner -> (field("stepDialog").get(owner) as SwiggyOrderStepDialog).dismiss() }
                }
            } finally {
                scenario.close()
            }
        }
    }

    private fun field(name: String) = SwiggyVoiceOrderCoordinator::class.java.getDeclaredField(name)
        .apply { isAccessible = true }
}

package com.example.beta

import android.view.View
import android.os.Build
import android.widget.CheckBox
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.isNotEnabled
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Before
import org.junit.After
import org.junit.Assume.assumeTrue
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SwiggyQuantityReviewUiTest {
    private var originalClients: Map<String, OkHttpClient> = emptyMap()

    @Before fun requireOfflineEmulator() {
        assumeTrue("Synthetic UI tests must never run on the owner's physical phone",
            Build.FINGERPRINT.contains("generic") || Build.MODEL.contains("Emulator") ||
                Build.MODEL.contains("sdk_gphone"))
        val stub = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(599).message("Offline UI test")
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        originalClients = listOf("safeRequestClient", "cartMutationClient").associateWith { name ->
            val field = SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
            (field.get(SwiggyMcpClient) as OkHttpClient).also { field.set(SwiggyMcpClient, stub) }
        }
    }

    @After fun restoreClients() {
        originalClients.forEach { (name, client) ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, client)
        }
    }

    @Test
    fun uncheckedAddShowsInlineErrorWithoutConsumingActionThenCheckedAddRunsOnce() {
        val addCalls = AtomicInteger(0)
        val changes = mutableListOf<Boolean>()
        val quantityCheckBox = AtomicReference<CheckBox>()
        val (scenario, dialog) = launchDialog(quantityScreen(
            onQuantityCheck = { changes += it },
            onAdd = { addCalls.incrementAndGet() },
            rowCount = 8,
        ))
        try {
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(captureCheckBox(quantityCheckBox))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .perform(scrollTo())
                .check(matches(isEnabled()))
                .perform(click())
            onView(withId(R.id.swiggyStepQuantityAcknowledgementError)).inRoot(isDialog())
                .perform(scrollTo())
                .check(matches(isDisplayed()))
            scenario.onActivity {
                assertTrue(quantityCheckBox.get().hasFocus())
                assertTrue(quantityCheckBox.get().rootView
                    .findViewById<android.widget.ScrollView>(R.id.swiggyStepScroll).scrollY > 0)
            }
            assertEquals(0, addCalls.get())
            assertEquals(listOf(false), changes)

            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
            onView(withId(R.id.swiggyStepQuantityAcknowledgementError)).inRoot(isDialog())
                .check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                    androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE,
                )))
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .perform(scrollTo(), click())
            assertEquals(1, addCalls.get())
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .check(matches(isNotEnabled()))
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .check(matches(isNotChecked()))
            scenario.onActivity { quantityCheckBox.get().isChecked = true }
            assertFalse(quantityCheckBox.get().isChecked)
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .check(matches(isNotEnabled()))
            assertEquals(1, addCalls.get())
            assertEquals(listOf(false, true), changes)
        } finally {
            scenario.onActivity { dialog.dismiss() }
            scenario.close()
        }
    }

    @Test
    fun wholeQuantityCardIsAToggleTarget() {
        val changes = mutableListOf<Boolean>()
        val (scenario, dialog) = launchDialog(quantityScreen(
            onQuantityCheck = { changes += it }, onAdd = {},
        ))
        try {
            onView(withId(R.id.swiggyStepQuantityAcknowledgementCard)).inRoot(isDialog())
                .perform(scrollTo(), click())
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .check(matches(androidx.test.espresso.matcher.ViewMatchers.isChecked()))
            assertEquals(listOf(false, true), changes)
        } finally {
            scenario.onActivity { dialog.dismiss() }
            scenario.close()
        }
    }

    @Test
    fun oldCheckboxListenerCannotAcknowledgeNewDisplayAndDisplayResetsErrorAndCheck() {
        val staleChanges = mutableListOf<Boolean>()
        val freshChanges = mutableListOf<Boolean>()
        val staleCheckBox = AtomicReference<CheckBox>()
        val addCalls = AtomicInteger(0)
        val (scenario, dialog) = launchDialog(quantityScreen(
            onQuantityCheck = { staleChanges += it }, onAdd = { addCalls.incrementAndGet() },
        ))
        try {
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog()).perform(scrollTo(), click())
            onView(withId(R.id.swiggyStepQuantityAcknowledgementError)).inRoot(isDialog())
                .check(matches(isDisplayed()))
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(captureCheckBox(staleCheckBox))

            scenario.onActivity {
                dialog.show(quantityScreen(
                    onQuantityCheck = { freshChanges += it }, onAdd = { addCalls.incrementAndGet() },
                ))
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(listOf(false), freshChanges)
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .check(matches(isNotChecked()))
            onView(withId(R.id.swiggyStepQuantityAcknowledgementError)).inRoot(isDialog())
                .check(matches(androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility(
                    androidx.test.espresso.matcher.ViewMatchers.Visibility.GONE,
                )))

            scenario.onActivity { staleCheckBox.get().isChecked = true }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertEquals(listOf(false), freshChanges)
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .check(matches(isNotChecked()))
            assertEquals(0, addCalls.get())
        } finally {
            scenario.onActivity { dialog.dismiss() }
            scenario.close()
        }
    }

    @Test
    fun existingAcknowledgementAndQuantityAcknowledgementAreBothRequired() {
        val addCalls = AtomicInteger(0)
        val (scenario, dialog) = launchDialog(quantityScreen(
            onQuantityCheck = {},
            onAdd = { addCalls.incrementAndGet() },
            withExistingAcknowledgement = true,
        ))
        try {
            // Quantity acknowledgement is first; existing review acknowledgement remains independently required.
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .perform(scrollTo())
                .check(matches(isNotEnabled()))
            assertEquals(0, addCalls.get())

            onView(withId(R.id.swiggyStepAcknowledgement)).inRoot(isDialog())
                .perform(scrollTo(), click())
            onView(withId(R.id.swiggyStepPrimary)).inRoot(isDialog())
                .perform(scrollTo(), click())
            assertEquals(1, addCalls.get())
        } finally {
            scenario.onActivity { dialog.dismiss() }
            scenario.close()
        }
    }

    @Test
    fun suppliedLongAcknowledgementWrapsAtCompactWidthAndLargeListsCanJumpToIt() {
        val longLabel = "I reviewed the suggested amounts and confirm every proposed pack quantity for this basket before Beta adds anything. " +
            "Please keep the complete wording visible so I can read it before I agree."
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var dialog: SwiggyOrderStepDialog
        try {
            scenario.onActivity { activity ->
                dialog = SwiggyOrderStepDialog(activity)
                dialog.show(quantityScreen(
                    onQuantityCheck = {}, onAdd = {}, label = longLabel, rowCount = 6,
                    jumpToQuantityAcknowledgement = true,
                ))
                val dialogField = SwiggyOrderStepDialog::class.java.getDeclaredField("dialog").apply {
                    isAccessible = true
                }
                val platformDialog = dialogField.get(dialog) as android.app.Dialog
                val width = (320 * activity.resources.displayMetrics.density).toInt()
                platformDialog.window?.setLayout(width, android.view.WindowManager.LayoutParams.MATCH_PARENT)
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            onView(withId(R.id.swiggyStepQuantityAcknowledgementJump)).inRoot(isDialog())
                .perform(scrollTo())
                .check(matches(isDisplayed()))
                .perform(click())
            onView(withId(R.id.swiggyStepQuantityAcknowledgementHelper)).inRoot(isDialog())
                .check(matches(withText("Beta only adds the suggested amounts if you tick this box.")))
            val checkBox = AtomicReference<CheckBox>()
            onView(withId(R.id.swiggyStepQuantityAcknowledgement)).inRoot(isDialog())
                .perform(captureCheckBox(checkBox))
            scenario.onActivity {
                val rendered = checkBox.get()
                assertEquals(longLabel, rendered.text.toString())
                assertTrue("Acknowledgement target must be at least 64dp", rendered.minimumHeight >=
                    (64 * it.resources.displayMetrics.density).toInt())
                assertTrue("Acknowledgement label must remain 17sp", kotlin.math.abs(
                    rendered.textSize - android.util.TypedValue.applyDimension(
                        android.util.TypedValue.COMPLEX_UNIT_SP, 17f, it.resources.displayMetrics),
                ) < 0.5f)
                assertTrue("Long acknowledgement must wrap", rendered.lineCount > 1)
                assertNull("Acknowledgement must not use ellipsis", rendered.ellipsize)
                assertTrue("Jump control must focus the acknowledgement", rendered.hasFocus())
            }
            if (InstrumentationRegistry.getArguments().getString("captureQuantityReview") == "true") {
                androidx.test.uiautomator.UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
                    .takeScreenshot(java.io.File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null),
                        "quantity-review-compact-synthetic.png"))
            }
        } finally {
            scenario.onActivity { dialog.dismiss() }
            scenario.close()
        }
    }

    private fun launchDialog(screen: SwiggyStepScreen): Pair<ActivityScenario<MainActivity>, SwiggyOrderStepDialog> {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var dialog: SwiggyOrderStepDialog
        scenario.onActivity { activity ->
            dialog = SwiggyOrderStepDialog(activity)
            dialog.show(screen)
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        return scenario to dialog
    }

    private fun quantityScreen(
        onQuantityCheck: (Boolean) -> Unit,
        onAdd: () -> Unit,
        label: String = "Confirm the suggested pack amounts",
        rowCount: Int = 1,
        jumpToQuantityAcknowledgement: Boolean = false,
        withExistingAcknowledgement: Boolean = false,
    ) = SwiggyStepScreen(
        eyebrow = "Review",
        title = "Suggested pack amounts",
        message = "Check the suggested amounts before adding.",
        caption = "",
        rows = (0 until rowCount).map { SwiggyStepRow("Suggested row ${it + 1}") },
        primary = SwiggyStepAction("Add", onAdd),
        acknowledgement = if (withExistingAcknowledgement)
            SwiggyStepAcknowledgement("I reviewed the rest of this basket", {}) else null,
        quantityAcknowledgement = SwiggyStepAcknowledgement(label, onQuantityCheck),
        jumpToQuantityAcknowledgement = jumpToQuantityAcknowledgement,
    )

    private fun captureCheckBox(target: AtomicReference<CheckBox>): androidx.test.espresso.ViewAction =
        object : androidx.test.espresso.ViewAction {
            override fun getConstraints() = androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom(CheckBox::class.java)
            override fun getDescription() = "capture quantity acknowledgement checkbox"
            override fun perform(uiController: androidx.test.espresso.UiController, view: View) {
                target.set(view as CheckBox)
                uiController.loopMainThreadUntilIdle()
            }
        }
}

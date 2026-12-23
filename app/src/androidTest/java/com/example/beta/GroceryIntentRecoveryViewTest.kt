package com.example.beta

import android.os.Build
import android.view.ViewGroup
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GroceryIntentRecoveryViewTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val draftNames = listOf("swiggy-draft-v1.bin", "swiggy-draft-v1.bin.bak", "swiggy-draft-v1.bin.new")
    private lateinit var originalMode: GroceryIntentPreferences.Mode
    private lateinit var originalFiles: Map<String, ByteArray?>
    private lateinit var originalClients: Map<String, OkHttpClient>
    private lateinit var syntheticClient: OkHttpClient

    @Before
    fun isolateMainActivityOnEmulator() {
        assumeTrue("Instrumentation must run on an emulator, never a physical phone", isEmulator())
        assertFalse("Do not run while a real cart mutation is active", SwiggyCartMutationGuard.isInFlight())
        originalMode = GroceryIntentPreferences.getMode(context)
        originalFiles = draftNames.associateWith { name ->
            File(context.noBackupFilesDir, name).takeIf { it.exists() }?.readBytes()
        }
        originalClients = listOf("safeRequestClient", "cartMutationClient").associateWith { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .get(SwiggyMcpClient) as OkHttpClient
        }
        syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(599)
                .message("Synthetic UI view test")
                .body("{}".toResponseBody("application/json".toMediaType())).build()
        }.build()
        listOf("safeRequestClient", "cartMutationClient").forEach { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }
                .set(SwiggyMcpClient, syntheticClient)
        }
    }

    @After
    fun restoreMainActivityState() {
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
        syntheticClient.dispatcher.cancelAll()
    }

    @Test
    fun optionalWholeMessageEntryNeverAbandonsLegacyEdits() {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val original = "Synthetic milk\nSynthetic rice"
                val display = GroceryIntentRecoveryDisplay(original, "Synthetic recovery", emptyList(), spokenPrompt = "Synthetic")
                var opens = 0
                fun surface(model: GroceryIntentRecoveryDisplay, callback: (() -> Unit)?) = GroceryIntentRecoveryView(
                    activity, model, {}, {}, {}, {}, {}, onEditWholeMessage = callback,
                )
                val absent = surface(display, null)
                assertEquals(null, absent.findViewById<Button>(R.id.groceryIntentRecoveryWholeMessage))
                val recovery = surface(display) { opens++ }
                val action = recovery.findViewById<Button>(R.id.groceryIntentRecoveryWholeMessage)
                assertTrue(action.isEnabled)
                action.performClick()
                assertEquals(1, opens)
                assertEquals(original, recovery.editor.text.toString())
                val dirty = "Synthetic milk\nSynthetic oats"
                recovery.editor.setText(dirty)
                assertFalse(action.isEnabled)
                action.performClick() // Direct invocation must also fail closed, not only disabled touch.
                assertEquals(1, opens)
                assertEquals(dirty, recovery.editor.text.toString())
                val persisted = surface(display.copy(editorText = dirty)) { opens++ }
                val persistedAction = persisted.findViewById<Button>(R.id.groceryIntentRecoveryWholeMessage)
                assertFalse(persistedAction.isEnabled)
                persistedAction.performClick()
                assertEquals(1, opens)
                assertEquals(dirty, persisted.editor.text.toString())
                recovery.editor.setText(original)
                assertTrue(action.isEnabled)
                assertTrue(recovery.findViewById<Button>(R.id.groceryIntentRecoveryCheck).isEnabled)

                val dirtyChoice = GroceryIntentRecoveryView(activity, display, {}, {}, {}, {}, {},
                    onEditWholeMessage = { opens++ }, allowDirtyWholeChoice = true)
                dirtyChoice.editor.setText(dirty)
                val choiceAction = dirtyChoice.findViewById<Button>(R.id.groceryIntentRecoveryWholeMessage)
                assertTrue(choiceAction.isEnabled)
                choiceAction.performClick()
                assertEquals(2, opens)
                assertEquals("Opening a host-owned choice must not mutate the legacy draft", dirty, dirtyChoice.editor.text.toString())
                val persistedChoice = GroceryIntentRecoveryView(activity, display.copy(editorText = dirty), {}, {}, {}, {}, {},
                    onEditWholeMessage = { opens++ }, allowDirtyWholeChoice = true)
                val persistedChoiceAction = persistedChoice.findViewById<Button>(R.id.groceryIntentRecoveryWholeMessage)
                assertFalse(persistedChoiceAction.isEnabled)
                persistedChoiceAction.performClick()
                assertEquals(2, opens)
            }
        } finally {
            scenario.close()
        }
    }

    @Test
    fun twentyHeldRowsRemainWrappedAndEditorCallbacksCanRetry() {
        val original = "Synthetic request, exact punctuation!\nKeep this second line."
        val edited = "Synthetic request, clarified punctuation!\nKeep this second line."
        val rows = (1..20).map { index ->
            GroceryIntentRecoveryTextRow(
                title = "Synthetic held part $index",
                detail = "Synthetic reason for row $index with enough text to wrap naturally.",
                spoken = "Not confirmed. You said synthetic held part $index. Synthetic reason for row $index.",
            )
        }
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val changed = mutableListOf<String>()
        var rechecks = 0
        var voices = 0
        var cancels = 0
        var leaves = 0
        lateinit var recovery: GroceryIntentRecoveryView

        try {
            scenario.onActivity { activity ->
                val host = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    isFocusableInTouchMode = true
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
                val header = TextView(activity).apply {
                    text = "Please check your list"
                    isFocusable = true
                    isFocusableInTouchMode = true
                }
                host.addView(header, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
                val scroll = ScrollView(activity).apply {
                    isFillViewport = true
                    isFocusable = false
                    isFocusableInTouchMode = false
                }
                val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                recovery = GroceryIntentRecoveryView(
                    activity = activity,
                    display = GroceryIntentRecoveryDisplay(
                        originalInstruction = original,
                        body = "Synthetic recovery body",
                        heldRows = rows,
                        showJump = true,
                        spokenPrompt = "Synthetic recovery prompt",
                    ),
                    onTextChanged = { changed.add(it) },
                    onRecheck = { rechecks++ },
                    onVoice = { voices++ },
                    onCancel = { cancels++ },
                    onLeaveWithoutSaving = { leaves++ },
                )
                content.addView(recovery)
                scroll.addView(content, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ))
                host.addView(scroll, LinearLayout.LayoutParams(
                    dp(activity, 320),
                    0,
                    1f,
                ))
                activity.setContentView(host)
                header.requestFocus()
            }
            instrumentation.waitForIdleSync()

            scenario.onActivity { activity ->
                val check = recovery.findViewById<Button>(R.id.groceryIntentRecoveryCheck)
                val cancel = recovery.findViewById<Button>(R.id.groceryIntentRecoveryCancel)
                val say = recovery.findViewById<Button>(R.id.groceryIntentRecoverySay)
                val leave = recovery.findViewById<Button>(R.id.groceryIntentRecoveryLeave)
                val originalCard = recovery.findViewById<TextView>(R.id.groceryIntentRecoveryOriginalWords)

                assertEquals(original, recovery.editor.text.toString())
                assertEquals("Your list, editable", recovery.editor.contentDescription)
                assertEquals(original, originalCard.text.toString())
                assertTrue("initial text must not trigger the editor callback", changed.isEmpty())
                assertFalse("the editor must not autofocus on entry", recovery.editor.hasFocus())
                assertEquals(20, rows.size)
                assertTrue("recovery content should fit the 320dp host", recovery.width <= dp(activity, 320))
                assertTrue("the editor must show at least four lines", recovery.editor.minLines >= 4)

                // Simulate the requested 2x reading size while keeping natural-height rows.
                recovery.editor.setTextSize(34f)
                for (index in rows.indices) {
                    val card = recovery.getChildAt(index + 2) as LinearLayout
                    assertEquals(rows[index].spoken, card.contentDescription)
                    for (childIndex in 0 until card.childCount) {
                        (card.getChildAt(childIndex) as TextView).setTextSize(34f)
                    }
                }

                recovery.updateViewportHeight(dp(activity, 400))
                assertTrue(
                    "the forty-percent cap must not shrink below four readable lines",
                    recovery.editor.maxHeight >= recovery.editor.lineHeight * 4,
                )
                assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, check.layoutParams.height)
                assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, cancel.layoutParams.height)
                assertTrue(check.minHeight >= dp(activity, 64))
                assertTrue(say.minHeight >= dp(activity, 56))
                assertTrue(cancel.minHeight >= dp(activity, 48))
                assertTrue(check.height >= dp(activity, 64))
                assertTrue(say.height >= dp(activity, 56))
                assertTrue(cancel.height >= dp(activity, 48))

                // The UI callback is deliberately reusable: unchanged/save-failed attempts can retry.
                check.performClick()
                check.performClick()
                assertEquals(2, rechecks)
                recovery.editor.requestFocus()
                recovery.editor.setSelection(5)
                recovery.editor.setText(edited)
                assertEquals(edited, changed.last())
                recovery.editor.setSelection(7)
                recovery.updateStatus("Synthetic save warning", canLeaveWithoutSaving = false)
                assertEquals(edited, recovery.editor.text.toString())
                assertTrue(recovery.editor.hasFocus())
                assertEquals(7, recovery.editor.selectionStart)
                assertEquals(View.VISIBLE, recovery.findViewById<TextView>(R.id.groceryIntentRecoveryWarning).visibility)
                assertEquals(View.GONE, leave.visibility)

                recovery.updateStatus("Synthetic repeated-save warning", canLeaveWithoutSaving = true)
                assertEquals(View.VISIBLE, leave.visibility)
                say.performClick()
                leave.performClick()
                cancel.performClick()
                assertEquals(1, voices)
                assertEquals(1, leaves)
                assertEquals(1, cancels)
                assertEquals(original, originalCard.text.toString())
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                for (index in rows.indices) {
                    val card = recovery.getChildAt(index + 2) as LinearLayout
                    assertTrue("row $index must have natural wrapped height", card.height > 0)
                    for (childIndex in 0 until card.childCount) {
                        val text = card.getChildAt(childIndex) as TextView
                        assertTrue("row text must be laid out", text.height > 0)
                        val layout = text.layout ?: throw AssertionError("row text must have a layout")
                        assertTrue("row text must have lines", layout.lineCount > 0)
                        for (line in 0 until layout.lineCount) {
                            assertEquals("row text must not be ellipsized", 0, layout.getEllipsisCount(line))
                        }
                    }
                }
            }
        } finally {
            scenario.close()
        }
    }

    private fun dp(activity: MainActivity, value: Int): Int =
        (value * activity.resources.displayMetrics.density).toInt()

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
            Build.MODEL.contains("Emulator", ignoreCase = true) || Build.MODEL.contains("Android SDK", ignoreCase = true) ||
            Build.HARDWARE in setOf("goldfish", "ranchu", "cutf")
}

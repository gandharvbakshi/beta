package com.example.beta

import android.content.res.Configuration
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GroceryIntentScopedRecoveryViewTest {
    /** Physical-safe: bare Activity, transient synthetic record; never start shopping, save or checkpoint. */
    @Test fun wholeMessageRecoveryKeepsOtherGroceriesDuringDictation() {
        val text = "two apples, one tea, three milk cartons"
        val spoken = mutableListOf<String>()
        val scenario = ActivityScenario.launch(androidx.activity.ComponentActivity::class.java)
        try {
            scenario.onActivity { activity ->
                val owner = SwiggyVoiceOrderCoordinator(activity, announce = { spoken += it }, onReconnectRequired = { error("Unexpected auth") })
                val type = SwiggyVoiceOrderCoordinator::class.java
                type.getDeclaredField("running").apply { isAccessible = true }.setBoolean(owner, true)
                type.getDeclaredMethod("showWholeMessageRecovery", GroceryIntentRecoveryRecord::class.java, GroceryIntentProvider::class.java)
                    .apply { isAccessible = true }.invoke(owner, GroceryIntentRecoveryRecord.begin(text), GroceryIntentProvider.GEMINI)
                val step = type.getDeclaredField("stepDialog").apply { isAccessible = true }.get(owner)
                val dialog = step.javaClass.getDeclaredField("dialog").apply { isAccessible = true }.get(step) as android.app.Dialog
                try {
                    assertTrue(dialog.isShowing)
                    val editor = requireNotNull(dialog.findViewById<android.widget.EditText>(R.id.groceryIntentScopedEditor))
                    assertEquals(text, editor.text.toString())
                    assertEquals("Change your message", dialog.findViewById<TextView>(R.id.groceryIntentScopedEditorHeading).text)
                    assertEquals(null, dialog.findViewById<View>(R.id.groceryIntentScopedChoose))
                    assertTrue(spoken.single().contains("read my message"))
                    editor.setSelection(text.indexOf("tea"))
                    owner.onScopedVoiceRequested = { callback -> callback("green ") }
                    assertTrue(dialog.findViewById<Button>(R.id.groceryIntentScopedVoice).performClick())
                    assertEquals("two apples, one green tea, three milk cartons", editor.text.toString())
                } finally { dialog.dismiss() }
            }
        } finally { scenario.close() }
    }

    @Test fun verifiedSiblingsAreReadOnlyBesideTheExistingHeldPhraseActions() = withPreviewHost { activity, _, scroll ->
        val text = "ek pack ground coffee; one bottle opener; do packet filter coffee; one can opener"
        val held = listOf("ek pack ground coffee", "do packet filter coffee").map { quote(text, it) }
        val understood = listOf("one bottle opener", "one can opener").map { quote(text, it) }
        val picked = mutableListOf<GroceryIntentReviewV2Quote>()
        val recovery = GroceryIntentScopedRecoveryView(activity, text, text, emptyList(), held, null, null,
            false, { picked += it }, {}, {}, {}, {}, readBack = understood)
        scroll.addView(recovery)
        findText(recovery, "Beta read these parts as")
        for (q in understood) {
            val title = findText(recovery, q.text)
            val detail = findText(recovery, "From: “${q.text}”")
            assertTrue(!title.isClickable && !detail.isClickable && !(title.parent as View).isClickable)
        }
        recovery.findViewsById(R.id.groceryIntentScopedChoose).forEach { it.performClick() }
        assertEquals(held, picked)
        findText(recovery, "Edit my whole message")
        assertTrue(recovery.walkViews().filterIsInstance<Button>().none { "cart" in it.text.toString().lowercase() })
    }

    @Test
    fun wholeMessageUsesCurrentWordingAndPreservesCursorAndOriginalAccess() = withPreviewHost { activity, host, scroll ->
        val original = "Original synthetic wording"
        val current = (1..20).joinToString("\n") { "Synthetic item $it" }
        val source = GroceryIntentReviewV2Quote(current, 0, current.length)
        var wholeClicks = 0
        val recovery = GroceryIntentScopedRecoveryView(
            activity, original, current, emptyList(), listOf(quote(current, "Synthetic item 2")),
            source, current, true, {}, {}, {}, {}, {},
            editKind = GroceryIntentEditKind.WHOLE_MESSAGE,
            onChooseWholeMessage = { wholeClicks++ },
        )
        scroll.addView(recovery)
        measureViewport(activity, host)
        assertEquals(current, recovery.editor?.text?.toString())
        assertEquals(current.length to current.length, recovery.editorSelection())
        assertEquals(6, recovery.editor?.maxLines)
        assertEquals(R.id.groceryIntentScopedEditorHeading, recovery.editor?.accessibilityTraversalAfter)
        assertEquals(R.id.groceryIntentScopedEditor, recovery.findViewById<TextView>(R.id.groceryIntentScopedEditorHeading).accessibilityTraversalBefore)
        assertTrue(requireNotNull(recovery.editor).height < requireNotNull(recovery.editor).layout.height)
        assertEquals("Change your message", recovery.findViewById<TextView>(R.id.groceryIntentScopedEditorHeading).text)
        assertEquals(View.GONE, recovery.findViewById<View>(R.id.groceryIntentScopedOriginal).visibility)
        recovery.findViewById<Button>(R.id.groceryIntentScopedOriginalToggle).performClick()
        assertEquals(original, recovery.findViewById<TextView>(R.id.groceryIntentScopedOriginal).text.toString())
        assertEquals(View.VISIBLE, recovery.findViewById<View>(R.id.groceryIntentScopedOriginal).visibility)
        recovery.updateText("Changed\n$current", 3)
        assertEquals(3 to 3, recovery.editorSelection())
        assertTrue(recovery.findViewById<Button>(R.id.groceryIntentScopedSave).isEnabled)
        recovery.findViewById<Button>(R.id.groceryIntentScopedWholeMessage).performClick()
        assertEquals(1, wholeClicks)
        assertEquals("Your unsaved changes were restored. Save or cancel.", recovery.findViewById<TextView>(R.id.groceryIntentScopedStatus).text)
    }

    @Test
    fun threeCardsAndTwentyItemWordingWrapAt320dpAndDoubleFontScale() = withPreviewHost { activity, host, scroll ->
        val original = (1..20).joinToString(", ") { "Synthetic item $it" }
        val current = original.replace("Synthetic item 11", "Synthetic item eleven")
        val q1 = quote(current, "Synthetic item 2")
        val q2 = quote(current, "Synthetic item eleven")
        val q3 = quote(current, "Synthetic item 19")
        val changedRange = GroceryIntentRecoveryRecord.ChangedRange(q2.startUtf16, q2.endUtf16)
        val recovery = GroceryIntentScopedRecoveryView(
            activity = activity,
            originalInstruction = original,
            currentInstruction = current,
            changedRanges = listOf(changedRange),
            quotes = listOf(q1, q2, q3),
            selectedQuote = q2,
            editorText = q2.text,
            restored = true,
            onChoose = {}, onTextChanged = {}, onSave = {}, onCancelEdit = {}, onVoice = {},
        )
        scroll.addView(recovery, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        measureViewport(activity, host)

        assertEquals(dp(activity, 320), scroll.width)
        assertTrue("emulator host must fit the full 320dp test viewport", host.width >= scroll.width)
        assertTrue("recovery content must fit the 320dp viewport", recovery.width <= scroll.width)
        assertEquals(original, findText(recovery, original).text.toString())
        assertEquals(current, findText(recovery, current).text.toString())
        assertEquals("Synthetic item eleven", recovery.editor?.text?.toString())
        assertEquals(2f, activity.resources.configuration.fontScale, 0.001f)

        recovery.walkViews().filterIsInstance<TextView>().forEach { textView ->
            assertTrue("all text must be measured", textView.width > 0 && textView.height > 0)
            val layout = textView.layout
            assertNotNull("all text must have a layout", layout)
            assertTrue("text must occupy at least one line", layout!!.lineCount > 0)
            for (line in 0 until layout.lineCount) {
                assertEquals("text must not be ellipsized", 0, layout.getEllipsisCount(line))
            }
            assertTrue("text lines must fit their view", layout.height <=
                textView.height - textView.compoundPaddingTop - textView.compoundPaddingBottom)
        }
        recovery.walkViews().filterIsInstance<Button>().forEach { button ->
            assertTrue("every control must retain a 48dp touch target", button.height >= dp(activity, 48))
            assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, button.layoutParams.height)
        }
        assertTrue("all three phrase cards must be present", recovery.findViewsById(R.id.groceryIntentScopedChoose).size == 2)
        assertTrue("selected card must include editor controls", recovery.findViewById<Button>(R.id.groceryIntentScopedSave) != null)
        assertEquals(ViewGroup.LayoutParams.WRAP_CONTENT, recovery.layoutParams.height)
        assertTrue(host.containsView(recovery))
    }

    @Test
    fun programmaticVoiceUpdateDoesNotEchoButUserEditDoes() = withPreviewHost { activity, _, scroll ->
        val text = "Synthetic rice and milk"
        val source = quote(text, "rice")
        val changes = mutableListOf<String>()
        val recovery = GroceryIntentScopedRecoveryView(
            activity, text, text, emptyList(), listOf(source), source, source.text, false,
            {}, { changes += it }, {}, {}, {},
        )
        scroll.addView(recovery, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        measureViewport(activity, requireNotNull(scroll.parent as? FrameLayout))

        recovery.updateText("oats")
        assertTrue("programmatic speech insertion must not callback-echo", changes.isEmpty())
        recovery.editor?.setText("beans")
        assertEquals(listOf("beans"), changes)
    }

    private fun withPreviewHost(block: (SwiggyDesignPreviewActivity, FrameLayout, ScrollView) -> Unit) {
        assumeTrue("debug-only preview UI test", BuildConfig.DEBUG)
        assumeTrue("layout measurement test is emulator-only", isEmulator())
        val scenario = ActivityScenario.launch(SwiggyDesignPreviewActivity::class.java)
        var originalConfiguration: Configuration? = null
        var host: FrameLayout? = null
        var scroll: ScrollView? = null
        try {
            scenario.onActivity { activity ->
                // The debug preview has static sample content only; dismiss its dialog before mounting this view.
                SwiggyDesignPreviewActivity::class.java.getDeclaredField("previewDialog").apply {
                    isAccessible = true
                    (get(activity) as? SwiggyOrderStepDialog)?.dismiss()
                }
                val savedConfiguration = Configuration(activity.resources.configuration)
                originalConfiguration = savedConfiguration
                val doubleScale = Configuration(savedConfiguration).apply { fontScale = 2f }
                activity.resources.updateConfiguration(doubleScale, activity.resources.displayMetrics)

                host = FrameLayout(activity).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
                scroll = ScrollView(activity).apply {
                    isFillViewport = true
                }
                host!!.addView(scroll, FrameLayout.LayoutParams(dp(activity, 320),
                    ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL))
                activity.setContentView(requireNotNull(host))
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            scenario.onActivity { activity -> block(activity, requireNotNull(host), requireNotNull(scroll)) }
        } finally {
            try {
                val restore = originalConfiguration
                if (restore != null) scenario.onActivity { activity ->
                    activity.resources.updateConfiguration(restore, activity.resources.displayMetrics)
                }
            } finally {
                scenario.close()
            }
        }
    }

    private fun quote(text: String, value: String): GroceryIntentReviewV2Quote {
        val start = text.indexOf(value)
        require(start >= 0)
        return GroceryIntentReviewV2Quote(value, start, start + value.length)
    }

    private fun findText(root: View, value: String): TextView =
        root.walkViews().filterIsInstance<TextView>().single { it.text.toString() == value }

    private fun View.walkViews(): List<View> = buildList {
        add(this@walkViews)
        if (this@walkViews is ViewGroup) {
            for (index in 0 until this@walkViews.childCount) addAll(this@walkViews.getChildAt(index).walkViews())
        }
    }

    private fun View.findViewsById(id: Int): List<View> = walkViews().filter { it.id == id }

    private fun ViewGroup.containsView(target: View): Boolean = walkViews().any { it === target }

    private fun dp(activity: SwiggyDesignPreviewActivity, value: Int): Int =
        (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun measureViewport(activity: SwiggyDesignPreviewActivity, host: FrameLayout) {
        val width = dp(activity, 320)
        val height = dp(activity, 640)
        host.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, width, height)
    }

    private fun isEmulator(): Boolean =
        Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
            Build.MODEL.contains("Emulator", ignoreCase = true) || Build.MODEL.contains("Android SDK", ignoreCase = true) ||
            Build.HARDWARE in setOf("goldfish", "ranchu", "cutf")
}

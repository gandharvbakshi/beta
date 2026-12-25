package com.example.beta

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.containsString
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class PublicMatchingSettingsDialogTest {
    private val on = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED)

    // The debug-only design host draws synthetic data and never opens the shopping coordinator.
    private fun isolated(block: (Activity) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent().setClassName(context, "com.example.beta.SwiggyDesignPreviewActivity")
        ActivityScenario.launch<Activity>(intent).use { scenario -> scenario.onActivity { block(it) } }
    }

    private fun AlertDialog.body(): LinearLayout = requireNotNull(findViewById<LinearLayout>(android.R.id.list))
    private fun AlertDialog.panel() = (body().parent as ScrollView).parent as LinearLayout
    private fun AlertDialog.action(primary: Boolean = true): Button =
        panel().findViewById(if (primary) android.R.id.button1 else android.R.id.button2)
    private fun AlertDialog.titleText(): String = body().findViewById<TextView>(android.R.id.title).text.toString()
    private fun AlertDialog.hasMessage(text: String): Boolean = (0 until body().childCount)
        .any { (body().getChildAt(it) as? TextView)?.text?.toString() == text }
    private fun AlertDialog.radioNamed(name: String): RadioButton = (0 until body().childCount)
        .mapNotNull { body().getChildAt(it) as? RadioButton }
        .single { it.text.toString().substringBefore('\n') == name }
    private fun AlertDialog.buttonContaining(text: String): Button = (0 until body().childCount)
        .mapNotNull { body().getChildAt(it) as? Button }
        .single { it.text.toString().contains(text, ignoreCase = true) }

    @Test fun shopperNetworkRetryDoesNotWriteOrSubmit() = isolated { activity ->
        var retries = 0
        val dialog = PublicMatchingSettingsDialog(activity, { on }, { error("no opt in") },
            { error("no opt out") }).showShopper(null, false, retry = { retries++ }) { error("no submit") }
        val button = dialog.action()
        button.performClick()
        button.performClick()
        assertEquals(1, retries)
        assertFalse(dialog.isShowing)
    }

    @Test fun shopperOffersOneChoiceAndRemembersOnlyAnExplicitDecision() = isolated { activity ->
        var choice: GroceryIntentSelection = GroceryIntentSelection.Disabled
        var saves = 0
        val mode = GroceryIntentPreferences.Mode.DEEPSEEK
        val approved = GroceryIntentSelection.Enabled(mode, GroceryIntentContract.INTERPRETED,
            shopperPreview = true, shopperPick = true)
        fun open() = PublicMatchingSettingsDialog(activity, { choice },
            { choice = approved; true }, { choice = GroceryIntentSelection.Disabled; true })
            .showShopper(mode, false) { saves++ }
        val first = open()
        assertEquals(activity.getString(R.string.shopper_offer), first.titleText())
        assertFalse((0 until first.body().childCount).any { first.body().getChildAt(it) is RadioButton })
        assertTrue(first.hasMessage(activity.getString(R.string.shopper_disclosure, "DeepSeek")))
        assertFalse(first.hasMessage(activity.getString(R.string.matching_internal_test_banner)))
        val stale = first.action()
        first.cancel()
        stale.performClick()
        assertEquals(0, saves)
        open().action().performClick()
        assertEquals(approved, choice)
        assertEquals(1, saves)
        val settings = open()
        assertEquals(activity.getString(R.string.shopper_on), settings.titleText())
        settings.action(false).performClick()
        assertEquals(GroceryIntentSelection.Disabled, choice)
        assertEquals(2, saves)
    }

    @Test fun disclosureAndDismissalsNeverGrantOrMoveRadioAndAllowRequiresSave() = isolated { activity ->
        var choice: GroceryIntentSelection = GroceryIntentSelection.Disabled
        var writes = 0
        fun open() = PublicMatchingSettingsDialog(activity, { choice }, { writes++; choice = on; true },
            { error("No off action expected") }).show()
        for (cancelWithBack in listOf(false, true)) {
            val dialog = open()
            assertTrue(dialog.body().findViewById<RadioButton>(android.R.id.text1).isChecked)
            val openAiRow = dialog.body().findViewById<RadioButton>(android.R.id.text2)
            openAiRow.performClick()
            assertFalse(openAiRow.isChecked)
            assertEquals(activity.getString(R.string.matching_openai_consent), dialog.titleText())
            assertTrue(dialog.hasMessage(activity.getString(R.string.matching_openai_disclosure, "OpenAI")))
            val staleAllow = dialog.action()
            if (cancelWithBack) dialog.onBackPressed() else dialog.action(false).performClick()
            assertFalse(dialog.isShowing)
            staleAllow.performClick()
            assertEquals(0, writes)
        }
        val dialog = open()
        dialog.body().findViewById<RadioButton>(android.R.id.text2).performClick()
        dialog.action().performClick()
        assertEquals(1, writes)
        assertTrue(dialog.body().findViewById<RadioButton>(android.R.id.text2).isChecked)
        assertTrue(dialog.hasMessage(activity.getString(R.string.matching_openai_on)))
        dialog.dismiss()
    }

    @Test fun tappingVisibleProviderAndNotNowLeavesPermissionUnchanged() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val intent = Intent().setClassName(context, "com.example.beta.SwiggyDesignPreviewActivity")
        var writes = 0
        ActivityScenario.launch<Activity>(intent).use { scenario ->
            lateinit var dialog: AlertDialog
            scenario.onActivity { activity ->
                dialog = PublicMatchingSettingsDialog(activity, { GroceryIntentSelection.Disabled },
                    { writes++; true }, { writes++; true }).show()
            }
            onView(withText(containsString(context.getString(R.string.matching_openai_detail)))).inRoot(isDialog()).perform(scrollTo(), click())
            var pinned = false
            scenario.onActivity { pinned = (dialog.action(false).parent as LinearLayout).parent === dialog.panel() }
            val decline = onView(withText(R.string.common_not_now)).inRoot(isDialog())
            if (pinned) decline.perform(click()) else decline.perform(scrollTo(), click())
            scenario.onActivity { assertEquals(0, writes) }
        }
    }

    @Test fun twoHundredPercentConsentPinsBothActionsAndScrollsDisclosure() = checkLargeConsent(short = false)
    @Test fun twoHundredPercentShortLandscapeScrollsToBothFullActions() = checkLargeConsent(short = true)

    private fun checkLargeConsent(short: Boolean) = isolated { activity ->
        val ui = ContextThemeWrapper(activity, R.style.Theme_Beta).apply {
            applyOverrideConfiguration(Configuration().apply { fontScale = 2f })
        }
        fun dp(value: Int) = (value * ui.resources.displayMetrics.density).roundToInt()
        var writes = 0
        val dialog = PublicMatchingSettingsDialog(activity, { GroceryIntentSelection.Disabled },
            { writes++; true }, { writes++; true }, ui).show()
        try {
            dialog.body().findViewById<RadioButton>(android.R.id.text2).performClick()
            val panel = dialog.panel()
            val scroll = dialog.body().parent as ScrollView
            assertEquals(MATCH_PARENT, dialog.window!!.attributes.width)
            assertEquals(MATCH_PARENT, dialog.window!!.attributes.height)
            // Apply test-only viewport constraints to the real layout. Never change device display or font settings.
            val width = dp(if (short) 550 else 360)
            val height = dp(if (short) 144 else 620)
            fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
            panel.measure(exact(width), exact(height))
            panel.layout(0, 0, width, height)
            assertEquals(2f, ui.resources.configuration.fontScale, 0f)
            val disclosure = dialog.body().getChildAt(1) as TextView
            assertEquals(activity.getString(R.string.matching_openai_disclosure, "OpenAI"), disclosure.text.toString())
            val fullText = requireNotNull(disclosure.layout)
            assertEquals(disclosure.text.length, fullText.getLineEnd(fullText.lineCount - 1))
            assertTrue((0 until fullText.lineCount).all { fullText.getEllipsisCount(it) == 0 })
            val allow = dialog.action()
            val decline = dialog.action(false)
            assertTrue(allow.width >= dp(48))
            assertEquals(allow.width, decline.width)
            assertSame(allow.parent, decline.parent)
            val footer = allow.parent as LinearLayout
            assertSame(if (short) dialog.body() else panel, footer.parent)
            assertTrue(scroll.canScrollVertically(1))
            for (button in listOf(allow, decline)) {
                assertTrue(button.isEnabled && button.isClickable && button.height >= dp(48))
                val textLayout = requireNotNull(button.layout)
                assertTrue(textLayout.lineCount > 0)
                assertTrue((0 until textLayout.lineCount).all { textLayout.getEllipsisCount(it) == 0 })
                assertEquals(button.text.length, textLayout.getLineEnd(textLayout.lineCount - 1))
                if (short) {
                    val bounds = Rect()
                    button.getDrawingRect(bounds)
                    scroll.offsetDescendantRectToMyCoords(button, bounds)
                    scroll.scrollTo(0, (bounds.bottom - scroll.height).coerceAtLeast(0))
                    assertTrue(bounds.top >= scroll.scrollY && bounds.bottom <= scroll.scrollY + scroll.height)
                } else {
                    assertTrue(scroll.bottom <= footer.top && footer.bottom <= panel.height)
                    val top = footer.top
                    scroll.scrollTo(0, dialog.body().height)
                    assertEquals(top, footer.top)
                }
            }
            assertEquals(activity.getString(R.string.matching_allow_openai), allow.text.toString())
            assertEquals(activity.getString(R.string.common_not_now), decline.text.toString())
            decline.performClick()
            allow.performClick() // dismissed/late click cannot authorize
            assertEquals(0, writes)
        } finally {
            dialog.dismiss()
        }
    }

    @Test fun standardOnlyUpgradeNeverEnablesAnOlderProviderOrWritesOnDismiss() = isolated { activity ->
        var choice: GroceryIntentSelection = GroceryIntentSelection.Unavailable
        var writes = 0
        fun open() = PublicMatchingSettingsDialog(activity, { choice }, { error("No AI grant expected") },
            { writes++; choice = GroceryIntentSelection.Disabled; true }, standardOnly = true).show()
        val first = open()
        assertTrue(first.hasMessage(activity.getString(R.string.matching_earlier_unavailable)))
        assertNull(first.body().findViewById<RadioButton>(android.R.id.text2))
        first.action(false).performClick()
        assertEquals(0, writes)
        val again = open()
        assertEquals(activity.getString(R.string.matching_use_standard), again.action().text.toString())
        again.action().performClick()
        assertEquals(1, writes)
        assertFalse(again.isShowing)
        val saved = open()
        assertTrue(saved.hasMessage(activity.getString(R.string.matching_standard_detail)))
        saved.action().performClick()
        assertEquals(1, writes)
    }

    @Test fun legacyAndUnavailableChoicesAreNotMisrepresentedAsStandard() = isolated { activity ->
        var choice: GroceryIntentSelection = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.GEMINI, GroceryIntentContract.V1)
        var writes = 0
        fun open() = PublicMatchingSettingsDialog(activity, { choice }, { error("No AI grant expected") },
            { writes++; choice = GroceryIntentSelection.Disabled; true }).show()
        val legacy = open()
        assertTrue(legacy.hasMessage(activity.getString(R.string.matching_legacy_gemini)))
        assertFalse(legacy.body().findViewById<RadioButton>(android.R.id.text1).isChecked)
        assertFalse(legacy.body().findViewById<RadioButton>(android.R.id.text2).isChecked)
        legacy.dismiss()
        choice = GroceryIntentSelection.Unavailable
        val stale = open()
        assertTrue(stale.hasMessage(activity.getString(R.string.matching_earlier_unavailable)))
        assertNull(stale.body().findViewById<RadioButton>(android.R.id.text1))
        stale.action().performClick()
        assertFalse(stale.body().findViewById<RadioButton>(android.R.id.text1).isChecked)
        stale.dismiss()
        assertEquals(0, writes)
        val standard = open()
        standard.action(false).performClick()
        assertEquals(1, writes)
        assertTrue(standard.body().findViewById<RadioButton>(android.R.id.text1).isChecked)
        standard.dismiss()
    }

    @Test fun failedOrUnverifiedOffNeedsExplicitRetryAndShowsNoSuccess() = isolated { activity ->
        var choice: GroceryIntentSelection = on
        var writes = 0
        fun open() = PublicMatchingSettingsDialog(activity, { choice }, { error("No AI grant expected") }, {
            writes++
            if (writes == 3) choice = GroceryIntentSelection.Disabled
            writes != 1  // failed commit, then mismatched readback, then confirmed
        }).show()
        val cancelled = open()
        cancelled.action().performClick()
        cancelled.action(false).performClick()
        assertEquals(0, writes)
        val dialog = open()
        dialog.action().performClick()
        dialog.action().performClick()
        for (expectedWrites in 1..2) {
            assertEquals(expectedWrites, writes)
            assertEquals(activity.getString(R.string.matching_could_not_save), dialog.titleText())
            assertFalse(dialog.hasMessage(activity.getString(R.string.matching_openai_off)))
            assertEquals(activity.getString(R.string.matching_retry), dialog.action().text.toString())
            dialog.action().performClick()
        }
        assertEquals(3, writes)
        assertTrue(dialog.hasMessage(activity.getString(R.string.matching_openai_off)))
        dialog.dismiss()
    }

    @Test fun internalTesterOptionsAreNamedDisclosedAndCancellationCannotWrite() = isolated { activity ->
        val old = GroceryIntentSelection.Enabled(GroceryIntentPreferences.Mode.OPENAI, GroceryIntentContract.INTERPRETED)
        var choice = old
        var writes = 0
        val dialog = PublicMatchingSettingsDialog(activity, { choice }, { error("Public grant must not be used") },
            { error("Not turning off here") }, internalAllow = { mode ->
                writes++
                choice = GroceryIntentSelection.Enabled(mode, GroceryIntentContract.INTERPRETED)
                true
            }).show()
        val banner = "Internal test build. Not for public phones."
        try {
            assertTrue(dialog.hasMessage(banner))
            for (name in listOf("Google Gemini", "DeepSeek", "OpenAI", activity.getString(R.string.matching_standard))) {
                assertEquals(name, dialog.radioNamed(name).text.toString().substringBefore('\n'))
            }
            assertEquals(old, choice)
            dialog.radioNamed("Google Gemini").performClick()
            assertTrue(dialog.hasMessage(banner))
            dialog.buttonContaining("Continue").performClick()
            assertTrue(dialog.hasMessage(banner))
            assertEquals("Send your list to Google Gemini?", dialog.titleText())
            assertTrue((0 until dialog.body().childCount).mapNotNull { dialog.body().getChildAt(it) as? TextView }
                .any { it.text.toString().contains("Google Gemini") })
            val staleAllow = dialog.action()
            dialog.action(false).performClick()
            staleAllow.performClick()
            assertFalse(dialog.isShowing)
            assertEquals(old, choice)
            assertEquals(0, writes)
        } finally {
            dialog.dismiss()
        }
    }

    @Test fun affirmativeInternalProviderSaveRequiresExactInterpretedReadbackAndOffStillWorks() = isolated { activity ->
        val preview = BuildConfig.BETA_SHOPPER_PREVIEW_ENABLED
        val pick = BuildConfig.BETA_SHOPPER_PICK_V3_ENABLED
        // Exercise the real internal receipt codecs without touching preferences or the app's authority.
        var stored = GroceryIntentPreferences.Mode.OFF.storedValue
        fun read() = GroceryIntentPreferences.resolveSelection(stored, debug = true, v2Enabled = false,
            contextEnabled = false, interpretedEnabled = true, shopperPreview = preview, shopperPick = pick)
        val modes = listOf(GroceryIntentPreferences.Mode.DEEPSEEK, GroceryIntentPreferences.Mode.GEMINI,
            GroceryIntentPreferences.Mode.OPENAI)
        val writes = mutableListOf<GroceryIntentPreferences.Mode>()
        val dialog = PublicMatchingSettingsDialog(activity, ::read, { error("Public grant must not be used") },
            { stored = GroceryIntentPreferences.Mode.OFF.storedValue; true }, internalAllow = { mode ->
                writes += mode
                stored = if (preview) GroceryIntentPreferences.encodeShopperChoice(mode, pick)
                    else GroceryIntentPreferences.encodeInterpretedDevelopmentChoice(mode)
                true
            }).show()
        try {
            for ((index, mode) in modes.withIndex()) {
                val name = requireNotNull(mode.providerOrNull()).displayName
                val before = stored
                dialog.radioNamed(name).performClick()
                if (index > 0) {
                    assertEquals(activity.getString(R.string.matching_provider_switch_title), dialog.titleText())
                    dialog.action().performClick()
                }
                assertEquals(before, stored)
                assertEquals("Send your list to $name?", dialog.titleText())
                assertTrue(dialog.action().text.toString().contains(name))
                if (pick) assertTrue(dialog.hasMessage(activity.getString(R.string.matching_shopper_pick_disclosure, name)))
                dialog.action().performClick()
                assertEquals(modes.take(index + 1), writes)
                assertEquals(GroceryIntentSelection.Enabled(mode, GroceryIntentContract.INTERPRETED,
                    shopperPreview = preview, shopperPick = pick), read())
                if (pick) assertEquals("private|shopper-pick-v3|${mode.storedValue}", stored)
                assertTrue(dialog.radioNamed(name).isChecked)
                assertFalse(dialog.hasMessage("$name on, this phone"))
            }

            dialog.radioNamed(activity.getString(R.string.matching_standard)).performClick()
            dialog.action().performClick()
            assertEquals(GroceryIntentSelection.Disabled, read())
            assertEquals(modes, writes)
            assertTrue(dialog.radioNamed(activity.getString(R.string.matching_standard)).isChecked)
        } finally {
            dialog.dismiss()
        }
    }

    @Test fun internalUnavailableAndFailedOrMismatchedSaveNeverLooksEnabled() = isolated { activity ->
        val readbacks = mutableListOf<GroceryIntentSelection>(GroceryIntentSelection.Unavailable, GroceryIntentSelection.Disabled)
        if (BuildConfig.BETA_SHOPPER_PICK_V3_ENABLED) {
            // Same provider and contract, but a stale text-only grant is not listing consent.
            val stale = GroceryIntentPreferences.encodeShopperChoice(GroceryIntentPreferences.Mode.OPENAI, shopperPick = false)
            val earlier = GroceryIntentPreferences.resolveSelection(stale, debug = true, v2Enabled = false,
                contextEnabled = false, interpretedEnabled = true, shopperPreview = true, shopperPick = false)
            assertEquals(on.copy(shopperPreview = true), earlier)
            readbacks += earlier
        }
        for (readbackMode in readbacks) {
            var choice: GroceryIntentSelection = GroceryIntentSelection.Unavailable
            var writes = 0
            val dialog = PublicMatchingSettingsDialog(activity, { choice }, { error("Public grant must not be used") },
                { error("No off action expected") }, internalAllow = { mode ->
                    writes++
                    choice = readbackMode
                    readbackMode != GroceryIntentSelection.Unavailable // true with wrong readback is also rejected
                }).show()
            try {
                assertTrue(dialog.hasMessage("Internal test build. Not for public phones."))
                dialog.radioNamed("OpenAI").performClick()
                assertEquals("Send your list to OpenAI?", dialog.titleText())
                assertTrue(dialog.action().text.toString().contains("OpenAI"))
                dialog.action().performClick()
                assertEquals(1, writes)
                assertTrue(dialog.titleText().contains("save", ignoreCase = true))
                assertFalse(dialog.hasMessage("OpenAI on, this phone"))
                assertFalse((0 until dialog.body().childCount).mapNotNull { dialog.body().getChildAt(it) as? RadioButton }
                    .any { it.isChecked && it.text.toString().startsWith("OpenAI") })
            } finally {
                dialog.dismiss()
            }
        }
    }

    @Test fun defaultPublicDialogHasNoInternalBannerOrExtraProviderRows() = isolated { activity ->
        val dialog = PublicMatchingSettingsDialog(activity, { GroceryIntentSelection.Disabled },
            { true }, { true }).show()
        try {
            val radios = (0 until dialog.body().childCount).mapNotNull { dialog.body().getChildAt(it) as? RadioButton }
            assertEquals(listOf(activity.getString(R.string.matching_standard), activity.getString(R.string.matching_openai)),
                radios.map { it.text.toString().substringBefore('\n') })
            assertFalse(dialog.hasMessage("Internal test build. Not for public phones."))
        } finally {
            dialog.dismiss()
        }
    }
}

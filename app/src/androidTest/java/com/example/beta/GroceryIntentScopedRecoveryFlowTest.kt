package com.example.beta

import android.os.Build
import android.os.Process
import android.app.Dialog
import android.content.Context
import android.util.Base64
import android.view.ViewTreeObserver
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TestName
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Real activity/coordinator UI with synthetic HTTP only; interceptors never forward requests. */
@RunWith(AndroidJUnit4::class)
class GroceryIntentScopedRecoveryFlowTest {
    @Rule @JvmField val testName = TestName()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val draftNames = listOf("swiggy-draft-v1.bin", "swiggy-draft-v1.bin.bak", "swiggy-draft-v1.bin.new")
    private lateinit var originalMode: GroceryIntentPreferences.Mode
    private lateinit var originalSelection: GroceryIntentSelection
    private lateinit var originalFiles: Map<String, ByteArray?>
    private var originalLocationAsked: Boolean? = null
    private lateinit var originalClients: Map<String, OkHttpClient>
    private lateinit var scenario: ActivityScenario<MainActivity>
    private lateinit var syntheticClient: OkHttpClient
    private val paths = CopyOnWriteArrayList<String>()
    private val intentBodies = CopyOnWriteArrayList<String>()
    private val intentContracts = CopyOnWriteArrayList<String>()
    private val intentCalls = AtomicInteger()
    // Only the two real V1 transport -> held editor tests arm these. No network is ever forwarded.
    @Volatile private var firstHintQuote: String? = null
    @Volatile private var staleFirstHintDigest = false
    private val releaseFirstHint = CountDownLatch(1)
    private val hintCapabilities = CopyOnWriteArrayList<String>()
    private val intentEntered = CountDownLatch(1)
    private val intentFinished = CountDownLatch(1)
    private val statusEntered = CountDownLatch(1)
    private val statusFinished = CountDownLatch(1)
    private val secondIntentEntered = CountDownLatch(1)
    private val secondIntentFinished = CountDownLatch(1)
    private val standardAddressEntered = CountDownLatch(1)
    private val addressesSeen = AtomicInteger()
    private val standardAddressThreshold = AtomicInteger(Int.MAX_VALUE)
    private val unexpected = CopyOnWriteArrayList<String>()
    private var coordinator: SwiggyVoiceOrderCoordinator? = null
    private var processDeathPhase: String? = null
    private var processDeathPrepareMode = GroceryIntentPreferences.Mode.GEMINI
    private var processDeathPrepareKind = GroceryIntentEditKind.PHRASE
    private var processDeathCleanupOnly = false

    @Before fun preserveLocalStateAndRequireEmulator() {
        val requestedPhase = InstrumentationRegistry.getArguments().getString(PROCESS_DEATH_PHASE_ARGUMENT)
        val requestedMode = InstrumentationRegistry.getArguments().getString(PROCESS_DEATH_MODE_ARGUMENT)
        val requestedKind = InstrumentationRegistry.getArguments().getString(PROCESS_DEATH_KIND_ARGUMENT)
        val selectedPhase = processDeathPhaseForMethod(testName.methodName)
        if (selectedPhase != null) {
            assumeTrue("Select this process-death phase explicitly", requestedPhase == selectedPhase)
            assumeTrue("This integration test is emulator-only", isEmulator())
            processDeathPhase = selectedPhase
            if (selectedPhase == "prepare") {
                processDeathPrepareMode = parseProcessDeathMode(requestedMode)
                processDeathPrepareKind = if (requestedKind == null) GroceryIntentEditKind.PHRASE
                    else GroceryIntentEditKind.entries.firstOrNull { it.name == requestedKind }
                        ?: throw AssertionError("Unsupported betaScopedProcessDeathEditKind")
            } else {
                assertNull("betaScopedProcessDeathMode applies only to prepare", requestedMode)
                assertNull("betaScopedProcessDeathEditKind applies only to prepare; verify uses witness", requestedKind)
            }
            assertFalse("Do not run while a real cart mutation is active", SwiggyCartMutationGuard.isInFlight())
            assertFalse("A pending cart write requires user review", SwiggyPendingCartStore(context).isPending())
            assertFalse("A pending checkout attempt requires user review", SwiggyCheckoutStore(context).isPending())
            if (selectedPhase == "cleanup") {
                processDeathCleanupOnly = true
                return
            }
            val baseline = processDeathBaselineFile(context)
            val witness = processDeathWitnessFile(context)
            if (selectedPhase == "prepare") {
                assertFalse("A prior process-death baseline must be cleaned up first", baseline.exists())
                assertFalse("A prior process-death witness must be cleaned up first", witness.exists())
                assertFalse("An interrupted process-death baseline write must be cleaned up first",
                    processDeathBaselineTempFile(context).exists())
                assertFalse("An interrupted process-death witness write must be cleaned up first",
                    processDeathWitnessTempFile(context).exists())
                writeProcessDeathBaseline(context)
                readValidatedProcessDeathBaseline(context)
            } else {
                assertTrue("Process-death baseline is missing", baseline.isFile)
                assertTrue("Process-death witness is missing", witness.isFile)
                readValidatedProcessDeathBaseline(context)
                val expectedMode = processDeathModeFromWitness(readProcessDeathWitness(context))
                assertProcessDeathMode(expectedMode)
            }
        } else if (requestedPhase != null) {
            assumeTrue("A process-death phase run is limited to its matching test method", false)
        } else if (requestedMode != null) {
            throw AssertionError("betaScopedProcessDeathMode requires the prepare phase")
        } else if (requestedKind != null) {
            throw AssertionError("betaScopedProcessDeathEditKind requires the prepare phase")
        }

        assumeTrue("This integration test is emulator-only", isEmulator())
        assertFalse("Do not run while a real cart mutation is active", SwiggyCartMutationGuard.isInFlight())
        originalMode = GroceryIntentPreferences.getMode(context)
        originalSelection = GroceryIntentPreferences.getSelection(context)
        originalFiles = draftNames.associateWith { name -> File(context.noBackupFilesDir, name).takeIf { it.exists() }?.readBytes() }
        val locationPreferences = context.getSharedPreferences("swiggy_location_preferences", 0)
        originalLocationAsked = if (locationPreferences.contains("location_permission_asked"))
            locationPreferences.getBoolean("location_permission_asked", false) else null
        // Bypass only the separate first-use explanation dialog; never request/grant location permission or use GPS.
        check(locationPreferences.edit().putBoolean("location_permission_asked", true).commit())
        originalClients = listOf("safeRequestClient", "cartMutationClient").associateWith { name ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }.get(SwiggyMcpClient) as OkHttpClient
        }
        syntheticClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val route = "${request.method} $path"
            paths += route
            if (route == "GET /swiggy/status") statusEntered.countDown()
            if (route == "GET /swiggy/addresses" && addressesSeen.incrementAndGet() >= standardAddressThreshold.get()) {
                standardAddressEntered.countDown()
            }
            val body = when (route) {
                "GET /swiggy/status" -> """{"connected":true}"""
                "GET /swiggy/addresses" -> """{"addresses":[{"id":"synthetic-home","label":"Home"}]}"""
                "GET /swiggy/orders" -> """{"orders":[]}"""
                "POST /swiggy/intent" -> {
                    val attempt = intentCalls.incrementAndGet()
                    val buffer = Buffer()
                    request.body?.writeTo(buffer)
                    val intentBody = buffer.readUtf8()
                    val sent=JSONObject(intentBody).getString("instruction")
                    intentBodies += sent
                    intentContracts += JSONObject(intentBody).optString("contract_version")
                    val capability=request.header("X-Beta-Intent-Edit-Hints").orEmpty()
                    hintCapabilities += capability
                    intentEntered.countDown()
                    if (attempt >= 2) secondIntentEntered.countDown()
                    val phrase = firstHintQuote
                    if (attempt==1 && phrase!=null && capability=="1") {
                        check(releaseFirstHint.await(10,TimeUnit.SECONDS)) { "First synthetic hinted response not released" }
                        val at=sent.indexOf(phrase)
                        require(at>=0 && sent.lastIndexOf(phrase)==at)
                        val sha=java.security.MessageDigest.getInstance("SHA-256").digest(sent.toByteArray(Charsets.UTF_8))
                            .joinToString("") { "%02x".format(it) }
                        val digest = if (staleFirstHintDigest) "0".repeat(64) else sha
                        """{"detail":{"accepted":false,"reason":"intent_needs_review","editHint":{"version":1,"instructionSha256":"$digest","ranges":[{"startUtf16":$at,"endUtf16":${at+phrase.length}}]}}}"""
                    } else """{"detail":{"accepted":false,"reason":"intent_needs_review"}}"""
                }
                else -> { unexpected += route; "{}" }
            }
            val code = when (route) {
                "GET /swiggy/status", "GET /swiggy/addresses", "GET /swiggy/orders" -> 200
                "POST /swiggy/intent" -> 422
                else -> 599
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("Synthetic response only")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        syntheticClient.dispatcher.idleCallback = Runnable {
            if (statusEntered.count == 0L) statusFinished.countDown()
            if (intentCalls.get() > 0) intentFinished.countDown()
            if (intentCalls.get() >= 2) secondIntentFinished.countDown()
        }
        installSyntheticClient(syntheticClient)
        if (processDeathPhase != "verify") {
            val setupMode = if (processDeathPhase == "prepare" && processDeathPrepareMode == GroceryIntentPreferences.Mode.OFF)
                GroceryIntentPreferences.Mode.GEMINI else processDeathPrepareMode
            GroceryIntentPreferences.setMode(context, setupMode)
        }
    }

    @After fun restoreState() {
        releaseFirstHint.countDown()
        if (processDeathCleanupOnly) return
        if (!::originalClients.isInitialized) {
            return
        }
        runCatching {
            if (::scenario.isInitialized) scenario.onActivity { activity ->
                coordinator?.cancel()
                coordinator = null
                MainActivity::class.java.getDeclaredField("swiggyOrderCoordinator").apply { isAccessible = true }
                    .get(activity).let { owner ->
                        val dialog = SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("stepDialog")
                            .apply { isAccessible = true }.get(owner)
                        dialog.javaClass.getMethod("dismiss").invoke(dialog)
                    }
            }
        }
        if (::scenario.isInitialized) runCatching { scenario.close() }
        installClients(originalClients)
        if (::syntheticClient.isInitialized) syntheticClient.dispatcher.cancelAll()
        // Preserve the prepare checkpoint and its baseline on every normal failure/timeout.
        // The explicit cleanup phase restores it; successful external process kill skips @After.
        if (processDeathPhase == "prepare") return
        when (val selection = originalSelection) {
            is GroceryIntentSelection.Enabled -> if (selection.contract == GroceryIntentContract.INTERPRETED) {
                if (selection.mode == GroceryIntentPreferences.Mode.OPENAI &&
                    GroceryIntentPreferences.eligiblePublicOptionAudience() == "public")
                    GroceryIntentPreferences.savePublicOpenAiConsent(context)
                else GroceryIntentPreferences.setInterpretedDevelopmentMode(context, selection.mode)
            } else GroceryIntentPreferences.setMode(context, selection.mode)
            else -> GroceryIntentPreferences.setMode(context, GroceryIntentPreferences.Mode.OFF)
        }
        originalFiles.forEach { (name, bytes) ->
            val target = File(context.noBackupFilesDir, name)
            if (bytes == null) target.delete() else target.writeBytes(bytes)
        }
        val locationPreferences = context.getSharedPreferences("swiggy_location_preferences", 0)
        val restoreAsked = locationPreferences.edit()
        if (originalLocationAsked == null) restoreAsked.remove("location_permission_asked")
        else restoreAsked.putBoolean("location_permission_asked", originalLocationAsked!!)
        restoreAsked.commit()
    }

    /**
     * External host protocol: prepare with betaScopedProcessDeathPhase=prepare, optionally
     * betaScopedProcessDeathEditKind=WHOLE_MESSAGE (default PHRASE). After witness publication,
     * kill only the selected emulator app process; run verify without edit-kind/mode overrides,
     * then cleanup. Never run two cases before restoring the first case's baseline.
     */
    @Test fun prepareDirtyEditForExternalProcessDeath() {
        assertEquals("prepare", processDeathPhase)
        val wholeMessage = processDeathPrepareKind == GroceryIntentEditKind.WHOLE_MESSAGE
        val original = if (wholeMessage) (1..18).joinToString("\n") { line ->
            when (line) { 1 -> "two milk packs"; 9 -> "sugar free tea"; else -> "Synthetic grocery line $line" }
        } else "two milk packs, sugar free tea, four apples"
        val edited = if (wholeMessage) original.replace("two milk packs", "two milk cartons")
            .replace("Synthetic grocery line 18", "Synthetic revised grocery line 18") else "two cartons of milk"
        launchHeldContext(original, provider = processDeathPrepareMode.providerOrNull() ?: GroceryIntentProvider.GEMINI)
        if (wholeMessage) openWholeMessage()
        else onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .perform(scrollTo(), replaceText(edited), closeSoftKeyboard())
        if (processDeathPrepareMode == GroceryIntentPreferences.Mode.OFF) {
            scenario.onActivity { GroceryIntentPreferences.setMode(it, GroceryIntentPreferences.Mode.OFF) }
        }
        scenario.moveToState(Lifecycle.State.CREATED)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()

        val record = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertDirtyProcessDeathRecord(record, original, edited, processDeathPrepareKind)
        assertEquals(0, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
        assertProcessDeathMode(processDeathPrepareMode)
        val witness = JSONObject()
            .put("version", PROCESS_DEATH_ARTIFACT_VERSION)
            .put("pid", Process.myPid())
            .put("mode", processDeathPrepareMode.storedValue)
            .put("record", processDeathRecordJson(record))
        val witnessTemp = processDeathWitnessTempFile(context)
        FileOutputStream(witnessTemp).use { output ->
            output.write(witness.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        check(witnessTemp.renameTo(processDeathWitnessFile(context))) { "Could not publish process-death witness" }

        if (!CountDownLatch(1).await(PROCESS_DEATH_HOST_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw AssertionError("Host did not terminate the witnessed emulator process before timeout")
        }
    }

    @Test fun restoresDirtyEditAfterExternalProcessDeath() {
        assertEquals("verify", processDeathPhase)
        val witness = readProcessDeathWitness(context)
        assertTrue("Verification must use a fresh app/instrumentation process",
            witness.getInt("pid") != Process.myPid())
        val expectedMode = processDeathModeFromWitness(witness)
        assertProcessDeathMode(expectedMode)
        val expectedRecord = witness.getJSONObject("record")
        val persisted = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertProcessDeathRecordMatches(expectedRecord, persisted)

        val original = persisted.originalInstruction
        val edited = requireNotNull(persisted.dirty).text
        val kind = requireNotNull(persisted.dirty).kind
        scenario = ActivityScenario.launch(MainActivity::class.java)
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertTrue("Restored activity did not request synthetic status", statusEntered.await(10, TimeUnit.SECONDS))
        assertTrue("Synthetic status response did not finish", statusFinished.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertProcessDeathMode(expectedMode)
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .check(matches(withText(edited)))
        onView(withId(R.id.groceryIntentScopedStatus)).inRoot(isDialog())
            .check(matches(withText(if (kind == GroceryIntentEditKind.WHOLE_MESSAGE)
                "Your unsaved changes were restored. Save or cancel." else "Your unsaved change was restored. Save or cancel.")))
        onView(withId(R.id.groceryIntentScopedEditorHeading)).inRoot(isDialog())
            .check(matches(withText(if (kind == GroceryIntentEditKind.WHOLE_MESSAGE) "Change your message" else "Change your words")))
        val afterRestore = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertProcessDeathRecordMatches(expectedRecord, afterRestore)
        assertDirtyProcessDeathRecord(afterRestore, original, edited, kind)
        assertEquals("Restoration left queued synthetic requests", 0, syntheticClient.dispatcher.queuedCallsCount())
        assertEquals("Restoration left running synthetic requests", 0, syntheticClient.dispatcher.runningCallsCount())
        assertEquals(0, intentCalls.get())
        assertTrue("Unexpected synthetic requests: $unexpected", unexpected.isEmpty())
        assertTrue("Expected a synthetic status request after process restart", paths.isNotEmpty())
        assertTrue("Restoring dirty recovery may request status only: $paths", paths.all {
            it == "GET /swiggy/status"
        })
    }

    @Test fun restoresProcessDeathDiagnosticBaseline() {
        assertEquals("cleanup", processDeathPhase)
        assertTrue("Process-death baseline is missing", processDeathBaselineFile(context).isFile)
        restoreAndDeleteProcessDeathArtifacts(context)
    }

    private fun processDeathPhaseForMethod(methodName: String): String? = when (methodName) {
        "prepareDirtyEditForExternalProcessDeath" -> "prepare"
        "restoresDirtyEditAfterExternalProcessDeath" -> "verify"
        "restoresProcessDeathDiagnosticBaseline" -> "cleanup"
        else -> null
    }

    private fun processDeathStateFiles(context: Context): Map<String, File> = linkedMapOf(
        "draft/swiggy-draft-v1.bin" to File(context.noBackupFilesDir, "swiggy-draft-v1.bin"),
        "draft/swiggy-draft-v1.bin.bak" to File(context.noBackupFilesDir, "swiggy-draft-v1.bin.bak"),
        "draft/swiggy-draft-v1.bin.new" to File(context.noBackupFilesDir, "swiggy-draft-v1.bin.new"),
        "preferences/grocery_intent_preferences.xml" to File(context.applicationInfo.dataDir,
            "shared_prefs/grocery_intent_preferences.xml"),
        "preferences/grocery_intent_preferences.xml.bak" to File(context.applicationInfo.dataDir,
            "shared_prefs/grocery_intent_preferences.xml.bak"),
        "preferences/swiggy_location_preferences.xml" to File(context.applicationInfo.dataDir,
            "shared_prefs/swiggy_location_preferences.xml"),
        "preferences/swiggy_location_preferences.xml.bak" to File(context.applicationInfo.dataDir,
            "shared_prefs/swiggy_location_preferences.xml.bak"),
    )

    private fun processDeathBaselineFile(context: Context) = File(context.filesDir, PROCESS_DEATH_BASELINE_FILE)
    private fun processDeathBaselineTempFile(context: Context) = File(context.filesDir, "$PROCESS_DEATH_BASELINE_FILE.tmp")
    private fun processDeathWitnessFile(context: Context) = File(context.filesDir, PROCESS_DEATH_WITNESS_FILE)
    private fun processDeathWitnessTempFile(context: Context) = File(context.filesDir, "$PROCESS_DEATH_WITNESS_FILE.tmp")

    private fun writeProcessDeathBaseline(context: Context) {
        val files = JSONArray()
        processDeathStateFiles(context).forEach { (key, file) ->
            val exists = file.exists()
            files.put(JSONObject()
                .put("key", key)
                .put("exists", exists)
                .put("base64", if (exists) Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) else JSONObject.NULL))
        }
        val document = JSONObject()
            .put("version", PROCESS_DEATH_ARTIFACT_VERSION)
            .put("files", files)
        val temp = processDeathBaselineTempFile(context)
        try {
            FileOutputStream(temp).use { output ->
                output.write(document.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            check(temp.renameTo(processDeathBaselineFile(context))) { "Could not publish process-death baseline" }
        } catch (error: Throwable) {
            runCatching { temp.delete() }
            throw error
        }
    }

    private data class ProcessDeathFileState(val existed: Boolean, val bytes: ByteArray?)

    /** Validate the complete schema and all bytes before any restoration write. */
    private fun readValidatedProcessDeathBaseline(context: Context): Map<String, ProcessDeathFileState> {
        val baseline = processDeathBaselineFile(context)
        require(baseline.isFile) { "Process-death baseline is missing" }
        val document = JSONObject(baseline.readText(Charsets.UTF_8))
        require(document.getInt("version") == PROCESS_DEATH_ARTIFACT_VERSION) { "Process-death baseline version is invalid" }
        val allowed = processDeathStateFiles(context).keys
        val entries = document.getJSONArray("files")
        require(entries.length() == allowed.size) { "Process-death baseline file set is incomplete" }
        val states = linkedMapOf<String, ProcessDeathFileState>()
        for (index in 0 until entries.length()) {
            val entry = entries.getJSONObject(index)
            val key = entry.getString("key")
            require(key in allowed && key !in states) { "Process-death baseline contains an unknown or duplicate key" }
            val existed = entry.getBoolean("exists")
            val bytes = if (existed) {
                val encoded = entry.getString("base64")
                Base64.decode(encoded, Base64.DEFAULT).also { decoded ->
                    require(Base64.encodeToString(decoded, Base64.NO_WRAP) == encoded) {
                        "Process-death baseline contains invalid file bytes"
                    }
                }
            } else {
                require(entry.isNull("base64")) { "Absent process-death baseline file has unexpected bytes" }
                null
            }
            states[key] = ProcessDeathFileState(existed, bytes)
        }
        require(states.keys == allowed) { "Process-death baseline file set is incomplete" }
        return states
    }

    private fun restoreAndDeleteProcessDeathArtifacts(context: Context) {
        val paths = processDeathStateFiles(context)
        val states = readValidatedProcessDeathBaseline(context)
        // The entire manifest is validated before the first target is modified.
        paths.forEach { (key, file) ->
            val state = states.getValue(key)
            if (state.existed) {
                val bytes = requireNotNull(state.bytes)
                file.writeBytes(bytes)
                check(file.readBytes().contentEquals(bytes)) { "Could not restore process-death state file" }
            } else {
                if (file.exists()) check(file.delete()) { "Could not remove process-death-created state file" }
                check(!file.exists()) { "Process-death state file remains after cleanup" }
            }
        }
        val temp = processDeathBaselineTempFile(context)
        if (temp.exists()) check(temp.delete()) { "Could not remove process-death baseline temporary file" }
        val witnessTemp = processDeathWitnessTempFile(context)
        if (witnessTemp.exists()) check(witnessTemp.delete()) { "Could not remove process-death witness temporary file" }
        val witness = processDeathWitnessFile(context)
        if (witness.exists()) check(witness.delete()) { "Could not remove process-death witness" }
        check(processDeathBaselineFile(context).delete()) { "Could not remove process-death baseline" }
    }

    private fun processDeathRecordJson(record: GroceryIntentRecoveryRecord): JSONObject {
        val changedRanges = JSONArray().apply {
            record.changedRanges.forEach { range ->
                put(JSONObject().put("startUtf16", range.startUtf16).put("endUtf16", range.endUtf16))
            }
        }
        val dirty = record.dirty?.let { edit ->
            JSONObject()
                .put("text", edit.text)
                .put("kind", edit.kind.name)
                .put("quote", JSONObject()
                    .put("text", edit.quote.text)
                    .put("startUtf16", edit.quote.startUtf16)
                    .put("endUtf16", edit.quote.endUtf16))
        } ?: JSONObject.NULL
        return JSONObject()
            .put("requestId", record.requestId)
            .put("originalInstruction", record.originalInstruction)
            .put("instruction", record.instruction)
            .put("revision", record.revision)
            .put("mutationGeneration", record.mutationGeneration)
            .put("changedRanges", changedRanges)
            .put("dirty", dirty)
    }

    private fun readProcessDeathWitness(context: Context): JSONObject {
        val witness = JSONObject(processDeathWitnessFile(context).readText(Charsets.UTF_8))
        require(witness.getInt("version") == PROCESS_DEATH_ARTIFACT_VERSION) { "Process-death witness version is invalid" }
        require(witness.getInt("pid") > 0) { "Process-death witness PID is invalid" }
        witness.getJSONObject("record")
        return witness
    }

    private fun parseProcessDeathMode(value: String?): GroceryIntentPreferences.Mode {
        val mode = if (value == null) GroceryIntentPreferences.Mode.GEMINI else {
            GroceryIntentPreferences.Mode.entries.firstOrNull { it.storedValue == value }
                ?: throw AssertionError("Unsupported betaScopedProcessDeathMode")
        }
        require(mode in GroceryIntentPreferences.availableModes()) {
            "betaScopedProcessDeathMode is unavailable in this test build"
        }
        return mode
    }

    private fun processDeathModeFromWitness(witness: JSONObject): GroceryIntentPreferences.Mode =
        GroceryIntentPreferences.Mode.entries.firstOrNull { it.storedValue == witness.getString("mode") }
            ?.takeIf { it in GroceryIntentPreferences.availableModes() }
            ?: throw AssertionError("Process-death witness provider mode is invalid")

    private fun assertProcessDeathMode(expected: GroceryIntentPreferences.Mode) {
        val stored = context.getSharedPreferences("grocery_intent_preferences", Context.MODE_PRIVATE)
            .getString("provider_mode", null)
        assertEquals("Raw provider mode was not persisted", expected.storedValue, stored)
        assertEquals("Public provider mode differs from the persisted value", expected,
            GroceryIntentPreferences.getMode(context))
    }

    private fun assertProcessDeathRecordMatches(expected: JSONObject, actual: GroceryIntentRecoveryRecord) {
        assertEquals(expected.getString("requestId"), actual.requestId)
        assertEquals(expected.getString("originalInstruction"), actual.originalInstruction)
        assertEquals(expected.getString("instruction"), actual.instruction)
        assertEquals(expected.getInt("revision"), actual.revision)
        assertEquals(expected.getLong("mutationGeneration"), actual.mutationGeneration)
        val expectedRanges = expected.getJSONArray("changedRanges")
        assertEquals(expectedRanges.length(), actual.changedRanges.size)
        for (index in 0 until expectedRanges.length()) {
            val expectedRange = expectedRanges.getJSONObject(index)
            val actualRange = actual.changedRanges[index]
            assertEquals(expectedRange.getInt("startUtf16"), actualRange.startUtf16)
            assertEquals(expectedRange.getInt("endUtf16"), actualRange.endUtf16)
        }
        val expectedDirty = expected.optJSONObject("dirty")
        if (expectedDirty == null) {
            assertNull(actual.dirty)
        } else {
            val actualDirty = requireNotNull(actual.dirty)
            val expectedQuote = expectedDirty.getJSONObject("quote")
            assertEquals(expectedDirty.optString("kind", GroceryIntentEditKind.PHRASE.name), actualDirty.kind.name)
            assertEquals(expectedDirty.getString("text"), actualDirty.text)
            assertEquals(expectedQuote.getString("text"), actualDirty.quote.text)
            assertEquals(expectedQuote.getInt("startUtf16"), actualDirty.quote.startUtf16)
            assertEquals(expectedQuote.getInt("endUtf16"), actualDirty.quote.endUtf16)
        }
    }

    private fun assertDirtyProcessDeathRecord(record: GroceryIntentRecoveryRecord, original: String, edited: String,
        kind: GroceryIntentEditKind = GroceryIntentEditKind.PHRASE) {
        val wholeMessage = kind == GroceryIntentEditKind.WHOLE_MESSAGE
        val start = if (wholeMessage) 0 else original.indexOf("two milk packs")
        assertEquals(original, record.originalInstruction)
        assertEquals(original, record.instruction)
        assertEquals(0, record.revision)
        assertEquals(1L, record.mutationGeneration)
        assertTrue(record.changedRanges.isEmpty())
        val dirty = requireNotNull(record.dirty)
        assertEquals(kind, dirty.kind)
        assertEquals(edited, dirty.text)
        assertEquals(if (wholeMessage) original else "two milk packs", dirty.quote.text)
        assertEquals(start, dirty.quote.startUtf16)
        assertEquals(start + dirty.quote.text.length, dirty.quote.endUtf16)
        if (wholeMessage) {
            assertEquals(18, original.lines().size)
            assertEquals(18, edited.lines().size)
            assertTrue(original != edited)
        }
    }

    @Test fun wholeMessageMultiPartSaveCreatesOneRevisionAndOneFullRevalidation() {
        val original = "two milk packs\nsugar free tea\nfour apples"
        val revised = "two milk cartons\nsugar free tea\nfour green apples"
        launchHeldContext(original)
        openWholeMessage()
        replaceScopedText(revised)
        val revalidated = armEditorLayoutLatch(revised)
        onView(withId(R.id.groceryIntentScopedSave)).inRoot(isDialog()).perform(scrollTo(), click())
        assertTrue(intentEntered.await(10, TimeUnit.SECONDS))
        assertTrue(intentFinished.await(10, TimeUnit.SECONDS))
        assertTrue("Full revalidation must display the newly committed source", revalidated.await(10, TimeUnit.SECONDS))
        assertEquals(listOf(revised), intentBodies.toList())
        assertEquals(1, intentCalls.get())
        val saved = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original, saved.originalInstruction)
        assertEquals(revised, saved.instruction)
        assertEquals(1, saved.revision)
        assertNull(saved.dirty)
        scenario.recreate()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertEquals("Recreation is not a second explicit Save", 1, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun wholeDirtyBackContinuesAndSameSpanPhraseSwitchRequiresExplicitChoice() {
        val original = "two milk packs, sugar free tea, four apples"
        val dirty = "two milk cartons, sugar free tea, four apples"
        launchHeldContext(original, quoteText = original)
        openWholeMessage()
        replaceScopedText(dirty)
        pressBack()
        val checkpoint = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original, checkpoint.instruction)
        assertEquals(0, checkpoint.revision)
        assertEquals(dirty, checkpoint.dirty?.text)
        assertEquals(GroceryIntentEditKind.WHOLE_MESSAGE, checkpoint.dirty?.kind)
        onView(withId(R.id.groceryIntentScopedWholeMessage)).inRoot(isDialog())
            .check(matches(withText("Continue editing your message"))).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(dirty)))
        // The phrase and whole-message quote bounds are identical; kind still requires a choice.
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withText("Continue editing")).inRoot(isDialog()).perform(click())
        onView(withId(R.id.groceryIntentScopedEditorHeading)).inRoot(isDialog()).check(matches(withText("Change your message")))
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(dirty)))
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withText("Discard")).inRoot(isDialog()).perform(click())
        onView(withId(R.id.groceryIntentScopedEditorHeading)).inRoot(isDialog()).check(matches(withText("Change your words")))
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(original)))
        val saved = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original, saved.instruction)
        assertEquals(0, saved.revision)
        assertNull(saved.dirty)
        assertEquals(0, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun wholeLargeRemovalKeepEditingAndDirtyCancelKeepThenDiscardPreserveSource() {
        val original = "two milk packs, sugar free tea, four apples"
        launchHeldContext(original)
        openWholeMessage()
        replaceScopedText("milk")
        onView(withId(R.id.groceryIntentScopedSave)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withText("This removes most of your message. Save anyway?")).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText("Keep editing")).inRoot(isDialog()).perform(click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText("milk")))
        onView(withId(R.id.groceryIntentScopedCancel)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withText("Discard your changes? Your message stays as it was.")).inRoot(isDialog()).check(matches(isDisplayed()))
        onView(withText("Keep editing")).inRoot(isDialog()).perform(click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText("milk")))
        onView(withId(R.id.groceryIntentScopedCancel)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withText("Discard")).inRoot(isDialog()).perform(click())
        onView(withId(R.id.groceryIntentScopedEditor)).check(doesNotExist())
        val saved = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original, saved.originalInstruction)
        assertEquals(original, saved.instruction)
        assertEquals(0, saved.revision)
        assertNull(saved.dirty)
        assertEquals(0, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun wholeLargeRemovalExplicitSaveCommitsOnlyAfterConfirmation() {
        if (GroceryIntentPreferences.isInterpretedTestAudience())
            assertTrue(GroceryIntentPreferences.setInterpretedDevelopmentMode(context, GroceryIntentPreferences.Mode.GEMINI))
        val original = "two milk packs, sugar free tea, four apples"
        val replacement = "milk"
        launchHeldContext(original)
        openWholeMessage()
        replaceScopedText(replacement)
        onView(withId(R.id.groceryIntentScopedSave)).inRoot(isDialog()).perform(scrollTo(), click())
        assertEquals("The removal warning is not an implicit commit", 0, requireNotNull(SwiggyDraftStore(context).loadRecovery()).revision)
        assertEquals(0, intentCalls.get())
        val revalidated = armEditorLayoutLatch(replacement)
        onView(withText("Save")).inRoot(isDialog()).perform(click())
        assertTrue(intentEntered.await(10, TimeUnit.SECONDS))
        assertTrue(intentFinished.await(10, TimeUnit.SECONDS))
        assertTrue(revalidated.await(10, TimeUnit.SECONDS))
        val saved = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original, saved.originalInstruction)
        assertEquals(replacement, saved.instruction)
        assertEquals(1, saved.revision)
        assertNull(saved.dirty)
        assertEquals(listOf(replacement), intentBodies.toList())
        assertEquals(1, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun bundledLegacyWholeCancelReturnsToLegacyAndDoesNotResurrectOnRecreate() {
        val original = "two milk packs, sugar free tea, four apples"
        launchHeldContext(original)
        scenario.onActivity {
            val owner = requireNotNull(coordinator)
            val generation = SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("operationGeneration")
                .apply { isAccessible = true }.getLong(owner)
            // Enter the real bundled legacy renderer, not a test-only implementation.
            SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod("showIntentEditor",
                Long::class.javaPrimitiveType, String::class.java, GroceryIntentProvider::class.java,
                GroceryIntentRecoverySnapshot::class.java, String::class.java, String::class.java,
                Boolean::class.javaPrimitiveType).apply { isAccessible = true }
                .invoke(owner, generation, original, GroceryIntentProvider.GEMINI, null, original, original, true)
        }
        onView(withId(R.id.groceryIntentRecoveryWholeMessage)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditorHeading)).inRoot(isDialog()).check(matches(withText("Change your message")))
        onView(withId(R.id.groceryIntentScopedCancel)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog()).check(matches(withText(original)))
        scenario.recreate()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        // Legacy lifecycle may return to Home after its successful draft checkpoint.
        // It must not resurrect the cancelled whole-message editor in either case.
        onView(withId(R.id.groceryIntentScopedEditor)).check(doesNotExist())
        scenario.onActivity { activity ->
            assertEquals(original, activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
        }
        val saved = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original, saved.instruction)
        assertEquals(0, saved.revision)
        assertNull(saved.dirty)
        assertEquals(0, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun wholeVoiceInsertsAtCursorAndRejectsChangedCursorAndDuplicateCallbacks() {
        val original = "two milk packs\nsugar free tea\nfour apples"
        launchHeldContext(original)
        openWholeMessage()
        var callback: ((String?) -> Unit)? = null
        val cursor = original.indexOf("tea")
        scenario.onActivity {
            requireNotNull(coordinator).onScopedVoiceRequested = { callback = it }
            scopedEditor().setSelection(cursor)
        }
        onView(withId(R.id.groceryIntentScopedVoice)).inRoot(isDialog()).perform(scrollTo(), click())
        val first = requireNotNull(callback)
        val inserted = original.substring(0, cursor) + "green " + original.substring(cursor)
        scenario.onActivity { first("green ") }
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(inserted)))
        scenario.onActivity {
            assertEquals(cursor + "green ".length, scopedEditor().selectionStart)
            first("duplicate")
            assertEquals(inserted, scopedEditor().text.toString())
        }
        onView(withId(R.id.groceryIntentScopedVoice)).inRoot(isDialog()).perform(scrollTo(), click())
        val stale = requireNotNull(callback)
        scenario.onActivity {
            scopedEditor().setSelection(0)
            stale("stale")
            assertEquals(inserted, scopedEditor().text.toString())
        }
        assertEquals(0, intentCalls.get())
        val saved = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original, saved.instruction)
        assertEquals(0, saved.revision)
        assertNoCartOrUnexpectedRequests()
    }

    private fun openWholeMessage() {
        onView(withId(R.id.groceryIntentScopedWholeMessage)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditorHeading)).inRoot(isDialog()).check(matches(withText("Change your message")))
    }

    private fun replaceScopedText(value: String) {
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .perform(scrollTo(), replaceText(value), closeSoftKeyboard())
    }

    /** Called only on the activity thread; the same actual dialog/view owns voice selection. */
    private fun scopedEditor(): EditText {
        val step = SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("stepDialog")
            .apply { isAccessible = true }.get(requireNotNull(coordinator))
        val dialog = step.javaClass.getDeclaredField("dialog").apply { isAccessible = true }.get(step) as Dialog
        return requireNotNull(dialog.window).decorView.findViewById(R.id.groceryIntentScopedEditor)
    }

    @Test fun saveCommitsOnlyTheQuoteThen422ShowsRecoveryWithoutCartOrAutomaticRetry() {
        val original = "two milk packs, sugar free tea, four apples"
        val revised = "two cartons of milk, sugar free tea, four apples"
        launchHeldContext(original)
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .perform(scrollTo(), replaceText("two cartons of milk"))
        val recoveredEditorLaidOut = armEditorLayoutLatch(revised)
        onView(withId(R.id.groceryIntentScopedSave)).inRoot(isDialog()).perform(scrollTo(), click())

        assertTrue("Synthetic intent request was not reached", intentEntered.await(10, TimeUnit.SECONDS))
        assertTrue("Synthetic intent response did not finish", intentFinished.await(10, TimeUnit.SECONDS))
        assertTrue("New recovery editor did not lay out the revalidated wording", recoveredEditorLaidOut.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.originalInstruction)
            assertEquals(revised, saved.instruction)
            assertEquals(1, saved.revision)
            assertNull(saved.dirty)
            assertEquals(revised, SwiggyDraftStore(activity).load())
        }
        assertEquals(listOf(revised), intentBodies.toList())
        assertEquals(1, intentCalls.get())
        onView(withId(R.id.groceryIntentScopedTitle)).inRoot(isDialog())
            .check(matches(withText("Help Beta with your message (1)")))
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(revised)))
        assertNoCartOrUnexpectedRequests()

        // Recreating after the 422 must not repeat validation or jump to a cart action.
        scenario.recreate()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(revised, saved.instruction)
            assertEquals(1, saved.revision)
            assertNull(saved.dirty)
        }
        assertEquals("Saved revision must not retry intent on restore", 1, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    /** Starts the real production flow; no server/intent/issue object is injected into the coordinator. */
    private fun launchRealHintAwaitingResponse(
        original: String, phrase: String?, contract: GroceryIntentContract = GroceryIntentContract.V1,
        staleDigest: Boolean = false, existingLineage: Boolean = true,
    ) {
        assumeTrue("The test build must select the requested contract", GroceryIntentPreferences.contractVersion() == contract)
        firstHintQuote=phrase
        staleFirstHintDigest = staleDigest
        scenario=ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity ->
            activity.findViewById<EditText>(R.id.orderCommandInput).setText(original)
            MainActivity::class.java.getDeclaredMethod("persistGroceryDraft").apply { isAccessible=true }.invoke(activity)
            // Pre-existing durable request lineage, but no dirty edit, just as after returning to a saved request.
            if (existingLineage) requireNotNull(SwiggyDraftStore(activity).openRecovery(original))
            coordinator=MainActivity::class.java.getDeclaredField("swiggyOrderCoordinator").apply { isAccessible=true }
                .get(activity) as SwiggyVoiceOrderCoordinator
            requireNotNull(coordinator).start(original)
        }
        assertTrue("Real V1 HTTP request missing",intentEntered.await(10,TimeUnit.SECONDS))
        assertEquals("Only explicitly negotiated 422s receive the test-server hint",listOf("1"),hintCapabilities.toList())
    }

    private fun launchRealV1AwaitingHint(original: String, phrase: String) =
        launchRealHintAwaitingResponse(original, phrase, GroceryIntentContract.V1)

    @Test fun optedInV1HttpHintEditsOnlyTheExactPhraseThenRechecksFullRevisionOnce() {
        val phrase="two small milk cartons"
        val original="🛒 bread,  $phrase,\nदही and fresh peas"
        val replacement="three 200 ml cartons of milk"
        val revised=original.replace(phrase,replacement)
        launchRealV1AwaitingHint(original,phrase)
        releaseFirstHint.countDown()
        assertTrue(intentFinished.await(10,TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        onView(withId(R.id.groceryIntentScopedWholeMessage)).inRoot(isDialog()).perform(scrollTo()).check(matches(isDisplayed()))
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(),click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(phrase)))
        replaceScopedText(replacement)
        val layout=armEditorLayoutLatch(revised)
        onView(withId(R.id.groceryIntentScopedSave)).inRoot(isDialog()).perform(scrollTo(),click())
        assertTrue(secondIntentEntered.await(10,TimeUnit.SECONDS))
        assertTrue(secondIntentFinished.await(10,TimeUnit.SECONDS))
        assertTrue("Second 422 deliberately has no hint: whole *revised* request remains editable",layout.await(10,TimeUnit.SECONDS))
        val saved=requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original,saved.originalInstruction)
        assertEquals(revised,saved.instruction)
        assertEquals(1,saved.revision)
        assertNull(saved.dirty)
        assertEquals(listOf(original,revised),intentBodies.toList())
        assertEquals(listOf("1","1"),hintCapabilities.toList())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun interpretedHttpHintOpensExistingScopedEditorForFullOriginalRowOnly() {
        assumeTrue("This test requires an interpreted-enabled debug build",
            GroceryIntentPreferences.contractVersion() == GroceryIntentContract.INTERPRETED)
        assertTrue(GroceryIntentPreferences.setInterpretedDevelopmentMode(context, GroceryIntentPreferences.Mode.GEMINI))
        val original = "Kitchen ke liye 2 scrub pads, ek 500 ml floor cleaner, 1 dishwash bar aur 3 kachre ke bags add kar do."
        val firstRow = "Kitchen ke liye 2 scrub pads"
        launchRealHintAwaitingResponse(original, firstRow, GroceryIntentContract.INTERPRETED)
        releaseFirstHint.countDown()
        assertTrue("Negotiated interpreted 422 did not finish", intentFinished.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()

        assertEquals(listOf(original), intentBodies.toList())
        assertEquals(listOf("1"), hintCapabilities.toList())
        onView(withId(R.id.groceryIntentScopedWholeMessage)).inRoot(isDialog()).perform(scrollTo())
            .check(matches(isDisplayed()))
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(firstRow)))
        val saved = requireNotNull(SwiggyDraftStore(context).loadRecovery())
        assertEquals(original, saved.originalInstruction)
        assertEquals(original, saved.instruction)
        assertEquals(original, SwiggyDraftStore(context).load())
        assertNoCartOrUnexpectedRequests()
        assertEquals("Only the single intent request is dispatched", 1, paths.count { it == "POST /swiggy/intent" })
        assertEquals(listOf(GroceryIntentContract.INTERPRETED.requestValue), intentContracts.toList())
    }

    @Test fun interpretedRejectionWithoutHintOpensOriginalForVoiceInsertionWithoutAnotherTap() {
        assumeTrue("Requires interpreted build", GroceryIntentPreferences.contractVersion() == GroceryIntentContract.INTERPRETED)
        assertTrue(GroceryIntentPreferences.setInterpretedDevelopmentMode(context, GroceryIntentPreferences.Mode.GEMINI))
        val original = "two milk cartons, one tea, four apples"
        launchRealHintAwaitingResponse(original, null, GroceryIntentContract.INTERPRETED, existingLineage = false)
        assertTrue("Unhinted 422 did not finish", intentFinished.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        onView(withId(R.id.groceryIntentScopedEditorHeading)).inRoot(isDialog()).check(matches(withText("Change your message")))
        onView(withId(R.id.groceryIntentScopedChoose)).check(doesNotExist())
        val cursor = original.indexOf("tea")
        var heard: ((String?) -> Unit)? = null
        scenario.onActivity {
            assertEquals(original, scopedEditor().text.toString())
            scopedEditor().setSelection(cursor)
            requireNotNull(coordinator).onScopedVoiceRequested = { heard = it }
        }
        onView(withId(R.id.groceryIntentScopedVoice)).inRoot(isDialog()).perform(scrollTo(), click())
        scenario.onActivity { requireNotNull(heard)("green ") }
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .check(matches(withText("two milk cartons, one green tea, four apples")))
        assertEquals(original, SwiggyDraftStore(context).load())
        assertEquals(listOf(original), intentBodies.toList())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun unlocatedContextIssueOffersWholeListNotAnInventedProblemPhrase() {
        val original = "two apples, three cartons of milk"
        launchHeldContext(original, quoteText = null)
        onView(withId(R.id.groceryIntentScopedEditorHeading)).inRoot(isDialog()).check(matches(withText("Change your message")))
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(original)))
        onView(withId(R.id.groceryIntentScopedChoose)).check(doesNotExist())
        assertEquals(0, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun unmigratableUnchangedLegacySourceKeepsItsOriginalEditor() {
        assumeTrue("Requires interpreted build", GroceryIntentPreferences.contractVersion() == GroceryIntentContract.INTERPRETED)
        assertTrue(GroceryIntentPreferences.setInterpretedDevelopmentMode(context, GroceryIntentPreferences.Mode.GEMINI))
        // A legacy composer can retain a control character that structured revisions rightly reject.
        val original = "two milk cartons\u000bthree apples"
        launchRealHintAwaitingResponse(original, null, GroceryIntentContract.INTERPRETED, existingLineage = false)
        assertTrue(intentFinished.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        onView(withId(R.id.groceryIntentRecoveryEditor)).inRoot(isDialog()).check(matches(withText(original)))
        assertEquals(listOf(original), intentBodies.toList())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun lateUnusableInterpretedHintDoesNotReopenAnOlderWholeMessage() {
        assumeTrue("Requires interpreted build", GroceryIntentPreferences.contractVersion() == GroceryIntentContract.INTERPRETED)
        assertTrue(GroceryIntentPreferences.setInterpretedDevelopmentMode(context, GroceryIntentPreferences.Mode.GEMINI))
        val original = "two apples, one bottle of milk"
        launchRealHintAwaitingResponse(original, "two apples", GroceryIntentContract.INTERPRETED, staleDigest = true)
        val store = SwiggyDraftStore(context)
        val before = requireNotNull(store.loadRecovery())
        val dirty = requireNotNull(before.withDirty(GroceryIntentReviewV2Quote("two apples", 0, 10), "three apples"))
        assertTrue(store.compareAndSetRecovery(before, dirty))
        releaseFirstHint.countDown()
        assertTrue(intentFinished.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertEquals(dirty, store.loadRecovery())
        onView(withId(R.id.groceryIntentRecoveryEditor)).check(doesNotExist())
        onView(withId(R.id.groceryIntentScopedEditorHeading)).check(doesNotExist())
        assertEquals(listOf(original), intentBodies.toList())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun staleInterpretedHttpHintFailsClosedToWholeOriginalEditor() {
        assumeTrue("This test requires an interpreted-enabled debug build",
            GroceryIntentPreferences.contractVersion() == GroceryIntentContract.INTERPRETED)
        assertTrue(GroceryIntentPreferences.setInterpretedDevelopmentMode(context, GroceryIntentPreferences.Mode.GEMINI))
        val original = "Kitchen ke liye 2 scrub pads, one soap"
        val claimedRow = "Kitchen ke liye 2 scrub pads"
        launchRealHintAwaitingResponse(original, claimedRow, GroceryIntentContract.INTERPRETED, staleDigest = true)
        releaseFirstHint.countDown()
        assertTrue("Stale-hint 422 did not finish", intentFinished.await(10, TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()

        onView(withId(R.id.groceryIntentScopedEditorHeading)).inRoot(isDialog()).check(matches(withText("Change your message")))
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(original)))
        assertEquals(listOf(original), intentBodies.toList())
        assertEquals(listOf(GroceryIntentContract.INTERPRETED.requestValue), intentContracts.toList())
        assertNoCartOrUnexpectedRequests()
        assertEquals(1, paths.count { it == "POST /swiggy/intent" })
    }

    @Test fun lateV1HttpHintCannotReplaceNewerDirtyBufferAtSameRevision() {
        val original="brown bread, two small milk cartons, fresh peas"
        val phrase="two small milk cartons"
        launchRealV1AwaitingHint(original,phrase)
        val store=SwiggyDraftStore(context)
        val before=requireNotNull(store.loadRecovery())
        val q=GroceryIntentReviewV2Quote("fresh peas",original.indexOf("fresh peas"),original.length)
        val newer=requireNotNull(before.withDirty(q,"two bags of peas"))
        assertTrue(store.compareAndSetRecovery(before,newer))
        releaseFirstHint.countDown()
        assertTrue(intentFinished.await(10,TimeUnit.SECONDS))
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertEquals(newer,store.loadRecovery())
        assertEquals(listOf(original),intentBodies.toList())
        // Remaining on the earlier progress screen or restoring the actual newer buffer is safe;
        // replacing it with this stale hint, or an entire unedited instruction, is not.
        onView(withText("Beta can't follow this yet: '$phrase'")).check(doesNotExist())
        onView(withId(R.id.groceryIntentRecoveryEditor)).check(doesNotExist())
        scenario.onActivity {
            val owner=requireNotNull(coordinator)
            val step=SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("stepDialog").apply { isAccessible=true }.get(owner)
            val dialog=step.javaClass.getDeclaredField("dialog").apply { isAccessible=true }.get(step) as? Dialog
            val editor=dialog?.window?.decorView?.findViewById<EditText>(R.id.groceryIntentScopedEditor)
            if(editor!=null) assertEquals(newer.dirty?.text,editor.text.toString())
        }
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun dirtyBackSurvivesRecreationThenCancelClearsOnlyTheBuffer() {
        val original = "two milk packs, sugar free tea, four apples"
        val edited = "two cartons of milk"
        launchHeldContext(original)
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .perform(scrollTo(), replaceText(edited), closeSoftKeyboard())
        pressBack()
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog())
            .check(matches(withText("Continue editing")))
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.instruction)
            assertEquals(0, saved.revision)
            assertEquals(edited, saved.dirty?.text)
        }

        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(edited)))
        scenario.recreate()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(edited)))
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.originalInstruction)
            assertEquals(original, saved.instruction)
            assertEquals(0, saved.revision)
            assertEquals(edited, saved.dirty?.text)
        }
        onView(withId(R.id.groceryIntentScopedCancel)).inRoot(isDialog()).perform(scrollTo(), click())
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.originalInstruction)
            assertEquals(original, saved.instruction)
            assertEquals(0, saved.revision)
            assertNull(saved.dirty)
            assertEquals(original, SwiggyDraftStore(activity).load())
        }
        assertEquals(0, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun userSavedWhitespaceLineageContinuesExactlyWithoutResettingRevision() {
        val original = "two milk packs, sugar free tea, four apples"
        val exactCurrent = "  two cartons of milk, sugar free tea, four apples  "
        launchHeldContext(original, quoteText = original)
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .perform(scrollTo(), replaceText(exactCurrent), closeSoftKeyboard())
        val recoveredEditorLaidOut = armEditorLayoutLatch(exactCurrent)
        onView(withId(R.id.groceryIntentScopedSave)).inRoot(isDialog()).perform(scrollTo(), click())
        assertTrue("Synthetic scoped-save intent was not reached", intentEntered.await(10, TimeUnit.SECONDS))
        assertTrue("Synthetic scoped-save response did not finish", intentFinished.await(10, TimeUnit.SECONDS))
        assertTrue("Whitespace-preserving recovery editor did not lay out", recoveredEditorLaidOut.await(10, TimeUnit.SECONDS))

        var committedId = ""
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            committedId = saved.requestId
            assertEquals(original, saved.originalInstruction)
            assertEquals(exactCurrent, saved.instruction)
            assertEquals(1, saved.revision)
            assertNull(saved.dirty)
        }
        assertEquals(listOf(exactCurrent), intentBodies.toList())
        scenario.recreate()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertEquals("Restore must not submit automatically", 1, intentCalls.get())
        scenario.onActivity { activity ->
            MainActivity::class.java.getDeclaredMethod("submitOrderInstruction", String::class.java, String::class.java)
                .apply { isAccessible = true }.invoke(activity, exactCurrent, "text")
        }
        assertTrue("Continue did not submit the exact saved whitespace revision", secondIntentEntered.await(10, TimeUnit.SECONDS))
        assertTrue("Continued synthetic intent response did not finish", secondIntentFinished.await(10, TimeUnit.SECONDS))
        assertEquals(listOf(exactCurrent, exactCurrent), intentBodies.toList())
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(committedId, saved.requestId)
            assertEquals(original, saved.originalInstruction)
            assertEquals(exactCurrent, saved.instruction)
            assertEquals(1, saved.revision)
            assertNull(saved.dirty)
        }
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun hostPauseCannotRebaseAnOlderBufferOverANewerDurableBuffer() {
        val original = "two milk packs, sugar free tea, four apples"
        val olderBuffer = "two cartons of milk"
        val newerBuffer = "two packs of oat milk"
        launchHeldContext(original)
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .perform(scrollTo(), replaceText(olderBuffer), closeSoftKeyboard())
        scenario.onActivity { activity ->
            val owner = requireNotNull(coordinator)
            owner.onHostPaused() // Exercise the real lifecycle checkpoint/retention caller.
            val store = SwiggyDraftStore(activity)
            val checkpointed = requireNotNull(store.loadRecovery())
            assertEquals(olderBuffer, checkpointed.dirty?.text)
            val quote = requireNotNull(checkpointed.dirty).quote
            val newer = requireNotNull(checkpointed.withDirty(quote, newerBuffer))
            assertTrue("Could not install the newer same-revision durable buffer", store.compareAndSetRecovery(checkpointed, newer))
            owner.onHostResumed()
        }
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(newerBuffer)))
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.instruction)
            assertEquals(0, saved.revision)
            assertEquals(newerBuffer, saved.dirty?.text)
        }
        onView(withId(R.id.groceryIntentScopedCancel)).inRoot(isDialog()).perform(scrollTo(), click())
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.instruction)
            assertEquals(0, saved.revision)
            assertNull(saved.dirty)
        }
        assertEquals(0, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun unchangedStaleComposerCannotOverwriteANewerCommittedLineage() {
        val original = "two milk packs, sugar free tea, four apples"
        val revised = "two cartons of milk, sugar free tea, four apples"
        launchHeldContext(original)
        var committedId = ""
        scenario.onActivity { activity ->
            val store = SwiggyDraftStore(activity)
            val root = requireNotNull(store.loadRecovery())
            val quote = GroceryIntentReviewV2Quote("two milk packs", 0, "two milk packs".length)
            val dirty = requireNotNull(root.withDirty(quote, "two cartons of milk"))
            assertTrue(store.compareAndSetRecovery(root, dirty))
            val committed = requireNotNull(dirty.commitDirty())
            assertTrue(store.compareAndSetRecovery(dirty, committed))
            committedId = committed.requestId
            assertEquals(original, activity.findViewById<EditText>(R.id.orderCommandInput).text.toString())
            val wrote = MainActivity::class.java.getDeclaredMethod("persistGroceryDraft").apply { isAccessible = true }
                .invoke(activity) as Boolean
            assertFalse("Unchanged stale composer must be rejected", wrote)
            val after = requireNotNull(store.loadRecovery())
            assertEquals(committedId, after.requestId)
            assertEquals(original, after.originalInstruction)
            assertEquals(revised, after.instruction)
            assertEquals(1, after.revision)
            assertNull(after.dirty)
        }
        assertEquals(0, intentCalls.get())
        assertNoCartOrUnexpectedRequests()
    }

    @Test fun modeOffDirtyEditRestoresLocallyAndExplicitSaveUsesStandardMatching() {
        val original = "two milk packs, sugar free tea, four apples"
        val edited = "two cartons of milk"
        val revised = "two cartons of milk, sugar free tea, four apples"
        launchHeldContext(original)
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .perform(scrollTo(), replaceText(edited), closeSoftKeyboard())
        scenario.onActivity { activity ->
            requireNotNull(coordinator).onHostPaused()
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.instruction)
            assertEquals(0, saved.revision)
            assertEquals(edited, saved.dirty?.text)
            GroceryIntentPreferences.setMode(activity, GroceryIntentPreferences.Mode.OFF)
        }

        scenario.recreate()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        assertEquals(GroceryIntentPreferences.Mode.OFF, GroceryIntentPreferences.getMode(context))
        assertEquals(0, intentCalls.get())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog()).check(matches(withText(edited)))
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.instruction)
            assertEquals(0, saved.revision)
            assertEquals(edited, saved.dirty?.text)
        }

        val previousAddressRequests = addressesSeen.get()
        standardAddressThreshold.set(previousAddressRequests + 1)
        onView(withId(R.id.groceryIntentScopedSave)).inRoot(isDialog()).perform(scrollTo(), click())
        assertTrue("Explicit Save did not start standard preparation/address confirmation", standardAddressEntered.await(10, TimeUnit.SECONDS))
        assertEquals(GroceryIntentPreferences.Mode.OFF, GroceryIntentPreferences.getMode(context))
        assertEquals("Mode OFF must not submit to the intent/LLM endpoint", 0, intentCalls.get())
        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.originalInstruction)
            assertEquals(revised, saved.instruction)
            assertEquals(1, saved.revision)
            assertNull(saved.dirty)
            assertEquals(revised, SwiggyDraftStore(activity).load())
        }
        assertTrue("Unexpected requests: $unexpected", unexpected.isEmpty())
        assertFalse("No cart endpoint may run: $paths", paths.any { it.contains("/cart", ignoreCase = true) })
        assertTrue("Only synthetic connection/address/recent-order/intent paths are permitted: $paths", paths.all {
            it in setOf("GET /swiggy/status", "GET /swiggy/addresses", "GET /swiggy/orders", "POST /swiggy/intent")
        })
    }

    @Test fun modeOffReplacementSaveCommitsThenStopsBeforeAddressLookupAndCanRetry() {
        val original = "two milk packs, sugar free tea, four apples"
        val replacement = "replace milk with oat milk"
        val revised = "$replacement, sugar free tea, four apples"
        val reason = "This list includes a product replacement. Standard matching cannot safely preserve which item replaces which, so edit the list or use enhanced understanding. Nothing was added."
        launchHeldContext(original)
        onView(withId(R.id.groceryIntentScopedChoose)).inRoot(isDialog()).perform(scrollTo(), click())
        onView(withId(R.id.groceryIntentScopedEditor)).inRoot(isDialog())
            .perform(scrollTo(), replaceText(replacement), closeSoftKeyboard())
        scenario.onActivity { GroceryIntentPreferences.setMode(it, GroceryIntentPreferences.Mode.OFF) }
        val addressesBeforeSave = addressesSeen.get()
        onView(withId(R.id.groceryIntentScopedSave)).inRoot(isDialog()).perform(scrollTo(), click())

        scenario.onActivity { activity ->
            val saved = requireNotNull(SwiggyDraftStore(activity).loadRecovery())
            assertEquals(original, saved.originalInstruction)
            assertEquals(revised, saved.instruction)
            assertEquals(1, saved.revision)
            assertNull(saved.dirty)
            assertEquals(revised, SwiggyDraftStore(activity).load())
            assertFalse("Rejected standard preparation must leave coordinator inactive", requireNotNull(coordinator).isActive())
        }
        onView(withId(R.id.orderInputStatus)).check(matches(withText(reason)))
        onView(withId(R.id.groceryIntentScopedEditor)).check(doesNotExist())
        assertEquals("Early product-operation guard must run before address lookup", addressesBeforeSave, addressesSeen.get())
        assertEquals("OFF mode must not invoke intent/LLM", 0, intentCalls.get())
        assertFalse("No cart endpoint may run: $paths", paths.any { it.contains("/cart", ignoreCase = true) })

        // A subsequent coordinator start must be accepted and retain the useful rejection reason.
        scenario.onActivity { requireNotNull(coordinator).start(revised) }
        scenario.onActivity { activity ->
            assertFalse("A new request must not be rejected as already working", requireNotNull(coordinator).isActive())
            assertEquals(revised, requireNotNull(SwiggyDraftStore(activity).loadRecovery()).instruction)
        }
        onView(withId(R.id.orderInputStatus)).check(matches(withText(reason)))
        assertEquals(addressesBeforeSave, addressesSeen.get())
        assertEquals(0, intentCalls.get())
        assertTrue("Unexpected synthetic requests: $unexpected", unexpected.isEmpty())
        assertFalse("No cart endpoint may run: $paths", paths.any { it.contains("/cart", ignoreCase = true) })
    }

    private fun launchHeldContext(
        instruction: String,
        quoteText: String? = "two milk packs",
        provider: GroceryIntentProvider = GroceryIntentProvider.GEMINI,
    ) {
        scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity ->
            activity.findViewById<EditText>(R.id.orderCommandInput).setText(instruction)
            MainActivity::class.java.getDeclaredMethod("persistGroceryDraft").apply { isAccessible = true }.invoke(activity)
            coordinator = MainActivity::class.java.getDeclaredField("swiggyOrderCoordinator").apply { isAccessible = true }
                .get(activity) as SwiggyVoiceOrderCoordinator
            val owner = requireNotNull(coordinator)
            val generationField = SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("operationGeneration").apply { isAccessible = true }
            val generation = generationField.getLong(owner)
            SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("running").apply { isAccessible = true }.setBoolean(owner, true)
            val quote = quoteText?.let {
                val start = instruction.indexOf(it)
                GroceryIntentReviewV2Quote(it, start, start + it.length)
            }
            val issue = GroceryIntentContextIssue(GroceryIntentContextIssueKind.UNRESOLVED_CONTEXT, quote)
            SwiggyVoiceOrderCoordinator::class.java.getDeclaredMethod(
                "showContextIssues", Long::class.javaPrimitiveType, String::class.java, List::class.java, GroceryIntentProvider::class.java,
            ).apply { isAccessible = true }.invoke(owner, generation, instruction, listOf(issue), provider)
        }
    }

    private fun armEditorLayoutLatch(expected: String): CountDownLatch {
        val latch = CountDownLatch(1)
        scenario.onActivity {
            val owner = requireNotNull(coordinator)
            val stepDialog = SwiggyVoiceOrderCoordinator::class.java.getDeclaredField("stepDialog")
                .apply { isAccessible = true }.get(owner)
            val dialog = stepDialog.javaClass.getDeclaredField("dialog").apply { isAccessible = true }
                .get(stepDialog) as Dialog
            val decor = requireNotNull(dialog.window).decorView
            val previousEditor = decor.findViewById<EditText>(R.id.groceryIntentScopedEditor)
            val observer = decor.viewTreeObserver
            observer.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    val editor = decor.findViewById<EditText>(R.id.groceryIntentScopedEditor)
                    if (editor != null && editor !== previousEditor && editor.text?.toString() == expected) {
                        latch.countDown()
                        if (observer.isAlive) observer.removeOnGlobalLayoutListener(this)
                    }
                }
            })
        }
        return latch
    }

    private fun assertNoCartOrUnexpectedRequests() {
        assertTrue("Unexpected synthetic requests: $unexpected", unexpected.isEmpty())
        assertFalse("A cart endpoint was requested: $paths", paths.any { it.contains("/cart", ignoreCase = true) })
        assertTrue("A held request must not advance to address-history ranking or matching: $paths", paths.all {
            it in setOf("GET /swiggy/status", "GET /swiggy/addresses", "POST /swiggy/intent")
        })
    }

    private fun installSyntheticClient(client: OkHttpClient) = installClients(
        mapOf("safeRequestClient" to client, "cartMutationClient" to client),
    )

    private fun installClients(clients: Map<String, OkHttpClient>) {
        clients.forEach { (name, client) ->
            SwiggyMcpClient::class.java.getDeclaredField(name).apply { isAccessible = true }.set(SwiggyMcpClient, client)
        }
    }

    private fun isEmulator(): Boolean = Build.FINGERPRINT.startsWith("generic") || Build.FINGERPRINT.startsWith("unknown") ||
        Build.MODEL.contains("Emulator", ignoreCase = true) || Build.MODEL.contains("Android SDK", ignoreCase = true) ||
        Build.HARDWARE in setOf("goldfish", "ranchu", "cutf")

    private companion object {
        const val PROCESS_DEATH_PHASE_ARGUMENT = "betaScopedProcessDeathPhase"
        const val PROCESS_DEATH_MODE_ARGUMENT = "betaScopedProcessDeathMode"
        const val PROCESS_DEATH_KIND_ARGUMENT = "betaScopedProcessDeathEditKind"
        const val PROCESS_DEATH_BASELINE_FILE = "scoped-recovery-process-death-baseline.json"
        const val PROCESS_DEATH_WITNESS_FILE = "scoped-recovery-process-death-witness.json"
        const val PROCESS_DEATH_ARTIFACT_VERSION = 1
        const val PROCESS_DEATH_HOST_TIMEOUT_SECONDS = 120L
    }
}

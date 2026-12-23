package com.example.beta

import android.content.Context
import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SwiggyDraftStoreTest {
    private val recoveryTestDirectories = mutableListOf<File>()

    @Test fun unchangedLegacyEditorCheckpointPreservesLineageAndRejectsStaleText() {
        val (_, store, _) = recoveryStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val source = "synthetic first line"
        assertFalse(store.saveConfirmedComposerEdit(source, source, NOW))
        assertTrue(store.save(source, NOW))
        val base = requireNotNull(store.openRecovery(source, NOW))
        val quote = GroceryIntentReviewV2Quote(source, 0, source.length)
        val dirty = requireNotNull(base.withDirty(quote, "synthetic draft", GroceryIntentEditKind.WHOLE_MESSAGE))
        assertTrue(store.compareAndSetRecovery(base, dirty, NOW))
        assertTrue(store.saveConfirmedComposerEdit(source, source, NOW))
        assertFalse(store.saveConfirmedComposerEdit("obsolete", source, NOW))
        assertFalse(store.saveConfirmedComposerEdit(source, "would drop my draft", NOW))
        assertEquals(dirty, store.loadRecovery(NOW))
    }

    @Test fun wholeMessageKindEncryptedRoundTripAndSameBoundsCas() {
        val (isolated, store, raw) = recoveryStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val text = "milk\napples"
        assertTrue(store.save(text, nowMillis = NOW))
        val base = requireNotNull(store.openRecovery(text, nowMillis = NOW))
        val source = GroceryIntentReviewV2Quote(text, 0, text.length)
        val phrase = requireNotNull(base.withDirty(source, "fresh milk\napples"))
        val whole = requireNotNull(phrase.withDirty(source, phrase.dirty!!.text, GroceryIntentEditKind.WHOLE_MESSAGE))
        assertTrue(store.compareAndSetRecovery(base, phrase, nowMillis = NOW))
        assertEquals(GroceryIntentEditKind.PHRASE, SwiggyDraftStore(isolated).loadRecovery(nowMillis = NOW)!!.dirty!!.kind)
        assertTrue(store.compareAndSetRecovery(phrase, whole, nowMillis = NOW + 1))
        val restarted = SwiggyDraftStore(isolated)
        assertEquals(whole, restarted.loadRecovery(nowMillis = NOW + 1))
        assertEquals(GroceryIntentEditKind.WHOLE_MESSAGE, restarted.loadRecovery(nowMillis = NOW + 1)!!.dirty!!.kind)
        assertFalse(raw.readBytes().containsSequence("WHOLE_MESSAGE".toByteArray()))
        assertFalse(raw.readBytes().containsSequence(whole.dirty!!.text.toByteArray()))
        assertFalse(restarted.compareAndSetRecovery(phrase, phrase, nowMillis = NOW + 1))
        assertEquals(text, restarted.load(nowMillis = NOW + 1))
    }

    @Test fun legacyMissingKindDefaultsPhraseAndUnknownKindFailsClosed() {
        val (_, store, _) = recoveryStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val base = GroceryIntentRecoveryRecord.begin("milk apples")
        val quote = GroceryIntentReviewV2Quote(base.instruction, 0, base.instruction.length)
        val phrase = requireNotNull(base.withDirty(quote, "milk pears"))
        // Only synthetic in-memory payloads; never decrypt or inspect a user's stored record.
        val writer = SwiggyDraftStore::class.java.getDeclaredMethod("writeRecoveryPayload",
            GroceryIntentRecoveryRecord::class.java, java.lang.Long.TYPE).apply { isAccessible = true }
        val reader = SwiggyDraftStore::class.java.getDeclaredMethod("readRecord", ByteArray::class.java)
            .apply { isAccessible = true }
        val legacy = ByteArrayOutputStream().use { buffer ->
            DataOutputStream(buffer).use { out ->
                out.writeInt(2); out.writeLong(NOW); out.writeUTF(phrase.requestId)
                out.writeUTF(phrase.originalInstruction); out.writeUTF(phrase.instruction)
                out.writeInt(phrase.revision); out.writeLong(phrase.mutationGeneration)
                out.writeInt(0); out.writeByte(1); out.writeUTF(quote.text)
                out.writeInt(quote.startUtf16); out.writeInt(quote.endUtf16); out.writeUTF(phrase.dirty!!.text)
            }
            buffer.toByteArray()
        }
        assertArrayEquals(legacy, writer.invoke(store, phrase, NOW) as ByteArray)
        val decoded = reader.invoke(store, legacy)
        val recovery = decoded.javaClass.getDeclaredField("recovery").apply { isAccessible = true }.get(decoded)
            as GroceryIntentRecoveryRecord
        assertEquals(phrase, recovery)
        assertEquals(GroceryIntentEditKind.PHRASE, recovery.dirty!!.kind)
        val unknown = ByteArrayOutputStream().use { buffer ->
            buffer.write(legacy)
            DataOutputStream(buffer).use { it.writeUTF("FUTURE_UNKNOWN_KIND") }
            buffer.toByteArray()
        }
        val failure = runCatching { reader.invoke(store, unknown) }.exceptionOrNull()
        assertTrue(failure is java.lang.reflect.InvocationTargetException && failure.cause is IllegalArgumentException)
    }

    @Test
    fun roundTrip_isEncrypted_and_clear_writes_tombstone() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context, "roundtrip")
        val text = "milk, bread, eggs"

        assertTrue(store.save(text, nowMillis = NOW))
        assertEquals(text, store.load(nowMillis = NOW))

        val raw = rawFile(context, "roundtrip").readBytes()
        assertFalse(raw.containsSequence(text.toByteArray(Charsets.UTF_8)))

        assertTrue(store.save("", nowMillis = NOW + 1))
        assertNull(store.load(nowMillis = NOW + 1))

        assertTrue(store.clear())
        assertNull(store.load(nowMillis = System.currentTimeMillis()))
    }

    @Test
    fun loadIncludingEmpty_distinguishes_tombstone_and_expiry_can_be_disabled() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = SwiggyDraftStore(context, draftFileName("permanent"), expireAfterMillis = null)

        assertTrue(store.save("future permanent text", nowMillis = NOW + TTL + 1))
        assertEquals("future permanent text", store.loadIncludingEmpty(nowMillis = NOW))
        assertEquals("future permanent text", store.loadIncludingEmpty(nowMillis = NOW + TTL * 10))
        assertTrue(store.clear())
        assertEquals("", store.loadIncludingEmpty(nowMillis = System.currentTimeMillis()))
        assertNull(store.load(nowMillis = System.currentTimeMillis()))
    }

    @Test
    fun hasStoredRecord_includes_atomicfile_recovery_artifacts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context, "artifacts")
        val base = rawFile(context, "artifacts")
        assertFalse(store.hasStoredRecord())
        assertTrue(store.save("valid record", nowMillis = NOW))

        File(base.parentFile, "${base.name}.bak").writeBytes(byteArrayOf(1))
        assertTrue(store.hasStoredRecord())
        assertNull(store.loadIncludingEmpty(nowMillis = NOW))
        File(base.parentFile, "${base.name}.bak").delete()
        File(base.parentFile, "${base.name}.new").writeBytes(byteArrayOf(1))
        assertTrue(store.hasStoredRecord())
        assertNull(store.loadIncludingEmpty(nowMillis = NOW))
    }

    @Test
    fun expiry_future_and_corruption_fail_closed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val futureStore = newStore(context, "future")
        val expiredStore = newStore(context, "expired")
        val corruptFile = rawFile(context, "corrupt")

        assertTrue(futureStore.save("future text", nowMillis = NOW + TTL + 1))
        assertNull(futureStore.load(nowMillis = NOW))

        assertTrue(expiredStore.save("old text", nowMillis = NOW - TTL - 1))
        assertNull(expiredStore.load(nowMillis = NOW))

        corruptFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03, 0x04))
        assertNull(SwiggyDraftStore(context, draftFileName("corrupt")).load(nowMillis = NOW))
    }

    @Test
    fun oversize_save_is_rejected_without_truncating_existing_payload() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val store = newStore(context, "oversize")
        val initial = "milk, bread"
        val oversize = buildString {
            repeat(8001) { append('a') }
        }

        assertTrue(store.save(initial, nowMillis = NOW))
        val before = rawFile(context, "oversize").readBytes()

        assertFalse(store.save(oversize, nowMillis = NOW))
        val after = rawFile(context, "oversize").readBytes()

        assertArrayEquals(before, after)
        assertEquals(initial, store.load(nowMillis = NOW))
    }

    @Test
    fun directory_target_returns_false_without_overwriting_gate() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val path = rawFile(context, "directory")
        path.deleteRecursively()
        assertTrue(path.mkdirs() || path.isDirectory)
        File(path, "sentinel.txt").writeText("sentinel")

        val store = newStore(context, "directory")
        assertFalse(store.save("milk", nowMillis = NOW))
        assertTrue(path.isDirectory)
        assertTrue(File(path, "sentinel.txt").exists())
    }

    @Test
    fun oversized_on_disk_file_loads_as_null() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val path = rawFile(context, "oversized-load")
        val bytes = ByteArray(64 * 1024 + 1) { 7 }
        path.writeBytes(bytes)

        assertNull(SwiggyDraftStore(context, draftFileName("oversized-load")).load(nowMillis = NOW))
    }

    @Test
    fun unsafe_basenames_are_rejected() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        try {
            SwiggyDraftStore(context, "../escape")
            throw AssertionError("Expected unsafe basename to be rejected.")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun recoveryMigrationIsExactEncryptedAndRejectsOversizedLegacyWithoutOverwrite() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (isolated, store, raw) = recoveryStore(context)
        val text = "For dinner get 2 rice and milk"
        assertTrue(store.save(text, nowMillis = NOW))
        val legacyBytes = raw.readBytes()
        assertNull(store.loadRecovery(nowMillis = NOW))

        val opened = requireNotNull(store.openRecovery(text, nowMillis = NOW + 1))
        assertEquals(text, opened.originalInstruction)
        assertEquals(text, opened.instruction)
        assertEquals(0, opened.revision)
        assertEquals(0L, opened.mutationGeneration)
        assertNotNullEqual(legacyBytes, raw.readBytes())
        assertFalse(raw.readBytes().containsSequence(text.toByteArray(Charsets.UTF_8)))
        assertEquals(opened, SwiggyDraftStore(isolated).loadRecovery(nowMillis = NOW + 1))
        assertEquals(text, SwiggyDraftStore(isolated).load(nowMillis = NOW + 1))

        val tooLong = "x".repeat(6001)
        assertTrue(store.save(tooLong, nowMillis = NOW + 2)) // Legacy API still accepts this length.
        val beforeFailedMigration = raw.readBytes()
        assertNull(store.openRecovery(tooLong, nowMillis = NOW + 2))
        assertArrayEquals(beforeFailedMigration, raw.readBytes())
        assertEquals(tooLong, store.load(nowMillis = NOW + 2))
    }

    @Test
    fun recoveryDirtyRoundTripAndFullRecordCasRejectWrongLineages() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (isolated, store, raw) = recoveryStore(context)
        val text = "2 rice and milk"
        assertTrue(store.save(text, nowMillis = NOW))
        val base = requireNotNull(store.openRecovery(text, nowMillis = NOW))
        assertTrue("unchanged checkpoint is an idempotent no-op",
            store.compareAndSetRecovery(base, base, nowMillis = NOW))
        val start = text.indexOf("rice")
        val quote = GroceryIntentReviewV2Quote("rice", start, start + 4)
        val dirty = requireNotNull(base.withDirty(quote, "basmati rice"))
        assertTrue(store.compareAndSetRecovery(base, dirty, nowMillis = NOW + 1))
        assertTrue("retry after ambiguous write must be idempotent",
            store.compareAndSetRecovery(base, dirty, nowMillis = NOW + 1))

        val restarted = SwiggyDraftStore(isolated)
        assertEquals(dirty, restarted.loadRecovery(nowMillis = NOW + 1))
        assertEquals(text, restarted.load(nowMillis = NOW + 1)) // Dirty text never becomes committed wording.
        assertFalse(raw.readBytes().containsSequence("basmati rice".toByteArray(Charsets.UTF_8)))

        val wrongId = GroceryIntentRecoveryRecord.begin(text)
        val wrongIdUpdate = requireNotNull(wrongId.withDirty(quote, "brown rice"))
        assertFalse(store.compareAndSetRecovery(wrongId, wrongIdUpdate, nowMillis = NOW + 2))
        assertFalse("no-op must not acknowledge another request",
            store.compareAndSetRecovery(wrongId, wrongId, nowMillis = NOW + 2))
        val wrongRevision = requireNotNull(GroceryIntentRecoveryRecord.restore(
            dirty.requestId, dirty.originalInstruction, dirty.instruction, dirty.revision + 1,
            dirty.mutationGeneration, dirty.changedRanges, dirty.dirty,
        ))
        assertFalse(store.compareAndSetRecovery(wrongRevision, dirty, nowMillis = NOW + 2))
        val wrongText = requireNotNull(GroceryIntentRecoveryRecord.restore(
            dirty.requestId, dirty.originalInstruction, "other current text", dirty.revision,
            dirty.mutationGeneration, emptyList(), null,
        ))
        assertFalse(store.compareAndSetRecovery(wrongText, dirty, nowMillis = NOW + 2))
        assertEquals(dirty, store.loadRecovery(nowMillis = NOW + 2))
    }

    @Test
    fun saveComposerPreservesSameSchemaTwoIncludingDirtyAndResetsChangedTextToSchemaOne() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (_, store, _) = recoveryStore(context)
        val text = "rice and milk"
        assertTrue(store.save(text, nowMillis = NOW))
        val base = requireNotNull(store.openRecovery(text, nowMillis = NOW))
        val source = GroceryIntentReviewV2Quote("rice", 0, 4)
        val pending = requireNotNull(base.withDirty(source, ""))
        assertTrue(store.compareAndSetRecovery(base, pending, nowMillis = NOW + 1))

        assertTrue(store.saveComposer(text, nowMillis = NOW + 2))
        assertEquals(pending, store.loadRecovery(nowMillis = NOW + 2))
        assertTrue(store.saveComposer("oats and milk", nowMillis = NOW + 3))
        assertNull(store.loadRecovery(nowMillis = NOW + 3))
        assertEquals("oats and milk", store.load(nowMillis = NOW + 3))
        val fresh = requireNotNull(store.openRecovery("oats and milk", nowMillis = NOW + 3))
        assertNotEquals(base.requestId, fresh.requestId)
        assertEquals(0, fresh.revision)
        assertEquals(0L, fresh.mutationGeneration)
    }

    @Test
    fun recoveryCommitIsPersistedAndWrongCurrentSnapshotCannotOpen() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (isolated, store, _) = recoveryStore(context)
        val text = "2 rice and milk"
        assertTrue(store.save(text, nowMillis = NOW))
        val base = requireNotNull(store.openRecovery(text, nowMillis = NOW))
        val quote = GroceryIntentReviewV2Quote("rice", 2, 6)
        val edit = requireNotNull(base.withDirty(quote, "basmati rice"))
        val committed = requireNotNull(edit.commitDirty())
        assertTrue(store.compareAndSetRecovery(base, edit, nowMillis = NOW + 1))
        assertTrue(store.compareAndSetRecovery(edit, committed, nowMillis = NOW + 2))
        assertNull(store.openRecovery(text, nowMillis = NOW + 2))
        assertEquals("2 basmati rice and milk", SwiggyDraftStore(isolated).load(nowMillis = NOW + 2))
        assertEquals(committed, SwiggyDraftStore(isolated).loadRecovery(nowMillis = NOW + 2))
    }

    @Test
    fun mainDraftAtomicNewUsesCommittedBaseAndBackupRestoresSchemaTwoDirtyRecord() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (isolated, store, raw) = recoveryStore(context)
        val text = "2 rice and milk"
        assertTrue(store.save(text, nowMillis = NOW))
        val base = requireNotNull(store.openRecovery(text, nowMillis = NOW))
        val quote = GroceryIntentReviewV2Quote("rice", 2, 6)
        val dirty = requireNotNull(base.withDirty(quote, "basmati rice"))
        assertTrue(store.compareAndSetRecovery(base, dirty, nowMillis = NOW + 1))

        File(raw.parentFile, "${raw.name}.new").writeBytes(byteArrayOf(0x01, 0x02, 0x03))
        assertEquals(text, SwiggyDraftStore(isolated).load(nowMillis = NOW + 1))
        assertEquals(dirty, SwiggyDraftStore(isolated).loadRecovery(nowMillis = NOW + 1))

        val backup = File(raw.parentFile, "${raw.name}.bak")
        assertTrue(raw.renameTo(backup))
        assertFalse(raw.exists())
        File(raw.parentFile, "${raw.name}.new").delete()
        assertEquals(text, SwiggyDraftStore(isolated).load(nowMillis = NOW + 1))
        assertEquals(dirty, SwiggyDraftStore(isolated).loadRecovery(nowMillis = NOW + 1))
        assertTrue("AtomicFile should restore its valid backup", raw.exists())
        assertFalse(backup.exists())
    }

    @Test
    fun mainDraftAtomicRecoveryRejectsCorruptAndOversizedBackupArtifacts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val (isolated, store, raw) = recoveryStore(context)
        val backup = File(raw.parentFile, "${raw.name}.bak")

        backup.writeBytes(byteArrayOf(0x01, 0x02, 0x03))
        assertNull(store.load(nowMillis = NOW))

        backup.delete()
        backup.writeBytes(ByteArray(256 * 1024 + 1) { 0x7f })
        assertNull(SwiggyDraftStore(isolated).load(nowMillis = NOW))
    }

    @After
    fun cleanUpSyntheticArtifacts() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        listOf("roundtrip", "future", "expired", "corrupt", "oversize", "directory", "oversized-load", "permanent", "artifacts")
            .map { rawFile(context, it) }
            .forEach { file ->
                if (file.isDirectory) {
                    file.deleteRecursively()
                } else {
                    file.delete()
                }
                File(file.parentFile, "${file.name}.new").delete()
                File(file.parentFile, "${file.name}.bak").delete()
            }
        recoveryTestDirectories.forEach { it.deleteRecursively() }
    }

    private fun newStore(context: Context, suffix: String): SwiggyDraftStore {
        return SwiggyDraftStore(context, draftFileName(suffix))
    }

    private fun recoveryStore(context: Context): Triple<Context, SwiggyDraftStore, File> {
        val directory = File(context.cacheDir, "recovery-${UUID.randomUUID()}").apply {
            check(mkdirs() || isDirectory)
        }
        recoveryTestDirectories += directory
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = directory
        }
        val raw = File(directory, "swiggy-draft-v1.bin")
        return Triple(isolated, SwiggyDraftStore(isolated), raw)
    }

    private fun assertNotNullEqual(before: ByteArray, after: ByteArray) {
        assertFalse(before.contentEquals(after))
    }

    private fun rawFile(context: Context, suffix: String): File {
        return File(context.noBackupFilesDir, draftFileName(suffix))
    }

    private fun draftFileName(suffix: String): String {
        return "test-swiggy-draft-$suffix.bin"
    }

    private fun ByteArray.containsSequence(sequence: ByteArray): Boolean {
        if (sequence.isEmpty() || sequence.size > size) return false
        for (start in 0..(size - sequence.size)) {
            var matched = true
            for (index in sequence.indices) {
                if (this[start + index] != sequence[index]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
        }
        return false
    }

    private companion object {
        const val NOW = 1_700_000_000_000L
        const val TTL = 24L * 60L * 60L * 1000L
    }
}

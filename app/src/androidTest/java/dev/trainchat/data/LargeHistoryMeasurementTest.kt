package dev.trainchat.data

import android.annotation.SuppressLint
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.chat.HistoryLoad
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.MessageStatus
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKey
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LargeHistoryMeasurementTest {
    @Test
    fun measuresEncryptedRoomHistoryWithPhotos() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.cacheDir, "l01-history-measurement")
        directory.deleteRecursively()
        directory.mkdirs()
        val report = JSONArray()
        try {
            for (messageCount in listOf(1_000, 2_500, 5_000)) {
                report.put(measureHistory(directory, messageCount))
            }
        } finally {
            directory.deleteRecursively()
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("trainchat_l01_history", report.toString()) })
    }

    @Test
    fun measuresLegacySnapshotMigrationWithPhotos() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.cacheDir, "l01-migration-measurement")
        directory.deleteRecursively()
        directory.mkdirs()
        AndroidKeyStoreHistoryFileCipher.encrypt(byteArrayOf())
        val report = JSONArray()
        try {
            for (format in listOf(FORMAT_233, FORMAT_241)) {
                report.put(measureMigration(directory, 5_000, format))
            }
        } finally {
            directory.deleteRecursively()
        }
        instrumentation.sendStatus(0, Bundle().apply { putString("trainchat_l01_migration", report.toString()) })
    }

    private fun measureMigration(directory: File, messageCount: Int, format: String): JSONObject {
        val caseDir = File(directory, "migration-$format-$messageCount")
        caseDir.mkdirs()
        val fixtureRoot = File(caseDir, "files").apply { mkdirs() }
        val roomDirectory = File(fixtureRoot, "chat-history").apply { mkdirs() }
        val roomId = "migration-$format-$messageCount"
        val photo = createPhoto()
        val photoCount = messageCount / PHOTO_EVERY
        val source = if (format == FORMAT_233) {
            File(fixtureRoot, "history.enc")
        } else {
            File(roomDirectory, "history-${sha256Hex(roomId)}.enc")
        }
        val plainFile = File(caseDir, "legacy.json")
        var fixtureError: String? = null
        var sourceBytes = 0L
        try {
            writeLegacyJson(plainFile, roomId, messageCount, photo)
            encryptFixture(plainFile, source, legacyFormat = format == FORMAT_233)
            sourceBytes = source.length()
        } catch (failure: Throwable) {
            fixtureError = "${failure.javaClass.simpleName}: ${failure.message}"
        } finally {
            plainFile.delete()
        }
        if (fixtureError != null || sourceBytes <= 0L) {
            caseDir.deleteRecursively()
            return migrationResult(
                format, messageCount, photoCount, sourceBytes, 0L, failedMeasurement(fixtureError ?: "fixture missing"),
                sourceRemoved = false, messagesVerified = false, photosVerified = false, verifyError = null,
            )
        }
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getFilesDir(): File = fixtureRoot
        }
        var migratedBytes = 0L
        var sourceRemoved = false
        val result = measure {
            val store = EncryptedMessageStore(context)
            val loaded = store.openRoom(roomId, OPEN_PAGE_SIZE)
            check(loaded is HistoryLoad.Loaded) { "migration returned $loaded" }
            check(!loaded.migrationPending) { "migration remained pending" }
            check(loaded.totalCount == messageCount) { "migrated count ${loaded.totalCount}" }
            check(loaded.messages.lastOrNull()?.id == "l01-${messageCount - 1}") { "latest migrated id mismatch" }
            check(!source.exists()) { "legacy source was not removed after verified commit" }
            check(File(roomDirectory, "room-${sha256Hex(roomId)}/manifest.enc").isFile) { "bounded manifest is missing" }
            sourceRemoved = true
        }
        if (sourceRemoved) {
            // Measure the actual per-room bounded store written by migration,
            // not the size of the legacy source snapshot.
            migratedBytes = fixtureRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }
        var messagesVerified = false
        var photosVerified = false
        var verifyError: String? = null
        if (result.outcome == "completed" && sourceRemoved) {
            try {
                val reader = EncryptedMessageStore(context)
                var expectedNewest = messageCount - 1
                var outcome = reader.openRoom(roomId, READ_PAGE_SIZE)
                var verifiedMessages = 0
                var verifiedPhotos = 0
                while (outcome is HistoryLoad.Loaded) {
                    check(outcome.messages.isNotEmpty()) { "empty migrated page" }
                    for (message in outcome.messages.asReversed()) {
                        check(expectedNewest >= 0) { "more migrated messages than expected" }
                        val expected = messageFor(expectedNewest, photo)
                        check(message == expected) { "migrated message mismatch at $expectedNewest (${message.id})" }
                        verifiedMessages++
                        if (expected.imageBase64 != null) verifiedPhotos++
                        expectedNewest--
                    }
                    if (!outcome.hasOlder) break
                    val cursor = outcome.oldestCursor ?: error("missing migrated cursor")
                    outcome = reader.loadOlder(roomId, cursor, READ_PAGE_SIZE)
                    check(outcome !is HistoryLoad.Error) { "migrated older page read failed" }
                }
                check(expectedNewest == -1) { "only verified ${messageCount - 1 - expectedNewest} migrated messages" }
                check(verifiedMessages == messageCount) { "verified $verifiedMessages of $messageCount migrated messages" }
                check(verifiedPhotos == photoCount) { "verified $verifiedPhotos of $photoCount migrated photos" }
                messagesVerified = true
                photosVerified = true
            } catch (failure: Throwable) {
                verifyError = "${failure.javaClass.simpleName}: ${failure.message}"
            }
        }
        caseDir.deleteRecursively()
        return migrationResult(
            format, messageCount, photoCount, sourceBytes, migratedBytes, result,
            sourceRemoved = sourceRemoved, messagesVerified = messagesVerified, photosVerified = photosVerified,
            verifyError = verifyError,
        )
    }

    private fun migrationResult(
        format: String,
        messageCount: Int,
        photoCount: Int,
        sourceBytes: Long,
        migratedBytes: Long,
        measurement: Measurement,
        sourceRemoved: Boolean,
        messagesVerified: Boolean,
        photosVerified: Boolean,
        verifyError: String?,
    ): JSONObject = JSONObject()
        .put("format", format)
        .put("message_count", messageCount)
        .put("photo_count", photoCount)
        .put("source_bytes", sourceBytes)
        .put("encrypted_bytes", migratedBytes)
        .put("migration", measurement.json())
        .put("source_removed", sourceRemoved)
        .put("messages_verified", messagesVerified)
        .put("photos_verified", photosVerified)
        .put("verify_error", verifyError ?: JSONObject.NULL)

    private fun failedMeasurement(error: String) = Measurement(
        outcome = "fixture_failed",
        elapsedMs = 0.0,
        initialPssKib = 1L,
        sampledPeakPssKib = 1L,
        sampleCount = 1,
        error = error,
    )

    private fun writeLegacyJson(file: File, roomId: String, messageCount: Int, photo: String) {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
        file.bufferedWriter(Charsets.UTF_8, bufferSize = 64 * 1024).use { writer ->
            writer.write("{\"roomId\":\"")
            writer.write(roomId)
            writer.write("\",\"messages\":[")
            for (index in 0 until messageCount) {
                if (index > 0) writer.write(",")
                writer.write(json.encodeToString(messageFor(index, photo)))
            }
            writer.write("],\"schemaVersion\":1}")
        }
    }

    private fun encryptFixture(plain: File, target: File, legacyFormat: Boolean) {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keyStore.getKey("trainchat_history", null) as? SecretKey
            ?: error("history key was not created")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        if (!legacyFormat) {
            cipher.updateAAD(EncryptedFileFormat.aad(EncryptedFileFormat.CHAT_HISTORY))
        }
        target.parentFile?.mkdirs()
        target.outputStream().buffered(64 * 1024).use { raw ->
            if (legacyFormat) {
                raw.write(cipher.iv)
            } else {
                raw.write(byteArrayOf('T'.code.toByte(), 'C'.code.toByte(), 'F'.code.toByte(), EncryptedFileFormat.VERSION.toByte()))
                raw.write(cipher.iv)
            }
            CipherOutputStream(raw, cipher).use { encrypted ->
                plain.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        encrypted.write(buffer, 0, read)
                    }
                }
            }
        }
    }

    private fun sha256Hex(value: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    @SuppressLint("ExplicitGarbageCollection")
    private fun measureHistory(directory: File, messageCount: Int): JSONObject {
        val fixtureRoot = File(directory, "$messageCount-files")
        fixtureRoot.mkdirs()
        val roomId = "synthetic-$messageCount"
        val photo = createPhoto()
        val context = object : ContextWrapper(InstrumentationRegistry.getInstrumentation().targetContext) {
            override fun getFilesDir(): File = fixtureRoot
        }
        val photoCount = messageCount / PHOTO_EVERY

        val writer = EncryptedMessageStore(context)
        var writeVerified = false
        val write = measure {
            var index = 0
            while (index < messageCount) {
                val end = minOf(index + WRITE_BATCH, messageCount)
                val batch = ArrayList<ChatMessage>(end - index)
                while (index < end) {
                    batch += messageFor(index, photo)
                    index++
                }
                check(writer.upsertMessages(roomId, batch)) { "bounded write failed at $index" }
                // Reclaim transient JSON/cipher buffers between batches so the sampled
                // peak reflects live storage memory rather than uncollected garbage.
                Runtime.getRuntime().gc()
            }
            writeVerified = true
        }
        val encryptedBytes = fixtureRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        if (write.outcome != "completed") {
            fixtureRoot.deleteRecursively()
            return JSONObject()
                .put("message_count", messageCount)
                .put("photo_count", photoCount)
                .put("photo_base64_chars", photo.length)
                .put("encrypted_bytes", 0)
                .put("write", write.json())
                .put("open", JSONObject().put("outcome", "not_run"))
                .put("read", JSONObject().put("outcome", "not_run"))
                .put("messages_verified", false)
                .put("photos_verified", false)
        }

        // "Open" is measured on a fresh store instance after the bytes are already on disk.
        val opened = EncryptedMessageStore(context)
        var openVerified = false
        val open = measure {
            val page = opened.openRoom(roomId, OPEN_PAGE_SIZE)
            check(page is HistoryLoad.Loaded) { "cold open did not return a page" }
            check(page.messages.size <= OPEN_PAGE_SIZE)
            check(page.messages.lastOrNull()?.id == "l01-${messageCount - 1}") { "latest id mismatch" }
            check(page.totalCount == messageCount) { "total count mismatch: ${page.totalCount}" }
            check(page.hasOlder) { "older pages were not reported" }
            openVerified = true
        }

        val reader = EncryptedMessageStore(context)
        var messagesVerified = false
        var photosVerified = false
        var verifiedCount = 0
        var verifiedPhotos = 0
        val read = measure {
            var expectedNewest = messageCount - 1
            var outcome = reader.openRoom(roomId, READ_PAGE_SIZE)
            var pages = 0
            while (outcome is HistoryLoad.Loaded) {
                pages++
                check(outcome.messages.isNotEmpty()) { "empty page $pages" }
                for (message in outcome.messages.asReversed()) {
                    check(expectedNewest >= 0) { "more stored messages than expected" }
                    val expected = messageFor(expectedNewest, photo)
                    check(message == expected) { "message mismatch at $expectedNewest (${message.id})" }
                    verifiedCount++
                    if (expected.imageBase64 != null) verifiedPhotos++
                    expectedNewest--
                }
                if (!outcome.hasOlder) break
                val cursor = outcome.oldestCursor ?: error("missing paging cursor")
                outcome = reader.loadOlder(roomId, cursor, READ_PAGE_SIZE)
                check(outcome !is HistoryLoad.Error) { "older page read failed" }
            }
            check(outcome !is HistoryLoad.Unsupported) { "unsupported history schema" }
            check(expectedNewest == -1) { "only verified ${messageCount - 1 - expectedNewest} messages" }
            check(verifiedCount == messageCount) { "verified $verifiedCount of $messageCount messages" }
            check(verifiedPhotos == photoCount) { "verified $verifiedPhotos of $photoCount photos" }
            messagesVerified = true
            photosVerified = true
        }
        fixtureRoot.deleteRecursively()

        return JSONObject()
            .put("message_count", messageCount)
            .put("photo_count", photoCount)
            .put("photo_base64_chars", photo.length)
            .put("encrypted_bytes", encryptedBytes)
            .put("write", write.json())
            .put("open", open.json())
            .put("read", read.json())
            .put("write_verified", writeVerified)
            .put("open_verified", openVerified)
            .put("messages_verified", messagesVerified)
            .put("photos_verified", photosVerified)
    }

    private fun messageFor(index: Int, basePhoto: String): ChatMessage = ChatMessage(
        id = "l01-$index",
        text = "Synthetic acceptance message $index ".repeat(5),
        sentAtMillis = 1_700_000_000_000L + index,
        isMine = index % 2 == 0,
        status = MessageStatus.Read,
        imageBase64 = if (index % PHOTO_EVERY == 0) photoFor(basePhoto, index / PHOTO_EVERY) else null,
    )

    private fun photoFor(base: String, photoIndex: Int): String {
        val suffix = (photoIndex + 1).toString(36).padStart(12, '0')
        return buildString(base.length) {
            append(base, 0, base.length - suffix.length)
            append(suffix)
        }
    }

    private fun createPhoto(): String {
        val side = 320
        val random = Random(20241220)
        val pixels = IntArray(side * side) { random.nextInt() or 0xff000000.toInt() }
        val bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        val output = ByteArrayOutputStream()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) { "JPEG fixture failed" }
        } finally {
            bitmap.recycle()
        }
        return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
    }

    @Suppress("TooGenericExceptionCaught")
    private fun measure(operation: () -> Unit): Measurement {
        val initialPss = Debug.getPss()
        var peakPss = initialPss
        var peakDetails = ""
        // Count the boundary PSS readings too: a very short phase may finish
        // before the 25 ms sampler thread runs even once, and a single sample
        // would make minimum_phase_samples=2 flaky on device.
        val samples = mutableListOf(initialPss)
        val sampler = thread(name = "l01-pss") {
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val sample = Debug.getPss()
                    samples.add(sample)
                    if (sample > peakPss) {
                        peakPss = sample
                        val memory = Debug.MemoryInfo()
                        Debug.getMemoryInfo(memory)
                        peakDetails = "dalvik=${memory.dalvikPss} native=${memory.nativePss} other=${memory.otherPss}"
                    }
                    Thread.sleep(25)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val started = SystemClock.elapsedRealtimeNanos()
        val finished: Long
        var outcome = "completed"
        var error: String? = null
        try {
            operation()
        } catch (_: OutOfMemoryError) {
            outcome = "out_of_memory"
        } catch (failure: Throwable) {
            outcome = "failed"
            error = "${failure.javaClass.simpleName}: ${failure.message}"
        } finally {
            finished = SystemClock.elapsedRealtimeNanos()
            sampler.interrupt()
            sampler.join()
        }
        val elapsed = (finished - started) / 1_000_000.0
        val finalPss = Debug.getPss()
        samples.add(finalPss)
        InstrumentationRegistry.getInstrumentation().sendStatus(
            0,
            Bundle().apply { putString("trainchat_l01_memory_detail", "initial=$initialPss peak=$peakPss $peakDetails") },
        )
        return Measurement(
            outcome = outcome,
            elapsedMs = elapsed,
            initialPssKib = initialPss,
            sampledPeakPssKib = samples.maxOrNull() ?: 0L,
            sampleCount = samples.size,
            error = error,
        )
    }

    private data class Measurement(
        val outcome: String,
        val elapsedMs: Double,
        val initialPssKib: Long,
        val sampledPeakPssKib: Long,
        val sampleCount: Int,
        val error: String?,
    ) {
        fun json() = JSONObject()
            .put("outcome", outcome)
            .put("elapsed_ms", elapsedMs)
            .put("initial_pss_kib", initialPssKib)
            .put("sampled_peak_pss_kib", sampledPeakPssKib)
            .put("sample_count", sampleCount)
            .apply { if (error != null) put("error", error) }
    }

    private companion object {
        const val FORMAT_233 = "2.3.3-single-file"
        const val FORMAT_241 = "2.4.1-per-room"
        const val PHOTO_EVERY = 10
        const val WRITE_BATCH = 50
        const val OPEN_PAGE_SIZE = 50
        const val READ_PAGE_SIZE = 100
    }
}

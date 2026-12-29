package dev.trainchat.data

import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiscardedMessageStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `legacy aggregate is readable and new tombstones use individual artifacts`() {
        val directory = folder.newFolder("history")
        val cipher = RecordingCipher()
        val room = "room-a"
        val legacy = File(directory, "discarded-${digest(room)}.enc")
        legacy.writeBytes(
            cipher.encryptArtifact(
                legacy.name,
                Json.encodeToString(DiscardedMessages(room, setOf("old"))).toByteArray(Charsets.UTF_8),
            ),
        )

        val store = DiscardedMessageStore(directory, cipher)
        assertEquals(true, store.contains(room, "old"))
        assertTrue(store.remember(room, listOf("old", "new")))
        assertEquals(true, DiscardedMessageStore(directory, cipher).contains(room, "new"))

        assertTrue(File(directory, "discarded-${digest(room)}-${digest("new")}.enc").isFile)
        assertTrue("legacy artifact stays intact for compatibility", legacy.isFile)
        assertTrue(store.clearBeforeKeyReset { it.listFiles() })
        assertEquals(emptyList<File>(), directory.listFiles()?.toList())
    }

    @Test
    fun `bulk markers survive interrupted write and retry without rewriting existing ids`() {
        val directory = folder.newFolder("bulk")
        val delegate = RecordingCipher()
        var calls = 0
        val cipher = object : HistoryFileCipher by delegate {
            override fun encryptArtifact(path: String, plain: ByteArray): ByteArray {
                if (++calls == 101) throw java.io.IOException("storage full")
                return delegate.encryptArtifact(path, plain)
            }
        }
        val ids = List(1000) { "bulk-$it" }
        val before = directory.usableSpace
        val start = System.nanoTime()
        val failure = runCatching { DiscardedMessageStore(directory, cipher).remember("room", ids) }
        assertTrue(failure.exceptionOrNull() is java.io.IOException)
        assertEquals(100, directory.listFiles()!!.size)
        assertTrue(DiscardedMessageStore(directory, cipher).remember("room", ids))
        val files = directory.listFiles()!!
        val elapsed = (System.nanoTime() - start) / 1_000_000
        val bytes = files.sumOf { it.length() }
        println("Bulk markers: files=0->${files.size} bytes=$bytes free=$before->${directory.usableSpace} ms=$elapsed")
        assertEquals(ids.size, files.size)
        assertEquals(1001, calls)
        val reopened = DiscardedMessageStore(directory, cipher)
        assertTrue(ids.all { reopened.contains("room", it) == true })
    }

    @Test
    fun `many single deletes write only the new marker instead of a growing aggregate`() {
        val directory = folder.newFolder("history")
        val cipher = RecordingCipher()
        val store = DiscardedMessageStore(directory, cipher)

        repeat(96) { index -> assertTrue(store.remember("room-a", listOf("m$index"))) }

        assertEquals(96, cipher.artifactPlainSizes.size)
        assertTrue(cipher.artifactPlainSizes.sum() < 96 * 160)
        assertFalse(File(directory, "discarded-${digest("room-a")}.enc").exists())
        assertEquals(96, directory.listFiles().orEmpty().count { it.name.endsWith(".enc") })
    }

    @Test
    fun `repeated delete is idempotent and tombstones are isolated by room`() {
        val directory = folder.newFolder("history")
        val cipher = RecordingCipher()
        val store = DiscardedMessageStore(directory, cipher)

        assertTrue(store.remember("room-a", emptyList()))
        assertTrue(store.remember("room-a", listOf("message", "message")))
        assertTrue(store.remember("room-a", listOf("message")))
        assertEquals(1, cipher.artifactPlainSizes.size)
        assertEquals(false, store.contains("room-b", "message"))
        assertFalse(store.clearBeforeKeyReset { null })
        assertEquals(true, store.contains("room-a", "message"))
    }

    @Test
    fun `marker directory may be missing but cannot be a regular file`() {
        val cipher = RecordingCipher()
        val missing = File(folder.root, "missing")
        assertTrue(DiscardedMessageStore(missing, cipher).clearBeforeKeyReset { null })
        val file = folder.newFile("file")
        assertFalse(DiscardedMessageStore(file, cipher).remember("room-a", listOf("message")))
    }

    @Test
    fun `unreadable markers report an unknown deletion state`() {
        val directory = folder.newFolder("history")
        val cipher = RecordingCipher()
        val store = DiscardedMessageStore(directory, cipher)
        assertTrue(store.remember("room-a", listOf("message")))
        val marker = directory.listFiles().orEmpty().single()

        marker.writeBytes(cipher.encryptArtifact(marker.name, "{}".toByteArray()))
        assertEquals(null, store.contains("room-a", "message"))
        marker.writeBytes(
            cipher.encryptArtifact(marker.name, """{"roomId":"room-b","id":"message"}""".toByteArray()),
        )
        assertEquals(null, store.contains("room-a", "message"))
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    private class RecordingCipher : HistoryFileCipher {
        val artifactPlainSizes = mutableListOf<Int>()

        override fun encrypt(plain: ByteArray): ByteArray = plain

        override fun decrypt(bytes: ByteArray): ByteArray = bytes

        override fun encryptArtifact(path: String, plain: ByteArray): ByteArray {
            artifactPlainSizes += plain.size
            val marker = path.hashCode().toByte()
            return byteArrayOf(marker) + plain
        }

        override fun decryptArtifact(path: String, bytes: ByteArray): ByteArray {
            require(bytes.firstOrNull() == path.hashCode().toByte())
            return bytes.copyOfRange(1, bytes.size)
        }

        override fun resetKey() = Unit
    }
}

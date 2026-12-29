package dev.trainchat.data

import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AtomicFileWriterTest {

    @Test
    fun `rename and delete sync their parent directory`() {
        val directory = Files.createTempDirectory("atomic-writer").toFile()
        try {
            val target = directory.resolve("history.enc")
            val synced = mutableListOf<java.io.File>()
            val writer = AtomicFileWriter(syncDirectory = synced::add)

            assertTrue(writer.writeAtomic(target, byteArrayOf(1, 2, 3)))
            assertEquals(listOf(directory), synced)

            assertTrue(writer.clear(target))
            assertEquals(listOf(directory, directory), synced)
            assertFalse(target.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `directory sync failure does not report completed rename or delete as failed`() {
        val directory = Files.createTempDirectory("atomic-writer-sync-failure").toFile()
        try {
            val target = directory.resolve("history.enc")
            val writer = AtomicFileWriter(syncDirectory = { throw IOException("injected directory sync failure") })

            assertTrue(writer.writeAtomic(target, byteArrayOf(4, 5, 6)))
            assertTrue(target.exists())
            assertTrue(writer.clear(target))
            assertFalse(target.exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}

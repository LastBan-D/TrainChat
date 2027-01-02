package dev.trainchat.chat

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PeerFrameWriterTest {
    @Test
    fun `controls are not queued behind multiple pending photo chunks`() = runTest {
        val writer = PeerFrameWriter()
        val writing = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val first = async {
            writer.write(bulk = true) {
                writing.await()
                order += "photo-1"
            }
        }
        runCurrent()
        val second = async { writer.write(bulk = true) { order += "photo-2" } }
        val third = async { writer.write(bulk = true) { order += "photo-3" } }
        val commands = listOf("play", "seek", "pause", "text").map { label ->
            async { writer.write(bulk = false) { order += label } }
        }
        runCurrent()
        writing.complete(Unit)
        first.await()
        commands.forEach { it.await() }
        second.await()
        third.await()
        assertEquals(listOf("photo-1", "play", "seek", "pause", "text", "photo-2", "photo-3"), order)
    }

    @Test
    fun `photo waiting at writer is not starved by further controls`() = runTest {
        val writer = PeerFrameWriter()
        val writing = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val first = async { writer.write(bulk = false) { writing.await() } }
        runCurrent()
        val photo = async { writer.write(bulk = true) { order += "photo" } }
        runCurrent()
        val controls = (1..20).map { index ->
            async { writer.write(bulk = false) { order += index.toString() } }
        }
        runCurrent()
        writing.complete(Unit)
        first.await()
        photo.await()
        controls.forEach { it.await() }
        assertEquals(listOf("photo") + (1..20).map(Int::toString), order)
    }

    @Test
    fun `queued cancellation and close do not run old writes`() = runTest {
        val writer = PeerFrameWriter()
        val writing = CompletableDeferred<Unit>()
        val first = async { writer.write(bulk = true) { writing.await() } }
        runCurrent()
        val cancelled = async { writer.write(bulk = true) { error("cancelled frame written") } }
        val pending = async {
            runCatching { writer.write(bulk = false) { error("closed frame written") } }
        }
        runCurrent()
        cancelled.cancelAndJoin()
        writer.close()
        writing.complete(Unit)
        first.await()
        assertTrue(pending.await().exceptionOrNull() is IOException)
        assertTrue(runCatching { writer.write(bulk = true) { Unit } }.exceptionOrNull() is IOException)
    }

    @Test
    fun `failed action releases both admission and writer`() = runTest {
        val writer = PeerFrameWriter()
        val failed = runCatching { writer.write(bulk = true) { throw IOException("write failed") } }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertEquals(42, writer.write(bulk = true) { 42 })
        assertEquals(43, writer.write(bulk = false) { 43 })
    }

    @Test
    fun `waiting for peer receipt prevents more bulk but not control frames`() = runTest {
        val writer = PeerFrameWriter()
        val receipt = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        val first = async {
            writer.writePacedBulk(
                block = { order += "chunk" },
                awaitReceipt = { receipt.await() },
            )
        }
        runCurrent()
        val second = async {
            writer.writePacedBulk(
                block = { order += "next chunk" },
                awaitReceipt = {},
            )
        }
        val command = async { writer.write(bulk = false) { order += "play" } }
        runCurrent()
        command.await()
        assertEquals(listOf("chunk", "play"), order)
        receipt.complete(Unit)
        first.await()
        second.await()
        assertEquals(listOf("chunk", "play", "next chunk"), order)
    }
}

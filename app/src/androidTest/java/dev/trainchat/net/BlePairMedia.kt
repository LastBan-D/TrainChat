package dev.trainchat.net

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.appGraph
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.media.PlaybackController
import dev.trainchat.model.ChatMessage
import dev.trainchat.model.ConnectionStatus
import dev.trainchat.model.MessageStatus
import dev.trainchat.proto.MediaCompatibility
import dev.trainchat.proto.MediaInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal class BlePairMedia(
    private val host: Boolean,
    private val marker: String,
    private val stage: (String) -> Unit,
) {
    private val chat get() = appGraph.chat
    private val sync get() = appGraph.sync

    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun image(side: Int): ByteArray {
        val random = Random(side)
        val pixels = IntArray(side * side) { random.nextInt() or 0xff000000.toInt() }
        val bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun receive(text: String): ChatMessage = chat.messages.first { list ->
        list.any { !it.isMine && it.text == text }
    }.single { !it.isMine && it.text == text }

    private suspend fun send(text: String) = checkNotNull(chat.send(text))

    suspend fun edits() {
        val original = "original $marker"
        val edited = "edited $marker"
        if (host) {
            val id = send(original).id
            chat.messages.first { list -> list.any { it.id == id && it.reactions["👍"] == 1 } }
            check(chat.edit(id, edited))
            receive("edited-ok $marker")
            check(chat.delete(id))
            receive("deleted-ok $marker")
        } else {
            val id = receive(original).id
            check(chat.react(id, "👍"))
            check(receive(edited).id == id)
            send("edited-ok $marker")
            chat.messages.first { list -> list.none { it.id == id } }
            send("deleted-ok $marker")
        }
        stage("mutations_ok")
    }

    suspend fun photo(fromHost: Boolean, side: Int, interrupt: Boolean = false, variant: String = "") {
        val label = "photo-$side-$marker$variant "
        if (host == fromHost) {
            val bytes = image(side)
            check(bytes.size <= 180000)
            val payload = Base64.encodeToString(bytes, Base64.NO_WRAP)
            check(if (side < 100) payload.length < 40000 else payload.length > 40000)
            val start = System.nanoTime()
            stage("photo_start_$side")
            val sent = checkNotNull(chat.sendImage(payload, label + hash(bytes)))
            chat.messages.first { list -> list.any { it.id == sent.id && it.status == MessageStatus.Read } }
            stage("photo_rtt_${side}_${(System.nanoTime() - start) / 1000000}")
        } else {
            if (interrupt) {
                val pending = chat.messages.first { list -> list.any { it.text.startsWith(label) && it.imagePending } }
                check(pending.single { it.text.startsWith(label) }.imageBase64 == null)
                stage("partial_photo")
                withContext(Dispatchers.Main) { appGraph.transport.closeAll() }
                appGraph.connection.status.first { it == ConnectionStatus.Reconnecting }
                appGraph.connection.status.first { it == ConnectionStatus.Connected }
                stage("photo_rejoined")
            }
            fun matches(item: ChatMessage) = !item.isMine && item.text.startsWith(label) && item.imageBase64 != null
            val photo = chat.messages.first { list -> list.any(::matches) }.single(::matches)
            check(chat.messages.value.count { it.text.startsWith(label) } == 1)
            val bytes = Base64.decode(checkNotNull(photo.imageBase64), Base64.NO_WRAP)
            check(!photo.imagePending && photo.text == label + hash(bytes))
            stage("photo_bytes_${side}_${bytes.size}")
            chat.markRead()
        }
        stage("photo_ok_$side")
    }

    suspend fun prepare(file: File, context: Context, expected: MediaCompatibility): ExoPlayer {
        stage("media_prepare_begin")
        val info = MediaInfo(file.name, file.length(), 90000L, hash(file.readBytes()))
        val uri = Uri.fromFile(file)
        val player = withContext(Dispatchers.Main) {
            MovieSelectionStore.select(uri, file.name, info)
            val player = PlaybackController.get(context)
            PlaybackController.submit(player, uri.toString(), MovieSelectionStore.contentGeneration.value, sha256 = info.sha256)
            player
        }
        PlaybackController.preparedContent.first { it?.uri == uri.toString() }
        stage("media_local_ready")
        val connection = appGraph.connection
        while (true) {
            val remote = if (host) {
                connection.participants.value.firstOrNull { !it.isHost }?.let { connection.mediaForPeer(it.id) }
            } else {
                connection.peer.value?.media
            }
            if (remote != null && info.compatibilityWith(remote) == expected) break
            delay(100)
        }
        stage("media_peer_ready")
        return player
    }

    private fun now() = System.nanoTime() / 1000000 + if (host) 0L else checkNotNull(sync.offsetMs())

    private fun clockBound(label: String) {
        if (!host) stage("clock_bound_${label}_${sync.offsetUncertaintyMs() ?: -1}")
    }

    private suspend fun command(
        player: ExoPlayer,
        mode: String,
        action: String,
        listener: Counts,
        target: Long = 0L,
        loadActive: (() -> Boolean)? = null,
    ) {
        val sender = host != (action == "guestpause")
        val label = "${mode}_$action"
        withTimeout(20000L) {
            if (sender) {
                delay(300)
                val start = System.nanoTime()
                withContext(Dispatchers.Main) {
                    loadActive?.let { stage("active_${label}_${if (it()) 1 else 0}") }
                    clockBound(label)
                    stage("sent_${label}_${now()}")
                    when (action) {
                        "play", "resume" -> player.play()
                        "pause", "guestpause" -> player.pause()
                        else -> player.seekTo(target)
                    }
                }
                receive("$label $marker")
                stage("roundtrip_${label}_${(System.nanoTime() - start) / 1_000_000L}")
            } else {
                withContext(Dispatchers.Main) {
                    while (true) {
                        val applied = when (action) {
                            "play", "resume" -> player.isPlaying
                            "pause", "guestpause" -> !player.playWhenReady
                            else -> listener.consumeSeek(target)
                        }
                        if (applied) break
                        delay(20)
                    }
                    clockBound(label)
                    stage("applied_${label}_${now()}")
                }
                send("$label $marker")
            }
        }
    }

    suspend fun movie(context: Context) {
        stage("prepare")
        val file = File(context.filesDir, "pair.mp4")
        val player = withTimeout(45000L) {
            // A valid extra MP4 free box changes the guest digest without damaging playback.
            val initial = if (host) {
                file
            } else {
                File(context.filesDir, "other.mp4").also {
                    file.copyTo(it, overwrite = true)
                    it.appendBytes(byteArrayOf(0, 0, 0, 8, 102, 114, 101, 101))
                }
            }
            prepare(initial, context, MediaCompatibility.Mismatch)
            stage("media_mismatch")
            if (host) send("mismatch $marker") else receive("mismatch $marker")
            prepare(file, context, MediaCompatibility.Match)
        }
        stage("media_match")
        val listener = Counts()
        withContext(Dispatchers.Main) { player.addListener(listener) }
        try {
            if (!host) {
                sync.noteLocalChange()
                withTimeout(35000L) { while (sync.offsetMs() == null) delay(100) }
                stage("clock_samples_${sync.sampleCount()}")
                send("clock $marker")
            } else {
                receive("clock $marker")
            }
            for (mode in listOf("eco", "normal")) {
                exercise(player, mode, listener)
                withTimeout(60000L) { loadedPlayback(player, mode, listener) }
            }
            stage("load_final_ok")
        } finally {
            SettingsStore.powerSaving = true
            withContext(Dispatchers.Main) { player.removeListener(listener) }
        }
    }

    private suspend fun exercise(player: ExoPlayer, mode: String, listener: Counts) = coroutineScope {
        SettingsStore.powerSaving = mode == "eco"
        val seeks = listener.seeks
        val speeds = listener.speeds
        stage("begin_$mode")
        command(player, mode, "play", listener)
        command(player, mode, "forward", listener, 44000L)
        command(player, mode, "pause", listener)
        command(player, mode, "back", listener, 12000L)
        command(player, mode, "resume", listener)
        if (!host) {
            val start = System.nanoTime()
            var consecutive = 0
            var stable = false
            repeat(50) {
                delay(100)
                val error = withContext(Dispatchers.Main) { sync.errorMsFor(player.currentPosition)?.let { abs(it) } }
                if (error != null) stage("drift_${mode}_$error")
                consecutive = if (error != null && error < 90) consecutive + 1 else 0
                if (!stable && consecutive == 3) {
                    stage("stable_${mode}_${(System.nanoTime() - start) / 1000000}")
                    stable = true
                }
            }
            if (!stable) stage("unstable_$mode")
        }
        command(player, mode, "guestpause", listener)
        textLatency(mode)
        stage("seeks_${mode}_${listener.seeks - seeks}")
        stage("speeds_${mode}_${listener.speeds - speeds}")
        stage("video_ok_$mode")
    }

    private suspend fun loadedPlayback(player: ExoPlayer, mode: String, listener: Counts) = coroutineScope {
        val label = "${mode}load"
        val transfer = launch(Dispatchers.IO) { photo(true, 480, variant = label) }
        val active = { transfer.isActive }
        val text = launch {
            delay(300)
            textLatency(label, active)
        }
        command(player, label, "play", listener, loadActive = active)
        command(player, label, "forward", listener, 62000L, loadActive = active)
        command(player, label, "pause", listener, loadActive = active)
        text.join()
        transfer.join()
    }

    private suspend fun textLatency(label: String, loadActive: (() -> Boolean)? = null) {
        if (host) {
            loadActive?.let { stage("active_${label}_text_${if (it()) 1 else 0}") }
            val start = System.nanoTime()
            stage("sent_${label}_text_${now()}")
            send("latency text $label $marker")
            receive("latency done $label $marker")
            stage("roundtrip_${label}_text_${(System.nanoTime() - start) / 1_000_000L}")
        } else {
            receive("latency text $label $marker")
            clockBound("${label}_text")
            stage("applied_${label}_text_${now()}")
            send("latency done $label $marker")
        }
    }

    private data class SeekObservation(val anchorPosition: Long, val position: Long, val projectedPosition: Long)

    private inner class Counts : Player.Listener {
        var seeks = 0
        var speeds = 0
        private var lastSeek: SeekObservation? = null

        fun consumeSeek(target: Long): Boolean {
            val observed = lastSeek ?: return false
            // A playing anchor advances in transit. Require the actual seek
            // event and the same tolerance against the projected host position,
            // not a later poll within 500 ms of the unadvanced command target.
            if (abs(observed.anchorPosition - target) >= 500 ||
                abs(observed.position - observed.projectedPosition) >= 500
            ) return false
            lastSeek = null
            return true
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK) return
            seeks++
            if (host) return
            val anchor = sync.remoteAnchor.value ?: return
            val offset = sync.offsetMs() ?: return
            val elapsed = if (anchor.playing) {
                (System.nanoTime() / 1_000_000L + offset - anchor.hostTimeNanos / 1_000_000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val projected = anchor.positionMs + elapsed
            lastSeek = SeekObservation(anchor.positionMs, newPosition.positionMs, projected)
            stage("seek_observed_${anchor.positionMs}_${newPosition.positionMs}_$projected")
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            if (playbackParameters.speed != 1f) speeds++
        }
    }
}

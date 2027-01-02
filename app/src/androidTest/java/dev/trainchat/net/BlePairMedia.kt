package dev.trainchat.net

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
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

    /** Valid synthetic APP15 padding exercises the exact transport JPEG byte limit. */
    private fun maximumImage(bytes: ByteArray): ByteArray {
        val padding = 180_000 - bytes.size
        check(padding in 4..65_537)
        val segment = ByteArray(padding)
        val length = padding - 2
        segment[0] = 0xff.toByte()
        segment[1] = 0xef.toByte()
        segment[2] = (length ushr 8).toByte()
        segment[3] = length.toByte()
        return bytes.copyOfRange(0, 2) + segment + bytes.copyOfRange(2, bytes.size)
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

    suspend fun photo(
        fromHost: Boolean,
        side: Int,
        interrupt: Boolean = false,
        variant: String = "",
        maximum: Boolean = false,
    ) {
        val label = "photo-$side-$marker$variant "
        if (host == fromHost) {
            val bytes = image(side).let { if (maximum) maximumImage(it) else it }
            check(bytes.size <= 180000)
            if (maximum) check(bytes.size == 180_000)
            val payload = Base64.encodeToString(bytes, Base64.NO_WRAP)
            check(if (side < 100) payload.length < 40000 else payload.length > 40000)
            val start = System.nanoTime()
            stage("photo_start_$side")
            val sent = checkNotNull(chat.sendImage(payload, label + hash(bytes)))
            chat.messages.first { list -> list.any { it.id == sent.id && it.status == MessageStatus.Read } }
            val elapsed = (System.nanoTime() - start) / 1_000_000L
            stage("photo_rtt_${side}_$elapsed")
            if (variant.isNotEmpty()) stage("photo_case_rtt_${variant}_${side}_$elapsed")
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
            if (maximum) check(bytes.size == 180_000)
            if (variant.isNotEmpty()) stage("photo_case_bytes_${variant}_${side}_${bytes.size}")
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
            }
            for (mode in listOf("eco", "normal")) {
                SettingsStore.powerSaving = mode == "eco"
                guestPauseCycles(player, mode)
            }
            for (mode in listOf("eco", "normal")) {
                SettingsStore.powerSaving = mode == "eco"
                for (scenario in listOf("load", "multi", "bidi")) {
                    withTimeout(60000L) { loadedPlayback(player, mode, listener, scenario) }
                }
            }
            stage("load_final_ok")
        } finally {
            SettingsStore.powerSaving = true
            withContext(Dispatchers.Main) { player.removeListener(listener) }
        }
    }

    private suspend fun samplePosition(player: ExoPlayer, mode: String): Long? = withContext(Dispatchers.Main) {
        val bootMs = SystemClock.elapsedRealtimeNanos() / 1_000_000L
        val position = player.currentPosition
        val speed = (player.playbackParameters.speed * 1000).toInt()
        val playing = if (player.isPlaying && player.playbackState == Player.STATE_READY) 1 else 0
        stage("position_${mode}_${bootMs}_${position}_${speed}_$playing")
        if (host) null else sync.errorMsFor(position)?.let { abs(it) }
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
        val hostSamples = if (host) {
            launch {
                repeat(50) {
                    delay(100)
                    samplePosition(player, mode)
                }
            }
        } else {
            null
        }
        if (!host) {
            val start = System.nanoTime()
            var consecutive = 0
            var stable = false
            repeat(50) {
                delay(100)
                val error = samplePosition(player, mode)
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
        hostSamples?.join()
        textLatency(mode)
        stage("seeks_${mode}_${listener.seeks - seeks}")
        stage("speeds_${mode}_${listener.speeds - speeds}")
        stage("video_ok_$mode")
    }

    private suspend fun loadedPlayback(
        player: ExoPlayer,
        mode: String,
        listener: Counts,
        scenario: String,
    ) = coroutineScope {
        val label = "$mode$scenario"
        val target = when (scenario) {
            "load" -> 62_000L
            "multi" -> 45_000L
            else -> 20_000L
        }
        val transfer = launch(Dispatchers.IO) {
            coroutineScope {
                when (scenario) {
                    "load" -> photo(true, 480, variant = label)

                    "multi" -> {
                        launch { photo(true, 480, variant = "${label}a", maximum = true) }
                        launch { photo(true, 448, variant = "${label}b") }
                    }

                    else -> {
                        launch { photo(true, 480, variant = "${label}a") }
                        launch { photo(false, 448, variant = "${label}b") }
                    }
                }
            }
        }
        val active = { transfer.isActive }
        val text = launch {
            delay(300)
            textLatency(label, active)
        }
        command(player, label, "play", listener, loadActive = active)
        command(player, label, "forward", listener, target, loadActive = active)
        command(player, label, "pause", listener, loadActive = active)
        text.join()
        transfer.join()
    }

    /** Delays are from host observing the guest pause, not estimates of remote wall time. */
    private suspend fun guestPauseCycles(player: ExoPlayer, mode: String) {
        for ((index, gap) in listOf(50L, 100L, 300L, 1_000L, 5_000L).withIndex()) {
            val label = "${mode}_$index"
            withTimeout(20_000L) {
                if (host) {
                    withContext(Dispatchers.Main) {
                        if (index == 0) player.seekTo(5_000L)
                        player.play()
                    }
                    receive("cycle playing $label $marker")
                    withContext(Dispatchers.Main) {
                        while (player.playWhenReady) delay(10)
                        stage("cycle_host_pause_${label}_${now()}")
                    }
                    delay(gap)
                    withContext(Dispatchers.Main) {
                        stage("cycle_host_play_${label}_${now()}")
                        player.play()
                    }
                    receive("cycle resumed $label $marker")
                    withContext(Dispatchers.Main) { player.pause() }
                    receive("cycle end $label $marker")
                } else {
                    withContext(Dispatchers.Main) { while (!player.isPlaying) delay(10) }
                    send("cycle playing $label $marker")
                    withContext(Dispatchers.Main) {
                        stage("cycle_guest_pause_${label}_${System.nanoTime() / 1_000_000L}")
                        player.pause()
                        check(!player.playWhenReady)
                        while (!player.isPlaying) delay(10)
                        stage("cycle_guest_play_${label}_${System.nanoTime() / 1_000_000L}")
                    }
                    send("cycle resumed $label $marker")
                    withContext(Dispatchers.Main) { while (player.playWhenReady) delay(10) }
                    send("cycle end $label $marker")
                }
                stage("cycle_ok_$label")
            }
        }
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
            ) {
                return false
            }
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

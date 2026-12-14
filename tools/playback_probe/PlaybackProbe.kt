package dev.trainchat

import android.os.SystemClock
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.SettingsStore
import dev.trainchat.di.AppGraph
import dev.trainchat.media.MovieLibrary
import dev.trainchat.media.PlaybackController
import dev.trainchat.proto.MediaInfo
import java.io.File
import org.junit.Rule
import org.junit.Test

class PlaybackProbe {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val host = InstrumentationRegistry.getArguments().getString("role") == "host"
    private fun file(name: String) = File(instrumentation.targetContext.filesDir, "probe-$name")
    private fun ui(action: () -> Unit) = instrumentation.runOnMainSync(action)

    @Test
    fun calibrate() {
        val context = instrumentation.targetContext
        val player = PlaybackController.get(context)
        ui {
            SettingsStore.powerSaving = InstrumentationRegistry.getArguments().getString("power_saving") == "true"
            player.setMediaItem(MediaItem.fromUri(file("clip.mp4").toUri()))
            player.setPlaybackSpeed(1f)
            player.prepare()
            player.play()
        }
        try {
            compose.waitUntil(30_000) {
                var ready = false
                ui { ready = player.isPlaying }
                ready
            }
            file("calibration.tsv").bufferedWriter().use { out ->
                out.appendLine("elapsed_realtime_ns\tposition_ms\tplayback_state\tis_playing\tspeed")
                repeat(160) {
                    var sample = ""
                    ui {
                        sample = listOf(
                            SystemClock.elapsedRealtimeNanos(),
                            player.currentPosition,
                            player.playbackState,
                            player.isPlaying,
                            player.playbackParameters.speed,
                        )
                            .joinToString("\t")
                    }
                    out.appendLine(sample)
                    Thread.sleep(100)
                }
            }
        } finally {
            ui {
                player.stop()
                player.clearMediaItems()
            }
        }
    }

    @Test
    fun collect() {
        ui {
            val video = file("clip.mp4")
            check(video.isFile)
            val uri = video.toUri()
            val info = MediaInfo(name = "Clip", sizeBytes = video.length(), sha256 = "11".repeat(32))
            MovieLibrary.select(uri, "Clip", info)
            SettingsStore.movieUri = uri.toString()
            SettingsStore.movieName = "Clip"
            SettingsStore.powerSaving = InstrumentationRegistry.getArguments().getString("power_saving") == "true"
            if (host) AppGraph.connection.startHosting(port = 0)
            if (!host) {
                val threshold = InstrumentationRegistry.getArguments().getString("seek_threshold_ms")
                if (threshold != null) {
                    val field = AppGraph.sync.javaClass.getDeclaredField("drift")
                    field.isAccessible = true
                    field.set(AppGraph.sync, dev.trainchat.sync.DriftController(seekThresholdMs = threshold.toLong()))
                }
            }
        }
        if (host) {
            await("host pairing") { AppGraph.connection.pairing.value != null }
            file("pair").writeText(checkNotNull(AppGraph.connection.pairing.value).encode())
            await("guest approval") { AppGraph.connection.joinRequest.value != null }
            ui { AppGraph.connection.approveJoin(true) }
        } else {
            val payload = PairingPayload.decode(file("pair-input").readText())
            ui { AppGraph.connection.join(payload) }
        }
        await("connected") { AppGraph.connection.status.value == ConnectionStatus.Connected }
        compose.onNodeWithText(compose.activity.getString(R.string.action_open_player)).performClick()
        compose.waitUntil(30_000) {
            var ready = false
            ui { ready = PlaybackController.peek()?.playbackState == Player.STATE_READY }
            ready
        }
        // A sampled correction is only a prediction. Capture actual player callbacks on Main.
        val events = StringBuilder("elapsed_realtime_ns\tevent\tposition_ms\tstate\tplaying\n")
        lateinit var player: Player
        val listener = object : Player.Listener {
            private fun record(event: String, position: Long = player.currentPosition) {
                events.appendLine(
                    listOf(SystemClock.elapsedRealtimeNanos(), event, position, player.playbackState, player.isPlaying)
                        .joinToString("\t"),
                )
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int,
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) record("seek", newPosition.positionMs)
            }

            override fun onPlaybackStateChanged(playbackState: Int) = record("state")
            override fun onIsPlayingChanged(isPlaying: Boolean) = record("playing")
        }
        ui {
            player = checkNotNull(PlaybackController.peek())
            player.addListener(listener)
        }
        try {
            collectSamples()
        } finally {
            ui { player.removeListener(listener) }
            file("events.tsv").writeText(events.toString())
        }
    }

    private fun collectSamples() {
        file("ready").writeText("ready")
        val commands = mutableSetOf<String>()
        file("sync.tsv").bufferedWriter().use { syncOut ->
            syncOut.appendLine("elapsed_realtime_ns\tjava_nano_time\tposition_ms\tanchor_position_ms\tanchor_host_nanos\tanchor_playing\tclock_offset_ms\terror_ms\tanchor_fresh\tdecision_seek_ms\tdecision_speed")
            file("trace.tsv").bufferedWriter().use { out ->
                val deadline = SystemClock.elapsedRealtime() + 85_000
                while (SystemClock.elapsedRealtime() < deadline && !file("stop").isFile) {
                    var sample = ""
                    ui {
                        val player = checkNotNull(PlaybackController.peek())
                        val now = SystemClock.elapsedRealtimeNanos()
                        if (host && file("play").isFile && commands.add("play")) {
                            out.write("$now\tevent\tplay\n")
                            player.play()
                        }
                        if (host && file("seek").isFile && commands.add("seek")) {
                            out.write("$now\tevent\tseek\n")
                            player.seekTo(player.currentPosition + 10_000)
                        }
                        if (host && file("pause").isFile && commands.add("pause")) {
                            out.write("$now\tevent\tpause\n")
                            player.pause()
                        }
                        if (!host && file("rejoin").isFile && commands.add("rejoin")) {
                            out.write("$now\tevent\trejoin\n")
                            val payload = checkNotNull(AppGraph.connection.lastPayload.value)
                            AppGraph.connection.disconnect()
                            AppGraph.connection.join(payload)
                        }
                        if (!host && file("alternate").isFile && commands.add("alternate")) {
                            out.write("$now\tevent\talternate\n")
                            val alt = file("alternate.mp4")
                            val altInfo = MediaInfo(name = "Другой фильм", sizeBytes = alt.length(), sha256 = "22".repeat(32))
                            MovieLibrary.select(alt.toUri(), "Другой фильм", altInfo)
                        }
                        sample = listOf(
                            now,
                            player.currentPosition,
                            player.playbackState,
                            player.isPlaying,
                            player.playbackParameters.speed,
                            AppGraph.connection.status.value,
                        ).joinToString("\t")
                        val sync = AppGraph.sync
                        val anchor = sync.remoteAnchor.value
                        val position = player.currentPosition
                        val decision = sync.correctionFor(position)
                        syncOut.appendLine(
                            listOf(
                                now, System.nanoTime(), position, anchor?.positionMs,
                                anchor?.hostTimeNanos, anchor?.playing, sync.offsetMs(), sync.errorMsFor(position),
                                sync.anchorIsFresh(), decision?.seekToMs, decision?.speed,
                            ).joinToString("\t") { it?.toString().orEmpty() },
                        )
                    }
                    out.appendLine(sample)
                    out.flush()
                    Thread.sleep(100)
                }
            }
        }
        if (host && file("verify-mismatch").isFile) {
            val label = compose.activity.getString(R.string.player_mismatch_peer, "Другой фильм")
            compose.onNodeWithText(label).assertExists()
        }
    }

    private fun await(phase: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 45_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) Thread.sleep(100)
        check(condition()) { "$phase: ${AppGraph.connection.status.value} ${AppGraph.connection.error.value}" }
    }
}

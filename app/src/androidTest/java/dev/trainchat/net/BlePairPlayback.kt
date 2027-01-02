package dev.trainchat.net

import android.content.Context
import android.view.KeyEvent
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.trainchat.R
import dev.trainchat.di.appGraph
import dev.trainchat.proto.MediaCompatibility
import java.io.File
import java.util.regex.Pattern
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal class BlePairPlayback(
    private val context: Context,
    private val host: Boolean,
    private val marker: String,
    private val stage: (String) -> Unit,
) {
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    private suspend fun barrier(label: String) {
        val mine = "$marker $label $host"
        val other = "$marker $label ${!host}"
        checkNotNull(appGraph.chat.send(mine))
        appGraph.chat.messages.first { list -> list.any { !it.isMine && it.text == other } }
    }

    private suspend fun verifyChatPlayback(player: ExoPlayer) = withContext(Dispatchers.Main) {
        withTimeout(10000L) {
            var start = player.currentPosition
            var samples = 0
            while (samples < 12) {
                delay(100)
                if (!player.playWhenReady) {
                    stage("chat_paused")
                    error("Playback paused in chat")
                }
                if (!player.isPlaying) {
                    if (samples > 0) stage("chat_interrupted")
                    samples = 0
                    start = player.currentPosition
                } else {
                    samples++
                }
            }
            check(player.currentPosition > start)
        }
    }

    private suspend fun openPlayer() {
        val open = By.text(context.getString(R.string.action_open_player))
        withTimeout(15000L) {
            while (true) {
                try {
                    val button = device.findObject(open)
                    if (button != null) {
                        button.click()
                        break
                    }
                } catch (_: StaleObjectException) {
                    // A Compose update replaced this node between lookup and click.
                    stage("open_retry")
                }
                delay(150)
            }
        }
    }

    suspend fun run() {
        val media = BlePairMedia(host, marker, stage)
        val file = File(context.filesDir, "pair.mp4")
        val initial = if (host) file else File(context.filesDir, "other.mp4")
        stage("screens_prepare_mismatch")
        media.prepare(initial, context, MediaCompatibility.Mismatch)
        stage("screens_mismatch_barrier")
        barrier("prepared mismatch")
        stage("open_player")
        openPlayer()
        val peerName = if (host) "other.mp4" else "pair.mp4"
        val warning = context.getString(R.string.player_mismatch_peer, peerName)
        check(device.wait(Until.hasObject(By.text(warning)), 10000L))
        stage("warning_visible")
        barrier("different")
        val player = media.prepare(file, context, MediaCompatibility.Match)
        check(device.wait(Until.gone(By.text(warning)), 10000L))
        barrier("equal")
        withContext(Dispatchers.Main) {
            if (host) player.play()
            while (!player.isPlaying) delay(50)
        }
        // An idle guest starts clock calibration only once playback becomes active.
        if (!host) {
            withTimeout(35000L) { while (appGraph.sync.offsetMs() == null) delay(100) }
            stage("clock_samples_${appGraph.sync.sampleCount()}")
        }
        barrier("both playing")
        withContext(Dispatchers.Main) {
            check(player.isPlaying)
            appGraph.requestOpenChat()
        }
        check(device.wait(Until.hasObject(By.text(context.getString(R.string.chat_limits_hint))), 10000L))
        verifyChatPlayback(player)
        stage("chat_playing")
        check(device.pressBack())
        val frame = By.res(Pattern.compile(".*trainchat_video_frame_[0-9]+_[0-9]+"))
        check(device.wait(Until.hasObject(frame), 10000L))
        stage("player_return")
        barrier("playing")
        if (host) {
            val session = "Media button session is ${context.packageName}/"
            while (!device.executeShellCommand("dumpsys media_session").contains(session)) delay(200)
            check(device.pressKeyCode(KeyEvent.KEYCODE_MEDIA_PAUSE))
        }
        withContext(Dispatchers.Main) { while (player.playWhenReady) delay(50) }
        barrier("paused")
        stage("media_pause")
    }
}

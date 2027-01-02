package dev.trainchat.net

import android.app.NotificationManager
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.app.RemoteInput
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.trainchat.MainActivity
import dev.trainchat.TrainChatApplication
import dev.trainchat.connect.ConnectionFailureKind
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.di.appGraph
import dev.trainchat.di.decodePairingCode
import dev.trainchat.model.ConnectionStatus
import dev.trainchat.notify.ChatNotifier
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

internal class BlePairLifecycle(
    private val context: Context,
    private val host: Boolean,
    private val stage: (String) -> Unit,
) {
    companion object {
        val phases = setOf("denied", "off", "cancel", "reject", "history", "guestOff", "hostOff", "pending", "screens", "revoke")
    }

    private val connection get() = appGraph.connection
    private val chat get() = appGraph.chat
    private val device get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    suspend fun exercise(phase: String, marker: String) {
        if (phase != "denied") awaitRadio(phase != "off")
        ActivityScenario.launch(MainActivity::class.java).use {
            withContext(Dispatchers.Main) {
                check((context.applicationContext as TrainChatApplication).ensureStarted())
            }
            stage("ready")
            try {
                withTimeout(85000L) {
                    when (phase) {
                        "denied", "off" -> unavailable(phase)
                        "cancel" -> cancel()
                        else -> restore(phase, marker)
                    }
                }
            } finally {
                withContext(Dispatchers.Main) { connection.disconnect() }
            }
        }
        stage("done")
    }

    private suspend fun awaitRadio(enabled: Boolean) {
        check(BlePermissions.allGranted(context))
        val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
        stage("waiting_radio")
        withTimeout(15000L) {
            while (adapter.isEnabled != enabled) delay(200)
        }
    }

    private fun randomRoom(): PairingPayload {
        val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return PairingPayload(PairingPayload.DEFAULT_PORT, Base64.getEncoder().encodeToString(secret), "Test")
    }

    private suspend fun unavailable(phase: String) {
        val expected = if (phase == "off") {
            val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
            check(BlePermissions.allGranted(context) && !adapter.isEnabled)
            ConnectionFailureKind.BLE_UNAVAILABLE
        } else {
            check(!BlePermissions.allGranted(context))
            ConnectionFailureKind.PERMISSION
        }
        val payload = randomRoom()
        withContext(Dispatchers.Main) {
            if (host) connection.startHosting() else connection.join(payload)
        }
        connection.status.first { it == ConnectionStatus.Failed }
        delay(1200)
        check(connection.failure.value?.kind == expected)
        check(connection.status.value == ConnectionStatus.Failed && connection.pairing.value == null)
        stage("terminal_$phase")
    }

    private suspend fun cancel() {
        check(BlePermissions.allGranted(context))
        check(runCatching { decodePairingCode("invalid") }.isFailure)
        if (host) {
            repeat(3) {
                withContext(Dispatchers.Main) { connection.startHosting() }
                connection.status.first { it == ConnectionStatus.Hosting }
                checkNotNull(connection.pairing.value)
                withContext(Dispatchers.Main) { connection.closeRoom() }
                connection.status.first { it == ConnectionStatus.Idle }
                check(connection.pairing.value == null)
                stage("listener_closed")
            }
        } else {
            val other = randomRoom()
            withContext(Dispatchers.Main) { connection.join(other) }
            connection.status.first { it == ConnectionStatus.Searching }
            delay(1000)
            withContext(Dispatchers.Main) { connection.disconnect() }
            delay(13000)
        }
        check(connection.status.value == ConnectionStatus.Idle)
        check(connection.peerJobCountForTest() == 0 && connection.preAuthSlotCountForTest() == 0)
        stage("cancel_ok")
    }

    private suspend fun restore(phase: String, marker: String) {
        RoomHistoryRepository.loaded.first { it }
        val entry = RoomHistoryRepository.entries.value.first { it.wasHost == host }
        val payload = entry.toPayload()
        if (host) {
            withContext(Dispatchers.Main) { connection.startHosting(restore = payload) }
            connection.status.first { it == ConnectionStatus.Hosting }
            stage("history_ready")
            val request = connection.joinRequest.filterNotNull().first()
            if (phase == "pending") {
                withContext(Dispatchers.Main) { connection.closeRoom() }
                connection.status.first { it == ConnectionStatus.Idle }
                check(connection.joinRequest.value == null && connection.peerJobCountForTest() == 0)
                stage("aborted")
                return
            }
            withContext(Dispatchers.Main) { connection.approveJoin(request, phase != "reject") }
        } else {
            withContext(Dispatchers.Main) { connection.join(payload) }
        }
        if (phase == "pending") {
            connection.status.first {
                it in setOf(ConnectionStatus.RoomClosed, ConnectionStatus.Reconnecting, ConnectionStatus.Failed)
            }
            withContext(Dispatchers.Main) { connection.disconnect() }
            check(connection.status.value == ConnectionStatus.Idle)
            stage("aborted")
            return
        }
        if (phase == "reject") {
            if (host) {
                delay(1800)
                check(connection.status.value == ConnectionStatus.Hosting)
            } else {
                connection.status.first { it == ConnectionStatus.Failed }
                check(connection.failure.value?.kind == ConnectionFailureKind.JOIN_REJECTED)
            }
            stage("rejected")
            return
        }
        connection.status.first { it == ConnectionStatus.Connected }
        while (!appGraph.isChatSessionReady() || appGraph.transport.soleRecipient() == null) delay(100)
        stage("history_connected")
        // Connected and the peer roster can precede publication of the encrypted history.
        // Wait for the previous process's last round trip before the first new mutation.
        val restored = chat.messages.first { rows -> rows.any { it.text == "restored $marker" } }
        check(restored.single { it.text == "restored $marker" }.isMine == !host)
        check(connection.status.value == ConnectionStatus.Connected)
        stage("history_loaded")
        if (phase == "screens") {
            BlePairPlayback(context, host, marker, stage).run()
            return
        }
        if (phase == "revoke") {
            if (host) {
                receive("revoke $marker")
                stage("revoke_ready")
                connection.status.first { it == ConnectionStatus.Hosting }
                stage("peer_lost")
            } else {
                checkNotNull(chat.send("revoke $marker"))
                stage("revoke_ready")
                // Android terminates this process on permission revocation.
                kotlinx.coroutines.awaitCancellation()
            }
            return
        }
        if (phase == "hostOff" || phase == "guestOff") {
            interruptRadio(phase, marker)
            return
        }
        if (host) {
            receive("away $marker")
            checkNotNull(chat.send("background $marker"))
            receive("reply $marker")
            stage("remote_reply")
            checkNotNull(chat.send("confirmed $marker"))
            receive("returned $marker")
            withContext(Dispatchers.Main) { connection.closeRoom() }
            connection.status.first { it == ConnectionStatus.Idle }
        } else {
            coroutineScope {
                val roomClosed = async(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                    connection.status.first { it == ConnectionStatus.RoomClosed }
                }
                background(marker)
                roomClosed.await()
            }
        }
        stage("history_ok")
    }

    private suspend fun interruptRadio(phase: String, marker: String) {
        val affected = host == (phase == "hostOff")
        if (affected) {
            receive("$phase $marker")
            val radio = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
            try {
                device.executeShellCommand("svc bluetooth disable")
                while (radio.isEnabled) delay(100)
                stage("radio_disabled")
                connection.status.first { it != ConnectionStatus.Connected }
                if (!host) {
                    connection.status.first { it == ConnectionStatus.Failed }
                    check(connection.failure.value?.kind == ConnectionFailureKind.BLE_UNAVAILABLE)
                }
                stage("observed_${connection.status.value.name}")
                delay(1800)
            } finally {
                device.executeShellCommand("svc bluetooth enable")
            }
            while (!radio.isEnabled) delay(100)
            stage("radio_enabled")
        } else {
            stage("sending_drop")
            val sent = checkNotNull(chat.send("$phase $marker"))
            check(sent.status != dev.trainchat.model.MessageStatus.Failed)
            stage("sent_drop")
            connection.status.first { it != ConnectionStatus.Connected }
            stage("observed_${connection.status.value.name}")
            delay(1800)
        }
        stage("radio_drop_ok")
    }

    private suspend fun receive(text: String) = chat.messages.first { messages ->
        messages.any { !it.isMine && it.text == text }
    }.single { !it.isMine && it.text == text }

    private suspend fun background(marker: String) {
        val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
        chat.markRead()
        check(device.pressHome())
        delay(1400)
        device.sleep()
        try {
            check(!device.isScreenOn)
            check(manager.activeNotifications.any { it.id == 2001 })
            stage("screen_off")
            checkNotNull(chat.send("away $marker"))
            val message = receive("background $marker")
            while (ChatNotifier.currentInstance()?.latestMessageId != message.id) delay(100)
            while (manager.activeNotifications.none { it.id == 1001 }) delay(100)
            val notification = manager.activeNotifications.first { it.id == 1001 }.notification
            val action = checkNotNull(notification.actions).single()
            val results = Bundle().apply { putCharSequence(ChatNotifier.KEY_REPLY, "reply $marker") }
            val input = RemoteInput.Builder(ChatNotifier.KEY_REPLY).build()
            val intent = Intent()
            RemoteInput.addResultsToIntent(arrayOf(input), intent, results)
            action.actionIntent.send(context, 0, intent)
            receive("confirmed $marker")
            stage("quick_reply")
        } finally {
            device.wakeUp()
            device.executeShellCommand("wm dismiss-keyguard")
        }
        stage("returning")
        val component = "${context.packageName}/${MainActivity::class.java.name}"
        device.executeShellCommand("am start -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n $component")
        check(device.wait(Until.hasObject(By.pkg(context.packageName)), 10000L))
        withContext(Dispatchers.Main) {
            while (!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                delay(100)
            }
        }
        stage("foreground")
        checkNotNull(chat.send("returned $marker"))
    }
}

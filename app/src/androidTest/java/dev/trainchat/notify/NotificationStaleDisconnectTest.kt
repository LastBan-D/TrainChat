package dev.trainchat.notify

import android.app.NotificationManager
import android.app.PendingIntent
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.trainchat.MainActivity
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.RoomId
import dev.trainchat.di.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationStaleDisconnectTest {
    // Активность выводит приложение на передний план: иначе старт
    // foreground-сервиса может быть отклонён как фоновый (Android 12+),
    // и уведомление с действием отключения не появится.
    @get:Rule
    val activityRule = ActivityScenarioRule(MainActivity::class.java)

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test
    fun `stale disconnect action leaves current room connected`(): Unit = runBlocking {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                android.Manifest.permission.POST_NOTIFICATIONS,
            )
        }
        try {
            val roomA = openRoom()
            val disconnectA = awaitDisconnectIntent()

            withContext(Dispatchers.Main) { AppGraph.connection.closeRoom() }
            withTimeout(10_000) {
                AppGraph.connection.status.first { it == ConnectionStatus.Idle }
            }

            val roomB = openRoom()
            assertNotEquals(roomA, roomB)
            withTimeout(10_000) {
                AppGraph.connection.status.first { it == ConnectionStatus.Hosting }
            }

            // Сохранённое действие отключения комнаты A не должно закрывать B.
            // Если исправление отзывает старый PendingIntent, send() бросит
            // CanceledException — это тоже корректный исход.
            try {
                disconnectA.send()
            } catch (_: PendingIntent.CanceledException) {
                // Действие отозвано: текущая комната заведомо не затронута.
            }
            withTimeoutOrNull(3_000) {
                AppGraph.connection.status.first { it == ConnectionStatus.Idle }
            }

            assertEquals(ConnectionStatus.Hosting, AppGraph.connection.status.value)
            val currentPayload = AppGraph.connection.pairing.value
            assertNotNull(currentPayload)
            assertEquals(roomB, RoomId.of(checkNotNull(currentPayload)))
        } finally {
            withContext(Dispatchers.Main) { AppGraph.connection.disconnect() }
        }
    }

    private suspend fun openRoom(): String {
        withContext(Dispatchers.Main) { AppGraph.connection.startHosting(port = 0, bindHost = "127.0.0.1") }
        val payload = withTimeoutOrNull(15_000) { AppGraph.connection.pairing.first { it != null } }
        check(payload != null) { "Test room was not created" }
        val room = RoomId.of(payload)
        withContext(Dispatchers.Main) {
            AppGraph.chat.switchRoom(room)
            AppGraph.chat.activateRoom()
        }
        withTimeout(10_000) {
            while (AppGraph.chat.send("fixture ready") == null) delay(50)
        }
        return room
    }

    private fun awaitDisconnectIntent(): PendingIntent {
        val manager = context.getSystemService(NotificationManager::class.java)
        val deadline = System.nanoTime() + 15_000_000_000L
        while (System.nanoTime() < deadline) {
            manager.activeNotifications
                .firstOrNull { it.id == 2001 }
                ?.notification
                ?.actions
                ?.firstOrNull()
                ?.actionIntent
                ?.let { return it }
            Thread.sleep(50)
        }
        error("disconnect notification did not appear")
    }
}

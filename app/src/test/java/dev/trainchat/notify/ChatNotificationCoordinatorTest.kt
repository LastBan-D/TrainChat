package dev.trainchat.notify

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.ChatMessage
import dev.trainchat.chat.ChatNotificationState
import dev.trainchat.chat.MessageStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatNotificationCoordinatorTest {
    @Test
    fun `background incoming message notifies once and foreground cancels`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        NotificationChannels.create(context)
        val source = FakeChatNotificationState()
        val coordinator = ChatNotificationCoordinator(
            context = context,
            repository = source,
            scope = backgroundScope,
            peerName = { "Гость" },
            processToken = "process-1",
        )
        coordinator.start()
        coordinator.setAppVisible(false)
        runCurrent()

        source.messages.value = listOf(incomingMessage())
        runCurrent()

        assertEquals(1, shadowOf(manager).getAllNotifications().size)
        assertEquals("Гость", shadowOf(manager).getAllNotifications().single().extras.getCharSequence("android.title"))

        source.messages.value = listOf(incomingMessage())
        runCurrent()
        assertEquals("одинаковое сообщение не создаёт второе уведомление", 1, shadowOf(manager).getAllNotifications().size)

        // Resuming the app does not dismiss an unread notification; only
        // reading the message (unread == 0) or ending the session cancels it.
        coordinator.setAppVisible(true)
        assertEquals(1, shadowOf(manager).getAllNotifications().size)
        source.unread.value = 0
        runCurrent()
        assertTrue(shadowOf(manager).getAllNotifications().isEmpty())
    }

    @Test
    fun `message received on foreground outside chat notifies when app goes background`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = context.getSystemService(NotificationManager::class.java)
        NotificationChannels.create(context)
        val source = FakeChatNotificationState()
        val coordinator = ChatNotificationCoordinator(
            context = context,
            repository = source,
            scope = backgroundScope,
            peerName = { "Гость" },
            processToken = "process-1",
        )
        coordinator.start()
        runCurrent()

        source.messages.value = listOf(incomingMessage())
        runCurrent()
        assertTrue("foreground message must not notify yet", shadowOf(manager).getAllNotifications().isEmpty())

        coordinator.setAppVisible(false)
        runCurrent()
        assertEquals(1, shadowOf(manager).getAllNotifications().size)

        coordinator.onSessionEnded()
        assertTrue(shadowOf(manager).getAllNotifications().isEmpty())
    }

    private fun incomingMessage() = ChatMessage(
        id = "incoming-1",
        text = "Привет",
        sentAtMillis = 1,
        isMine = false,
        status = MessageStatus.Delivered,
    )

    private class FakeChatNotificationState : ChatNotificationState {
        override val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
        override val unread = MutableStateFlow(1)
        override val currentRoomId = "room-1"
    }
}

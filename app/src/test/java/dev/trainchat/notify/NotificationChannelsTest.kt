package dev.trainchat.notify

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Каналы уведомлений: замысел — текст не виден на экране блокировки.
 * Раньше канал был `VISIBILITY_PUBLIC` при `PRIVATE`-уведомлении, из-за чего
 * на API 26+ потолок видимости задавал канал, а не уведомление.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NotificationChannelsTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        NotificationChannels.create(context)
    }

    @Test
    fun `messages channel hides content on the lock screen`() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = manager?.getNotificationChannel(NotificationChannels.MESSAGES)

        assertNotNull("канал сообщений должен быть создан", channel)
        assertEquals(
            "канал — PRIVATE, как и уведомление в ChatNotifier",
            Notification.VISIBILITY_PRIVATE,
            channel?.lockscreenVisibility,
        )
    }

    @Test
    fun `all channels are created`() {
        val manager = context.getSystemService(NotificationManager::class.java)
        assertNotNull(manager?.getNotificationChannel(NotificationChannels.MESSAGES))
        assertNotNull(manager?.getNotificationChannel(NotificationChannels.SERVICE))
        assertNotNull(manager?.getNotificationChannel(NotificationChannels.PLAYBACK))
    }

    @Test
    fun `playback channel is low importance and private on the lock screen`() {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = manager?.getNotificationChannel(NotificationChannels.PLAYBACK)

        assertNotNull("канал плеера должен быть создан", channel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel?.importance)
        assertEquals(Notification.VISIBILITY_PRIVATE, channel?.lockscreenVisibility)
    }
}

package dev.trainchat.notify

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Partial media access and the Media3 manifest permissions are preserved;
 * the synchronization service remains unexported.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ManifestContractTest {

    @Test
    fun `partial media access and Media3 wake lock are declared`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val requested = context.packageManager
            .getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions
            .orEmpty()
            .toList()

        assertTrue(
            "READ_MEDIA_VISUAL_USER_SELECTED нужен для частичного доступа",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED" in requested,
        )
        assertTrue("WAKE_LOCK declared by Media3 must stay in the APK", "android.permission.WAKE_LOCK" in requested)
        assertTrue("READ_MEDIA_VIDEO нужен для библиотеки", "android.permission.READ_MEDIA_VIDEO" in requested)
    }

    @Test
    fun `sync service is not exported`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getServiceInfo(
                ComponentName(context, dev.trainchat.service.ChatSyncService::class.java),
                PackageManager.ComponentInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getServiceInfo(
                ComponentName(context, dev.trainchat.service.ChatSyncService::class.java),
                0,
            )
        }
        assertFalse("ChatSyncService должен быть exported=false", info.exported)
    }

    @Test
    fun `playback service is a non-exported media playback foreground service`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getServiceInfo(
                ComponentName(context, dev.trainchat.service.PlaybackService::class.java),
                PackageManager.ComponentInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getServiceInfo(
                ComponentName(context, dev.trainchat.service.PlaybackService::class.java),
                0,
            )
        }
        assertFalse("PlaybackService должен быть exported=false", info.exported)
        assertTrue(
            "PlaybackService должен иметь тип mediaPlayback",
            info.foregroundServiceType and android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK != 0,
        )
    }
}

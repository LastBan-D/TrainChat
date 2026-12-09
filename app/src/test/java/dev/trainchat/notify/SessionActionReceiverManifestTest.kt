package dev.trainchat.notify

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Манифест: получатель шторки не экспортирован.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionActionReceiverManifestTest {

    @Test
    fun `receiver is not exported`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val info = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getReceiverInfo(
                ComponentName(context, SessionActionReceiver::class.java),
                PackageManager.ComponentInfoFlags.of(0),
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getReceiverInfo(
                ComponentName(context, SessionActionReceiver::class.java),
                0,
            )
        }
        assertFalse("SessionActionReceiver должен быть android:exported=false", info.exported)
        assertEquals(
            SessionActionReceiver.ACTION_DISCONNECT,
            "dev.trainchat.action.DISCONNECT",
        )
    }
}

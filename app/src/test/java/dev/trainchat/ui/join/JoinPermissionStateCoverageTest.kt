package dev.trainchat.ui.join

import android.Manifest
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Behavioral branch coverage for join permission state, permission results and app settings intent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class JoinPermissionStateCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    private val application: ContextWrapper get() = ApplicationProvider.getApplicationContext()
    private lateinit var latestState: JoinPermissionState
    private lateinit var lifecycleOwner: TestLifecycleOwner

    @Before
    fun setUp() {
        shadowOf(application).denyPermissions(
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.CAMERA,
        )
    }

    private fun str(id: Int) = application.getString(id)

    private class RecordingRegistry : ActivityResultRegistry() {
        data class Launch(
            val requestCode: Int,
            val contract: ActivityResultContract<*, *>,
            val input: Any?,
        )

        val launches = mutableListOf<Launch>()

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            launches += Launch(requestCode, contract, input)
        }
    }

    private class RegistryOwner(private val registry: ActivityResultRegistry) : ActivityResultRegistryOwner {
        override val activityResultRegistry: ActivityResultRegistry get() = registry
    }

    private class TestLifecycleOwner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private fun launchState(
        context: Context = application,
        onCameraDenied: () -> Unit = {},
        onWifiGranted: () -> Unit = {},
    ): RecordingRegistry {
        val resultRegistry = RecordingRegistry()
        lifecycleOwner = TestLifecycleOwner().apply {
            registry.currentState = Lifecycle.State.STARTED
        }
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides context,
                LocalLifecycleOwner provides lifecycleOwner,
                LocalActivityResultRegistryOwner provides RegistryOwner(resultRegistry),
            ) {
                TrainChatTheme {
                    val state = rememberJoinPermissionState(
                        onCameraDenied = onCameraDenied,
                        onWifiGranted = onWifiGranted,
                    )
                    SideEffect { latestState = state }
                }
            }
        }
        compose.waitForIdle()
        return resultRegistry
    }

    private fun state(): JoinPermissionState {
        compose.waitForIdle()
        return latestState
    }

    private fun resume() {
        lifecycleOwner.registry.currentState = Lifecycle.State.RESUMED
        compose.waitForIdle()
    }

    private fun pauseAndResume() {
        lifecycleOwner.registry.currentState = Lifecycle.State.STARTED
        compose.waitForIdle()
        resume()
    }

    @Test
    fun `granted wifi and camera resolve immediately without launching requests`() {
        shadowOf(application).grantPermissions(
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.CAMERA,
        )
        val registry = launchState()
        val initial = state()

        assertTrue(initial.wifiGranted)
        assertTrue(initial.permissionResolved)
        assertTrue(initial.cameraGranted)
        assertFalse(initial.cameraDenied)
        assertTrue("already granted permissions must not launch dialogs", registry.launches.isEmpty())
    }

    @Test
    fun `missing wifi requests wifi then camera and reports both results`() {
        var deniedCount = 0
        var wifiGrantedCount = 0
        val registry = launchState(
            onCameraDenied = { deniedCount += 1 },
            onWifiGranted = { wifiGrantedCount += 1 },
        )
        val initial = state()
        assertFalse(initial.wifiGranted)
        assertFalse(initial.permissionResolved)
        assertFalse(initial.cameraGranted)
        assertFalse(initial.cameraDenied)

        val wifiLaunch = registry.launches.single()
        assertTrue(wifiLaunch.contract is ActivityResultContracts.RequestMultiplePermissions)
        assertTrue(
            (wifiLaunch.input as Array<*>).contains(Manifest.permission.NEARBY_WIFI_DEVICES),
        )

        shadowOf(application).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        registry.dispatchResult<Map<String, Boolean>>(
            wifiLaunch.requestCode,
            mapOf(Manifest.permission.NEARBY_WIFI_DEVICES to true),
        )
        compose.waitForIdle()
        val wifiResolved = state()
        assertTrue(wifiResolved.wifiGranted)
        assertTrue(wifiResolved.permissionResolved)
        assertEquals(1, wifiGrantedCount)
        assertEquals(2, registry.launches.size)
        val cameraLaunch = registry.launches[1]
        assertTrue(cameraLaunch.contract is ActivityResultContracts.RequestPermission)
        assertEquals(Manifest.permission.CAMERA, cameraLaunch.input)

        registry.dispatchResult<Boolean>(cameraLaunch.requestCode, false)
        compose.waitForIdle()
        val cameraDenied = state()
        assertFalse(cameraDenied.cameraGranted)
        assertTrue(cameraDenied.cameraDenied)
        assertEquals(1, deniedCount)

        cameraDenied.requestCamera()
        compose.waitForIdle()
        assertEquals(3, registry.launches.size)
        val retryLaunch = registry.launches[2]
        assertEquals(Manifest.permission.CAMERA, retryLaunch.input)
        registry.dispatchResult<Boolean>(retryLaunch.requestCode, true)
        compose.waitForIdle()
        val cameraGranted = state()
        assertTrue(cameraGranted.cameraGranted)
        assertFalse(cameraGranted.cameraDenied)
        assertEquals("granting camera must not report denial", 1, deniedCount)
    }

    @Test
    fun `rejected empty or unconfirmed wifi results do not request camera`() {
        var wifiGrantedCount = 0
        val registry = launchState(onWifiGranted = { wifiGrantedCount += 1 })
        val firstLaunch = registry.launches.single()

        registry.dispatchResult<Map<String, Boolean>>(
            firstLaunch.requestCode,
            mapOf(Manifest.permission.NEARBY_WIFI_DEVICES to false),
        )
        compose.waitForIdle()
        var current = state()
        assertFalse(current.wifiGranted)
        assertTrue(current.permissionResolved)
        assertEquals(0, wifiGrantedCount)
        assertEquals("rejected wifi must not request camera", 1, registry.launches.size)

        current.requestWifi()
        compose.waitForIdle()
        assertFalse("retry must reset resolved state", state().permissionResolved)
        assertEquals(2, registry.launches.size)
        registry.dispatchResult<Map<String, Boolean>>(registry.launches[1].requestCode, emptyMap())
        compose.waitForIdle()
        current = state()
        assertFalse(current.wifiGranted)
        assertTrue(current.permissionResolved)
        assertEquals(0, wifiGrantedCount)
        assertEquals(2, registry.launches.size)

        current.requestWifi()
        compose.waitForIdle()
        assertEquals(3, registry.launches.size)
        registry.dispatchResult<Map<String, Boolean>>(
            registry.launches[2].requestCode,
            mapOf(Manifest.permission.NEARBY_WIFI_DEVICES to true),
        )
        compose.waitForIdle()
        current = state()
        assertFalse("system permission must confirm OS grant", current.wifiGranted)
        assertTrue(current.permissionResolved)
        assertEquals(0, wifiGrantedCount)
        assertEquals("unconfirmed OS grant must not request camera", 3, registry.launches.size)
    }

    @Test
    fun `wifi already granted but camera missing requests camera immediately`() {
        shadowOf(application).grantPermissions(Manifest.permission.NEARBY_WIFI_DEVICES)
        val registry = launchState()
        val initial = state()

        assertTrue(initial.wifiGranted)
        assertTrue(initial.permissionResolved)
        assertFalse(initial.cameraGranted)
        val launch = registry.launches.single()
        assertTrue(launch.contract is ActivityResultContracts.RequestPermission)
        assertEquals(Manifest.permission.CAMERA, launch.input)

        registry.dispatchResult<Boolean>(launch.requestCode, true)
        compose.waitForIdle()
        val granted = state()
        assertTrue(granted.cameraGranted)
        assertFalse(granted.cameraDenied)
    }

    @Test
    fun `resume rechecks both permissions and notifies wifi only when granted`() {
        var wifiGrantedCount = 0
        launchState(onWifiGranted = { wifiGrantedCount += 1 })

        resume()
        var current = state()
        assertFalse(current.wifiGranted)
        assertFalse(current.cameraGranted)
        assertTrue(current.cameraDenied)
        assertTrue(current.permissionResolved)
        assertEquals("denied wifi must not notify", 0, wifiGrantedCount)

        shadowOf(application).grantPermissions(
            Manifest.permission.NEARBY_WIFI_DEVICES,
            Manifest.permission.CAMERA,
        )
        pauseAndResume()
        current = state()
        assertTrue(current.wifiGranted)
        assertTrue(current.cameraGranted)
        assertFalse(current.cameraDenied)
        assertEquals(1, wifiGrantedCount)

        shadowOf(application).denyPermissions(Manifest.permission.CAMERA)
        pauseAndResume()
        current = state()
        assertTrue(current.wifiGranted)
        assertFalse(current.cameraGranted)
        assertTrue(current.cameraDenied)
        assertEquals(2, wifiGrantedCount)
    }

    @Test
    fun `open app settings starts details intent and swallows launch failure`() {
        val started = mutableListOf<Intent>()
        val recording = object : ContextWrapper(application) {
            override fun startActivity(intent: Intent?) {
                if (intent != null) started += intent
            }
        }
        launchState(context = recording)
        state().openAppSettings()

        val intent = started.single()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
        assertEquals("package:${application.packageName}", intent.dataString)
    }

    @Test
    fun `open app settings ignores activity launch failures`() {
        val attempts = mutableListOf<Intent>()
        val failing = object : ContextWrapper(application) {
            override fun startActivity(intent: Intent?) {
                attempts += checkNotNull(intent)
                throw SecurityException("settings unavailable")
            }
        }
        launchState(context = failing)
        state().openAppSettings()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, attempts.single().action)
    }

    @Test
    fun `camera denied card renders localized copy and fires both actions`() {
        var allowCalls = 0
        var settingsCalls = 0
        compose.setContent {
            TrainChatTheme {
                JoinCameraDeniedCard(
                    onAllow = { allowCalls += 1 },
                    onOpenSettings = { settingsCalls += 1 },
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.join_camera_permission_title)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_camera_permission_body)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_allow)).performClick()
        compose.onNodeWithText(str(R.string.common_open_settings)).performClick()
        assertEquals(1, allowCalls)
        assertEquals(1, settingsCalls)
    }

    @Test
    fun `checking permissions indicator shows waiting copy`() {
        compose.setContent { TrainChatTheme { JoinCheckingPermissions() } }
        compose.waitForIdle()
        compose.onNodeWithText(str(R.string.join_checking_permissions)).assertIsDisplayed()
    }

    @Test
    fun `state callbacks request wifi and camera through launchers`() {
        val registry = launchState()
        val current = state()
        current.requestWifi()
        compose.waitForIdle()
        assertEquals(2, registry.launches.size)
        assertTrue(registry.launches.last().contract is ActivityResultContracts.RequestMultiplePermissions)

        current.requestCamera()
        compose.waitForIdle()
        assertEquals(3, registry.launches.size)
        assertTrue(registry.launches.last().contract is ActivityResultContracts.RequestPermission)
        assertEquals(Manifest.permission.CAMERA, registry.launches.last().input)

        shadowOf(application).grantPermissions(Manifest.permission.CAMERA)
        pauseAndResume()
        state().requestCamera()
        compose.waitForIdle()
        assertEquals("granted camera must not relaunch permission dialog", 3, registry.launches.size)
    }
}

package dev.trainchat

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.data.AndroidKeyStoreCipher
import dev.trainchat.data.AtomicFileWriter
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.di.appGraph
import dev.trainchat.media.MediaPermissions
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern
import kotlin.io.path.createTempDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Инструментированный smoke на настоящем устройстве/эмуляторе.
 *
 * Robolectric-тесты (`UiSmokeTest`) проверяют композицию на подменённой
 * платформе; здесь важно, что Activity реально создаётся, `appGraph`
 * инициализируется, а Compose-дерево строится на настоящем Android.
 *
 * Тест отказа в разрешении рассчитан на чистую установку: `:app:connectedDebugAndroidTest`
 * переустанавливает приложение, но при повторных запусках через `am instrument`
 * на том же эмуляторе доступ к медиа мог уже выдаться. Такой случай тест
 * ловит сразу по `checkSelfPermission`, а не ждёт полный таймаут диалога;
 * лечение — `pm clear dev.trainchat` (или удаление пакетов) перед прогоном.
 */
@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Before
    fun resetConnection() {
        appGraph.connection.disconnect()
    }

    @Test
    fun homeScreenOpens() {
        compose.onNodeWithText(appText(R.string.app_name)).assertIsDisplayed()
        compose.onNodeWithText(appText(R.string.common_watch_together)).assertIsDisplayed()
        compose.onNodeWithText(appText(R.string.common_start)).assertIsDisplayed()
    }

    @Test
    fun homeSurvivesLandscapeRotation() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        try {
            device.setOrientationLeft()
            assertTrue(device.wait(Until.hasObject(By.text(appText(R.string.common_watch_together))), 10_000))
            assertTrue(device.hasObject(By.text(appText(R.string.common_start))))
        } finally {
            device.setOrientationNatural()
        }
    }

    @Test
    fun secureScreenSetsAndClearsWindowFlag() {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        compose.onNodeWithText(appText(R.string.common_start)).performClick()
        compose.onNodeWithText(appText(R.string.common_join_room)).performClick()
        compose.waitForIdle()
        assertTrue(
            compose.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0,
        )

        // Join requests camera on entry; dismiss the system dialog before returning.
        denyPermissionDialog(timeoutMillis = 10_000)
        device.pressBack()
        compose.waitForIdle()
        compose.onNodeWithText(appText(R.string.common_watch_together)).assertIsDisplayed()
        assertEquals(
            0,
            compose.activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE,
        )
    }

    @Test
    fun roomHistorySaveFailureCanBeRetriedFromTheBanner() {
        val context = compose.activity.applicationContext
        val directory = createTempDirectory(context.cacheDir.toPath(), "room-retry-").toFile()
        val isolatedContext = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = directory
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences(directory.name, mode)
        }
        val failRename = AtomicBoolean(true)
        val writer = AtomicFileWriter(rename = { source, target ->
            !failRename.get() && AtomicFileWriter.atomicReplace(source, target)
        })
        val repository = RoomHistoryRepository
        repository.resetForTests(AndroidKeyStoreCipher, writer)
        try {
            repository.init(isolatedContext)
            repository.rememberAsync(
                PairingPayload(
                    port = 8988,
                    pskBase64 = Base64.getEncoder().encodeToString(ByteArray(32)),
                    displayName = "Room history test",
                ),
                peerName = null,
                wasHost = false,
            )
            val error = context.getString(R.string.rooms_history_save_error)
            waitForText(error)
            compose.onNodeWithText(error).assertIsDisplayed()
            failRename.set(false)
            compose.onNodeWithText(context.getString(R.string.action_retry)).performClick()
            compose.waitUntil(10_000) { repository.issue.value == null }
            assertNull(repository.issue.value)
            assertTrue(File(directory, "room_history.enc").isFile)
            compose.onNodeWithText(error).assertDoesNotExist()
        } finally {
            repository.resetForTests(AndroidKeyStoreCipher)
            repository.init(context)
            context.deleteSharedPreferences(directory.name)
            directory.deleteRecursively()
        }
    }

    @Test
    fun bottomNavigationSwitchesScreens() {
        openTab(appText(R.string.common_rooms))
        waitForText(appText(R.string.rooms_subtitle))
        compose.onNodeWithText(appText(R.string.rooms_recent_title)).assertIsDisplayed()

        openTab(appText(R.string.common_library))
        waitForText(appText(R.string.lib_search_hint))

        openTab(appText(R.string.common_settings))
        waitForText(appText(R.string.settings_audio_offset_title))

        openTab(appText(R.string.common_home))
        waitForText(appText(R.string.home_tagline))
        compose.onNodeWithText(appText(R.string.common_start)).assertIsDisplayed()
    }

    @Test
    fun libraryToolbarOpensSystemDocumentPicker() {
        openTab(appText(R.string.common_library))
        waitForText(appText(R.string.lib_search_hint))

        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val addButton = checkNotNull(device.wait(Until.findObject(By.desc(appText(R.string.common_add_movie))), 10_000))
        addButton.click()

        try {
            val packagePattern = Pattern.compile("com\\.(android|google\\.android)\\.documentsui")
            assertTrue(
                "toolbar button must be reachable outside the system status bar",
                device.wait(Until.hasObject(By.pkg(packagePattern)), 15_000),
            )
        } finally {
            device.pressBack()
        }
    }

    // Opt in on a disposable emulator with TrainGrant.mp4 in DocumentsUI Recents.
    @Test
    fun persistedDocumentReadSurvivesRestart() {
        val phase = InstrumentationRegistry.getArguments().getString("safPhase")
        org.junit.Assume.assumeTrue(phase == "pick" || phase == "verify")
        val resolver = compose.activity.contentResolver
        if (phase == "pick") {
            openTab(appText(R.string.common_library))
            waitForText(appText(R.string.lib_search_hint))
            val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
            checkNotNull(device.wait(Until.findObject(By.desc(appText(R.string.common_add_movie))), 10_000)).click()
            checkNotNull(device.wait(Until.findObject(By.text("TrainGrant.mp4")), 20_000)).click()
        }
        compose.waitUntil(20_000) {
            dev.trainchat.data.SettingsStore.movieName == "TrainGrant.mp4" &&
                dev.trainchat.media.MovieSelectionStore.uri.value != null
        }
        val uri = checkNotNull(dev.trainchat.media.MovieSelectionStore.uri.value)
        assertTrue(resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission })
        checkNotNull(resolver.openInputStream(uri)).use { assertTrue(it.read() >= 0) }
    }

    @Test
    fun createRoomOpensAndReturns() {
        compose.onNodeWithText(appText(R.string.common_start)).performClick()
        waitForText(appText(R.string.common_create_room))
        compose.onNodeWithText(appText(R.string.common_create_room)).performClick()

        waitForText(appText(R.string.create_title))
        compose.onNodeWithText(appText(R.string.create_intro))
            .assertIsDisplayed()
        compose.onNodeWithText(appText(R.string.create_ble_room)).assertIsDisplayed()
        compose.onAllNodesWithText(appText(R.string.create_ble_room)).assertCountEquals(1)

        compose.onNodeWithText(appText(R.string.common_back)).performClick()
        waitForText(appText(R.string.app_name))
        compose.onNodeWithText(appText(R.string.common_start)).assertIsDisplayed()
    }

    @Test
    fun mediaPermissionDeniedShowsRetryError() {
        // Сценарий отказа проверяем на библиотеке, а не на экране
        // присоединения: его первая отрисовка в debug-сборке на эмуляторе
        // с программным рендером занимает десятки секунд, а текст ошибки
        // медиа-доступа не зависит от состояния подключения и не исчезает.
        openTab(appText(R.string.common_library))
        waitForText(appText(R.string.lib_scan))

        // Fail-fast вместо 120 с ожидания диалога, которого не будет:
        // доступ уже выдан с прошлого запуска на этом эмуляторе.
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertFalse(
            "media permission already granted - reinstall the app cleanly before this test",
            MediaPermissions.hasAccess(Build.VERSION.SDK_INT) { permission ->
                context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            },
        )

        compose.onNodeWithText(appText(R.string.lib_scan)).performClick()
        // Первый диалог обязан появиться: иначе установка не чистая
        // (доступ уже выдан) или образ не совпал ни с одним селектором.
        assertTrue(
            "permission dialog did not appear - clean install?",
            denyPermissionDialog(timeoutMillis = 120_000),
        )

        waitForText(appText(R.string.lib_error_no_permission), timeoutMillis = 60_000)
        compose.onNodeWithText(appText(R.string.lib_scan)).assertIsDisplayed()

        // Повтор запроса: диалог может как появиться снова, так и сразу
        // вернуть отказ после первого запрета (auto-deny, ждать тут нечего).
        // Проверяем, что кнопка повтора кликабельна и состояние ошибки не
        // сбросилось; сам факт повторного callback тем же текстом ошибки
        // по UI не отличить, поэтому диалог ждём недолго и результат
        // второго ожидания не требуем.
        compose.onNodeWithText(appText(R.string.lib_scan)).performClick()
        denyPermissionDialog(timeoutMillis = 15_000)
        waitForText(appText(R.string.lib_error_no_permission), timeoutMillis = 60_000)
        compose.onNodeWithText(appText(R.string.lib_scan)).assertIsDisplayed()
    }

    private fun appText(resource: Int): String = compose.activity.getString(resource)

    private fun openTab(label: String) {
        compose.onNode((hasContentDescription(label) or hasText(label)) and isSelectable()).performClick()
    }

    private fun waitForText(text: String, timeoutMillis: Long = 15_000) {
        compose.waitUntil(timeoutMillis) {
            // Пока системный диалог разрешений наверху, Compose-правило не
            // видит ни одного корневого узла и бросает IllegalStateException.
            // Это не повод падать: ждём, пока приложение снова станет активным.
            try {
                compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
            } catch (e: IllegalStateException) {
                false
            }
        }
    }

    /**
     * Нажимает «Запретить» в системном диалоге, если он появился.
     *
     * Селектор — полное имя ресурса: голое `permission_deny_button` с полным
     * именем узла не совпадает. Пакет зависит от образа (`com.google.android.*`
     * на Google-образах, `com.android.*` на AOSP), поэтому пробуем оба полных
     * имени и текстовые варианты кнопки.
     */
    private fun denyPermissionDialog(timeoutMillis: Long): Boolean {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val selectors = listOf(
            By.res("com.android.permissioncontroller", "permission_deny_button"),
            By.res("com.google.android.permissioncontroller", "permission_deny_button"),
            By.text("Don\u2019t allow"),
            By.text("Don't allow"),
            By.text("Запретить"),
        )
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            val deny = selectors.firstNotNullOfOrNull { device.findObject(it) }
            if (deny != null) {
                // Диалог может быть уже найден, но ещё не принимать ввод:
                // клик по такому окну теряется с NO_INPUT_CHANNEL. Повторяем
                // нажатие, пока окно разрешений действительно не закроется.
                if (runCatching { deny.click() }.isFailure) {
                    Thread.sleep(200)
                    continue
                }
                val dismissDeadline = System.currentTimeMillis() + 5_000
                while (System.currentTimeMillis() < dismissDeadline) {
                    if (selectors.none { device.findObject(it) != null }) return true
                    Thread.sleep(200)
                }
            }
            Thread.sleep(500)
        }
        return false
    }
}

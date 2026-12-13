package dev.trainchat

import androidx.compose.ui.test.assertIsDisplayed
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
import dev.trainchat.di.AppGraph
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Инструментированный smoke на настоящем устройстве/эмуляторе.
 *
 * Robolectric-тесты (`UiSmokeTest`) проверяют композицию на подменённой
 * платформе; здесь важно, что Activity реально создаётся, `AppGraph`
 * инициализируется, а Compose-дерево строится на настоящем Android.
 *
 * Тест отказа в разрешении рассчитан на чистую установку: если Wi-Fi-доступ
 * уже выдан, системный диалог не появится и карточка отказа не покажется.
 * Перед прогоном удаляйте `dev.trainchat` и `dev.trainchat.test`.
 */
@RunWith(AndroidJUnit4::class)
class MainActivitySmokeTest {

    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Before
    fun resetConnection() {
        AppGraph.connection.disconnect()
    }

    @Test
    fun homeScreenOpens() {
        compose.onNodeWithText("TrainChat").assertIsDisplayed()
        compose.onNodeWithText("Смотреть вместе").assertIsDisplayed()
        compose.onNodeWithText("Начать").assertIsDisplayed()
    }

    @Test
    fun bottomNavigationSwitchesScreens() {
        openTab("Комнаты")
        waitForText("Локальная сеть, без интернета")
        compose.onNodeWithText("Недавние комнаты").assertIsDisplayed()

        openTab("Библиотека")
        waitForText("Поиск по библиотеке")

        openTab("Настройки")
        waitForText("Сдвиг звука")

        openTab("Главная")
        waitForText("Кино рядом, без интернета")
        compose.onNodeWithText("Начать").assertIsDisplayed()
    }

    @Test
    fun createRoomOpensAndReturns() {
        compose.onNodeWithText("Начать").performClick()
        waitForText("Создать комнату")
        compose.onNodeWithText("Создать комнату").performClick()

        waitForText("Новая комната")
        compose.onNodeWithText("Создайте комнату и покажите QR-код второму устройству.")
            .assertIsDisplayed()
        compose.onNodeWithText("Создать точку доступа").assertIsDisplayed()
        compose.onNodeWithText("Использовать общую сеть").assertIsDisplayed()

        compose.onNodeWithText("Назад").performClick()
        waitForText("TrainChat")
        compose.onNodeWithText("Начать").assertIsDisplayed()
    }

    @Test
    fun wifiPermissionDeniedShowsRetry() {
        compose.onNodeWithText("Начать").performClick()
        waitForText("Присоединиться")
        compose.onNodeWithText("Присоединиться").performClick()

        denyPermissionDialog()

        waitForText("Нужен доступ к Wi-Fi")
        compose.onNodeWithText("Разрешить").assertIsDisplayed()

        // Повтор запроса: диалог может как появиться снова, так и сразу
        // вернуть отказ после первого запрета. В обоих случаях карточка
        // с кнопкой повтора должна остаться на месте.
        compose.onNodeWithText("Разрешить").performClick()
        denyPermissionDialog(timeoutMillis = 4_000)
        waitForText("Нужен доступ к Wi-Fi")
        compose.onNodeWithText("Разрешить").assertIsDisplayed()
    }

    private fun openTab(label: String) {
        compose.onNode(hasText(label) and isSelectable()).performClick()
    }

    private fun waitForText(text: String, timeoutMillis: Long = 5_000) {
        compose.waitUntil(timeoutMillis) {
            compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /**
     * Нажимает «Запретить» в системном диалоге, если он появился.
     *
     * `permission_deny_button` одинаков на AOSP и Google-образцах API 31–36;
     * пакет указывать нельзя: на разных образах он `com.android.*` или
     * `com.google.android.*`.
     */
    private fun denyPermissionDialog(timeoutMillis: Long = 5_000) {
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        device.wait(Until.findObject(By.res("permission_deny_button")), timeoutMillis)?.click()
    }
}

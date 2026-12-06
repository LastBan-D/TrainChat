package dev.trainchat.ui

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.di.AppGraph
import dev.trainchat.ui.screens.ChatScreen
import dev.trainchat.ui.screens.HomeScreen
import dev.trainchat.ui.screens.SettingsScreen
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Smoke-проверка экранов без телефона: Robolectric + Compose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@Suppress("DEPRECATION")
class UiSmokeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Before
    fun setUp() {
        AppGraph.init(ApplicationProvider.getApplicationContext())
        AppGraph.chat.clear()
    }

    @Test
    fun `home screen shows title and cards`() {
        composeTestRule.setContent {
            TrainChatTheme {
                HomeScreen(
                    onCreateRoom = {},
                    onJoinRoom = {},
                    onLibrary = {},
                    onChat = {},
                    onSettings = {},
                )
            }
        }

        composeTestRule.onNodeWithText("TrainChat").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Создать комнату").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Присоединиться").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Библиотека фильмов").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Не подключено").fetchSemanticsNode()
    }

    @Test
    fun `chat screen sends text from composer`() {
        composeTestRule.setContent {
            TrainChatTheme {
                ChatScreen(onBack = {})
            }
        }

        composeTestRule.onNodeWithText("Пока нет сообщений").fetchSemanticsNode()

        composeTestRule.onNodeWithText("Сообщение").performTextInput("привет")
        composeTestRule.onNodeWithText("→").performClick()

        composeTestRule.onNodeWithText("привет").fetchSemanticsNode()
    }

    @Test
    fun `long press opens message actions and reply banner`() {
        composeTestRule.setContent {
            TrainChatTheme {
                ChatScreen(onBack = {})
            }
        }

        composeTestRule.onNodeWithText("Сообщение").performTextInput("привет")
        composeTestRule.onNodeWithText("→").performClick()

        composeTestRule.onNodeWithText("привет").performTouchInput { longClick() }
        composeTestRule.onNodeWithText("Ответить").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Удалить").fetchSemanticsNode()

        composeTestRule.onNodeWithText("Ответить").performClick()
        composeTestRule.onNodeWithText("Ответ").fetchSemanticsNode()
    }

    @Test
    fun `settings screen exposes actions`() {
        composeTestRule.setContent {
            TrainChatTheme {
                SettingsScreen(onBack = {}, onDiagnostics = {})
            }
        }

        composeTestRule.onNodeWithText("Сдвиг звука: 0 мс").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Очистить историю").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Отключиться от собеседника").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Диагностика соединения").fetchSemanticsNode()
    }
}

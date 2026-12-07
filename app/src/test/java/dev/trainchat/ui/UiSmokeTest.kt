package dev.trainchat.ui

import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.di.AppGraph
import dev.trainchat.ui.components.TcBottomNav
import dev.trainchat.ui.screens.ChatScreen
import dev.trainchat.ui.screens.HomeScreen
import dev.trainchat.ui.screens.JoinRoomScreen
import dev.trainchat.ui.screens.LibraryScreen
import dev.trainchat.ui.screens.RoomsScreen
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
                    onRooms = {},
                    onWatch = {},
                    onOpenChat = {},
                    onRestoreSession = {},
                )
            }
        }

        composeTestRule.onNodeWithText("TrainChat").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Смотреть вместе").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Начать").performClick()
        composeTestRule.onNodeWithText("Создать комнату").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Присоединиться").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Библиотека").fetchSemanticsNode()
    }

    @Test
    fun `home renders in dark theme`() {
        composeTestRule.setContent {
            TrainChatTheme(darkTheme = true) {
                HomeScreen(
                    onCreateRoom = {},
                    onJoinRoom = {},
                    onLibrary = {},
                    onRooms = {},
                    onWatch = {},
                    onOpenChat = {},
                    onRestoreSession = {},
                )
            }
        }

        composeTestRule.onNodeWithText("TrainChat").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Смотреть вместе").fetchSemanticsNode()
    }

    @Test
    fun `bottom nav exposes four root sections`() {
        composeTestRule.setContent {
            TrainChatTheme {
                TcBottomNav(currentRoute = "home", onNavigate = {})
            }
        }

        composeTestRule.onNodeWithText("Главная").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Библиотека").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Комнаты").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Настройки").fetchSemanticsNode()
    }

    @Test
    fun `join screen renders without starting a connection`() {
        composeTestRule.setContent {
            TrainChatTheme {
                JoinRoomScreen(
                    onBack = {},
                    onOpenChat = {},
                    onOpenWatch = {},
                )
            }
        }

        composeTestRule.onNodeWithText("Присоединиться").fetchSemanticsNode()
    }

    @Test
    fun `empty library explains how to add a movie`() {
        composeTestRule.setContent {
            TrainChatTheme {
                LibraryScreen(onOpenPlayer = {})
            }
        }

        composeTestRule.onNodeWithText("Библиотека пуста").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Добавить фильм").fetchSemanticsNode()
    }

    @Test
    fun `rooms screen offers create and join`() {
        composeTestRule.setContent {
            TrainChatTheme {
                RoomsScreen(
                    onCreateRoom = {},
                    onJoinRoom = {},
                    onOpenWatch = {},
                    onOpenChat = {},
                )
            }
        }

        composeTestRule.onNodeWithText("Создать комнату").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Присоединиться").fetchSemanticsNode()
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
                SettingsScreen(onDiagnostics = {})
            }
        }

        composeTestRule.onNodeWithText("Сдвиг звука").fetchSemanticsNode()
        composeTestRule.onNodeWithText("0 мс").fetchSemanticsNode()
        composeTestRule.onNode(hasScrollAction())
            .performScrollToNode(hasText("Открыть диагностику"))
        composeTestRule.onNodeWithText("Очистить историю сообщений").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Очистить историю комнат").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Открыть диагностику").fetchSemanticsNode()
    }
}

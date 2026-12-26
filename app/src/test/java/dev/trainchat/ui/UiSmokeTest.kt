package dev.trainchat.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.chat.ChatRepository
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.connect.ConnectionManager
import dev.trainchat.connect.SessionHistory
import dev.trainchat.data.InstallTokenCipher
import dev.trainchat.data.RoomHistoryRepository
import dev.trainchat.data.SettingsStore
import dev.trainchat.media.MediaLibraryStore
import dev.trainchat.media.MovieSelectionStore
import dev.trainchat.sync.SyncEngine
import dev.trainchat.ui.components.TcBottomNav
import dev.trainchat.ui.screens.ChatScreen
import dev.trainchat.ui.screens.HomeScreen
import dev.trainchat.ui.screens.JoinRoomScreen
import dev.trainchat.ui.screens.LibraryScreen
import dev.trainchat.ui.screens.PlayerScreen
import dev.trainchat.ui.screens.RoomsScreen
import dev.trainchat.ui.screens.SettingsScreen
import dev.trainchat.ui.state.ChatStateStore
import dev.trainchat.ui.state.HomeStateHolder
import dev.trainchat.ui.state.JoinStateHolder
import dev.trainchat.ui.state.LibraryStateHolder
import dev.trainchat.ui.state.PlayerStateHolder
import dev.trainchat.ui.state.RoomsStateHolder
import dev.trainchat.ui.state.SettingsStateHolder
import dev.trainchat.ui.theme.TrainChatTheme
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Smoke-проверка экранов без телефона: Robolectric + Compose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
@Suppress("DEPRECATION")
class UiSmokeTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var screenChat: ChatStateStore
    private lateinit var playerState: PlayerStateHolder
    private lateinit var joinState: JoinStateHolder
    private lateinit var settingsState: SettingsStateHolder
    private lateinit var scope: CoroutineScope
    private lateinit var homeState: HomeStateHolder
    private lateinit var libraryState: LibraryStateHolder
    private lateinit var roomsState: RoomsStateHolder

    @Before
    fun setUp() {
        InstallTokenCipher.setKeySourceForTesting {
            SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
        }
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        context.getSharedPreferences("trainchat", android.content.Context.MODE_PRIVATE).edit().clear().commit()
        SettingsStore.init(context)
        MediaLibraryStore.init(context)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val transport = SwitchableTransport(scope)
        val repository = ChatRepository(
            transport = transport,
            scope = scope,
            expectedRoom = { "ui-smoke-room" },
        ).apply {
            start()
            runBlocking { switchRoom("ui-smoke-room") }
        }
        val connection = ConnectionManager(
            context = context,
            scope = scope,
            deviceName = "UI test",
            transport = transport,
            localDeviceId = "ui-test-device",
            sessionHistory = SessionHistory.None,
        )
        val sync = SyncEngine(transport = transport, scope = scope, isHost = { false })
        screenChat = ChatStateStore(repository, connection, transport)
        playerState = PlayerStateHolder(screenChat, connection, sync) { }
        joinState = JoinStateHolder(connection)
        settingsState = SettingsStateHolder(connection, repository)
        homeState = HomeStateHolder(connection, repository, RoomHistoryRepository.lastSession) { false }
        libraryState = LibraryStateHolder(connection, {}, {}, { _, _ -> })
        roomsState = RoomsStateHolder(connection, RoomHistoryRepository.entries, {})
    }

    @After
    fun tearDown() {
        scope.cancel()
        MediaLibraryStore.resetForTests()
    }

    @Test
    fun `player with no movie links to the library`() {
        MovieSelectionStore.clear()
        var libraryOpened = false
        composeTestRule.setContent {
            TrainChatTheme {
                PlayerScreen(
                    onBack = {},
                    onOpenChat = {},
                    onOpenSettings = {},
                    onOpenDiagnostics = {},
                    onOpenLibrary = { libraryOpened = true },
                    onFullscreenChange = {},
                    state = playerState,
                )
            }
        }

        composeTestRule.onNodeWithText("Выберите фильм").assertIsDisplayed()
        composeTestRule.onNodeWithText("Открыть библиотеку").performClick()
        assertTrue(libraryOpened)
    }

    @Test
    fun `home screen shows title and cards`() {
        var createRoomClicked = false
        var joinRoomClicked = false
        composeTestRule.setContent {
            TrainChatTheme {
                HomeScreen(
                    onCreateRoom = { createRoomClicked = true },
                    onJoinRoom = { joinRoomClicked = true },
                    onLibrary = {},
                    onRooms = {},
                    onWatch = {},
                    onOpenChat = {},
                    onRestoreSession = {},
                    state = homeState,
                )
            }
        }

        composeTestRule.onNodeWithText("TrainChat").fetchSemanticsNode()
        // Заголовок реально виден на экране и текст совпадает дословно.
        composeTestRule.onNodeWithText("TrainChat").assertIsDisplayed()
        composeTestRule.onNodeWithText("TrainChat").assertTextEquals("TrainChat")
        composeTestRule.onNodeWithText("Смотреть вместе").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Смотреть вместе").assertIsDisplayed()
        composeTestRule.onNodeWithText("Смотреть вместе").assertTextEquals("Смотреть вместе")
        // «Начать» — рабочая кнопка, а не декоративный текст.
        composeTestRule.onNodeWithText("Начать").assertIsEnabled()
        composeTestRule.onNodeWithText("Начать").performClick()
        composeTestRule.onNodeWithText("Создать комнату").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Создать комнату").assertIsEnabled()
        // Клик по кнопке действительно вызывает колбэк, а не просто рисуется.
        composeTestRule.onNodeWithText("Создать комнату").performClick()
        assertTrue("onCreateRoom должен сработать", createRoomClicked)
        // Лист закрылся — открываем заново, чтобы проверить второе действие.
        composeTestRule.onNodeWithText("Начать").performClick()
        composeTestRule.onNodeWithText("Присоединиться").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Присоединиться").assertIsEnabled()
        composeTestRule.onNodeWithText("Присоединиться").performClick()
        assertTrue("onJoinRoom должен сработать", joinRoomClicked)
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
                    state = homeState,
                )
            }
        }

        composeTestRule.onNodeWithText("TrainChat").fetchSemanticsNode()
        composeTestRule.onNodeWithText("TrainChat").assertIsDisplayed()
        composeTestRule.onNodeWithText("TrainChat").assertTextEquals("TrainChat")
        composeTestRule.onNodeWithText("Смотреть вместе").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Смотреть вместе").assertIsDisplayed()
        composeTestRule.onNodeWithText("Смотреть вместе").assertTextEquals("Смотреть вместе")
    }

    @Test
    fun `bottom nav exposes four root sections`() {
        var navigatedTo: String? = null
        composeTestRule.setContent {
            TrainChatTheme {
                TcBottomNav(currentRoute = "home", onNavigate = { navigatedTo = it })
            }
        }

        composeTestRule.onNodeWithText("Главная").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Главная").assertIsDisplayed()
        composeTestRule.onNodeWithText("Главная").assertTextEquals("Главная")
        composeTestRule.onNodeWithText("Библиотека").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Библиотека").assertIsDisplayed()
        composeTestRule.onNodeWithText("Библиотека").assertTextEquals("Библиотека")
        composeTestRule.onNodeWithText("Комнаты").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Комнаты").assertIsDisplayed()
        composeTestRule.onNodeWithText("Комнаты").assertTextEquals("Комнаты")
        composeTestRule.onNodeWithText("Настройки").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Настройки").assertIsDisplayed()
        composeTestRule.onNodeWithText("Настройки").assertTextEquals("Настройки")

        // Клик по вкладке отдаёт её маршрут, а не только подсвечивает иконку.
        composeTestRule.onNodeWithText("Комнаты").performClick()
        assertEquals("rooms", navigatedTo)
    }

    @Test
    fun `bottom nav keeps accessible labels without visual overflow at 200 percent`() {
        composeTestRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
                TrainChatTheme {
                    TcBottomNav(currentRoute = "home", onNavigate = {})
                }
            }
        }

        composeTestRule.onNodeWithContentDescription("Главная").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Библиотека").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Комнаты").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Настройки").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Библиотека").assertCountEquals(0)
    }

    @Test
    fun `join screen renders without starting a connection`() {
        var backClicked = false
        composeTestRule.setContent {
            TrainChatTheme {
                JoinRoomScreen(
                    onBack = { backClicked = true },
                    onOpenChat = {},
                    onOpenWatch = {},
                    state = joinState,
                )
            }
        }

        composeTestRule.onNodeWithText("Присоединиться").fetchSemanticsNode()
        // Заголовок в топбаре виден и не совпадает с подзаголовками.
        composeTestRule.onNodeWithText("Присоединиться").assertIsDisplayed()
        composeTestRule.onNodeWithText("Присоединиться").assertTextEquals("Присоединиться")
        // «Назад» — рабочая кнопка: колбэк вызывается по клику.
        composeTestRule.onNodeWithText("Назад").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Назад").assertIsEnabled()
        composeTestRule.onNodeWithText("Назад").assertTextEquals("Назад")
        composeTestRule.onNodeWithText("Назад").performClick()
        assertTrue("onBack должен сработать", backClicked)
    }

    @Test
    fun `empty library explains how to add a movie`() {
        composeTestRule.setContent {
            TrainChatTheme {
                LibraryScreen(onOpenPlayer = {}, state = libraryState)
            }
        }

        composeTestRule.onNodeWithText("Библиотека пуста").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Библиотека пуста").assertIsDisplayed()
        composeTestRule.onNodeWithText("Библиотека пуста").assertTextEquals("Библиотека пуста")
        composeTestRule.onNodeWithText("Добавить фильм").fetchSemanticsNode()
        // Кнопка действия пустого состояния — активна ( SAF-пикер по клику ).
        composeTestRule.onNodeWithText("Добавить фильм").assertIsDisplayed()
        composeTestRule.onNodeWithText("Добавить фильм").assertIsEnabled()
        composeTestRule.onNodeWithText("Добавить фильм").assertTextEquals("Добавить фильм")
    }

    @Test
    fun `library search has a reset action when it finds nothing`() {
        composeTestRule.setContent {
            TrainChatTheme {
                LibraryScreen(onOpenPlayer = {}, state = libraryState)
            }
        }

        composeTestRule.onNodeWithText("Поиск по библиотеке").performTextInput("нет такого фильма")
        composeTestRule.onNodeWithText("Ничего не найдено").assertIsDisplayed()
        composeTestRule.onNodeWithText("Сбросить поиск").performClick()
        composeTestRule.onNodeWithText("Библиотека пуста").assertIsDisplayed()
    }

    @Test
    fun `rooms screen offers create and join`() {
        var createRoomClicked = false
        var joinRoomClicked = false
        composeTestRule.setContent {
            TrainChatTheme {
                RoomsScreen(
                    onCreateRoom = { createRoomClicked = true },
                    onJoinRoom = { joinRoomClicked = true },
                    onOpenWatch = {},
                    onOpenChat = {},
                    state = roomsState,
                )
            }
        }

        composeTestRule.onNodeWithText("Создать комнату").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Создать комнату").assertIsDisplayed()
        composeTestRule.onNodeWithText("Создать комнату").assertTextEquals("Создать комнату")
        composeTestRule.onNodeWithText("Присоединиться").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Присоединиться").assertIsDisplayed()
        composeTestRule.onNodeWithText("Присоединиться").assertTextEquals("Присоединиться")

        // Обе кнопки активны и по клику отдают свои колбэки.
        composeTestRule.onNodeWithText("Создать комнату").assertIsEnabled()
        composeTestRule.onNodeWithText("Создать комнату").performClick()
        assertTrue("onCreateRoom должен сработать", createRoomClicked)
        composeTestRule.onNodeWithText("Присоединиться").assertIsEnabled()
        composeTestRule.onNodeWithText("Присоединиться").performClick()
        assertTrue("onJoinRoom должен сработать", joinRoomClicked)
    }

    @Test
    fun `chat screen sends text from composer`() {
        composeTestRule.setContent {
            TrainChatTheme {
                ChatScreen(onBack = {}, state = screenChat)
            }
        }

        composeTestRule.onNodeWithText("Пока нет сообщений").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Пока нет сообщений").assertIsDisplayed()
        composeTestRule.onNodeWithText("Пока нет сообщений")
            .assertTextEquals("Пока нет сообщений")

        // Отправка заблокирована, пока в поле пусто.
        composeTestRule.onNodeWithText("→").assertIsNotEnabled()

        composeTestRule.onNodeWithText("Сообщение").performTextInput("привет")
        // После ввода текста кнопка отправки разблокируется.
        composeTestRule.onNodeWithText("→").assertIsEnabled()
        composeTestRule.onNodeWithText("→").performClick()

        // Клик реально отправил сообщение: оно появилось в ленте.
        composeTestRule.onNodeWithText("привет").fetchSemanticsNode()
        composeTestRule.onNodeWithText("привет").assertIsDisplayed()
        // Поле очищается после отправки.
        composeTestRule.onNodeWithText("Сообщение").fetchSemanticsNode()
    }

    @Test
    fun `chat without a selected room cannot create a ghost message`() {
        val noRoomTransport = SwitchableTransport(scope)
        val noRoomRepository = ChatRepository(
            transport = noRoomTransport,
            scope = scope,
            expectedRoom = { null },
        ).apply { start() }
        val noRoomState = ChatStateStore(noRoomRepository, playerState.connection, noRoomTransport)
        assertFalse(noRoomState.isReady())

        composeTestRule.setContent {
            TrainChatTheme { ChatScreen(onBack = {}, state = noRoomState) }
        }
        composeTestRule.onNodeWithText("Сообщение").performTextInput("не должно отправиться")
        composeTestRule.onNodeWithText("→").assertIsNotEnabled()
        assertNull(runBlocking { noRoomRepository.send("ghost") })
        assertTrue(noRoomRepository.messages.value.isEmpty())
    }

    @Test
    fun `long press opens message actions and reply banner`() {
        composeTestRule.setContent {
            TrainChatTheme {
                ChatScreen(onBack = {}, state = screenChat)
            }
        }

        composeTestRule.onNodeWithText("Сообщение").performTextInput("привет")
        composeTestRule.onNodeWithText("→").performClick()

        composeTestRule.onNodeWithText("привет").performTouchInput { longClick() }
        composeTestRule.onNodeWithText("Ответить").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Ответить").assertIsEnabled()
        composeTestRule.onNodeWithText("Удалить").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Удалить").assertIsEnabled()

        composeTestRule.onNodeWithText("Ответить").performClick()
        composeTestRule.onNodeWithText("Ответ").fetchSemanticsNode()
        // Баннер ответа открыт и подписан ровно «Ответ».
        composeTestRule.onNodeWithText("Ответ").assertIsDisplayed()
        composeTestRule.onNodeWithText("Ответ").assertTextEquals("Ответ")
    }

    @Test
    fun `message deletion requires confirmation`() {
        composeTestRule.setContent {
            TrainChatTheme {
                ChatScreen(onBack = {}, state = screenChat)
            }
        }

        composeTestRule.onNodeWithText("Сообщение").performTextInput("оставить до подтверждения")
        composeTestRule.onNodeWithText("→").performClick()
        composeTestRule.onNodeWithText("оставить до подтверждения").performTouchInput { longClick() }
        composeTestRule.onNodeWithText("Удалить").performClick()
        composeTestRule.onNodeWithText("Удалить сообщение?").assertIsDisplayed()
        composeTestRule.onNodeWithText("оставить до подтверждения").assertExists()
        composeTestRule.onNodeWithText("Отмена").performClick()
        composeTestRule.onNodeWithText("оставить до подтверждения").assertExists()
    }

    @Test
    fun `settings screen exposes actions`() {
        var diagnosticsOpened = false
        composeTestRule.setContent {
            TrainChatTheme {
                SettingsScreen(onDiagnostics = { diagnosticsOpened = true }, state = settingsState)
            }
        }

        composeTestRule.onNodeWithText("Сдвиг звука").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Сдвиг звука").assertIsDisplayed()
        composeTestRule.onNodeWithText("0 мс").fetchSemanticsNode()
        composeTestRule.onNodeWithText("0 мс").assertIsDisplayed()
        composeTestRule.onNodeWithText("0 мс").assertTextEquals("0 мс")
        composeTestRule.onNode(hasScrollAction())
            .performScrollToNode(hasText("Открыть диагностику"))
        composeTestRule.onNodeWithText("Очистить историю сообщений").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Очистить историю сообщений").assertIsEnabled()
        composeTestRule.onNodeWithText("Очистить историю комнат").fetchSemanticsNode()
        composeTestRule.onNodeWithText("Очистить историю комнат").assertIsEnabled()
        composeTestRule.onNodeWithText("Открыть диагностику").fetchSemanticsNode()
        // После прокрутки кнопка видна и нажимается: колбэк вызывается.
        composeTestRule.onNodeWithText("Открыть диагностику").assertIsDisplayed()
        composeTestRule.onNodeWithText("Открыть диагностику").assertIsEnabled()
        composeTestRule.onNodeWithText("Открыть диагностику").performClick()
        assertTrue("onDiagnostics должен сработать", diagnosticsOpened)
    }
}

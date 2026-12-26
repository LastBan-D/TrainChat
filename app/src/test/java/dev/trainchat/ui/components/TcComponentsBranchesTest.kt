package dev.trainchat.ui.components

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.ui.theme.TrainChatTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Covers both outcomes of every condition in the shared UI component kit. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class TcComponentsBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private fun str(id: Int, vararg args: Any) = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    @Test
    fun `connectionPresentation maps every status and connected peer detail`() {
        val withPeer = mutableMapOf<ConnectionStatus, StatusPresentation>()
        val withoutPeer = mutableMapOf<ConnectionStatus, StatusPresentation>()

        compose.setContent {
            TrainChatTheme {
                ConnectionStatus.entries.forEach { status ->
                    withPeer[status] = connectionPresentation(status, "Аня")
                    withoutPeer[status] = connectionPresentation(status)
                }
            }
        }
        compose.waitForIdle()

        assertEquals(ConnectionStatus.entries.size, withPeer.size)
        assertEquals(ConnectionStatus.entries.size, withoutPeer.size)
        assertEquals(str(R.string.status_idle), withPeer[ConnectionStatus.Idle]?.title)
        assertEquals(str(R.string.status_starting_hotspot), withPeer[ConnectionStatus.StartingHotspot]?.title)
        assertEquals(str(R.string.status_searching), withPeer[ConnectionStatus.Searching]?.title)
        assertEquals(str(R.string.status_connecting), withPeer[ConnectionStatus.Connecting]?.title)
        assertEquals(str(R.string.status_handshaking), withPeer[ConnectionStatus.Handshaking]?.title)
        assertEquals(str(R.string.common_connected), withPeer[ConnectionStatus.Connected]?.title)
        assertEquals(str(R.string.common_peer_name, "Аня"), withPeer[ConnectionStatus.Connected]?.detail)
        assertEquals(str(R.string.status_connected_detail), withoutPeer[ConnectionStatus.Connected]?.detail)
        assertEquals(str(R.string.common_room_open), withPeer[ConnectionStatus.Hosting]?.title)
        assertEquals(str(R.string.status_waiting_approval), withPeer[ConnectionStatus.WaitingApproval]?.title)
        assertEquals(str(R.string.status_reconnecting), withPeer[ConnectionStatus.Reconnecting]?.title)
        assertEquals(str(R.string.status_room_closed), withPeer[ConnectionStatus.RoomClosed]?.title)
        assertEquals(str(R.string.status_failed), withPeer[ConnectionStatus.Failed]?.title)
        assertNotEquals(withPeer[ConnectionStatus.Idle]?.color, withPeer[ConnectionStatus.Failed]?.color)
    }

    @Test
    fun `TcStatusPill renders connected peer title`() {
        compose.setContent { TrainChatTheme { TcStatusPill(status = ConnectionStatus.Connected, peerName = "Аня") } }
        compose.onNodeWithText(str(R.string.common_connected)).assertIsDisplayed()
    }

    @Test
    fun `TcStatusPill renders failed status title`() {
        compose.setContent { TrainChatTheme { TcStatusPill(status = ConnectionStatus.Failed) } }
        compose.onNodeWithText(str(R.string.status_failed)).assertIsDisplayed()
    }

    @Test
    fun `TcSectionHeader shows action and invokes callback`() {
        var clicked = false
        compose.setContent {
            TrainChatTheme {
                TcSectionHeader(title = "Раздел", actionLabel = str(R.string.common_clear), onAction = { clicked = true })
            }
        }
        compose.onNodeWithText("Раздел").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_clear)).performClick()
        assertEquals("section action must invoke callback", true, clicked)
    }

    @Test
    fun `TcSectionHeader omits action without label or callback`() {
        var clicked = false
        compose.setContent {
            TrainChatTheme {
                Column {
                    TcSectionHeader(title = "Без действия", actionLabel = str(R.string.common_clear))
                    TcSectionHeader(title = "Без подписи", onAction = { clicked = true })
                }
            }
        }
        compose.onNodeWithText("Без действия").assertIsDisplayed()
        compose.onNodeWithText("Без подписи").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_clear)).assertCountEquals(0)
        assertEquals("missing label or callback must not fire action", false, clicked)
    }

    @Test
    fun `TcAvatar uses uppercase initial with host styling`() {
        compose.setContent { TrainChatTheme { TcAvatar(name = "  аня  ", isHost = true) } }
        compose.onNodeWithText("А").assertIsDisplayed()
    }

    @Test
    fun `TcAvatar uses question mark for blank name`() {
        compose.setContent { TrainChatTheme { TcAvatar(name = "", isHost = false) } }
        compose.onNodeWithText("?").assertIsDisplayed()
    }

    @Test
    fun `TcEmptyState renders action and invokes callback`() {
        var actionCalls = 0
        compose.setContent {
            TrainChatTheme {
                TcEmptyState(
                    title = "Пусто",
                    message = "Добавьте элемент",
                    actionLabel = str(R.string.common_add_movie),
                    onAction = { actionCalls++ },
                )
            }
        }
        compose.onNodeWithText("Пусто").assertIsDisplayed()
        compose.onNodeWithText("Добавьте элемент").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_add_movie)).performClick()
        assertEquals(1, actionCalls)
    }

    @Test
    fun `TcEmptyState omits action without callback`() {
        compose.setContent {
            TrainChatTheme {
                TcEmptyState(
                    title = "Только текст",
                    message = "Подсказка",
                    actionLabel = str(R.string.common_add_movie),
                )
            }
        }
        compose.onNodeWithText("Только текст").assertIsDisplayed()
        compose.onNodeWithText("Подсказка").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_add_movie)).assertCountEquals(0)
    }

    @Test
    fun `TcEmptyState omits action without label`() {
        var actionCalls = 0
        compose.setContent {
            TrainChatTheme {
                TcEmptyState(title = "Без кнопки", message = "Подсказка", onAction = { actionCalls++ })
            }
        }
        compose.onNodeWithText("Без кнопки").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_add_movie)).assertCountEquals(0)
        assertEquals(0, actionCalls)
    }

    @Test
    fun `TcLoadingState displays message`() {
        compose.setContent { TrainChatTheme { TcLoadingState(message = str(R.string.lib_loading_scanning)) } }
        compose.onNodeWithText(str(R.string.lib_loading_scanning)).assertIsDisplayed()
    }

    @Test
    fun `TcScreenTopBar handles back button and actions`() {
        var back = false
        var actionClicked = false
        compose.setContent {
            TrainChatTheme {
                TcScreenTopBar(
                    title = "Экран",
                    onBack = { back = true },
                    actions = {
                        androidx.compose.material3.TextButton(onClick = { actionClicked = true }) {
                            androidx.compose.material3.Text("Действие")
                        }
                    },
                )
            }
        }
        compose.onNodeWithText(str(R.string.common_back)).performClick()
        assertEquals("back click must propagate", true, back)
        compose.onNodeWithText("Действие").assertIsEnabled()
        compose.onNodeWithText("Действие").performClick()
        assertEquals("action click must propagate", true, actionClicked)
    }

    @Test
    fun `TcScreenTopBar omits back button when callback is null`() {
        compose.setContent { TrainChatTheme { TcScreenTopBar(title = "БезBack") } }
        compose.onNodeWithText("БезBack").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_back)).assertCountEquals(0)
    }

    @Test
    fun `TcBottomNav marks active route and exposes content descriptions at large font`() {
        var selected: String? = null
        compose.setContent {
            val density = androidx.compose.ui.platform.LocalDensity.current
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, fontScale = 2f),
            ) {
                TrainChatTheme {
                    TcBottomNav(currentRoute = "home", onNavigate = { selected = it })
                }
            }
        }
        compose.onNodeWithContentDescription(str(R.string.common_home)).assertIsSelected()
        compose.onNodeWithContentDescription(str(R.string.common_library)).assertIsNotSelected()
        compose.onAllNodesWithText(str(R.string.common_home)).assertCountEquals(0)
        compose.onNodeWithContentDescription(str(R.string.common_home)).performClick()
        assertEquals("home", selected)
        compose.onNodeWithContentDescription(str(R.string.common_rooms)).performClick()
        assertEquals("rooms", selected)
    }

    @Test
    fun `MovieThumbnail shows placeholder for unresolvable uri`() {
        compose.setContent {
            TrainChatTheme {
                MovieThumbnail(uri = android.net.Uri.parse("content://missing/movie"), contentDescription = "Обложка")
            }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Обложка").assertIsDisplayed()
    }
}

package dev.trainchat.ui.join

import android.content.Context
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.trainchat.R
import dev.trainchat.connect.ConnectionStatus
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.ui.theme.TrainChatTheme
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Branch coverage for join forms, status cards and QR frame decoding. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class JoinComponentsBranchesTest {
    @get:Rule
    val compose = createComposeRule()

    private fun str(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)
    private val psk = Base64.getEncoder().encodeToString(ByteArray(32) { 3 })

    @Test
    fun `manual address form enables join for valid address on shared network`() {
        var joined = false
        compose.setContent {
            TrainChatTheme {
                ManualAddressForm(
                    manualIp = "192.168.1.10",
                    manualAddressAllowed = true,
                    hasPayload = true,
                    fieldModifier = Modifier,
                    onChange = {},
                    onJoin = { joined = true },
                )
            }
        }
        compose.onNodeWithText(str(R.string.join_by_address)).assertIsEnabled()
        compose.onNodeWithText(str(R.string.join_by_address)).performClick()
        assertTrue("valid address must enable join", joined)
        compose.onNodeWithText(str(R.string.join_address_hint_shared)).assertIsDisplayed()
    }

    @Test
    fun `manual address form rejects invalid address`() {
        compose.setContent {
            TrainChatTheme {
                ManualAddressForm(
                    manualIp = "bad host!",
                    manualAddressAllowed = true,
                    hasPayload = true,
                    fieldModifier = Modifier,
                    onChange = {},
                    onJoin = {},
                )
            }
        }
        compose.onNodeWithText(str(R.string.join_invalid_address)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_by_address)).assertIsNotEnabled()
    }

    @Test
    fun `manual address form disables join in hotspot mode`() {
        compose.setContent {
            TrainChatTheme {
                ManualAddressForm(
                    manualIp = "192.168.1.10",
                    manualAddressAllowed = false,
                    hasPayload = true,
                    fieldModifier = Modifier,
                    onChange = {},
                    onJoin = {},
                )
            }
        }
        compose.onNodeWithText(str(R.string.join_address_hint_hotspot)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_by_address)).assertIsNotEnabled()
    }

    @Test
    fun `room code form enables join only for non blank code`() {
        var joined = false
        compose.setContent {
            TrainChatTheme {
                RoomCodeForm(roomCode = "5|5555|abc", fieldModifier = Modifier, onChange = {}, onJoin = { joined = true })
            }
        }
        compose.onNodeWithText(str(R.string.join_no_camera_hint)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.join_by_code)).performClick()
        assertTrue("non-blank room code must enable join", joined)
    }

    @Test
    fun `room code form disables join for blank code`() {
        compose.setContent {
            TrainChatTheme {
                RoomCodeForm(roomCode = "", fieldModifier = Modifier, onChange = {}, onJoin = {})
            }
        }
        compose.onNodeWithText(str(R.string.join_by_code)).assertIsNotEnabled()
    }

    @Test
    fun `JoinHistoryWarning displays room separation hint`() {
        compose.setContent { TrainChatTheme { JoinHistoryWarning() } }
        compose.onNodeWithText(str(R.string.join_history_warning)).assertIsDisplayed()
    }

    @Test
    fun `JoinConnectedCard falls back to generic peer name and opens watch and chat`() {
        var watch = false
        var chat = false
        compose.setContent {
            TrainChatTheme {
                JoinConnectedCard(peerName = null, onOpenWatch = { watch = true }, onOpenChat = { chat = true })
            }
        }
        compose.onNodeWithText(str(R.string.common_peer)).assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_watch)).performClick()
        compose.onNodeWithText(str(R.string.common_chat)).performClick()
        assertTrue(watch)
        assertTrue(chat)
    }

    @Test
    fun `JoinConnectedCard shows provided peer name instead of fallback`() {
        compose.setContent {
            TrainChatTheme {
                JoinConnectedCard(peerName = "Аня", onOpenWatch = {}, onOpenChat = {})
            }
        }
        compose.onNodeWithText("Аня").assertIsDisplayed()
        compose.onAllNodesWithText(str(R.string.common_peer)).assertCountEquals(0)
    }

    @Test
    fun `JoinNetworkLabel distinguishes hotspot and shared wifi`() {
        compose.setContent { TrainChatTheme { JoinNetworkLabel(hasWifi = true) } }
        compose.onNodeWithText(str(R.string.join_hotspot_room)).assertIsDisplayed()
    }

    @Test
    fun `JoinNetworkLabel shows shared wifi hint`() {
        compose.setContent { TrainChatTheme { JoinNetworkLabel(hasWifi = false) } }
        compose.onNodeWithText(str(R.string.join_shared_wifi)).assertIsDisplayed()
    }

    @Test
    fun `JoinConnecting shows reconnecting text`() {
        compose.setContent { TrainChatTheme { JoinConnecting(status = ConnectionStatus.Reconnecting) } }
        compose.onNodeWithText(str(R.string.join_reconnecting)).assertIsDisplayed()
    }

    @Test
    fun `JoinConnecting shows searching text`() {
        compose.setContent { TrainChatTheme { JoinConnecting(status = ConnectionStatus.Searching) } }
        compose.onNodeWithText(str(R.string.join_searching)).assertIsDisplayed()
    }

    @Test
    fun `JoinErrorCard offers settings and retry when enabled`() {
        var settings = false
        var retry = false
        compose.setContent {
            TrainChatTheme {
                JoinErrorCard(
                    message = "Нет доступа",
                    needsPermission = true,
                    retryEnabled = true,
                    onOpenSettings = { settings = true },
                    onRetry = { retry = true },
                )
            }
        }
        compose.onNodeWithText("Нет доступа").assertIsDisplayed()
        compose.onNodeWithText(str(R.string.common_settings)).performClick()
        compose.onNodeWithText(str(R.string.common_retry)).performClick()
        assertTrue(settings)
        assertTrue(retry)
    }

    @Test
    fun `JoinErrorCard hides settings and disables retry when not allowed`() {
        compose.setContent {
            TrainChatTheme {
                JoinErrorCard(
                    message = "Отказ",
                    needsPermission = false,
                    retryEnabled = false,
                    onOpenSettings = {},
                    onRetry = {},
                )
            }
        }
        compose.onAllNodesWithText(str(R.string.common_settings)).assertCountEquals(0)
        compose.onNodeWithText(str(R.string.common_retry)).assertIsNotEnabled()
    }

    @Test
    fun `decodePairingQr accepts valid payload and never leaks raw decoder details`() {
        val payload = PairingPayload(port = 5555, pskBase64 = psk, displayName = "Зал")
        var decoded: PairingPayload? = null
        val accepted = decodePairingQr(payload.encode(), onDecoded = { decoded = it }, onError = { error("must not error") })
        assertTrue(accepted)
        assertEquals(payload, decoded)

        var reportedError: String? = "sentinel"
        val rejected = decodePairingQr(
            "5|5555|bad-secret-value",
            onDecoded = { error("must not decode") },
            onError = { reportedError = it },
        )
        assertFalse(rejected)
        assertNull("malformed QR must report null error (localized by UI)", reportedError)
    }

    @Test
    fun `JoinScanError displays localized error text`() {
        compose.setContent { TrainChatTheme { JoinScanError(str(R.string.join_bad_code)) } }
        compose.onNodeWithText(str(R.string.join_bad_code)).assertIsDisplayed()
    }
}

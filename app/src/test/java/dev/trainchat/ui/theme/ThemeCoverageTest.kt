package dev.trainchat.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Light/dark palette selection and default status color fallback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "ru")
class ThemeCoverageTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `local status colors fall back to light palette without provider`() {
        var colors: TcStatusColors? = null
        compose.setContent {
            val current = LocalTcStatusColors.current
            SideEffect { colors = current }
        }
        compose.waitForIdle()
        assertEquals(LightTcStatusColors, colors)
    }

    @Test
    fun `light and dark themes provide matching color schemes and status colors`() {
        var lightPrimary: Color? = null
        var darkPrimary: Color? = null
        var lightStatus: TcStatusColors? = null
        var darkStatus: TcStatusColors? = null
        compose.setContent {
            TrainChatTheme(darkTheme = false) {
                val primary = MaterialTheme.colorScheme.primary
                val status = LocalTcStatusColors.current
                SideEffect {
                    lightPrimary = primary
                    lightStatus = status
                }
            }
            TrainChatTheme(darkTheme = true) {
                val primary = MaterialTheme.colorScheme.primary
                val status = LocalTcStatusColors.current
                SideEffect {
                    darkPrimary = primary
                    darkStatus = status
                }
            }
        }
        compose.waitForIdle()
        assertEquals(TcLightScheme.primary, lightPrimary)
        assertEquals(TcDarkScheme.primary, darkPrimary)
        assertEquals(LightTcStatusColors, lightStatus)
        assertEquals(DarkTcStatusColors, darkStatus)
    }

    @Test
    @Config(qualifiers = "ru-night")
    fun `default theme parameter uses system dark setting`() {
        assertDefaultPalette(DarkTcStatusColors)
    }

    @Test
    @Config(qualifiers = "ru-notnight")
    fun `default theme parameter uses system light setting`() {
        assertDefaultPalette(LightTcStatusColors)
    }

    private fun assertDefaultPalette(expected: TcStatusColors) {
        var status: TcStatusColors? = null
        compose.setContent {
            TrainChatTheme {
                val current = LocalTcStatusColors.current
                SideEffect { status = current }
            }
        }
        compose.waitForIdle()
        assertEquals(expected, status)
    }
}

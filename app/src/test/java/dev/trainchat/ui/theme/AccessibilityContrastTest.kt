package dev.trainchat.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityContrastTest {

    @Test
    fun `theme text pairs meet WCAG AA contrast`() {
        listOf(
            TcLightScheme.primary to TcLightScheme.onPrimary,
            TcLightScheme.primaryContainer to TcLightScheme.onPrimaryContainer,
            TcLightScheme.secondary to TcLightScheme.onSecondary,
            TcLightScheme.secondaryContainer to TcLightScheme.onSecondaryContainer,
            TcLightScheme.tertiary to TcLightScheme.onTertiary,
            TcLightScheme.tertiaryContainer to TcLightScheme.onTertiaryContainer,
            TcLightScheme.background to TcLightScheme.onBackground,
            TcLightScheme.surface to TcLightScheme.onSurface,
            TcLightScheme.surfaceVariant to TcLightScheme.onSurfaceVariant,
            TcLightScheme.error to TcLightScheme.onError,
            TcLightScheme.errorContainer to TcLightScheme.onErrorContainer,
            TcDarkScheme.primary to TcDarkScheme.onPrimary,
            TcDarkScheme.primaryContainer to TcDarkScheme.onPrimaryContainer,
            TcDarkScheme.secondary to TcDarkScheme.onSecondary,
            TcDarkScheme.secondaryContainer to TcDarkScheme.onSecondaryContainer,
            TcDarkScheme.tertiary to TcDarkScheme.onTertiary,
            TcDarkScheme.tertiaryContainer to TcDarkScheme.onTertiaryContainer,
            TcDarkScheme.background to TcDarkScheme.onBackground,
            TcDarkScheme.surface to TcDarkScheme.onSurface,
            TcDarkScheme.surfaceVariant to TcDarkScheme.onSurfaceVariant,
            TcDarkScheme.error to TcDarkScheme.onError,
            TcDarkScheme.errorContainer to TcDarkScheme.onErrorContainer,
        ).forEach { (background, foreground) ->
            assertTrue(
                "contrast ${contrastRatio(background, foreground)} for $foreground on $background",
                contrastRatio(background, foreground) >= 4.5,
            )
        }
    }

    @Test
    fun `player overlay white text remains readable over a white video frame`() {
        listOf(PlayerTopBarScrim, PlayerControlsScrim).forEach { scrim ->
            val background = scrim.compositeOver(Color.White)
            assertTrue("scrim $scrim", contrastRatio(background, Color.White) >= 4.5)
        }
    }

    private fun contrastRatio(first: Color, second: Color): Double {
        val lighter = maxOf(first.luminance(), second.luminance())
        val darker = minOf(first.luminance(), second.luminance())
        return (lighter + 0.05) / (darker + 0.05)
    }
}

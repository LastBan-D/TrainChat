package dev.trainchat.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

internal val TcLightScheme = lightColorScheme(
    primary = Color(0xFF6C4CF1),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE9E2FF),
    onPrimaryContainer = Color(0xFF21005D),
    secondary = Color(0xFF625B71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8DEF8),
    onSecondaryContainer = Color(0xFF1D192B),
    tertiary = Color(0xFF7D5260),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E4),
    onTertiaryContainer = Color(0xFF31111D),
    background = Color(0xFFFDFBFF),
    onBackground = Color(0xFF1C1B1F),
    surface = Color(0xFFFDFBFF),
    onSurface = Color(0xFF1C1B1F),
    surfaceVariant = Color(0xFFF1EDF8),
    onSurfaceVariant = Color(0xFF49454F),
    outline = Color(0xFF79747E),
    outlineVariant = Color(0xFFCAC4D0),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B),
    inverseSurface = Color(0xFF313033),
    inverseOnSurface = Color(0xFFF4EFF4),
    inversePrimary = Color(0xFFCFBCFF),
    scrim = Color(0xFF000000),
)

internal val TcDarkScheme = darkColorScheme(
    primary = Color(0xFFCFBCFF),
    onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B),
    onPrimaryContainer = Color(0xFFEADDFF),
    secondary = Color(0xFFCCC2DC),
    onSecondary = Color(0xFF332D41),
    secondaryContainer = Color(0xFF4A4458),
    onSecondaryContainer = Color(0xFFE8DEF8),
    tertiary = Color(0xFFEFB8C8),
    onTertiary = Color(0xFF492532),
    tertiaryContainer = Color(0xFF633B48),
    onTertiaryContainer = Color(0xFFFFD8E4),
    background = Color(0xFF141218),
    onBackground = Color(0xFFE6E1E5),
    surface = Color(0xFF141218),
    onSurface = Color(0xFFE6E1E5),
    surfaceVariant = Color(0xFF2A2435),
    onSurfaceVariant = Color(0xFFCAC4D0),
    outline = Color(0xFF938F99),
    outlineVariant = Color(0xFF49454F),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    inverseSurface = Color(0xFFE6E1E5),
    inverseOnSurface = Color(0xFF313033),
    inversePrimary = Color(0xFF6C4CF1),
    scrim = Color(0xFF000000),
)

@Immutable
data class TcStatusColors(
    val connected: Color,
    val waiting: Color,
    val warning: Color,
    val error: Color,
    val idle: Color,
    val host: Color,
)

internal val LightTcStatusColors = TcStatusColors(
    connected = Color(0xFF2E7D32),
    waiting = Color(0xFF6C4CF1),
    warning = Color(0xFF8A5A00),
    error = Color(0xFFB3261E),
    idle = Color(0xFF79747E),
    host = Color(0xFF6C4CF1),
)

internal val DarkTcStatusColors = TcStatusColors(
    connected = Color(0xFF7BD88F),
    waiting = Color(0xFFCFBCFF),
    warning = Color(0xFFFFD27A),
    error = Color(0xFFFFB4AB),
    idle = Color(0xFF938F99),
    host = Color(0xFFCFBCFF),
)

val LocalTcStatusColors = staticCompositionLocalOf { LightTcStatusColors }

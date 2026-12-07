package dev.trainchat.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.dp

/** Собственная фиолетовая тема; dynamic color отключён, чтобы бренд не менялся. */
private val TcShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun TrainChatTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalTcStatusColors provides if (darkTheme) DarkTcStatusColors else LightTcStatusColors,
    ) {
        MaterialTheme(
            colorScheme = if (darkTheme) TcDarkScheme else TcLightScheme,
            typography = TcTypography,
            shapes = TcShapes,
            content = content,
        )
    }
}

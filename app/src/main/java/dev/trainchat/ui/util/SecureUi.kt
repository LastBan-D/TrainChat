package dev.trainchat.ui.util

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/**
 * Код комнаты содержит PSK. Копируем его как sensitive-клип и сами чистим
 * буфер через минуту: Android показывает содержимое в превью буфера.
 */
fun copySensitiveClipboard(context: Context, text: String, clearAfterMs: Long = 60_000) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText("Код комнаты", text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
    }
    manager.setPrimaryClip(clip)
    Handler(Looper.getMainLooper()).postDelayed({
        // В фоне Android не отдаёт содержимое буфера (возвращает null),
        // поэтому «не смог прочитать» нельзя трактовать как «клип уже
        // заменили»: иначе секрет остался бы в буфере навсегда.
        // Чистим, если прочитать не удалось или там всё ещё наш код;
        // чужой клип, который удалось прочитать, не трогаем.
        val current = runCatching {
            manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        }.getOrNull()
        if (current == null || current == text) {
            runCatching { manager.clearPrimaryClip() }
        }
    }, clearAfterMs)
}

/**
 * Запрещает скриншоты и превью в списке задач на время показа экрана
 * (QR-код комнаты, ручной код).
 */
@Composable
fun SecureScreen() {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }
}

private fun Context.findActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

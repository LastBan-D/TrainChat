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
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import dev.trainchat.R

/**
 * Код комнаты содержит PSK. Копируем его как sensitive-клип и сами чистим
 * буфер через минуту: Android показывает содержимое в превью буфера.
 */
fun copySensitiveClipboard(context: Context, text: String, clearAfterMs: Long = 60_000) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val label = context.getString(R.string.join_room_code_label)
    val token = SensitiveClipboardTimers.nextToken()
    val clip = ClipData.newPlainText(label, text)
    val createdAt = clip.description.timestamp
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            putString(CLIP_TOKEN_KEY, token)
        }
    }
    manager.setPrimaryClip(clip)
    SensitiveClipboardTimers.schedule(
        manager = manager,
        text = text,
        label = label,
        token = token,
        createdAt = createdAt,
        delayMs = clearAfterMs,
    )
}

/** Clear a sensitive clip on app background, but preserve a newer user clip. */
fun clearSensitiveClipboardIfMatches(context: Context, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val label = context.getString(R.string.join_room_code_label)
    val current = runCatching { manager.primaryClip }.getOrNull() ?: return
    if (current.description.label?.toString() != label) return
    if (current.itemCount <= 0 || current.getItemAt(0).text?.toString() != text) return
    runCatching { manager.clearPrimaryClip() }
}

private const val CLIP_TOKEN_KEY = "dev.trainchat.clip_token"

private object SensitiveClipboardTimers {
    private val handler = Handler(Looper.getMainLooper())
    private val tokens = java.util.concurrent.atomic.AtomicLong()
    private var pending: Runnable? = null

    fun nextToken(): String = tokens.incrementAndGet().toString()

    @Synchronized
    fun schedule(
        manager: ClipboardManager,
        text: String,
        label: String,
        token: String,
        createdAt: Long,
        delayMs: Long,
    ) {
        // Новое копирование того же текста отменяет прежний таймер: он уже
        // не должен трогать свежий клип.
        pending?.let(handler::removeCallbacks)
        lateinit var runnable: Runnable
        runnable = Runnable {
            val current = runCatching { manager.primaryClip }.getOrNull()
            if (current != null && matchesOurClip(current, text, label, token, createdAt)) {
                runCatching { manager.clearPrimaryClip() }
            }
            synchronized(this) {
                if (pending === runnable) pending = null
            }
        }
        pending = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun matchesOurClip(
        clip: ClipData,
        text: String,
        label: String,
        token: String,
        createdAt: Long,
    ): Boolean {
        val description = clip.description
        if (description.label?.toString() != label) return false
        if (clip.itemCount != 1) return false
        val item = clip.getItemAt(0)
        if (item.text?.toString() != text) return false
        if (item.htmlText != null || item.uri != null || item.intent != null) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // На 33+ экземпляр клипа различаем по нашему токену в extras.
            return description.extras?.getString(CLIP_TOKEN_KEY) == token
        }
        // До 33 extras недоступны: отличаем свежую копию того же текста по
        // полному описанию и метке времени создания клипа.
        return description.timestamp == createdAt &&
            description.mimeTypeCount == 1 &&
            description.getMimeType(0) == ClipDescription.MIMETYPE_TEXT_PLAIN
    }
}

/**
 * Запрещает скриншоты и превью в списке задач на время показа экрана
 * (QR-код комнаты, ручной код).
 */
@Composable
fun SecureScreen(disableAutofill: Boolean = false) {
    val context = LocalContext.current
    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val decor = window?.decorView
        val oldAutofillImportance = decor?.importantForAutofill
        if (disableAutofill && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            decor?.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            if (disableAutofill && oldAutofillImportance != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                decor?.importantForAutofill = oldAutofillImportance
            }
        }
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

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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import dev.trainchat.R

private data class ActiveSensitiveClip(
    val label: String,
    val text: String,
    val token: String,
    val createdAt: Long,
)

private val sensitiveClipboardLock = Any()
private var activeSensitiveClip: ActiveSensitiveClip? = null
private var backgroundClearanceRegistered = false

/**
 * Код комнаты содержит PSK. Копируем его как sensitive-клип и сами чистим
 * буфер через минуту: Android показывает содержимое в превью буфера.
 */
fun copySensitiveClipboard(context: Context, text: String, clearAfterMs: Long = 60_000) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val appContext = context.applicationContext
    val label = context.getString(R.string.join_room_code_label)
    val token = SensitiveClipboardTimers.nextToken()
    val clip = ClipData.newPlainText(label, text)
    // ClipDescription extras exist since API 24 (minSdk 31), so both our token
    // and the sensitive hint are always attached. The platform redacts clipboard
    // previews from API 33+; older releases preserve extras for our own cleanup.
    clip.description.extras = PersistableBundle().apply {
        putBoolean(SENSITIVE_CLIP_EXTRA, true)
        putString(CLIP_TOKEN_KEY, token)
    }
    manager.setPrimaryClip(clip)
    // Some platform/shadow clipboard implementations refresh the timestamp in
    // setPrimaryClip; track the timestamp that is actually stored in the clip.
    val createdAt = manager.primaryClip?.description?.timestamp ?: clip.description.timestamp
    synchronized(sensitiveClipboardLock) {
        activeSensitiveClip = ActiveSensitiveClip(label = label, text = text, token = token, createdAt = createdAt)
    }
    ensureBackgroundClearance(appContext)
    SensitiveClipboardTimers.schedule(
        manager = manager,
        text = text,
        label = label,
        token = token,
        createdAt = createdAt,
        delayMs = clearAfterMs,
    )
}

/**
 * Registers app-background cleanup once: on ProcessLifecycleOwner ON_STOP the
 * last sensitive clip (room code/message text) is removed if it is still the
 * primary clip, so killing the process in background cannot leave PSK behind.
 */
private fun ensureBackgroundClearance(context: Context) {
    val alreadyRegistered = synchronized(sensitiveClipboardLock) {
        if (backgroundClearanceRegistered) {
            true
        } else {
            backgroundClearanceRegistered = true
            false
        }
    }
    if (alreadyRegistered) return
    val register: () -> Unit = {
        runCatching {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event ->
                    if (event == Lifecycle.Event.ON_STOP) {
                        clearSensitiveClipboardOnBackground(context)
                    }
                },
            )
        }.onFailure {
            synchronized(sensitiveClipboardLock) { backgroundClearanceRegistered = false }
        }
        Unit
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
        register()
    } else {
        Handler(Looper.getMainLooper()).post { register() }
    }
}

/** Clears the tracked sensitive clip on background if it is still our clip. */
internal fun clearSensitiveClipboardOnBackground(context: Context) {
    val active = synchronized(sensitiveClipboardLock) {
        val current = activeSensitiveClip
        activeSensitiveClip = null
        current
    } ?: return
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val current = runCatching { manager.primaryClip }.getOrNull() ?: return
    if (matchesTrackedClip(current, active)) {
        runCatching { manager.clearPrimaryClip() }
    }
}

private fun matchesTrackedClip(clip: ClipData, active: ActiveSensitiveClip): Boolean {
    val description = clip.description
    if (description.label?.toString() != active.label) return false
    if (clip.itemCount != 1) return false
    val item = clip.getItemAt(0)
    if (item.text?.toString() != active.text) return false
    if (item.htmlText != null || item.uri != null || item.intent != null) return false
    val token = description.extras?.getString(CLIP_TOKEN_KEY)
    if (token != null) return token == active.token
    // OEM/older builds may drop extras: fall back to the exact clip creation time.
    return description.timestamp == active.createdAt &&
        description.mimeTypeCount == 1 &&
        description.getMimeType(0) == ClipDescription.MIMETYPE_TEXT_PLAIN
}

/** Clear a sensitive clip on app background, but preserve a newer user clip. */
fun clearSensitiveClipboardIfMatches(context: Context, text: String) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val label = context.getString(R.string.join_room_code_label)
    val current = runCatching { manager.primaryClip }.getOrNull() ?: return
    if (current.description.label?.toString() != label) return
    if (current.itemCount <= 0 || current.getItemAt(0).text?.toString() != text) return
    runCatching { manager.clearPrimaryClip() }
    synchronized(sensitiveClipboardLock) {
        if (activeSensitiveClip?.text == text && activeSensitiveClip?.label == label) {
            activeSensitiveClip = null
        }
    }
}

private const val CLIP_TOKEN_KEY = "dev.trainchat.clip_token"
private const val SENSITIVE_CLIP_EXTRA = "android.content.extra.IS_SENSITIVE"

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
            synchronized(sensitiveClipboardLock) {
                if (activeSensitiveClip?.token == token) activeSensitiveClip = null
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
        val clipToken = description.extras?.getString(CLIP_TOKEN_KEY)
        if (clipToken != null) {
            // Наш клип различаем по токену в extras (доступны с API 24).
            return clipToken == token
        }
        // Если extras потеряны, отличаем копию того же текста по метке времени.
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

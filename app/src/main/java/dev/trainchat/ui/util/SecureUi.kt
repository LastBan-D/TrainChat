package dev.trainchat.ui.util

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import dev.trainchat.R
import java.util.WeakHashMap

private data class ActiveSensitiveClip(
    val label: String,
    val text: String,
    val token: String,
    val createdAt: Long,
    val manager: ClipboardManager,
    val listener: ClipboardManager.OnPrimaryClipChangedListener,
) {
    @Volatile
    var cleanupPending = false
}

private val sensitiveClipboardLock = Any()
private var activeSensitiveClip: ActiveSensitiveClip? = null
private var backgroundClearanceRegistered = false

/**
 * Помечает код комнаты или сообщение как sensitive и запрашивает очистку
 * по таймеру или при уходе в фон. Если Android закрыл чтение буфера,
 * проверка и очистка откладываются до возвращения фокуса.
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
    val listener = ClipboardManager.OnPrimaryClipChangedListener {
        val active = synchronized(sensitiveClipboardLock) { activeSensitiveClip }
        if (active?.token == token) {
            val current = runCatching { manager.primaryClip }.getOrNull()
            if (current != null && !matchesTrackedClip(current, active)) forgetTrackedClip(token)
        }
    }
    val active = ActiveSensitiveClip(label, text, token, createdAt, manager, listener)
    val previous = synchronized(sensitiveClipboardLock) {
        val previous = activeSensitiveClip
        activeSensitiveClip = active
        previous
    }
    previous?.manager?.removePrimaryClipChangedListener(previous.listener)
    manager.addPrimaryClipChangedListener(listener)
    ensureBackgroundClearance(appContext)
    SensitiveClipboardTimers.schedule(
        manager = manager,
        token = token,
        delayMs = clearAfterMs,
    )
}

/**
 * Registers app-background cleanup once: on ProcessLifecycleOwner ON_STOP the
 * last sensitive clip is cleared only if its ownership can be verified.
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
    }
    if (Looper.myLooper() == Looper.getMainLooper()) {
        register()
    } else {
        Handler(Looper.getMainLooper()).post { register() }
    }
}

/** Clears the tracked sensitive clip on background if it is still our clip. */
internal fun clearSensitiveClipboardOnBackground(context: Context) {
    val manager = context.getSystemService(ClipboardManager::class.java) ?: return
    val active = synchronized(sensitiveClipboardLock) { activeSensitiveClip } ?: return
    clearTrackedClip(manager, active)
}

internal fun retrySensitiveClipboardCleanup() {
    val active = synchronized(sensitiveClipboardLock) { activeSensitiveClip } ?: return
    if (active.cleanupPending) clearTrackedClip(active.manager, active)
}

private fun forgetTrackedClip(token: String): Boolean {
    val active = synchronized(sensitiveClipboardLock) {
        val current = activeSensitiveClip?.takeIf { it.token == token }
        if (current != null) activeSensitiveClip = null
        current
    } ?: return false
    active.manager.removePrimaryClipChangedListener(active.listener)
    return true
}

private fun clearTrackedClip(manager: ClipboardManager, active: ActiveSensitiveClip) {
    active.cleanupPending = true
    val current = runCatching { manager.primaryClip }.getOrNull() ?: return
    if (forgetTrackedClip(active.token) && matchesTrackedClip(current, active)) {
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
    val active = synchronized(sensitiveClipboardLock) { activeSensitiveClip }
    if (active?.text == text && active.label == label) {
        clearTrackedClip(manager, active)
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
        token: String,
        delayMs: Long,
    ) {
        // Новое копирование того же текста отменяет прежний таймер: он уже
        // не должен трогать свежий клип.
        pending?.let(handler::removeCallbacks)
        lateinit var runnable: Runnable
        runnable = Runnable {
            val active = synchronized(sensitiveClipboardLock) { activeSensitiveClip }
            if (active?.token == token) clearTrackedClip(manager, active)
            synchronized(this) {
                if (pending === runnable) pending = null
            }
        }
        pending = runnable
        handler.postDelayed(runnable, delayMs)
    }
}

/**
 * Запрещает скриншоты и превью в списке задач на время показа экрана
 * (QR-код комнаты, ручной код).
 */
@Composable
fun SecureScreen(disableAutofill: Boolean = false) {
    val window = LocalContext.current.findActivity()?.window ?: return
    DisposableEffect(window, disableAutofill) {
        val state = secureWindows.getOrPut(window) { SecureWindowState(window) }
        state.acquire(window, disableAutofill)
        onDispose {
            if (state.release(window, disableAutofill)) secureWindows.remove(window)
        }
    }
}

private val secureWindows = WeakHashMap<Window, SecureWindowState>()

private class SecureWindowState(window: Window) {
    private val initiallySecure = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    private var owners = 0
    private var autofillOwners = 0
    private var oldAutofillImportance = 0

    fun acquire(window: Window, disableAutofill: Boolean) {
        if (owners++ == 0) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (disableAutofill && autofillOwners++ == 0) {
            val decor = window.decorView
            oldAutofillImportance = decor.importantForAutofill
            decor.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
    }

    fun release(window: Window, disableAutofill: Boolean): Boolean {
        if (disableAutofill && --autofillOwners == 0) window.decorView.importantForAutofill = oldAutofillImportance
        if (--owners != 0) return false
        if (!initiallySecure) window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        return true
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

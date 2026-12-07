package dev.trainchat.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Локальные настройки. Пока SharedPreferences — для калибровки звука
 * и будущих переключателей.
 */
object SettingsStore {

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
    }

    /** Сдвиг звука в миллисекундах: компенсирует разную задержку наушников. */
    var audioOffsetMs: Long
        get() = prefs?.getLong(KEY_AUDIO_OFFSET, 0L) ?: 0L
        set(value) {
            prefs?.edit()?.putLong(KEY_AUDIO_OFFSET, value)?.apply()
        }

    var showTextInNotifications: Boolean
        get() = prefs?.getBoolean(KEY_SHOW_TEXT, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_SHOW_TEXT, value)?.apply()
        }

    var keepScreenOnInPlayer: Boolean
        get() = prefs?.getBoolean(KEY_KEEP_SCREEN_ON, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_KEEP_SCREEN_ON, value)?.apply()
        }

    /** Режим экономии: реже якоря/пинги и более грубая коррекция дрейфа. */
    var powerSaving: Boolean
        get() = prefs?.getBoolean(KEY_POWER_SAVING, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_POWER_SAVING, value)?.apply()
        }

    /** Ставить видео на паузу, когда приложение уходит в фон. */
    var pauseInBackground: Boolean
        get() = prefs?.getBoolean(KEY_PAUSE_BACKGROUND, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_PAUSE_BACKGROUND, value)?.apply()
        }

    var movieUri: String?
        get() = prefs?.getString(KEY_MOVIE_URI, null)
        set(value) {
            prefs?.edit()?.putString(KEY_MOVIE_URI, value)?.apply()
        }

    var movieName: String?
        get() = prefs?.getString(KEY_MOVIE_NAME, null)
        set(value) {
            prefs?.edit()?.putString(KEY_MOVIE_NAME, value)?.apply()
        }

    /** Позиция просмотра для конкретного фильма (0 — начинать сначала). */
    fun resumePosition(uri: String): Long =
        prefs?.getLong("resume_${uri.hashCode()}", 0L) ?: 0L

    fun setResumePosition(uri: String, positionMs: Long) {
        prefs?.edit()?.putLong("resume_${uri.hashCode()}", positionMs.coerceAtLeast(0L))?.apply()
    }

    /** Последняя комната: роль, payload и время — для кнопки «Вернуться». */
    var savedSessionRole: String?
        get() = prefs?.getString(KEY_SESSION_ROLE, null)
        set(value) {
            prefs?.edit()?.putString(KEY_SESSION_ROLE, value)?.apply()
        }

    var savedSessionPayload: String?
        get() = prefs?.getString(KEY_SESSION_PAYLOAD, null)
        set(value) {
            prefs?.edit()?.putString(KEY_SESSION_PAYLOAD, value)?.apply()
        }

    var savedSessionAt: Long
        get() = prefs?.getLong(KEY_SESSION_AT, 0L) ?: 0L
        set(value) {
            prefs?.edit()?.putLong(KEY_SESSION_AT, value)?.apply()
        }

    fun clearSavedSession() {
        prefs?.edit()
            ?.remove(KEY_SESSION_ROLE)
            ?.remove(KEY_SESSION_PAYLOAD)
            ?.remove(KEY_SESSION_AT)
            ?.apply()
    }

    private const val KEY_SESSION_ROLE = "session_role"
    private const val KEY_SESSION_PAYLOAD = "session_payload"
    private const val KEY_SESSION_AT = "session_at"

    private const val KEY_MOVIE_URI = "movie_uri"
    private const val KEY_MOVIE_NAME = "movie_name"
    private const val KEY_AUDIO_OFFSET = "audio_offset_ms"
    private const val KEY_SHOW_TEXT = "show_text_notifications"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on_player"
    private const val KEY_POWER_SAVING = "power_saving"
    private const val KEY_PAUSE_BACKGROUND = "pause_background"
}

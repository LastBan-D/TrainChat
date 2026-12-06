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
        get() = prefs?.getBoolean(KEY_POWER_SAVING, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_POWER_SAVING, value)?.apply()
        }

    private const val KEY_AUDIO_OFFSET = "audio_offset_ms"
    private const val KEY_SHOW_TEXT = "show_text_notifications"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on_player"
    private const val KEY_POWER_SAVING = "power_saving"
}

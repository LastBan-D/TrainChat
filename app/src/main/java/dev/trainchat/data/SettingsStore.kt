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
    fun resumePosition(uri: String): Long = prefs?.getLong("resume_${uri.hashCode()}", 0L) ?: 0L

    fun setResumePosition(uri: String, positionMs: Long) {
        prefs?.edit()?.putLong("resume_${uri.hashCode()}", positionMs.coerceAtLeast(0L))?.apply()
    }

    /**
     * Секрет установки: по нему хост узнаёт уже одобренного гостя после
     * переподключения. id устройства для этого не годится — его видит любой
     * участник комнаты и может назваться чужим.
     *
     * Если настройки ещё не инициализированы (тесты), каждый вызов получает
     * свой случайный токен: молчаливое одобрение между разными менеджерами
     * недопустимо.
     *
     * Для токена, привязанного к конкретному хосту/комнате, см. [hostScopedToken].
     */
    fun installToken(): String {
        val store = prefs ?: return newInstallToken()
        store.getString(KEY_INSTALL_TOKEN, null)?.takeIf { it.length >= 32 }?.let { return it }
        val token = newInstallToken()
        store.edit().putString(KEY_INSTALL_TOKEN, token).apply()
        return token
    }

    private fun newInstallToken(): String {
        val bytes = ByteArray(16)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /**
     * Токен установки, привязанный к конкретному хосту: HMAC-SHA256
     * от install-секрета и [hostId] в hex (64 символа).
     *
     * Зачем: install-токен — install-wide bearer-секрет, утёкший однажды
     * он даёт молчаливое одобрение везде, где его увидели, и не ротируется.
     * Производная невыводима из [hostId] (например, PSK комнаты) без знания
     * install-секрета, но детерминирована для пары «установка + хост»: гость
     * шлёт её при каждом переподключении, а при смене комнаты (новый PSK)
     * значение меняется — старый токен перестаёт действовать.
     *
     * Если настройки не инициализированы (тесты), [installToken] каждый раз
     * новый случайный, поэтому готовые производные кэшируются по hostId:
     * повторный вызов в одном процессе отдаёт то же значение, а разные
     * процессы («устройства») получают разные токены.
     */
    fun hostScopedToken(hostId: String): String = hostScopedTokens.getOrPut(hostId) { hostScopedToken(installToken(), hostId) }

    /**
     * То же, но с явным install-секретом: `ConnectionManager` привязывает
     * токен гостя к своему локальному секрету, чтобы менеджеры в одном
     * тестовом процессе не выглядели одной установкой. В проде локальный
     * секрет совпадает с [installToken], и обе функции дают одно значение.
     */
    fun hostScopedToken(installSecret: String, hostId: String): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(installSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(hostId.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Кэш производных для [hostScopedToken]: детерминизм при prefs == null. */
    private val hostScopedTokens = java.util.concurrent.ConcurrentHashMap<String, String>()

    /**
     * Стабильный id установки для `Hello.deviceId`.
     *
     * Раньше id генерировался `UUID.randomUUID()` на каждый запуск процесса:
     * после перезапуска собеседник считал устройство новым и отвергал правки
     * и удаления старых сообщений, а авторство в истории менялось.
     *
     * Если настройки ещё не инициализированы (тесты), каждый вызов получает
     * свой случайный id: разные менеджеры не должны выглядеть одним устройством.
     */
    fun installDeviceId(): String {
        val store = prefs ?: return java.util.UUID.randomUUID().toString()
        store.getString(KEY_INSTALL_DEVICE_ID, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        store.edit().putString(KEY_INSTALL_DEVICE_ID, id).apply()
        return id
    }

    /** Закреплённый ключ подписи хоста для legacy QR без ключа (TOFU). */
    fun pinnedHostKey(roomId: String): String? {
        val value = prefs?.getString("host_pin_$roomId", null)
        return value?.takeIf { it.isNotBlank() }
    }

    /**
     * Закрепить ключ хоста при первом подключении по legacy QR.
     * @return false — для комнаты уже закреплён другой ключ.
     */
    fun pinHostKeyIfAbsent(roomId: String, key: String): Boolean {
        if (key.isBlank()) return false
        val store = prefs ?: return true
        val existing = store.getString("host_pin_$roomId", null)?.takeIf { it.isNotBlank() }
        if (existing != null) return existing == key
        store.edit().putString("host_pin_$roomId", key).apply()
        return true
    }

    private const val KEY_MOVIE_URI = "movie_uri"
    private const val KEY_MOVIE_NAME = "movie_name"
    private const val KEY_AUDIO_OFFSET = "audio_offset_ms"
    private const val KEY_SHOW_TEXT = "show_text_notifications"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on_player"
    private const val KEY_POWER_SAVING = "power_saving"
    private const val KEY_PAUSE_BACKGROUND = "pause_background"
    private const val KEY_INSTALL_TOKEN = "install_token"
    private const val KEY_INSTALL_DEVICE_ID = "install_device_id"
}

/**
 * Имя фильма относится к конкретному URI. При выборе другого файла его
 * нужно погасить; при повторном выборе того же URI — сохранить (probe мог
 * не успеть, и заглушка затёрла бы уже известное имя).
 */
fun shouldClearMovieName(currentUri: String?, newUri: String?): Boolean = currentUri != newUri

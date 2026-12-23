package dev.trainchat.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Локальные настройки. Пока SharedPreferences — для калибровки звука
 * и будущих переключателей.
 */
@Suppress("TooManyFunctions") // Одна фасадная точка для настроек; значения по-прежнему живут в одном prefs-файле.
object SettingsStore {

    private var prefs: SharedPreferences? = null
    private val lock = Any()

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
    }

    /** Сдвиг звука в миллисекундах: компенсирует разную задержку наушников. */
    var audioOffsetMs: Long
        get() = prefs?.getLong(KEY_AUDIO_OFFSET, 0L) ?: 0L
        set(value) {
            prefs?.edit()?.putLong(KEY_AUDIO_OFFSET, value)?.commit()
        }

    var showTextInNotifications: Boolean
        get() = prefs?.getBoolean(KEY_SHOW_TEXT, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_SHOW_TEXT, value)?.commit()
        }

    var notificationPermissionAsked: Boolean
        get() = prefs?.getBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, value)?.commit()
        }

    var keepScreenOnInPlayer: Boolean
        get() = prefs?.getBoolean(KEY_KEEP_SCREEN_ON, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_KEEP_SCREEN_ON, value)?.commit()
        }

    /** Режим экономии: реже якоря/пинги и более грубая коррекция дрейфа. */
    var powerSaving: Boolean
        get() = prefs?.getBoolean(KEY_POWER_SAVING, true) ?: true
        set(value) {
            prefs?.edit()?.putBoolean(KEY_POWER_SAVING, value)?.commit()
        }

    /** Ставить видео на паузу, когда приложение уходит в фон. */
    var pauseInBackground: Boolean
        get() = prefs?.getBoolean(KEY_PAUSE_BACKGROUND, false) ?: false
        set(value) {
            prefs?.edit()?.putBoolean(KEY_PAUSE_BACKGROUND, value)?.commit()
        }

    var movieUri: String?
        get() = prefs?.getString(KEY_MOVIE_URI, null)
        set(value) {
            prefs?.edit()?.putString(KEY_MOVIE_URI, value)?.commit()
        }

    var movieName: String?
        get() = prefs?.getString(KEY_MOVIE_NAME, null)
        set(value) {
            prefs?.edit()?.putString(KEY_MOVIE_NAME, value)?.commit()
        }

    /**
     * Позиция просмотра для конкретного фильма (0 — начинать сначала).
     * При известной [contentRevision] ключ привязан к версии содержимого:
     * замена файла по тому же URI не наследует старую позицию.
     */
    fun resumePosition(uri: String, contentRevision: String? = null): Long = synchronized(lock) {
        val store = prefs ?: return@synchronized 0L
        val revision = contentRevision?.takeIf { it.isNotBlank() }
        val stableKey = resumeKey(uri, revision)
        if (store.contains(stableKey)) return@synchronized store.getLong(stableKey, 0L).coerceAtLeast(0L)
        if (revision != null) return@synchronized 0L

        // Migrate the former hashCode key once; Java hash collisions made it
        // possible for two different videos to share a resume position.
        val legacyKey = "resume_${uri.hashCode()}"
        if (!store.contains(legacyKey)) return@synchronized 0L
        val oldValue = store.getLong(legacyKey, 0L).coerceAtLeast(0L)
        store.edit().putLong(stableKey, oldValue).remove(legacyKey).commit()
        oldValue
    }

    fun setResumePosition(uri: String, positionMs: Long, contentRevision: String? = null) {
        synchronized(lock) {
            val store = prefs ?: return
            val revision = contentRevision?.takeIf { it.isNotBlank() }
            store.edit()
                .putLong(resumeKey(uri, revision), positionMs.coerceAtLeast(0L))
                .remove("resume_${uri.hashCode()}")
                .commit()
        }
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
        return synchronized(lock) {
            val saved = store.getString(KEY_INSTALL_TOKEN, null)
            if (saved?.startsWith("v1:") == true) {
                InstallTokenCipher.decrypt(saved)?.takeIf(::isInstallToken)?.let { return@synchronized it }
            } else {
                // Upgrade the previous plaintext preference without changing
                // the token already known to approved peers.
                saved?.takeIf(::isInstallToken)?.let { legacy ->
                    persistWrappedToken(store, legacy)
                    return@synchronized legacy
                }
            }
            val token = newInstallToken()
            persistWrappedToken(store, token)
            token
        }
    }

    private fun persistWrappedToken(store: SharedPreferences, token: String) {
        val wrapped = InstallTokenCipher.encrypt(token)
        check(store.edit().putString(KEY_INSTALL_TOKEN, wrapped).commit()) {
            "Не удалось сохранить токен установки"
        }
    }

    private fun isInstallToken(value: String): Boolean = value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private fun resumeKey(uri: String, contentRevision: String? = null): String {
        val material = if (contentRevision.isNullOrBlank()) uri else "$uri\n$contentRevision"
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return "resume_" + digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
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
    fun hostScopedToken(hostId: String): String = synchronized(lock) {
        hostScopedTokens.getOrPut(hostId) { hostScopedToken(installToken(), hostId) }
    }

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
        check(store.edit().putString(KEY_INSTALL_DEVICE_ID, id).commit()) {
            "Не удалось сохранить id установки"
        }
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
        return store.edit().putString("host_pin_$roomId", key).commit()
    }

    /**
     * Explicit key from a fresh v5 QR/history replaces a stale TOFU pin after the
     * Hello proof already verified this key. Returns false only on storage failure.
     */
    fun pinHostKey(roomId: String, key: String): Boolean {
        if (key.isBlank()) return false
        val store = prefs ?: return true
        return store.edit().putString("host_pin_$roomId", key).commit()
    }

    private const val KEY_MOVIE_URI = "movie_uri"
    private const val KEY_MOVIE_NAME = "movie_name"
    private const val KEY_AUDIO_OFFSET = "audio_offset_ms"
    private const val KEY_SHOW_TEXT = "show_text_notifications"
    private const val KEY_NOTIFICATION_PERMISSION_ASKED = "notification_permission_asked"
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

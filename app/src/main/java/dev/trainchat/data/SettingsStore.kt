package dev.trainchat.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/**
 * Локальные настройки. Пока SharedPreferences — для калибровки звука
 * и будущих переключателей.
 */
@Suppress("TooManyFunctions") // Одна фасадная точка для настроек; значения по-прежнему живут в одном prefs-файле.
object SettingsStore {

    private const val MAX_POSITIONS = 500
    private const val POSITION_ORDER = "position_order"
    private var prefs: SharedPreferences? = null
    private val lock = Any()
    private val hostPinLock = Any()

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences("trainchat", Context.MODE_PRIVATE)
    }

    /** Сдвиг звука в миллисекундах: компенсирует разную задержку наушников. */
    var audioOffsetMs: Long
        get() = prefs?.getLong(KEY_AUDIO_OFFSET, 0L) ?: 0L
        set(value) {
            prefs?.edit { putLong(KEY_AUDIO_OFFSET, value) }
        }

    var showTextInNotifications: Boolean
        get() = prefs?.getBoolean(KEY_SHOW_TEXT, false) ?: false
        set(value) {
            prefs?.edit { putBoolean(KEY_SHOW_TEXT, value) }
        }

    var notificationPermissionAsked: Boolean
        get() = prefs?.getBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, false) ?: false
        set(value) {
            prefs?.edit { putBoolean(KEY_NOTIFICATION_PERMISSION_ASKED, value) }
        }

    var keepScreenOnInPlayer: Boolean
        get() = prefs?.getBoolean(KEY_KEEP_SCREEN_ON, true) ?: true
        set(value) {
            prefs?.edit { putBoolean(KEY_KEEP_SCREEN_ON, value) }
        }

    /** Режим экономии: реже якоря/пинги и более грубая коррекция дрейфа. */
    var powerSaving: Boolean
        get() = prefs?.getBoolean(KEY_POWER_SAVING, true) ?: true
        set(value) {
            prefs?.edit { putBoolean(KEY_POWER_SAVING, value) }
        }

    /** Ставить видео на паузу, когда приложение уходит в фон. */
    var pauseInBackground: Boolean
        get() = prefs?.getBoolean(KEY_PAUSE_BACKGROUND, false) ?: false
        set(value) {
            prefs?.edit { putBoolean(KEY_PAUSE_BACKGROUND, value) }
        }

    fun saveMovie(uri: String?, name: String?) {
        prefs?.edit {
            putString(KEY_MOVIE_URI, uri)
            putString(KEY_MOVIE_NAME, name)
        }
    }

    var movieUri: String?
        get() = prefs?.getString(KEY_MOVIE_URI, null)
        set(value) {
            prefs?.edit { putString(KEY_MOVIE_URI, value) }
        }

    var movieName: String?
        get() = prefs?.getString(KEY_MOVIE_NAME, null)
        set(value) {
            prefs?.edit { putString(KEY_MOVIE_NAME, value) }
        }

    /**
     * Позиция просмотра для конкретного фильма (0 — начинать сначала).
     * При известной [contentRevision] или подтверждённом [contentSha256] ключ
     * привязан к версии содержимого: замена файла по тому же URI не наследует
     * старую позицию. [migrateLegacy] разрешает однократный перенос старых
     * ключей (2.4.1 URI-only, revision-only, hashCode); при известной замене
     * контента вызывающая сторона может запретить его, чтобы не унаследовать
     * чужую позицию.
     */
    fun resumePosition(
        uri: String,
        contentRevision: String? = null,
        contentSha256: String? = null,
        migrateLegacy: Boolean = true,
    ): Long = synchronized(lock) {
        val store = prefs ?: return@synchronized 0L
        val revision = contentRevision.normalizedResumeRevision()
        val sha = contentSha256.normalizedResumeSha()
        val exactKey = resumeKey(uri, revision, sha)
        val revisionKey = resumeKey(uri, revision)
        // A SHA-keyed write removes the slot without SHA for the same
        // revision. If both exist, the slot without SHA was written later.
        val newerPositionWithoutSha = migrateLegacy && sha != null && store.contains(revisionKey)
        if (!newerPositionWithoutSha && store.contains(exactKey)) {
            return@synchronized store.getLong(exactKey, 0L).coerceAtLeast(0L)
        }
        if (!migrateLegacy) return@synchronized 0L

        // Migrate one legacy slot (previous 2.4.1 URI-only key, the temporary
        // revision-only key, or the pre-2.4.1 hashCode key) into the exact
        // content-identity slot and remove the superseded keys.
        val legacyKeys = weakerResumeKeys(uri, revision, sha)
        for (legacyKey in legacyKeys) {
            if (legacyKey == exactKey || !store.contains(legacyKey)) continue
            val oldValue = store.getLong(legacyKey, 0L).coerceAtLeast(0L)
            store.edit {
                updatePositionOrder(store, exactKey, legacyKeys)
                putLong(exactKey, oldValue)
                legacyKeys.forEach { remove(it) }
            }
            return@synchronized oldValue
        }
        0L
    }

    fun setResumePosition(
        uri: String,
        positionMs: Long,
        contentRevision: String? = null,
        contentSha256: String? = null,
    ) {
        synchronized(lock) {
            val store = prefs ?: return
            val revision = contentRevision.normalizedResumeRevision()
            val sha = contentSha256.normalizedResumeSha()
            val exactKey = resumeKey(uri, revision, sha)
            val weakerKeys = weakerResumeKeys(uri, revision, sha).filter { it != exactKey }
            store.edit {
                updatePositionOrder(store, exactKey, weakerKeys)
                putLong(exactKey, positionMs.coerceAtLeast(0L))
                weakerKeys.forEach { remove(it) }
            }
        }
    }

    private fun SharedPreferences.Editor.updatePositionOrder(store: SharedPreferences, key: String, removed: Collection<String>) {
        val previous = store.getString(POSITION_ORDER, null)
        val order = previous?.split(',') ?: store.all.keys.filter { it.startsWith("resume_") }
        val updated = order.filter { it != key && it !in removed } + key
        if (previous == null || updated != order) putString(POSITION_ORDER, updated.takeLast(MAX_POSITIONS).joinToString(","))
        updated.dropLast(MAX_POSITIONS).forEach { remove(it) }
    }

    private fun String?.normalizedResumeRevision(): String? = this?.takeIf { it.isNotBlank() }

    private fun String?.normalizedResumeSha(): String? = this?.trim()?.lowercase()?.takeIf { it.isNotBlank() }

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
        check(store.commitChanges { putString(KEY_INSTALL_TOKEN, wrapped) }) {
            "Не удалось сохранить токен установки"
        }
    }

    private fun isInstallToken(value: String): Boolean = value.length == 32 && value.all { it in '0'..'9' || it in 'a'..'f' }

    private fun resumeKey(uri: String, contentRevision: String? = null, contentSha256: String? = null): String {
        val material = buildString {
            append(uri)
            if (!contentRevision.isNullOrBlank()) {
                append('\n')
                append(contentRevision)
            }
            if (!contentSha256.isNullOrBlank()) {
                append("\nsha256:")
                append(contentSha256)
            }
        }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
        return "resume_" + digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** Less-specific keys superseded by the requested content identity. */
    private fun weakerResumeKeys(uri: String, revision: String?, sha: String?): List<String> {
        val keys = mutableListOf<String>()
        if (sha != null) {
            // Revision-only key written by earlier 2.4.2 builds before SHA confirmation.
            keys += resumeKey(uri, revision, null)
            // 2.4.1-format URI-only key.
            keys += resumeKey(uri, null, null)
        } else if (revision != null) {
            // 2.4.1-format URI-only key superseded by the revision-keyed slot.
            keys += resumeKey(uri, null, null)
        }
        // Pre-2.4.1 hashCode key: Java hash collisions made it possible for
        // two different videos to share a resume position.
        keys += "resume_${uri.hashCode()}"
        return keys.distinct()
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
        check(store.commitChanges { putString(KEY_INSTALL_DEVICE_ID, id) }) {
            "Не удалось сохранить id установки"
        }
        return id
    }

    /**
     * Закреплённый ключ подписи хоста для legacy QR без ключа (TOFU).
     * [roomId] — полный 64-символьный signing id (или прежний 8-символьный);
     * для прежних установок читаем legacy-ключ по первым 8 hex.
     */
    fun pinnedHostKey(roomId: String): String? {
        val store = prefs ?: return null
        store.getString(hostPinKey(roomId), null)?.takeIf { it.isNotBlank() }?.let { return it }
        val legacyKey = legacyHostPinKey(roomId) ?: return null
        return store.getString(legacyKey, null)?.takeIf { it.isNotBlank() }
    }

    /**
     * Закрепить ключ хоста при первом подключении по legacy QR.
     * @return false — для комнаты уже закреплён другой ключ.
     */
    fun pinHostKeyIfAbsent(roomId: String, key: String, isCurrent: () -> Boolean = { true }): Boolean = synchronized(hostPinLock) {
        if (key.isBlank() || !isCurrent()) return@synchronized false
        val store = prefs ?: return@synchronized true
        val canonicalKey = hostPinKey(roomId)
        val legacyKey = legacyHostPinKey(roomId)
        val existing = store.getString(canonicalKey, null)?.takeIf { it.isNotBlank() }
            ?: legacyKey?.let { store.getString(it, null)?.takeIf { value -> value.isNotBlank() } }
        if (existing != null && existing != key) return@synchronized false
        writeHostPin(store, canonicalKey, legacyKey, key)
    }

    /**
     * Explicit key from a fresh v5 QR/history replaces a stale TOFU pin after the
     * Hello proof already verified this key. Returns false only on storage failure.
     */
    fun pinHostKey(roomId: String, key: String, isCurrent: () -> Boolean = { true }): Boolean = synchronized(hostPinLock) {
        if (key.isBlank() || !isCurrent()) return@synchronized false
        val store = prefs ?: return@synchronized true
        writeHostPin(store, hostPinKey(roomId), legacyHostPinKey(roomId), key)
    }

    private fun hostPinKey(roomId: String): String = "host_pin_$roomId"

    /** Legacy pins used the first 8 hex (4 bytes) of the signing id. */
    private fun legacyHostPinKey(roomId: String): String? {
        if (roomId.length <= 8) return null
        return "host_pin_${roomId.take(8)}"
    }

    // Pin persistence must be synchronous (commit result is the trust decision)
    // and remove the legacy short-id key in the same transaction; KTX edit()
    // discards the boolean result, so keep explicit commit under suppression.
    @SuppressLint("UseKtx")
    private fun writeHostPin(
        store: SharedPreferences,
        canonicalKey: String,
        legacyKey: String?,
        key: String,
    ): Boolean {
        if (store.getString(canonicalKey, null) == key && (legacyKey == null || !store.contains(legacyKey))) return true
        val editor = store.edit().putString(canonicalKey, key)
        if (legacyKey != null) editor.remove(legacyKey)
        return editor.commit()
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

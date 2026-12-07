package dev.trainchat.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.trainchat.crypto.PairingPayload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@Serializable
data class RoomHistoryEntry(
    val id: String,
    val peerName: String?,
    val displayName: String,
    val hostAddress: String?,
    val port: Int,
    val pskBase64: String,
    val wifiSsid: String?,
    val wifiPassword: String?,
    val lastConnectedAt: Long,
    val wasHost: Boolean,
) {
    fun toPayload(): PairingPayload = PairingPayload(
        port = port,
        pskBase64 = pskBase64,
        displayName = displayName,
        wifiSsid = wifiSsid,
        wifiPassword = wifiPassword,
        hostAddress = hostAddress,
    )
}

/**
 * История комнат в зашифрованном файле. PSK и Wi-Fi-пароль не лежат
 * открытым текстом; ключ — в Android Keystore.
 */
object RoomHistoryRepository {

    private const val PREFS_FILE = "room_history.enc"
    private const val KEY_ALIAS = "trainchat_room_history"
    private val json = Json { ignoreUnknownKeys = true }

    private var initialized = false
    private lateinit var file: File
    private val _entries = MutableStateFlow<List<RoomHistoryEntry>>(emptyList())
    val entries: StateFlow<List<RoomHistoryEntry>> = _entries.asStateFlow()

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        file = File(context.applicationContext.filesDir, PREFS_FILE)
        _entries.value = load()
    }

    fun remember(payload: PairingPayload, peerName: String?, wasHost: Boolean) {
        if (payload.pskBase64.isBlank()) return
        val entry = RoomHistoryEntry(
            id = UUID.randomUUID().toString(),
            peerName = peerName,
            displayName = payload.displayName,
            hostAddress = payload.hostAddress,
            port = payload.port,
            pskBase64 = payload.pskBase64,
            wifiSsid = payload.wifiSsid,
            wifiPassword = payload.wifiPassword,
            lastConnectedAt = System.currentTimeMillis(),
            wasHost = wasHost,
        )
        val existing = _entries.value.firstOrNull {
            it.port == entry.port &&
                it.hostAddress == entry.hostAddress &&
                it.peerName == entry.peerName &&
                it.wasHost == entry.wasHost
        }
        val updated = (_entries.value.filterNot { it.id == existing?.id } + entry)
            .sortedByDescending { it.lastConnectedAt }
            .take(20)
        _entries.value = updated
        save(updated)
    }

    fun clear() {
        _entries.value = emptyList()
        runCatching { file.delete() }
    }

    private fun load(): List<RoomHistoryEntry> = runCatching {
        if (!file.exists()) return emptyList()
        val bytes = file.readBytes()
        if (bytes.size <= 12) return emptyList()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(128, bytes.copyOfRange(0, 12)),
        )
        val plain = cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        json.decodeFromString<List<RoomHistoryEntry>>(plain.toString(Charsets.UTF_8))
    }.getOrDefault(emptyList())

    private fun save(entries: List<RoomHistoryEntry>) {
        runCatching {
            val plain = json.encodeToString(entries).toByteArray(Charsets.UTF_8)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            val encrypted = cipher.doFinal(plain)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeBytes(cipher.iv + encrypted)
            if (!tmp.renameTo(file)) {
                file.writeBytes(cipher.iv + encrypted)
                tmp.delete()
            }
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}

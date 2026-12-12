package dev.trainchat.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Шифрование файла истории комнат.
 *
 * Интерфейс нужен unit-тестам: Android Keystore в Robolectric недоступен,
 * поэтому продовый код использует [AndroidKeyStoreCipher], а тесты — фейк.
 */
internal interface RoomHistoryCipher {

    /** @return IV (12 байт) + AES-GCM-шифротекст. */
    fun encrypt(plain: ByteArray): ByteArray

    fun decrypt(bytes: ByteArray): ByteArray

    /**
     * true — файл записан старым форматом (IV + шифротекст без AAD).
     * После успешного чтения его нужно переписать в новый формат.
     */
    fun needsRewrite(bytes: ByteArray): Boolean = false

    /**
     * Ключ больше не подходит (отозван, потерян, файл не расшифровался):
     * удалить его, чтобы следующий [encrypt] создал новый.
     */
    fun resetKey()
}

/** AES-256-GCM, ключ в Android Keystore; наружу не выходит. */
internal object AndroidKeyStoreCipher : RoomHistoryCipher {

    private const val KEY_ALIAS = "trainchat_room_history"
    private val MAGIC = "TC1".toByteArray(Charsets.US_ASCII)
    private val AAD = "trainchat/room-history/v1".toByteArray(Charsets.US_ASCII)

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        // AAD привязывает шифротекст к формату файла: без этого тег можно
        // перепутать с другим GCM-сообщением на том же ключе.
        cipher.updateAAD(AAD)
        val encrypted = cipher.doFinal(plain)
        return MAGIC + cipher.iv + encrypted
    }

    override fun decrypt(bytes: ByteArray): ByteArray {
        if (isCurrentFormat(bytes)) {
            try {
                require(bytes.size > MAGIC.size + 12) { "файл истории комнат повреждён" }
                val ivOffset = MAGIC.size
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    key(),
                    GCMParameterSpec(128, bytes.copyOfRange(ivOffset, ivOffset + 12)),
                )
                cipher.updateAAD(AAD)
                return cipher.doFinal(bytes.copyOfRange(ivOffset + 12, bytes.size))
            } catch (badTag: AEADBadTagException) {
                // Совпадение первых трёх байт с «TC1» у легаси-файла —
                // редкая, но возможная случайность. Пробуем старый формат,
                // иначе история считалась бы испорченной.
            }
        }
        // Легаси 2.3.2: IV + шифротекст без AAD. Читаем, чтобы не потерять
        // историю при обновлении; repository перепишет файл в новом формате.
        require(bytes.size > 12) { "файл истории комнат повреждён" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(128, bytes.copyOfRange(0, 12)),
        )
        return cipher.doFinal(bytes.copyOfRange(12, bytes.size))
    }

    override fun needsRewrite(bytes: ByteArray): Boolean = !isCurrentFormat(bytes)

    private fun isCurrentFormat(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.size &&
            bytes[0] == MAGIC[0].toByte() &&
            bytes[1] == MAGIC[1].toByte() &&
            bytes[2] == MAGIC[2].toByte()

    override fun resetKey() {
        cachedKey = null
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(KEY_ALIAS)
        }
    }

    @Volatile
    private var cachedKey: SecretKey? = null

    private fun key(): SecretKey {
        cachedKey?.let { return it }
        return synchronized(this) { cachedKey ?: loadKey().also { cachedKey = it } }
    }

    private fun loadKey(): SecretKey {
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

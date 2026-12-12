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
    private val LEGACY_MAGIC = "TC1".toByteArray(Charsets.US_ASCII)
    private val LEGACY_AAD = "trainchat/room-history/v1".toByteArray(Charsets.US_ASCII)
    private val AAD = EncryptedFileFormat.aad(EncryptedFileFormat.ROOM_HISTORY)

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        // AAD привязывает шифротекст к формату и типу файла: без этого тег
        // можно перепутать с другим GCM-сообщением на том же ключе.
        cipher.updateAAD(AAD)
        return EncryptedFileFormat.wrap(cipher.iv, cipher.doFinal(plain))
    }

    override fun decrypt(bytes: ByteArray): ByteArray {
        if (EncryptedFileFormat.isCurrent(bytes)) {
            try {
                return decryptCurrent(bytes)
            } catch (badTag: AEADBadTagException) {
                // Совпадение первых байт с заголовком у легаси-файла — редкая,
                // но возможная случайность. Пробуем старые форматы ниже.
            }
        } else if (EncryptedFileFormat.hasMagic(bytes)) {
            // Заголовок наш, а версия/длина не сходятся: повреждение.
            EncryptedFileFormat.parseCurrent(bytes)
        }
        if (isLegacyTc1(bytes)) {
            try {
                return decryptLegacyTc1(bytes)
            } catch (badTag: AEADBadTagException) {
                // «TC1» могло случайно совпасть с первыми байтами IV.
            } catch (_: javax.crypto.BadPaddingException) {
                // Провайдер может сообщить о повреждении иначе — пробуем сырой
                // легаси-формат, чтобы не потерять историю.
            } catch (_: javax.crypto.IllegalBlockSizeException) {
                // см. выше
            }
        }
        // Легаси 2.3.2: IV + шифротекст без AAD. Читаем, чтобы не потерять
        // историю при обновлении; repository перепишет файл в новом формате.
        if (bytes.size <= EncryptedFileFormat.IV_BYTES) {
            throw CiphertextCorruptedException("файл истории комнат обрезан")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(128, bytes.copyOfRange(0, EncryptedFileFormat.IV_BYTES)),
        )
        return cipher.doFinal(bytes.copyOfRange(EncryptedFileFormat.IV_BYTES, bytes.size))
    }

    private fun decryptCurrent(bytes: ByteArray): ByteArray {
        val body = EncryptedFileFormat.parseCurrent(bytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, body.iv))
        cipher.updateAAD(AAD)
        return cipher.doFinal(body.ciphertext)
    }

    private fun decryptLegacyTc1(bytes: ByteArray): ByteArray {
        if (bytes.size < LEGACY_MAGIC.size + EncryptedFileFormat.MIN_BYTES - EncryptedFileFormat.HEADER_BYTES) {
            throw CiphertextCorruptedException("файл истории комнат обрезан")
        }
        val ivOffset = LEGACY_MAGIC.size
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            key(),
            GCMParameterSpec(128, bytes.copyOfRange(ivOffset, ivOffset + 12)),
        )
        cipher.updateAAD(LEGACY_AAD)
        return cipher.doFinal(bytes.copyOfRange(ivOffset + 12, bytes.size))
    }

    override fun needsRewrite(bytes: ByteArray): Boolean = !EncryptedFileFormat.isCurrent(bytes)

    private fun isLegacyTc1(bytes: ByteArray): Boolean = bytes.size >= LEGACY_MAGIC.size &&
        bytes[0] == LEGACY_MAGIC[0] &&
        bytes[1] == LEGACY_MAGIC[1] &&
        bytes[2] == LEGACY_MAGIC[2]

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

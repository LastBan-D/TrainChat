package dev.trainchat.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-GCM wrapper for the install-wide reconnect secret. */
internal object InstallTokenCipher {
    private const val KEY_ALIAS = "trainchat_install_token"
    private const val PREFIX = "v1:"
    private const val IV_BYTES = 12
    private const val AAD = "trainchat/install-token/v1"

    @Volatile
    private var cachedKey: SecretKey? = null

    @Volatile
    private var testKeySource: (() -> SecretKey)? = null

    /** Test seam for the host JVM, which does not provide AndroidKeyStore. */
    internal fun setKeySourceForTesting(source: (() -> SecretKey)?) {
        synchronized(this) {
            testKeySource = source
            cachedKey = null
        }
    }

    fun encrypt(token: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(AAD.toByteArray(Charsets.US_ASCII))
        return PREFIX + Base64.encodeToString(cipher.iv + cipher.doFinal(token.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }

    fun decrypt(value: String): String? {
        if (!value.startsWith(PREFIX)) return null
        return runCatching {
            val encrypted = Base64.decode(value.removePrefix(PREFIX), Base64.NO_WRAP)
            require(encrypted.size > IV_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                key(),
                GCMParameterSpec(128, encrypted.copyOfRange(0, IV_BYTES)),
            )
            cipher.updateAAD(AAD.toByteArray(Charsets.US_ASCII))
            cipher.doFinal(encrypted.copyOfRange(IV_BYTES, encrypted.size)).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun key(): SecretKey {
        testKeySource?.let { return it() }
        cachedKey?.let { return it }
        return synchronized(this) {
            testKeySource?.let { return@synchronized it() }
            cachedKey ?: loadKey().also { cachedKey = it }
        }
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

package dev.trainchat.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Ключ подписи установки.
 *
 * Приватный ключ не покидает устройство: в проде он лежит в Android Keystore
 * (см. [AndroidKeyStoreDeviceIdentity]), в JVM-тестах — в памяти
 * ([SoftwareDeviceIdentity]). Публичный ключ уходит в `Hello` и проверяет
 * авторство сообщений, правок, удалений, реакций и частей фото.
 */
interface DeviceIdentity {
    /** Публичный ключ в X.509 DER, base64. */
    fun publicKeyBase64(): String

    /** SHA256withECDSA(DER), base64. */
    fun sign(data: ByteArray): String
}

/** JVM-реализация для unit-тестов и Robolectric, где Keystore недоступен. */
object SoftwareDeviceIdentity : DeviceIdentity {

    private val keyPair: KeyPair by lazy {
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
    }

    override fun publicKeyBase64(): String = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    override fun sign(data: ByteArray): String {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(keyPair.private)
        signature.update(data)
        return Base64.getEncoder().encodeToString(signature.sign())
    }
}

/** Продакшн: неэкспортируемый EC P-256 ключ в Android Keystore. */
object AndroidKeyStoreDeviceIdentity : DeviceIdentity {

    private const val ALIAS = "trainchat_device_signing"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"

    private val keyPair: KeyPair by lazy { loadOrCreate() }

    override fun publicKeyBase64(): String = Base64.getEncoder().encodeToString(keyPair.public.encoded)

    override fun sign(data: ByteArray): String {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(keyPair.private)
        signature.update(data)
        return Base64.getEncoder().encodeToString(signature.sign())
    }

    private fun loadOrCreate(): KeyPair {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (store.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry)?.let {
            return KeyPair(it.certificate.publicKey, it.privateKey)
        }
        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            ANDROID_KEYSTORE,
        )
        generator.initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build(),
        )
        return generator.generateKeyPair()
    }
}

/** Проверка подписи по публичному ключу из сети. */
object DeviceIdentityVerifier {

    private val p256: ECParameterSpec by lazy {
        AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
    }

    /** Проверяет, что строка — корректный X.509-ключ EC P-256. */
    fun isValidPublicKey(publicKeyBase64: String): Boolean = runCatching {
        if (publicKeyBase64.isBlank() || publicKeyBase64.length > 512) return false
        val key = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)),
        ) as ECPublicKey
        val params = key.params
        params.curve == p256.curve &&
            params.generator == p256.generator &&
            params.order == p256.order &&
            params.cofactor == p256.cofactor
    }.getOrDefault(false)

    fun verify(
        publicKeyBase64: String,
        data: ByteArray,
        signatureBase64: String,
    ): Boolean = runCatching {
        val key = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64)),
        ) as ECPublicKey
        val params = key.params
        if (params.curve != p256.curve || params.generator != p256.generator) return false
        if (params.order != p256.order || params.cofactor != p256.cofactor) return false
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initVerify(key)
        signature.update(data)
        signature.verify(Base64.getDecoder().decode(signatureBase64))
    }.getOrDefault(false)
}

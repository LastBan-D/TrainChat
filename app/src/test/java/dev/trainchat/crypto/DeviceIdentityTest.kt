package dev.trainchat.crypto

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceIdentityTest {
    @Test
    fun `installation signature verifies with the installation public key`() {
        val data = "local identity check".toByteArray()
        val identity = SoftwareDeviceIdentity
        assertTrue(DeviceIdentityVerifier.verify(identity.publicKeyBase64(), data, identity.sign(data)))
    }

    @Test
    fun `a valid signature on a different curve is outside the identity contract`() {
        val pair = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp384r1"))
        }.generateKeyPair()
        val data = "local identity check".toByteArray()
        val signer = Signature.getInstance("SHA256withECDSA").apply {
            initSign(pair.private)
            update(data)
        }
        val base64 = Base64.getEncoder()
        val signature = base64.encodeToString(signer.sign())
        val publicKey = base64.encodeToString(pair.public.encoded)
        assertFalse(DeviceIdentityVerifier.verify(publicKey, data, signature))
    }
}

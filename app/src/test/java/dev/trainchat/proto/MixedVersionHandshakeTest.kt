package dev.trainchat.proto

import dev.trainchat.crypto.MessageSigner
import dev.trainchat.crypto.RoomId
import dev.trainchat.crypto.SoftwareDeviceIdentity
import dev.trainchat.transport.FakeLinkPair
import dev.trainchat.transport.Link
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Совместимость 2.4.2 ↔ 2.4.0/2.4.1: Hello всегда несёт legacy-proof
 * (32-битный домен) и 256-битный keyProofV2. Новый пир фиксирует домен на
 * сессию; старый пир проверяет только keyProof и продолжает работать.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MixedVersionHandshakeTest {
    private val psk = ByteArray(32) { (it + 1).toByte() }
    private val fullDomain = RoomId.signingIdOfPsk(psk)
    private val legacyDomain = RoomId.ofPsk(psk)

    @Test
    fun `two new peers negotiate the full 256-bit signing domain`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val host = newSession(pair.a, Role.HOST, "host", dispatcher)
        val guest = newSession(pair.b, Role.GUEST, "guest", dispatcher)

        host.start()
        guest.start()
        runCurrent()

        assertEquals(MessageSessionState.Ready, host.state.value)
        assertEquals(MessageSessionState.Ready, guest.state.value)
        assertEquals(fullDomain, host.negotiatedSigningRoomId)
        assertEquals(fullDomain, guest.negotiatedSigningRoomId)
        assertFalse(host.peerUsesLegacySigningDomain)
        assertFalse(guest.peerUsesLegacySigningDomain)
    }

    @Test
    fun `new hello carries valid legacy and v2 proofs`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val host = newSession(pair.a, Role.HOST, "host", dispatcher)
        host.start()
        runCurrent()

        val hello = withTimeout(1_000) {
            pair.b.incoming.map { MessageCodec.decode(it) }.first { it is Hello }
        } as Hello
        val key = hello.signingKey.orEmpty()
        assertTrue(
            "legacy keyProof должен проверяться старым 2.4.1 по 32-битному домену",
            MessageSigner.verify(
                publicKeyBase64 = key,
                payload = MessageSigner.helloPayload(
                    roomId = legacyDomain,
                    deviceId = "host",
                    authToken = "",
                    role = Role.HOST.name,
                ),
                signatureBase64 = hello.keyProof,
            ),
        )
        assertNotNull(hello.keyProofV2)
        assertTrue(
            "keyProofV2 подписан 256-битным доменом",
            MessageSigner.verify(
                publicKeyBase64 = key,
                payload = MessageSigner.helloPayloadV2(
                    roomId = fullDomain,
                    deviceId = "host",
                    authToken = "",
                    role = Role.HOST.name,
                ),
                signatureBase64 = hello.keyProofV2,
            ),
        )
        assertFalse(
            "legacy-proof не должен сходиться в 256-битном домене",
            MessageSigner.verify(
                publicKeyBase64 = key,
                payload = MessageSigner.helloPayloadV2(
                    roomId = fullDomain,
                    deviceId = "host",
                    authToken = "",
                    role = Role.HOST.name,
                    mediaName = "wrong.mp4",
                ),
                signatureBase64 = hello.keyProofV2,
            ),
        )
    }

    @Test
    fun `new host accepts legacy 2_4_1 hello and fixes the legacy domain for the session`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val host = newSession(pair.a, Role.HOST, "host", dispatcher)
        host.start()
        runCurrent()

        // Старый 2.4.1: Hello только с keyProof в 32-битном домене, без keyProofV2.
        val legacyProof = SoftwareDeviceIdentity.sign(
            MessageSigner.helloPayload(
                roomId = legacyDomain,
                deviceId = "old-guest",
                authToken = "old-token",
                role = Role.GUEST.name,
            ),
        )
        pair.b.send(
            MessageCodec.encode(
                Hello(
                    protocolVersion = PROTOCOL_VERSION,
                    role = Role.GUEST,
                    deviceName = "Old Guest",
                    deviceId = "old-guest",
                    authToken = "old-token",
                    signingKey = SoftwareDeviceIdentity.publicKeyBase64(),
                    keyProof = legacyProof,
                ),
            ),
        )
        runCurrent()

        assertEquals(MessageSessionState.Ready, host.state.value)
        assertEquals(legacyDomain, host.negotiatedSigningRoomId)
        assertTrue(host.peerUsesLegacySigningDomain)
        assertEquals("Old Guest", host.peer.value?.name)
    }

    @Test
    fun `invalid v2 proof does not downgrade to legacy proof`() = runTest {
        val pair = FakeLinkPair.create()
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val host = newSession(pair.a, Role.HOST, "host", dispatcher)
        host.start()
        runCurrent()

        val legacyProof = SoftwareDeviceIdentity.sign(
            MessageSigner.helloPayload(
                roomId = legacyDomain,
                deviceId = "attacker",
                authToken = "",
                role = Role.GUEST.name,
            ),
        )
        pair.b.send(
            MessageCodec.encode(
                Hello(
                    protocolVersion = PROTOCOL_VERSION,
                    role = Role.GUEST,
                    deviceName = "Attacker",
                    deviceId = "attacker",
                    signingKey = SoftwareDeviceIdentity.publicKeyBase64(),
                    keyProof = legacyProof,
                    keyProofV2 = "AAAA",
                ),
            ),
        )
        runCurrent()

        assertEquals(MessageSessionState.Failed, host.state.value)
        assertEquals("identity", host.failureReason)
        assertNull(host.peer.value)
    }

    private fun TestScope.newSession(
        channel: Link,
        role: Role,
        id: String,
        dispatcher: TestDispatcher,
    ): MessageSession = MessageSession(
        channel = channel,
        local = DeviceInfo(role = role, name = id, id = id),
        scope = backgroundScope,
        workDispatcher = dispatcher,
        roomId = fullDomain,
        legacyRoomId = legacyDomain,
    )
}

package dev.trainchat.connect

import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PeerApprovalTest {
    private val request = JoinRequest(DeviceInfo(Role.GUEST, "Guest"))
    private val approval = PeerApproval()

    @Test
    fun `closed session clears approval and next guest can be accepted`() = runTest {
        val firstState = MutableStateFlow(MessageSessionState.Ready)
        val first = async { approval.await(request, firstState, 1_000) {} }
        runCurrent()
        assertEquals(request, approval.current.value)

        firstState.value = MessageSessionState.Closed
        assertNull(first.await())
        assertNull(approval.current.value)

        val secondState = MutableStateFlow(MessageSessionState.Ready)
        val second = async { approval.await(request, secondState, 1_000) {} }
        runCurrent()
        approval.decide(true)
        assertEquals(true, second.await())
        assertNull(approval.current.value)
    }

    @Test
    fun `timeout clears approval and late response does not approve next request`() = runTest {
        val state = MutableStateFlow(MessageSessionState.Ready)
        assertNull(approval.await(request, state, 1_000) {})
        assertNull(approval.current.value)
        approval.decide(true)

        val next = async { approval.await(request, state, 1_000) {} }
        runCurrent()
        approval.decide(false)
        assertEquals(false, next.await())
    }

    @Test
    fun `expired guest approval cannot accept another pending guest`() = runTest {
        val requestA = JoinRequest(DeviceInfo(Role.GUEST, "Guest A", id = "guest-a"))
        val requestB = JoinRequest(DeviceInfo(Role.GUEST, "Guest B", id = "guest-b"))

        val stateA = MutableStateFlow(MessageSessionState.Ready)
        val first = async { approval.await(requestA, stateA, 1_000) {} }
        runCurrent()
        assertEquals(requestA, approval.current.value)

        advanceTimeBy(1_000)
        runCurrent()
        assertNull(first.await())
        assertNull(approval.current.value)

        val stateB = MutableStateFlow(MessageSessionState.Ready)
        val second = async { approval.await(requestB, stateB, 1_000) {} }
        runCurrent()
        assertEquals(requestB, approval.current.value)

        // Запоздавший обработчик диалога гостя A срабатывает, пока ожидает B:
        // решение привязано к запросу A и не должно завершать запрос B.
        approval.decide(requestA, true)
        runCurrent()

        assertFalse(second.isCompleted)

        approval.decide(requestB, false)
        assertEquals(false, second.await())
    }
}

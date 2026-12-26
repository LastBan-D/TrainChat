package dev.trainchat.connect

import dev.trainchat.proto.MessageSessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withTimeoutOrNull

/** Ожидание решения хоста. ConnectionManager сериализует запросы по комнате. */
internal class PeerApproval {
    private val request = MutableStateFlow<JoinRequest?>(null)
    val current: StateFlow<JoinRequest?> = request.asStateFlow()
    private var pending: CompletableDeferred<Boolean>? = null
    private var pendingRequest: JoinRequest? = null

    fun decide(accepted: Boolean) {
        pending?.complete(accepted)
    }

    /**
     * Решение конкретного диалога: запоздавший диалог гостя A не завершает запрос гостя B.
     * Контракт: передаётся тот самый экземпляр из [current] (===), который показал UI.
     * Необвязанный [decide] — только для программных путей/тестов, не для UI-колбэков.
     */
    fun decide(requestForDecision: JoinRequest, accepted: Boolean) {
        if (pendingRequest !== requestForDecision) return
        pending?.complete(accepted)
    }

    fun cancel() {
        val decision = pending
        pending = null
        pendingRequest = null
        request.value = null
        decision?.cancel()
    }

    suspend fun await(
        join: JoinRequest,
        state: StateFlow<MessageSessionState>,
        timeoutMs: Long,
        onWaiting: () -> Unit,
    ): Boolean? {
        val decision = CompletableDeferred<Boolean>()
        pending = decision
        pendingRequest = join
        request.value = join
        return try {
            onWaiting()
            withTimeoutOrNull(timeoutMs) {
                merge(
                    flow<Boolean?> { emit(decision.await()) },
                    state.filter { it == MessageSessionState.Closed || it == MessageSessionState.Failed }
                        .map { null as Boolean? },
                ).first()
            }
        } finally {
            if (pending === decision) cancel()
        }
    }
}

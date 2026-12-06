package dev.trainchat.transport

import kotlinx.coroutines.flow.Flow

/**
 * Минимальный двусторонний канал кадров.
 *
 * Реализации: [Session] (с переподключением), [Link] (сырой канал),
 * а на этапе 3 появится `SecureChannel` — тот же интерфейс, но с шифрованием.
 * Благодаря этому протокол не знает, шифруется он или нет.
 */
interface FrameChannel {
    /** Входящие кадры. */
    val incoming: Flow<ByteArray>

    /** Отправить один кадр. */
    suspend fun send(payload: ByteArray)
}

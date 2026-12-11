package dev.trainchat.transport

import kotlinx.coroutines.flow.Flow

/**
 * Канал обмена кадрами между двумя устройствами.
 *
 * Единственная точка, где код знает про способ доставки. Реализации:
 * - TcpLink — реальный канал по Wi-Fi;
 * - пара в памяти для тестов без телефонов.
 */
interface Link : FrameChannel {

    /** Отправить один кадр. Бросает исключение, если канал закрыт. */
    override suspend fun send(payload: ByteArray)

    /** Закрыть канал. Идемпотентно. */
    suspend fun close()
}

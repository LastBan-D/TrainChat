package dev.trainchat.transport

import kotlinx.coroutines.flow.Flow

/**
 * Канал обмена кадрами между двумя устройствами.
 *
 * Единственная точка, где код знает про способ доставки. Реализации:
 * - [RfcommLink] — реальный Bluetooth Classic;
 * - [FakeLink] — пара в памяти, для тестов без телефонов.
 */
interface Link : FrameChannel {

    /** Отправить один кадр. Бросает исключение, если канал закрыт. */
    override suspend fun send(payload: ByteArray)

    /** Закрыть канал. Идемпотентно. */
    suspend fun close()
}

/** Состояние соединения — для индикатора в UI и счётчиков в диагностике. */
enum class LinkState {
    Idle,
    Connecting,
    Connected,
    Reconnecting,
    Closed,
}

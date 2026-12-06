package dev.trainchat.bt

import kotlinx.coroutines.flow.Flow

/**
 * Канал обмена кадрами между двумя устройствами.
 *
 * Единственная точка, где код знает про способ доставки. Реализации:
 * - [RfcommLink] — реальный Bluetooth Classic;
 * - [FakeLink] — пара в памяти, для тестов без телефонов.
 */
interface Link {

    /** Входящие кадры. Поток завершается при закрытии канала. */
    val incoming: Flow<ByteArray>

    /** Отправить один кадр. Бросает исключение, если канал закрыт. */
    suspend fun send(payload: ByteArray)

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

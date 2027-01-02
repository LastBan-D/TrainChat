package dev.trainchat.transport

/**
 * Канал обмена кадрами между двумя устройствами.
 *
 * Единственная точка, где код знает про способ доставки. Реализации:
 * - BleLink — канал Bluetooth LE;
 * - пара в памяти для тестов без телефонов.
 */
interface Link : FrameChannel {

    /** Отправить один кадр. Бросает исключение, если канал закрыт. */
    override suspend fun send(payload: ByteArray)

    /** Закрыть канал. Идемпотентно. */
    suspend fun close()
}

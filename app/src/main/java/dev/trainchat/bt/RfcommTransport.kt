package dev.trainchat.bt

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.content.Context
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Создаёт [Link] поверх Bluetooth Classic RFCOMM.
 *
 * Хост вызывает [listen] (серверный сокет + видимость), гость — [connect] по MAC
 * из QR-кода. Классический discovery не используется.
 */
class RfcommTransport(private val context: Context) {

    private val adapter: BluetoothAdapter?
        get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    /**
     * Открыть серверный сокет и ждать подключения гостя.
     * На время ожидания хост должен быть видим (см. экран спаривания).
     */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun listen(
        serviceUuid: UUID,
        serviceName: String = "TrainChat",
    ): Link = withContext(Dispatchers.IO) {
        val bluetooth = requireNotNull(adapter) { "Bluetooth не поддерживается" }
        val server: BluetoothServerSocket =
            bluetooth.listenUsingRfcommWithServiceRecord(serviceName, serviceUuid)
        try {
            RfcommLink(server.accept())
        } finally {
            runCatching { server.close() }
        }
    }

    /** Подключиться к хосту по MAC-адресу из QR-кода. */
    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    suspend fun connect(
        macAddress: String,
        serviceUuid: UUID,
    ): Link = withContext(Dispatchers.IO) {
        val bluetooth = requireNotNull(adapter) { "Bluetooth не поддерживается" }
        // Поиск устройств мешает соединению и жрёт батарею.
        bluetooth.cancelDiscovery()
        val socket = bluetooth
            .getRemoteDevice(macAddress)
            .createRfcommSocketToServiceRecord(serviceUuid)
        try {
            socket.connect()
        } catch (error: Throwable) {
            runCatching { socket.close() }
            throw error
        }
        RfcommLink(socket)
    }
}

@file:Suppress("MissingPermission")

package dev.trainchat.net

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelUuid
import dev.trainchat.transport.Link
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object BlePermissions {
    fun required() = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
    )

    fun allGranted(context: Context) = required().all {
        context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }
}

internal class BleUnavailable : IOException("Bluetooth LE unavailable")

private fun adapter(context: Context): BluetoothAdapter {
    if (!BlePermissions.allGranted(context)) throw SecurityException("Bluetooth permissions required")
    return context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }
        ?: throw BleUnavailable()
}

// One 128-bit service UUID fits legacy advertising. The low byte is the dynamic LE PSM.
// This public selector never authorizes a peer. The session still authenticates both peers.
internal object BleService {
    val mask = UUID(-1L, -256L)

    fun id(room: String, psm: Int): UUID {
        require(psm in 128..255)
        return UUID(0x54434c4500000000L or room.take(8).toLong(16), (room.substring(8, 22).toLong(16) shl 8) or psm.toLong())
    }

    fun channel(room: String, uuid: UUID): Int? {
        val psm = uuid.leastSignificantBits.toInt() and 255
        return psm.takeIf { it >= 128 && id(room, it) == uuid }
    }
}

internal interface RoomListener : AutoCloseable {
    val port: Int get() = dev.trainchat.crypto.PairingPayload.DEFAULT_PORT
    suspend fun start(room: String)
    suspend fun accept(): Link
    fun address(link: Link): String?
}

internal class BleServer(context: Context) : RoomListener {
    private val radio by lazy { adapter(context) }
    private var advertiser: android.bluetooth.le.BluetoothLeAdvertiser? = null
    private val ready = CompletableDeferred<Unit>()
    private val callback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            ready.complete(Unit)
        }

        override fun onStartFailure(errorCode: Int) {
            ready.completeExceptionally(BleUnavailable())
        }
    }
    private var listener: BluetoothServerSocket? = null
    private var closed = false

    @Synchronized
    private fun listen(room: String) {
        check(!closed)
        val publisher = radio.bluetoothLeAdvertiser ?: throw BleUnavailable()
        val socket = radio.listenUsingL2capChannel()
        listener = socket
        val data = AdvertiseData.Builder().addServiceUuid(ParcelUuid(BleService.id(room, socket.psm))).build()
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
            .setConnectable(true)
            .build()
        advertiser = publisher
        publisher.startAdvertising(settings, data, callback)
    }

    override suspend fun start(room: String) {
        listen(room)
        withTimeoutOrNull(8_000L) { ready.await() } ?: throw BleUnavailable()
    }

    override fun address(link: Link) = (link as BleLink).peerAddress

    override suspend fun accept(): BleLink = openSocket { register ->
        val socket = checkNotNull(listener).accept()
        register(socket)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        ready.cancel()
        runCatching { listener?.close() }
        runCatching { advertiser?.stopAdvertising(callback) }
    }
}

private suspend fun discover(context: Context, room: String): Pair<BluetoothDevice, Int> {
    val scanner = adapter(context).bluetoothLeScanner ?: throw BleUnavailable()
    val found = CompletableDeferred<Pair<BluetoothDevice, Int>>()
    val callback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val psm = result.scanRecord?.serviceUuids?.firstNotNullOfOrNull { BleService.channel(room, it.uuid) } ?: return
            found.complete(result.device to psm)
        }

        override fun onScanFailed(errorCode: Int) {
            found.completeExceptionally(IOException("BLE scan failed ($errorCode)"))
        }
    }
    val filter = ScanFilter.Builder()
        .setServiceUuid(ParcelUuid(BleService.id(room, 128)), ParcelUuid(BleService.mask))
        .build()
    return try {
        scanner.startScan(listOf(filter), ScanSettings.Builder().build(), callback)
        withTimeoutOrNull(12_000L) { found.await() } ?: throw IOException("BLE discovery timeout")
    } finally {
        runCatching { scanner.stopScan(callback) }
    }
}

internal suspend fun connectBle(context: Context, room: String): Link {
    val (device, psm) = withContext(Dispatchers.IO) { discover(context, room) }
    return withTimeoutOrNull(45_000L) {
        openSocket { register ->
            val socket = device.createL2capChannel(psm)
            register(socket)
            socket.connect()
        }
    } ?: throw IOException("BLE connection timeout")
}

// Closing the socket interrupts blocking connect. The host closes its listener to abort accept.
@Suppress("TooGenericExceptionCaught") // Forward every socket setup failure from the IO worker to its caller.
private suspend fun openSocket(open: ((BluetoothSocket) -> Unit) -> Unit): BleLink = suspendCancellableCoroutine { continuation ->
    Dispatchers.IO.dispatch(continuation.context) {
        if (!continuation.isActive) return@dispatch
        var owned: BluetoothSocket? = null
        try {
            open { socket ->
                owned = socket
                continuation.invokeOnCancellation { runCatching { socket.close() } }
            }
            val socket = checkNotNull(owned)
            val link = BleLink(socket.remoteDevice.address, socket.inputStream, socket.outputStream, socket::close)
            continuation.resume(link) { _, value, _ -> value.dispose() }
        } catch (error: Exception) {
            runCatching { owned?.close() }
            continuation.resumeWith(Result.failure(error))
        }
    }
}

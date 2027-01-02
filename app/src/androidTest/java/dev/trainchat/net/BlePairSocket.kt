@file:Suppress("MissingPermission")

package dev.trainchat.net

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import java.io.DataInputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Isolate Android pairing and secure CoC from app framing. Only the advertisement carries the PSM. */
internal class BlePairSocket(private val radio: BluetoothAdapter, private val stage: (String) -> Unit) {
    suspend fun listen(room: String) {
        stage("listen")
        radio.listenUsingL2capChannel().use { server ->
            check(server.psm in 128..255)
            stage("dynamic_psm")
            val uuid = ParcelUuid(BleService.id(room, server.psm))
            val started = CompletableDeferred<Unit>()
            val callback = object : AdvertiseCallback() {
                override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
                    started.complete(Unit)
                }

                override fun onStartFailure(errorCode: Int) {
                    stage("advertise_error_$errorCode")
                    started.completeExceptionally(IllegalStateException())
                }
            }
            val advertiser = checkNotNull(radio.bluetoothLeAdvertiser)
            val settings = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER).build()
            try {
                advertiser.startAdvertising(settings, AdvertiseData.Builder().addServiceUuid(uuid).build(), callback)
                withTimeout(8000L) { started.await() }
                stage("accept")
                server.accept(75000).use { socket -> verify(socket, true, room) }
            } finally {
                advertiser.stopAdvertising(callback)
            }
        }
    }

    suspend fun dial(room: String) {
        val scanner = checkNotNull(radio.bluetoothLeScanner)
        val found = CompletableDeferred<Pair<BluetoothDevice, Int>>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val psm = result.scanRecord?.serviceUuids?.firstNotNullOfOrNull { BleService.channel(room, it.uuid) } ?: return
                found.complete(result.device to psm)
            }

            override fun onScanFailed(errorCode: Int) {
                stage("scan_error_$errorCode")
                found.completeExceptionally(IllegalStateException())
            }
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BleService.id(room, 128)), ParcelUuid(BleService.mask)).build()
        stage("scan")
        val (device, psm) = try {
            scanner.startScan(listOf(filter), ScanSettings.Builder().build(), callback)
            withTimeout(12000L) { found.await() }
        } finally {
            scanner.stopScan(callback)
        }
        stage("dynamic_psm")
        if (device.bondState == BluetoothDevice.BOND_NONE) {
            stage("bond_request")
            check(device.createBond())
        }
        withTimeout(35000L) {
            while (device.bondState != BluetoothDevice.BOND_BONDED) delay(200)
        }
        stage("bonded")
        device.createL2capChannel(psm).use { socket -> verify(socket, false, room) }
    }

    private suspend fun verify(socket: BluetoothSocket, host: Boolean, room: String) = coroutineScope {
        val deadline = launch(Dispatchers.IO) {
            delay(45000L)
            socket.close()
        }
        try {
            if (!host) {
                stage("connect")
                socket.connect()
            }
            stage("socket")
            check(socket.isConnected)
            stage("socket_open")
            withTimeout(5000L) {
                while (socket.remoteDevice.bondState != BluetoothDevice.BOND_BONDED) delay(100)
            }
            stage("socket_bonded")
            val input = DataInputStream(socket.inputStream)
            val request = room.encodeToByteArray()
            val response = request.reversedArray()
            val ack = ByteArray(request.size) { 1 }
            val bytes = ByteArray(request.size)
            if (host) {
                input.readFully(bytes)
                check(bytes.contentEquals(request))
                stage("request_ok")
                socket.outputStream.write(response)
                stage("wait_ack")
                input.readFully(bytes)
                check(bytes.contentEquals(ack))
            } else {
                socket.outputStream.write(request)
                input.readFully(bytes)
                check(bytes.contentEquals(response))
                stage("response_ok")
                socket.outputStream.write(ack)
                // A close immediately after write can discard the last SDU on older Android stacks.
                stage("wait_peer_close")
                val end = try {
                    input.read()
                } catch (_: IOException) {
                    // BluetoothSocket reports peer closure as an IOException on some builds.
                    -1
                }
                check(end == -1 && deadline.isActive)
            }
            stage("verified")
        } finally {
            deadline.cancel()
        }
    }
}

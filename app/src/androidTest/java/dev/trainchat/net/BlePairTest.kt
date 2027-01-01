@file:Suppress("MissingPermission")

package dev.trainchat.net

import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import dev.trainchat.transport.Link
import java.io.File
import java.util.regex.Pattern
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

class BlePairTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val probe = ParcelUuid.fromString("98af417a-7199-4202-b542-7003c00d00fe")

    private fun stage(name: String) {
        Log.i("TrainChatPair", name)
    }

    @Test
    fun pair() = runBlocking(Dispatchers.IO) {
        val args = InstrumentationRegistry.getArguments()
        val role = args.getString("bleRole")
        assumeTrue(role != null)
        require(role == "host" || role == "guest")
        val host = role == "host"
        val action = checkNotNull(args.getString("blePhase"))
        val marker = checkNotNull(args.getString("marker"))
        if (action in setOf("denied", "off", "cancel", "reject", "history", "guestOff", "hostOff")) {
            BlePairLifecycle(context, host, ::stage).exercise(action, marker)
            return@runBlocking
        }
        stage("feature")
        check(context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE))
        BlePermissions.required().forEach {
            stage(it.substringAfterLast('.'))
            check(context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED)
        }
        stage("manager")
        val manager = checkNotNull(context.getSystemService(BluetoothManager::class.java))
        stage("adapter")
        val radio = checkNotNull(manager.adapter)
        stage("enabled")
        if (!radio.isEnabled) stage("waiting_radio")
        withTimeout(15000L) { while (!radio.isEnabled) delay(200) }
        check(radio.isEnabled)
        stage("advertising_support")
        check(radio.isMultipleAdvertisementSupported)
        stage("advertiser")
        val advertiser = checkNotNull(radio.bluetoothLeAdvertiser)
        stage("scanner")
        val scanner = checkNotNull(radio.bluetoothLeScanner)
        stage("ready")
        when (action) {
            "discovery" -> if (host) advertise(advertiser) else scan(scanner)
            "cold" -> withPairing { BlePairRoom(context, ::stage).run(host, marker, false) }
            "room" -> BlePairRoom(context, ::stage).run(host, marker, args.getString("extended") == "yes")
            "raw" -> withPairing {
                val socket = BlePairSocket(radio, ::stage)
                if (host) socket.listen(marker) else socket.dial(marker)
            }
            "first", "second" -> withTimeout(85000L) { exchange(host, marker, action) }
            else -> error("Unknown phase")
        }
        stage("done")
    }

    private suspend fun advertise(advertiser: BluetoothLeAdvertiser) {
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
        val release = File(context.filesDir, "probe-release")
        release.delete()
        stage("advertise")
        try {
            val settings = AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER).build()
            advertiser.startAdvertising(settings, AdvertiseData.Builder().addServiceUuid(probe).build(), callback)
            withTimeout(8000L) { started.await() }
            stage("published")
            withTimeout(45000L) { while (!release.exists()) delay(200) }
        } finally {
            advertiser.stopAdvertising(callback)
            release.delete()
        }
    }

    private suspend fun scan(scanner: BluetoothLeScanner) {
        val seen = CompletableDeferred<Unit>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (result.scanRecord?.serviceUuids?.contains(probe) == true) seen.complete(Unit)
            }

            override fun onScanFailed(errorCode: Int) {
                stage("scan_error_$errorCode")
                seen.completeExceptionally(IllegalStateException())
            }
        }
        val base = ParcelUuid.fromString("98af417a-7199-4202-b542-7003c00d0000")
        val filter = ScanFilter.Builder().setServiceUuid(base, ParcelUuid(BleService.mask)).build()
        stage("scan")
        try {
            scanner.startScan(listOf(filter), ScanSettings.Builder().build(), callback)
            withTimeout(20000L) { seen.await() }
            stage("matched")
        } finally {
            scanner.stopScan(callback)
        }
    }

    private suspend fun withPairing(block: suspend () -> Unit) = coroutineScope {
        val pairing = launch(Dispatchers.IO) {
            val device = UiDevice.getInstance(instrumentation)
            val pair = Pattern.compile("(?i)pair|сопряжение|создать пару")
            val notification = Pattern.compile("(?i).*pairing request.*|.*запрос на сопряжение.*")
            var ticks = 0
            val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
            while (isActive && adapter.bondedDevices.isEmpty()) {
                val button = device.findObject(By.pkg("com.android.settings").text(pair))
                if (button != null) {
                    stage("pair_dialog")
                    button.click()
                    stage("paired_click")
                } else if (++ticks % 10 == 0) {
                    device.openNotification()
                    val alert = device.wait(androidx.test.uiautomator.Until.findObject(By.text(notification)), 800)
                    if (alert != null) {
                        alert.click()
                        stage("pair_notification")
                    } else {
                        device.pressBack()
                    }
                }
                delay(350)
            }
        }
        try {
            block()
        } finally {
            pairing.cancel()
        }
    }

    private suspend fun exchange(host: Boolean, marker: String, phase: String) {
        val server = if (host) BleServer(context) else null
        val room = (if (phase == "first") "01" else "02") + marker
        try {
            val link = if (server != null) {
                stage("listen")
                server.start(room)
                stage("accept")
                server.accept()
            } else {
                stage("discover_connect")
                connectBle(context, room)
            }
            try {
                stage("socket")
                transfer(link, host, "$marker-$phase")
                stage("verified")
            } finally {
                link.close()
            }
        } finally {
            server?.close()
        }
    }

    private suspend fun transfer(link: Link, host: Boolean, token: String) {
        val request = "host-$token".encodeToByteArray()
        val response = "guest-$token".encodeToByteArray()
        val ack = "ack-$token".encodeToByteArray()
        if (host) {
            link.send(request)
            check(link.incoming.first().contentEquals(response))
            link.send(ack)
            // Confirm peer teardown before starting the next connection.
            check(withTimeout(8000L) { link.incoming.firstOrNull() } == null)
        } else {
            check(link.incoming.first().contentEquals(request))
            link.send(response)
            check(link.incoming.first().contentEquals(ack))
        }
    }
}

package dev.trainchat.connect

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import dev.trainchat.bt.Link
import dev.trainchat.bt.RfcommTransport
import dev.trainchat.chat.SwitchableTransport
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.crypto.SecureChannel
import dev.trainchat.crypto.SecureChannelState
import dev.trainchat.proto.DeviceInfo
import dev.trainchat.proto.MessageSession
import dev.trainchat.proto.MessageSessionState
import dev.trainchat.proto.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

enum class ConnectionStatus {
    Idle,
    Hosting,
    Searching,
    Connecting,
    Handshaking,
    Connected,
    Failed,
}

/**
 * Поднимает соединение по Bluetooth и собирает цепочку:
 * RFCOMM → шифрованный канал → рукопожатие протокола → чат.
 */
class ConnectionManager(
    context: Context,
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val transport: SwitchableTransport,
) {

    private val appContext = context.applicationContext
    private val rfcomm = RfcommTransport(appContext)
    private val secureRandom = SecureRandom()

    private var job: Job? = null
    private var secure: SecureChannel? = null
    private var messages: MessageSession? = null
    private var discoveryReceiver: BroadcastReceiver? = null
    private var originalAdapterName: String? = null

    private val _status = MutableStateFlow(ConnectionStatus.Idle)
    val status: StateFlow<ConnectionStatus> = _status.asStateFlow()

    private val _peer = MutableStateFlow<DeviceInfo?>(null)
    val peer: StateFlow<DeviceInfo?> = _peer.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    /** Хост: включаем видимость, слушаем сокет и отдаём данные для QR. */
    fun startHosting(): PairingPayload {
        reset()
        val psk = ByteArray(32).also(secureRandom::nextBytes)
        val payload = PairingPayload(
            adapterName = "TrainChat-" + randomToken(),
            serviceUuid = SERVICE_UUID.toString(),
            pskBase64 = Base64.getEncoder().encodeToString(psk),
            displayName = deviceName,
        )

        job = scope.launch {
            _status.value = ConnectionStatus.Hosting
            try {
                val adapter = requireAdapter()
                originalAdapterName = adapter.name
                @SuppressLint("MissingPermission")
                adapter.name = payload.adapterName

                val link = rfcomm.listen(SERVICE_UUID)
                finishConnection(link, payload.psk(), Role.HOST)
            } catch (error: Throwable) {
                fail(error)
            }
        }
        return payload
    }

    /** Гость: ищем устройство по имени из QR и подключаемся. */
    fun join(payload: PairingPayload) {
        reset()
        job = scope.launch {
            _status.value = ConnectionStatus.Searching
            try {
                val adapter = requireAdapter()
                val device = discover(adapter, payload.adapterName)
                _status.value = ConnectionStatus.Connecting
                val link = rfcomm.connect(device.address, SERVICE_UUID)
                finishConnection(link, payload.psk(), Role.GUEST)
            } catch (error: Throwable) {
                fail(error)
            }
        }
    }

    fun disconnect() {
        job?.cancel()
        job = null
        scope.launch {
            runCatching { messages?.close() }
            runCatching { secure?.close() }
            transport.detach()
        }
        messages = null
        secure = null
        _peer.value = null
        _status.value = ConnectionStatus.Idle
        restoreAdapterName()
    }

    private suspend fun finishConnection(link: Link, psk: ByteArray, role: Role) {
        _status.value = ConnectionStatus.Handshaking

        val channel = SecureChannel(
            raw = link,
            psk = psk,
            role = role,
            scope = scope,
        )
        secure = channel
        channel.handshake()
        check(channel.state.value == SecureChannelState.Ready) { "шифрованный канал не готов" }

        val session = MessageSession(
            channel = channel,
            local = DeviceInfo(role = role, name = deviceName),
            scope = scope,
        )
        messages = session
        session.start()

        val ready = withTimeout(10.seconds) {
            session.state.first { it == MessageSessionState.Ready || it == MessageSessionState.Failed }
        }
        check(ready == MessageSessionState.Ready) { "рукопожатие протокола не удалось" }

        _peer.value = session.peer.value
        transport.attach(session)
        _status.value = ConnectionStatus.Connected
    }

    @SuppressLint("MissingPermission")
    private suspend fun discover(adapter: BluetoothAdapter, adapterName: String): BluetoothDevice =
        withTimeout(20.seconds) {
            suspendCancellableCoroutine { continuation ->
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        val device = intent.bluetoothDevice() ?: return
                        if (device.name == adapterName) {
                            adapter.cancelDiscovery()
                            cleanupDiscovery()
                            if (continuation.isActive) continuation.resume(device)
                        }
                    }
                }

                discoveryReceiver = receiver
                appContext.registerReceiver(
                    receiver,
                    IntentFilter(BluetoothDevice.ACTION_FOUND),
                    Context.RECEIVER_NOT_EXPORTED,
                )
                adapter.startDiscovery()

                continuation.invokeOnCancellation {
                    adapter.cancelDiscovery()
                    cleanupDiscovery()
                }
            }
        }

    private fun cleanupDiscovery() {
        discoveryReceiver?.let { receiver ->
            runCatching { appContext.unregisterReceiver(receiver) }
        }
        discoveryReceiver = null
    }

    private fun reset() {
        disconnect()
    }

    private fun restoreAdapterName() {
        val name = originalAdapterName ?: return
        originalAdapterName = null
        runCatching {
            @SuppressLint("MissingPermission")
            requireAdapter().name = name
        }
    }

    private fun requireAdapter(): BluetoothAdapter =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter
            ?: error("Bluetooth не поддерживается")

    private fun fail(error: Throwable) {
        if (error is kotlinx.coroutines.CancellationException) throw error
        _error.value = error.message ?: error::class.simpleName
        _status.value = ConnectionStatus.Failed
        restoreAdapterName()
    }

    private fun randomToken(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        return (1..4).map { alphabet[secureRandom.nextInt(alphabet.length)] }.joinToString("")
    }

    private fun Intent.bluetoothDevice(): BluetoothDevice? =
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    companion object {
        val SERVICE_UUID: UUID = UUID.fromString("6f1c2f8e-3a4b-4c5d-8e9f-001122334455")
    }
}

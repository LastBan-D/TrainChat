package dev.trainchat.connect

import android.net.Network
import dev.trainchat.crypto.PairingPayload
import dev.trainchat.diag.DiagnosticsLog
import dev.trainchat.net.DiscoveredHost
import dev.trainchat.net.UdpDiscovery
import dev.trainchat.net.WifiConnector
import dev.trainchat.net.WifiSetupException
import dev.trainchat.proto.CloseReason
import dev.trainchat.transport.BackoffPolicy
import dev.trainchat.transport.Link
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class PeerClosedException(val reason: CloseReason) : Exception(reason.wireValue)

internal class GuestConnector(
    private val wifiConnector: WifiConnector,
    private val backoff: BackoffPolicy,
    private val openLink: suspend (String, Int, Network?) -> Link,
    private val discover: suspend (Int, ByteArray, Network?) -> DiscoveredHost? =
        { port, psk, network -> UdpDiscovery.find(port, psk, network = network) },
) {
    interface Lifecycle {
        fun isCurrent(): Boolean
        fun status(status: ConnectionStatus)
        fun onWifiFailure(error: WifiSetupException, failures: Int): Boolean
        fun onClosed(reason: CloseReason)
        fun establishedAddress(address: String) = Unit
        fun closeChannel()
        fun fail(error: Throwable)

        /** Opens and runs the authenticated session; invokes [onEstablished] once the session is usable. */
        suspend fun onConnected(link: Link, onEstablished: () -> Unit): CloseReason?
    }

    // Цикл повторов сохраняет порядок работы с сетью и состояние попытки.
    @Suppress(
        "LongMethod",
        "TooGenericExceptionCaught",
        "CyclomaticComplexMethod",
        "NestedBlockDepth",
        "LoopWithTooManyJumpStatements",
        "ReturnCount",
    )
    suspend fun run(payload: PairingPayload, manualHost: String?, lifecycle: Lifecycle) {
        try {
            var address: String? = manualHost?.takeIf { it.isNotBlank() }
            var network: Network? = null
            var failures = 0
            val useHotspot = manualHost == null && payload.hasWifi
            // Отдельный счётчик именно отказов Wi-Fi: сбрасывается при
            // успешном подключении к сети комнаты.
            var wifiFailures = 0
            // После сброса адреса по счётчику ошибок rounds чередуются:
            // «адрес из кода комнаты» → UDP-discovery → снова адрес из кода.
            // В сетях без broadcast-доставки (например, между эмуляторами)
            // discovery может не ответить никогда, а адрес из QR при этом
            // остаётся единственным рабочим путём; если же DHCP выдал хосту
            // другой адрес, discovery-раунд находит актуальный.
            var retryPayloadAddress = false

            // Если в QR есть SSID/пароль — сначала подключаемся к точке
            // доступа хоста и привязываем сокеты именно к этой сети.
            if (useHotspot) {
                lifecycle.status(ConnectionStatus.Connecting)
                try {
                    network = wifiConnector.connect(payload.wifiSsid!!, payload.wifiPassword!!)
                    wifiFailures = 0
                    address = wifiConnector.gateway(network) ?: payload.hostAddress
                    DiagnosticsLog.add("гость: сеть комнаты подключена")
                } catch (error: WifiSetupException) {
                    wifiFailures++
                    // «Сеть недоступна» — это и реальное отсутствие сети,
                    // и «Отмена» в системном окне. После нескольких таких
                    // отказов подряд прекращаем автоповтор, иначе диалог
                    // всплывает бесконечно и с экрана не уйти.
                    if (lifecycle.onWifiFailure(error, wifiFailures)) return
                    // Wi-Fi выключили/сеть пропала на секунду — это не повод
                    // сдаваться: продолжаем цикл и пробуем снова.
                    failures++
                    DiagnosticsLog.addFailure("гость: Wi-Fi временно недоступен", error)
                    lifecycle.status(ConnectionStatus.Reconnecting)
                    delay(reconnectDelay(failures))
                }
            } else if (manualHost == null) {
                address = payload.hostAddress
            }

            // Бесконечно: ищем, подключаемся, при потере — снова.
            while (true) {
                if (useHotspot && (network == null || !wifiConnector.isAvailable(network))) {
                    lifecycle.status(ConnectionStatus.Connecting)
                    try {
                        network = wifiConnector.connect(payload.wifiSsid!!, payload.wifiPassword!!)
                        wifiFailures = 0
                        address = wifiConnector.gateway(network) ?: payload.hostAddress
                        DiagnosticsLog.add("гость: Wi-Fi переподключён")
                    } catch (error: WifiSetupException) {
                        wifiFailures++
                        if (lifecycle.onWifiFailure(error, wifiFailures)) return
                        failures++
                        DiagnosticsLog.addFailure("гость: Wi-Fi временно недоступен", error)
                        lifecycle.status(ConnectionStatus.Reconnecting)
                        delay(reconnectDelay(failures))
                        continue
                    }
                }

                if (address == null && useHotspot) address = network?.let(wifiConnector::gateway)
                if (address == null) {
                    if (!payload.hasWifi && retryPayloadAddress && payload.hostAddress != null) {
                        address = payload.hostAddress
                        DiagnosticsLog.add("гость: повторяем адрес хоста из кода комнаты")
                    } else {
                        lifecycle.status(ConnectionStatus.Searching)
                        DiagnosticsLog.add("гость: ищем хост по UDP")
                        val found = try {
                            discover(payload.port, payload.psk(), network)
                        } catch (_: java.io.IOException) {
                            kotlinx.coroutines.currentCoroutineContext().ensureActive()
                            null
                        }
                        if (found == null) {
                            failures++
                            // Следующий раунд — снова адрес из кода комнаты.
                            retryPayloadAddress = !payload.hasWifi && payload.hostAddress != null
                            lifecycle.status(ConnectionStatus.Reconnecting)
                            DiagnosticsLog.add("гость: хост не найден, повтор")
                            delay(reconnectDelay(failures))
                            continue
                        }
                        retryPayloadAddress = false
                        address = found.address
                        DiagnosticsLog.add("гость: хост найден по UDP")
                    }
                }

                val target = address
                lifecycle.status(ConnectionStatus.Connecting)
                DiagnosticsLog.add("гость: открываем TCP-подключение к порту ${payload.port}")

                try {
                    val link = openLink(target, payload.port, network)
                    // Recoverable failures are counted until a session actually succeeds;
                    // opening TCP or starting a handshake is not yet a usable session.
                    val closeReason = lifecycle.onConnected(link) {
                        if (lifecycle.isCurrent() && !payload.hasWifi) lifecycle.establishedAddress(target)
                        failures = 0
                        retryPayloadAddress = false
                    }
                    // Пока шёл handshake, пользователь мог закрыть комнату
                    // или начать новую: старая попытка не имеет права
                    // менять статус и запускать переподключение.
                    if (!lifecycle.isCurrent()) return
                    if (closeReason == CloseReason.ApprovalTimeout) {
                        failures++
                        DiagnosticsLog.add("гость: хост не подтвердил вовремя, повтор")
                        lifecycle.status(ConnectionStatus.Reconnecting)
                        delay(reconnectDelay(failures))
                        continue
                    }
                    if (closeReason != null) {
                        lifecycle.onClosed(closeReason)
                        return
                    }
                    lifecycle.status(ConnectionStatus.Reconnecting)
                    DiagnosticsLog.add("гость: связь потеряна, переподключаемся")
                    delay(300)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (closed: PeerClosedException) {
                    if (!lifecycle.isCurrent()) return
                    if (closed.reason == CloseReason.ApprovalTimeout) {
                        failures++
                        lifecycle.status(ConnectionStatus.Reconnecting)
                        delay(reconnectDelay(failures))
                        continue
                    }
                    lifecycle.onClosed(closed.reason)
                    return
                } catch (error: ConnectionRejectedException) {
                    // Неверный PSK/версия: повторять бессмысленно, показываем ошибку.
                    if (!lifecycle.isCurrent()) return
                    lifecycle.fail(error)
                    return
                } catch (error: Throwable) {
                    failures++
                    DiagnosticsLog.addFailure("гость: попытка не удалась", error)
                    // Ошибка могла всплыть уже после нового join(): тогда
                    // закрывать общее состояние нельзя.
                    if (!lifecycle.isCurrent()) return
                    lifecycle.closeChannel()
                    lifecycle.status(ConnectionStatus.Reconnecting)
                    // Раз в несколько ошибок адрес сбрасывается и раунды
                    // чередуются: адрес из кода ↔ UDP-discovery (DHCP мог
                    // выдать другой адрес).
                    if (manualHost == null && failures % 3 == 0) {
                        address = null
                        retryPayloadAddress =
                            !payload.hasWifi &&
                            payload.hostAddress != null &&
                            !retryPayloadAddress
                        if (payload.hasWifi) {
                            wifiConnector.release()
                            network = null
                        }
                    }
                    delay(reconnectDelay(failures))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            if (lifecycle.isCurrent()) lifecycle.fail(error)
        }
    }

    private fun reconnectDelay(failures: Int) = when {
        failures >= 20 -> maxOf(backoff.delayFor(failures), 30.seconds)
        failures >= 10 -> maxOf(backoff.delayFor(failures), 15.seconds)
        else -> backoff.delayFor(failures)
    }
}

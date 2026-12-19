package com.tinysync.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * Listens for UDP broadcast beacons from TinySync Windows desktops on the LAN.
 */
class LanDiscovery(
    private val scope: CoroutineScope,
    private val udpPort: Int = DEFAULT_UDP_PORT,
) {
    companion object {
        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val PRUNE_INTERVAL_MS = 3_000L
        private const val DEVICE_TTL_MS = 8_000L
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val _devices = MutableStateFlow<List<DiscoveredPc>>(emptyList())
    val devices: StateFlow<List<DiscoveredPc>> = _devices.asStateFlow()

    private val deviceMap = LinkedHashMap<String, DiscoveredPc>()
    private val lastSeenMap = HashMap<String, Long>()

    @Volatile
    private var activeSocket: DatagramSocket? = null
    private var listenJob: Job? = null
    private var pruneJob: Job? = null

    fun start() {
        if (listenJob?.isActive == true) return

        listenJob = scope.launch(Dispatchers.IO) {
            if (!isActive) return@launch
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket(null).apply {
                    reuseAddress = true
                    soTimeout = SOCKET_TIMEOUT_MS
                    bind(InetSocketAddress(udpPort))
                }
                activeSocket = socket
                val buffer = ByteArray(2048)
                val packet = DatagramPacket(buffer, buffer.size)

                while (isActive) {
                    packet.length = buffer.size
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: SocketException) {
                        break
                    }

                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val beacon = runCatching { json.decodeFromString<BeaconPacket>(text) }.getOrNull()
                        ?: continue

                    if (beacon.protocol == PROTOCOL_VERSION && beacon.type == "beacon") {
                        val ip = packet.address.hostAddress ?: continue
                        val pc = DiscoveredPc(
                            ip = ip,
                            port = beacon.httpsPort,
                            deviceId = beacon.deviceId,
                            deviceName = beacon.deviceName,
                            certFingerprint = beacon.certFingerprint,
                        )
                        synchronized(deviceMap) {
                            lastSeenMap[beacon.deviceId] = System.currentTimeMillis()
                            val prev = deviceMap.put(beacon.deviceId, pc)
                            if (prev != pc) {
                                _devices.value = deviceMap.values.toList()
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Socket closed or network unavailable
            } finally {
                if (activeSocket === socket) {
                    activeSocket = null
                }
                runCatching { socket?.close() }
            }
        }

        pruneJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(PRUNE_INTERVAL_MS)
                synchronized(deviceMap) {
                    if (deviceMap.isEmpty()) return@synchronized
                    val cutoff = System.currentTimeMillis() - DEVICE_TTL_MS
                    val expiredIds = lastSeenMap.entries
                        .filter { it.value < cutoff }
                        .map { it.key }
                    if (expiredIds.isNotEmpty()) {
                        expiredIds.forEach { id ->
                            lastSeenMap.remove(id)
                            deviceMap.remove(id)
                        }
                        _devices.value = deviceMap.values.toList()
                    }
                }
            }
        }
    }

    fun stop() {
        listenJob?.cancel()
        pruneJob?.cancel()
        listenJob = null
        pruneJob = null
        val sock = activeSocket
        activeSocket = null
        runCatching { sock?.close() }
        synchronized(deviceMap) {
            deviceMap.clear()
            lastSeenMap.clear()
            if (_devices.value.isNotEmpty()) {
                _devices.value = emptyList()
            }
        }
    }
}

package com.btrelay.app.audio

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import com.btrelay.app.model.AudioStats
import com.btrelay.app.model.DiscoveredHost
import com.btrelay.app.model.LatencyPreset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class WifiAudioReceiver(
    private val context: Context,
    private val onHostsChanged: (List<DiscoveredHost>) -> Unit,
    private val onStats: (AudioStats) -> Unit,
    private val onError: (String) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localPlayer = LocalOutputPlayer()
    private val clientId = UUID.randomUUID().toString().take(12)
    private val discovered = ConcurrentHashMap<String, DiscoveredHost>()
    private val packetsIn = AtomicLong(0)
    private val bytesWindow = AtomicLong(0)

    private var discoveryJob: Job? = null
    private var streamJob: Job? = null
    private var heartbeatJob: Job? = null
    private var statsJob: Job? = null

    @Volatile private var discoveryMulticastLock: WifiManager.MulticastLock? = null
    @Volatile private var discoverySocket: MulticastSocket? = null
    @Volatile private var streamSocket: DatagramSocket? = null
    @Volatile private var isReceiving: Boolean = false
    @Volatile private var connectedHostIp: String? = null
    @Volatile private var connectedControlPort: Int = AudioProtocol.DEFAULT_CONTROL_PORT
    @Volatile private var joinedStreamMulticast: Boolean = false
    @Volatile private var latestLeft = 0f
    @Volatile private var latestRight = 0f
    @Volatile private var lastPacketMs = 0L
    @Volatile var gain: Float = 1.0f
    @Volatile var isMuted: Boolean = false

    fun startHostDiscovery() {
        if (discoveryJob?.isActive == true) return
        acquireDiscoveryMulticastLock()
        discoveryJob = scope.launch {
            try {
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(AudioProtocol.DEFAULT_DISCOVERY_PORT))
                    try {
                        joinGroup(InetAddress.getByName(AudioProtocol.MULTICAST_GROUP))
                    } catch (_: Exception) {
                        // Still receives subnet UDP broadcasts even if multicast join fails.
                    }
                }
                discoverySocket = socket
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                while (true) {
                    socket.receive(pkt)
                    val senderAddr = pkt.address ?: continue
                    val ip = senderAddr.hostAddress ?: continue
                    // Skip our own Host beacons so a phone doesn't try to connect to itself.
                    if (isLocalAddress(ip)) continue
                    val parsed = AudioProtocol.parseDiscoveryBeacon(pkt.data, pkt.length) ?: continue
                    discovered[ip] = DiscoveredHost(
                        hostName = parsed.hostName,
                        address = ip,
                        streamPort = parsed.streamPort,
                        controlPort = parsed.controlPort,
                        inputSource = parsed.inputLabel,
                        lastSeenMs = System.currentTimeMillis()
                    )
                    pruneAndEmitHosts()
                }
            } catch (_: Exception) {
            } finally {
                try { discoverySocket?.close() } catch (_: Exception) {}
                discoverySocket = null
            }
        }
    }

    fun stopHostDiscovery() {
        discoveryJob?.cancel()
        discoveryJob = null
        try { discoverySocket?.close() } catch (_: Exception) {}
        discoverySocket = null
        releaseDiscoveryMulticastLock()
    }

    fun connect(
        hostIp: String,
        streamPort: Int = AudioProtocol.DEFAULT_STREAM_OUT_PORT,
        controlPort: Int = AudioProtocol.DEFAULT_CONTROL_PORT,
        latencyPreset: LatencyPreset = LatencyPreset.BALANCED
    ) {
        disconnect()
        val trimmedIp = hostIp.trim()
        if (trimmedIp.isEmpty()) {
            onError("Enter or select a host IP address first.")
            return
        }

        isReceiving = true
        connectedHostIp = trimmedIp
        connectedControlPort = controlPort
        joinedStreamMulticast = false
        packetsIn.set(0)
        bytesWindow.set(0)
        lastPacketMs = System.currentTimeMillis()

        streamJob = scope.launch {
            val hostAddr = try {
                InetAddress.getByName(trimmedIp)
            } catch (e: Exception) {
                isReceiving = false
                connectedHostIp = null
                onError("Invalid host address '$trimmedIp': ${e.message}")
                onStats(AudioStats(activeInputLabel = "Idle", statusMessage = "Invalid host address"))
                return@launch
            }

            if (!localPlayer.start(AudioProtocol.SAMPLE_RATE, latencyPreset)) {
                isReceiving = false
                connectedHostIp = null
                onError("Unable to initialize local audio playback (AudioTrack).")
                return@launch
            }

            // Start heartbeat after we know whether stream multicast join succeeded.
            val joinedMcast = bindReceiveSocket(streamPort)
            joinedStreamMulticast = joinedMcast

            heartbeatJob = scope.launch { runHeartbeatLoop(hostAddr, streamPort, controlPort) }
            statsJob = scope.launch { runStatsLoop(trimmedIp) }

            runReceiveLoop()
        }
    }

    fun disconnect() {
        val hostIp = connectedHostIp
        val ctrlPort = connectedControlPort
        isReceiving = false
        connectedHostIp = null
        joinedStreamMulticast = false

        heartbeatJob?.cancel()
        streamJob?.cancel()
        statsJob?.cancel()
        heartbeatJob = null
        streamJob = null
        statsJob = null

        try { streamSocket?.close() } catch (_: Exception) {}
        streamSocket = null
        localPlayer.stop()

        if (hostIp != null) {
            scope.launch {
                try {
                    DatagramSocket().use { sock ->
                        val leave = AudioProtocol.buildLeaveMessage(clientId)
                        sock.send(DatagramPacket(leave, leave.size, InetAddress.getByName(hostIp), ctrlPort))
                    }
                } catch (_: Exception) {
                }
            }
        }

        latestLeft = 0f
        latestRight = 0f
        onStats(AudioStats(activeInputLabel = "Idle", statusMessage = "Receiver disconnected"))
    }

    private fun bindReceiveSocket(listenPort: Int): Boolean {
        return try {
            val socket = MulticastSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 256 * 1024
                bind(InetSocketAddress(listenPort))
            }
            val joined = try {
                socket.joinGroup(InetAddress.getByName(AudioProtocol.MULTICAST_GROUP))
                true
            } catch (_: Exception) {
                false
            }
            streamSocket = socket
            joined
        } catch (e: Exception) {
            onError("Could not bind UDP receiver port $listenPort: ${e.message}")
            false
        }
    }

    private fun runReceiveLoop() {
        val socket = streamSocket ?: return
        try {
            val rxBuf = ByteArray(4096)
            val pkt = DatagramPacket(rxBuf, rxBuf.size)

            while (isReceiving) {
                socket.receive(pkt)
                val decoded = AudioProtocol.decodeAudioPacket(pkt.data, pkt.length) ?: continue
                packetsIn.incrementAndGet()
                lastPacketMs = System.currentTimeMillis()
                bytesWindow.addAndGet(decoded.pcmLength.toLong())

                val levels = AudioMath.applyGainAndMeasureStereoRms(
                    decoded.pcmBytes,
                    decoded.pcmLength,
                    gain,
                    isMuted || decoded.isMuted
                )
                latestLeft = (latestLeft * 0.65f + levels.left * 0.35f).coerceIn(0f, 1f)
                latestRight = (latestRight * 0.65f + levels.right * 0.35f).coerceIn(0f, 1f)

                localPlayer.write(decoded.pcmBytes, 0, decoded.pcmLength, decoded.sampleRate)
            }
        } catch (e: Exception) {
            if (isReceiving) {
                onError("Receiver stream error: ${e.message}")
            }
        } finally {
            try { streamSocket?.close() } catch (_: Exception) {}
            streamSocket = null
        }
    }

    private suspend fun runHeartbeatLoop(hostAddr: InetAddress, streamPort: Int, controlPort: Int) {
        val clientName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Receiver" }
        while (isReceiving) {
            val joinBytes = AudioProtocol.buildJoinMessage(
                clientId = clientId,
                clientName = clientName,
                listenPort = streamPort,
                joinedMulticast = joinedStreamMulticast
            )
            try {
                DatagramSocket().use { sock ->
                    sock.send(DatagramPacket(joinBytes, joinBytes.size, hostAddr, controlPort))
                }
            } catch (_: Exception) {
            }
            delay(3000)
        }
    }

    private suspend fun runStatsLoop(hostIp: String) {
        var lastTs = System.currentTimeMillis()
        while (isReceiving) {
            delay(150)
            val now = System.currentTimeMillis()
            val dtSec = ((now - lastTs).coerceAtLeast(1L)) / 1000.0
            lastTs = now
            val bytes = bytesWindow.getAndSet(0)
            val kbps = ((bytes * 8.0) / 1000.0 / dtSec).toInt()
            latestLeft *= 0.88f
            latestRight *= 0.88f
            val idleMs = now - lastPacketMs
            val status = when {
                packetsIn.get() == 0L -> "Joined $hostIp — waiting for audio packets..."
                idleMs > 3_000L -> "No packets from $hostIp (${idleMs / 1000}s)"
                else -> "Streaming from $hostIp to local Bluetooth"
            }
            onStats(
                AudioStats(
                    leftLevel = latestLeft,
                    rightLevel = latestRight,
                    packetsIn = packetsIn.get(),
                    bitrateKbps = kbps,
                    activeInputLabel = "Wi-Fi Rx",
                    statusMessage = status
                )
            )
        }
    }

    private fun pruneAndEmitHosts() {
        val cutoff = System.currentTimeMillis() - 8_000L
        discovered.entries.removeIf { it.value.lastSeenMs < cutoff }
        onHostsChanged(discovered.values.sortedByDescending { it.lastSeenMs })
    }

    private fun isLocalAddress(ip: String): Boolean {
        if (ip == "127.0.0.1" || ip == "::1") return true
        return runCatching {
            val nis = NetworkInterface.getNetworkInterfaces() ?: return false
            for (ni in nis) {
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && addr.hostAddress == ip) return true
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun acquireDiscoveryMulticastLock() {
        if (discoveryMulticastLock != null) return
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            discoveryMulticastLock = wm?.createMulticastLock("BtRelay::DiscoveryLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseDiscoveryMulticastLock() {
        runCatching {
            discoveryMulticastLock?.let { if (it.isHeld) it.release() }
        }
        discoveryMulticastLock = null
    }
}

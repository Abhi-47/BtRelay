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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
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
    private val dedup = AudioProtocol.SequenceDeduplicator(64)
    private val heartbeatWake = Channel<Unit>(Channel.CONFLATED)
    private val packetsIn = AtomicLong(0)
    private val bytesWindow = AtomicLong(0)

    private var discoveryJob: Job? = null
    private var streamJob: Job? = null
    private var heartbeatJob: Job? = null
    private var statsJob: Job? = null

    @Volatile private var discoveryMulticastLock: WifiManager.MulticastLock? = null
    @Volatile private var streamMulticastLock: WifiManager.MulticastLock? = null
    @Volatile private var discoverySocket: MulticastSocket? = null
    @Volatile private var streamSocket: DatagramSocket? = null
    @Volatile private var isReceiving: Boolean = false
    @Volatile private var connectedHostIp: String? = null
    @Volatile private var connectedControlPort: Int = AudioProtocol.DEFAULT_CONTROL_PORT
    @Volatile private var joinedStreamMulticast: Boolean = false
    @Volatile private var multicastVerified: Boolean = false
    @Volatile private var lastMulticastPacketMs: Long = 0L
    @Volatile private var lastPacketMuted: Boolean = false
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
                val lanIf = NetworkUtils.findLanNetworkInterface()
                val socket = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(AudioProtocol.DEFAULT_DISCOVERY_PORT))
                    try {
                        val group = InetAddress.getByName(AudioProtocol.MULTICAST_GROUP)
                        if (lanIf != null) {
                            joinGroup(InetSocketAddress(group, AudioProtocol.DEFAULT_DISCOVERY_PORT), lanIf)
                        } else {
                            @Suppress("DEPRECATION")
                            joinGroup(group)
                        }
                    } catch (_: Exception) {
                        // Still receives subnet UDP broadcasts even if multicast join fails.
                    }
                }
                discoverySocket = socket
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                while (true) {
                    pkt.length = buf.size
                    socket.receive(pkt)
                    val senderAddr = pkt.address ?: continue
                    val ip = senderAddr.hostAddress ?: continue
                    // Skip our own Host beacons so a phone doesn't try to connect to itself.
                    if (NetworkUtils.isLocalIpv4Address(ip)) continue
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
        multicastVerified = false
        lastMulticastPacketMs = 0L
        lastPacketMuted = false
        dedup.reset()
        packetsIn.set(0)
        bytesWindow.set(0)
        lastPacketMs = System.currentTimeMillis()
        acquireStreamMulticastLock()

        streamJob = scope.launch {
            val hostAddr = try {
                InetAddress.getByName(trimmedIp)
            } catch (e: Exception) {
                isReceiving = false
                connectedHostIp = null
                releaseStreamMulticastLock()
                onError("Invalid host address '$trimmedIp': ${e.message}")
                onStats(AudioStats(activeInputLabel = "Idle", statusMessage = "Invalid host address"))
                return@launch
            }

            if (!localPlayer.start(AudioProtocol.SAMPLE_RATE, latencyPreset)) {
                isReceiving = false
                connectedHostIp = null
                releaseStreamMulticastLock()
                onError("Unable to initialize local audio playback (AudioTrack).")
                return@launch
            }

            // Start heartbeat after we bind the receive socket and attempt multicast join.
            val joinedMcast = bindReceiveSocket(streamPort)
            if (streamSocket == null) {
                isReceiving = false
                connectedHostIp = null
                localPlayer.stop()
                releaseStreamMulticastLock()
                onStats(AudioStats(activeInputLabel = "Idle", statusMessage = "Failed to bind UDP port $streamPort"))
                return@launch
            }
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
        multicastVerified = false
        lastMulticastPacketMs = 0L
        lastPacketMuted = false
        dedup.reset()

        heartbeatJob?.cancel()
        streamJob?.cancel()
        statsJob?.cancel()
        heartbeatJob = null
        streamJob = null
        statsJob = null

        try { streamSocket?.close() } catch (_: Exception) {}
        streamSocket = null
        localPlayer.stop()
        releaseStreamMulticastLock()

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
            val lanIf = NetworkUtils.findLanNetworkInterface()
            val socket = MulticastSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 256 * 1024
                bind(InetSocketAddress(listenPort))
            }
            val joined = try {
                val group = InetAddress.getByName(AudioProtocol.MULTICAST_GROUP)
                if (lanIf != null) {
                    socket.joinGroup(InetSocketAddress(group, listenPort), lanIf)
                } else {
                    @Suppress("DEPRECATION")
                    socket.joinGroup(group)
                }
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
                pkt.length = rxBuf.size
                socket.receive(pkt)
                val decoded = AudioProtocol.decodeAudioPacket(pkt.data, pkt.length) ?: continue
                // Track multicast health before dedup so multicast packets confirm delivery even
                // if the unicast copy arrived slightly earlier.
                if (decoded.isMulticast) {
                    lastMulticastPacketMs = System.currentTimeMillis()
                    if (!multicastVerified) {
                        multicastVerified = true
                        heartbeatWake.trySend(Unit)
                    }
                }
                // Reject duplicate BTR1 frames when unicast fallback and multicast overlap.
                if (!dedup.accept(decoded.sequence)) continue

                packetsIn.incrementAndGet()
                lastPacketMs = System.currentTimeMillis()
                lastPacketMuted = decoded.isMuted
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
                joinedMulticast = joinedStreamMulticast,
                multicastVerified = multicastVerified
            )
            try {
                DatagramSocket().use { sock ->
                    sock.send(DatagramPacket(joinBytes, joinBytes.size, hostAddr, controlPort))
                }
            } catch (_: Exception) {
            }
            withTimeoutOrNull(3_000L) {
                heartbeatWake.receive()
            }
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

            // If multicast stops arriving (e.g. IGMP timeout or Wi-Fi roam), fall back to unicast immediately.
            if (multicastVerified && (now - lastMulticastPacketMs) > 4_000L) {
                multicastVerified = false
                heartbeatWake.trySend(Unit)
            }

            val idleMs = now - lastPacketMs
            val transport = if (multicastVerified) "Multicast" else "Unicast"
            val status = when {
                packetsIn.get() == 0L -> "Joined $hostIp — waiting for audio packets..."
                idleMs > 3_000L -> "No packets from $hostIp (${idleMs / 1000}s)"
                lastPacketMuted -> "Connected to $hostIp (Host is muted)"
                else -> "Streaming from $hostIp ($transport)"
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

    private fun acquireStreamMulticastLock() {
        if (streamMulticastLock != null) return
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            streamMulticastLock = wm?.createMulticastLock("BtRelay::StreamLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseStreamMulticastLock() {
        runCatching {
            streamMulticastLock?.let { if (it.isHeld) it.release() }
        }
        streamMulticastLock = null
    }
}

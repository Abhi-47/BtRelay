package com.btrelay.app.audio

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Process
import com.btrelay.app.model.AudioStats
import com.btrelay.app.model.ChannelRole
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
    @Volatile private var clientId = UUID.randomUUID().toString().take(12)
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
    @Volatile private var streamWifiLock: WifiManager.WifiLock? = null
    @Volatile private var discoverySocket: MulticastSocket? = null
    @Volatile private var streamSocket: DatagramSocket? = null
    @Volatile private var isReceiving: Boolean = false
    @Volatile private var connectedHostIp: String? = null
    @Volatile private var connectedControlPort: Int = AudioProtocol.DEFAULT_CONTROL_PORT
    @Volatile private var joinedStreamMulticast: Boolean = false
    @Volatile private var multicastVerified: Boolean = false
    @Volatile private var lastMulticastPacketMs: Long = 0L
    @Volatile private var lastPacketMuted: Boolean = false
    @Volatile private var activeChannelFromHost: ChannelRole = ChannelRole.FULL_STEREO
    @Volatile private var lastSampleRate: Int = AudioProtocol.SAMPLE_RATE
    @Volatile private var lastChannels: Int = AudioProtocol.CHANNELS
    @Volatile private var latestLeft = 0f
    @Volatile private var latestRight = 0f
    @Volatile private var lastPacketMs = 0L
    @Volatile var requestedChannel: ChannelRole = ChannelRole.FULL_STEREO
    @Volatile var gain: Float = 1.0f
    @Volatile var isMuted: Boolean = false

    fun updateRequestedChannel(role: ChannelRole) {
        if (requestedChannel != role) {
            requestedChannel = role
            if (isReceiving) {
                heartbeatWake.trySend(Unit)
            }
        }
    }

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
                        lastSeenMs = System.currentTimeMillis(),
                        surroundMode = parsed.surroundMode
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
        activeChannelFromHost = ChannelRole.FULL_STEREO
        dedup.reset()
        packetsIn.set(0)
        bytesWindow.set(0)
        lastPacketMs = System.currentTimeMillis()
        acquireStreamMulticastLock()
        acquireStreamWifiLock()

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
        val leavingId = clientId
        clientId = UUID.randomUUID().toString().take(12)
        isReceiving = false
        connectedHostIp = null
        joinedStreamMulticast = false
        multicastVerified = false
        lastMulticastPacketMs = 0L
        lastPacketMuted = false
        activeChannelFromHost = ChannelRole.FULL_STEREO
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
        releaseStreamWifiLock()

        if (hostIp != null) {
            scope.launch {
                try {
                    DatagramSocket().use { sock ->
                        val leave = AudioProtocol.buildLeaveMessage(leavingId)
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
                // Cap receive buffer at 24 KB (~125 ms) so Wi-Fi bursts never build multi-second lag.
                receiveBufferSize = 24 * 1024
                runCatching { trafficClass = 0xB8 }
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
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        try {
            val rxBuf = ByteArray(4096)
            val adpcmBuf = ByteArray(4096)
            val monoExpandBuf = ByteArray(8192)
            val pkt = DatagramPacket(rxBuf, rxBuf.size)

            while (isReceiving) {
                pkt.length = rxBuf.size
                socket.receive(pkt)
                val len = pkt.length
                if (len <= 0) continue

                // Zero-copy, zero-allocation header parse straight from rxBuf to avoid GC jitter.
                val seq: Int
                val sampleRate: Int
                val pktChannels: Int
                val remoteMuted: Boolean
                val isMcastPkt: Boolean
                val pktChannelRole: ChannelRole
                val payloadOffset: Int
                val payloadLen: Int

                val playSrc: ByteArray
                val playSrcOffset: Int
                val playSrcLen: Int
                val remoteAdpcm: Boolean

                if (AudioProtocol.hasMagicHeader(rxBuf, len)) {
                    val rawPayloadLen = len - AudioProtocol.HEADER_SIZE
                    val rawCh = rxBuf[10].toInt() and 0xFF
                    pktChannels = if (rawCh == 1) 1 else AudioProtocol.CHANNELS
                    seq = ((rxBuf[4].toInt() and 0xFF) shl 24) or
                        ((rxBuf[5].toInt() and 0xFF) shl 16) or
                        ((rxBuf[6].toInt() and 0xFF) shl 8) or
                        (rxBuf[7].toInt() and 0xFF)
                    val rate = (((rxBuf[8].toInt() and 0xFF) shl 8) or (rxBuf[9].toInt() and 0xFF)) * 10
                    sampleRate = if (rate in 8_000..192_000) rate else AudioProtocol.SAMPLE_RATE
                    val flags = rxBuf[11].toInt() and 0xFF
                    remoteMuted = (flags and AudioProtocol.FLAG_MUTED) != 0
                    isMcastPkt = (flags and AudioProtocol.FLAG_MULTICAST) != 0
                    remoteAdpcm = (flags and AudioProtocol.FLAG_ADPCM) != 0
                    pktChannelRole = ChannelRole.fromWireId(
                        (flags and AudioProtocol.FLAG_CHANNEL_MASK) ushr AudioProtocol.FLAG_CHANNEL_SHIFT
                    )
                    payloadOffset = AudioProtocol.HEADER_SIZE
                    if (remoteAdpcm) {
                        val decLen = AdpcmCodec.decodeStereo(rxBuf, payloadOffset, rawPayloadLen, adpcmBuf)
                        if (decLen <= 0) continue
                        payloadLen = rawPayloadLen
                        playSrc = adpcmBuf
                        playSrcOffset = 0
                        playSrcLen = decLen
                    } else {
                        val frameBytes = pktChannels * AudioProtocol.BYTES_PER_SAMPLE
                        val aligned = rawPayloadLen - (rawPayloadLen % frameBytes)
                        if (aligned <= 0) continue
                        payloadLen = aligned
                        playSrc = rxBuf
                        playSrcOffset = payloadOffset
                        playSrcLen = aligned
                    }
                } else {
                    val aligned = len - (len % AudioProtocol.FRAME_BYTES_PER_SAMPLE_PAIR)
                    if (aligned <= 0) continue
                    seq = -1
                    sampleRate = AudioProtocol.SAMPLE_RATE
                    pktChannels = AudioProtocol.CHANNELS
                    remoteMuted = false
                    isMcastPkt = false
                    remoteAdpcm = false
                    pktChannelRole = ChannelRole.FULL_STEREO
                    payloadOffset = 0
                    payloadLen = aligned
                    playSrc = rxBuf
                    playSrcOffset = 0
                    playSrcLen = aligned
                }

                // Track multicast health before dedup so multicast packets confirm delivery even
                // if the unicast copy arrived slightly earlier.
                if (isMcastPkt) {
                    lastMulticastPacketMs = System.currentTimeMillis()
                    if (!multicastVerified) {
                        multicastVerified = true
                        heartbeatWake.trySend(Unit)
                    }
                }
                // Reject duplicate BTR1 frames when unicast fallback and multicast overlap.
                if (!dedup.accept(seq)) continue

                packetsIn.incrementAndGet()
                lastPacketMs = System.currentTimeMillis()
                lastPacketMuted = remoteMuted
                activeChannelFromHost = pktChannelRole
                lastSampleRate = sampleRate
                lastChannels = pktChannels
                bytesWindow.addAndGet(payloadLen.toLong())

                val playBuf: ByteArray
                val playOffset: Int
                val playLen: Int
                if (!remoteAdpcm && pktChannels == 1) {
                    playLen = AudioMath.monoToStereoPcm16(playSrc, playSrcOffset, playSrcLen, monoExpandBuf)
                    playBuf = monoExpandBuf
                    playOffset = 0
                } else {
                    playBuf = playSrc
                    playOffset = playSrcOffset
                    playLen = playSrcLen
                }

                val effectiveMuted = isMuted || remoteMuted
                val localGain = gain
                if (localGain == 1.0f && !effectiveMuted) {
                    // Push audio to AudioTrack FIRST for minimal jitter, then update VU meter.
                    localPlayer.write(playBuf, playOffset, playLen, sampleRate)
                    val levels = AudioMath.applyGainAndMeasureStereoRms(playBuf, playLen, 1.0f, false, playOffset)
                    latestLeft = (latestLeft * 0.65f + levels.left * 0.35f).coerceIn(0f, 1f)
                    latestRight = (latestRight * 0.65f + levels.right * 0.35f).coerceIn(0f, 1f)
                } else {
                    val levels = AudioMath.applyGainAndMeasureStereoRms(playBuf, playLen, localGain, effectiveMuted, playOffset)
                    latestLeft = (latestLeft * 0.65f + levels.left * 0.35f).coerceIn(0f, 1f)
                    latestRight = (latestRight * 0.65f + levels.right * 0.35f).coerceIn(0f, 1f)
                    localPlayer.write(playBuf, playOffset, playLen, sampleRate)
                }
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
                multicastVerified = multicastVerified,
                requestedChannel = requestedChannel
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
        var lastRateTs = System.currentTimeMillis()
        var smoothedKbps = 0.0
        var displayedKbps = 0
        while (isReceiving) {
            delay(150)
            val now = System.currentTimeMillis()
            val elapsedMs = now - lastRateTs
            if (elapsedMs >= 1000L) {
                val bytes = bytesWindow.getAndSet(0)
                val instantKbps = (bytes * 8.0) / elapsedMs.toDouble()
                smoothedKbps = if (smoothedKbps <= 0.1 || instantKbps <= 0.1) {
                    instantKbps
                } else {
                    smoothedKbps * 0.65 + instantKbps * 0.35
                }
                displayedKbps = smoothedKbps.toInt()
                lastRateTs = now
            }
            latestLeft *= 0.88f
            latestRight *= 0.88f

            // If multicast stops arriving (e.g. IGMP timeout or Wi-Fi roam), fall back to unicast immediately.
            if (multicastVerified && (now - lastMulticastPacketMs) > 4_000L) {
                multicastVerified = false
                heartbeatWake.trySend(Unit)
            }

            val idleMs = now - lastPacketMs
            val transport = if (multicastVerified) "Multicast" else "Unicast"
            val roleLabel = activeChannelFromHost.shortLabel
            val fmtLabel = "${lastSampleRate / 1000} kHz ${if (lastChannels == 1) "mono" else "stereo"}"
            val status = when {
                packetsIn.get() == 0L -> "Joined $hostIp — waiting for audio packets..."
                idleMs > 3_000L -> "No packets from $hostIp (${idleMs / 1000}s)"
                lastPacketMuted -> "Connected to $hostIp (Host is muted)"
                activeChannelFromHost == ChannelRole.FULL_STEREO -> "Streaming $fmtLabel from $hostIp ($transport • All)"
                else -> "Playing $roleLabel ($fmtLabel) from $hostIp ($transport)"
            }
            onStats(
                AudioStats(
                    leftLevel = latestLeft,
                    rightLevel = latestRight,
                    packetsIn = packetsIn.get(),
                    bitrateKbps = displayedKbps,
                    activeInputLabel = "Wi-Fi Rx",
                    statusMessage = status,
                    activeChannelRole = activeChannelFromHost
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

    private fun acquireStreamWifiLock() {
        if (streamWifiLock != null) return
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            streamWifiLock = wm?.createWifiLock(mode, "BtRelay::RxWifiLowLatencyLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseStreamWifiLock() {
        runCatching {
            streamWifiLock?.let { if (it.isHeld) it.release() }
        }
        streamWifiLock = null
    }
}

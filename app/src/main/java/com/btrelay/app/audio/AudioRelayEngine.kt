package com.btrelay.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import com.btrelay.app.model.AudioInputDeviceInfo
import com.btrelay.app.model.AudioStats
import com.btrelay.app.model.ChannelRole
import com.btrelay.app.model.InputSource
import com.btrelay.app.model.LatencyPreset
import com.btrelay.app.model.ProjectorStatus
import com.btrelay.app.model.StreamQuality
import com.btrelay.app.model.SurroundMode
import com.btrelay.app.model.WifiReceiverClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AudioRelayEngine(
    private val context: Context,
    private val onStats: (AudioStats) -> Unit,
    private val onClientsChanged: (List<WifiReceiverClient>) -> Unit,
    private val onError: (String) -> Unit,
    private val onProjectionStopped: () -> Unit = {},
    private val onProjectorStatus: (ProjectorStatus?) -> Unit = {}
) {
    /**
     * Thread-safe client record so stats/packet updates never overwrite concurrent mute toggles
     * or keepalive timestamps, and InetAddress is cached once instead of resolved per packet.
     */
    private class ClientEntry(
        val id: String,
        val name: String,
        val address: String,
        val inetAddress: InetAddress,
        val port: Int,
        @Volatile var joinedMulticast: Boolean,
        @Volatile var multicastVerified: Boolean,
        @Volatile var lastSeenMs: Long,
        @Volatile var muted: Boolean = false,
        @Volatile var requestedChannel: ChannelRole = ChannelRole.FULL_STEREO,
        @Volatile var hostOverrideChannel: ChannelRole? = null,
        val packetsSent: AtomicLong = AtomicLong(0L)
    ) {
        fun effectiveChannel(mode: SurroundMode): ChannelRole {
            val chosen = hostOverrideChannel ?: requestedChannel
            return chosen.resolveFor(mode)
        }

        fun toSnapshot(usingMulticast: Boolean, mode: SurroundMode): WifiReceiverClient = WifiReceiverClient(
            id = id,
            name = name,
            address = address,
            port = port,
            lastSeenMs = lastSeenMs,
            packetsSent = packetsSent.get(),
            muted = muted,
            viaMulticast = usingMulticast,
            requestedChannel = requestedChannel,
            assignedChannel = effectiveChannel(mode),
            hostOverridden = hostOverrideChannel != null
        )
    }

    private val tag = "AudioRelayEngine"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localPlayer = LocalOutputPlayer()
    private val splitter = SurroundSplitter()
    private val beaconWake = Channel<Unit>(Channel.CONFLATED)
    private val clients = ConcurrentHashMap<String, ClientEntry>()
    private val sequence = AtomicInteger(0)
    private val packetsIn = AtomicLong(0)
    private val packetsOut = AtomicLong(0)
    private val bytesInWindow = AtomicLong(0)

    // Preallocated TX buffers & packet reused strictly inside the single audio capture coroutine
    // to eliminate per-receiver GC allocations when streaming to 2+ devices.
    private val txPacketBuf = ByteArray(AudioProtocol.HEADER_SIZE + AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
    private val rolePcmBuf = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
    private val localRolePcmBuf = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
    private val resamplePcmBuf = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
    private val monoPcmBuf = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET / 2)
    private val txDatagram = DatagramPacket(txPacketBuf, 0)

    private var captureJob: Job? = null
    private var controlJob: Job? = null
    private var beaconJob: Job? = null
    private var statsJob: Job? = null
    private var socketInitJob: Job? = null
    private var projectorPollJob: Job? = null

    @Volatile private var inputSocket: DatagramSocket? = null
    @Volatile private var controlSocket: DatagramSocket? = null
    @Volatile private var txSocket: DatagramSocket? = null
    @Volatile private var multicastTxSocket: MulticastSocket? = null
    @Volatile private var relayWifiLock: WifiManager.WifiLock? = null
    @Volatile private var relayMulticastLock: WifiManager.MulticastLock? = null
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var activeMediaProjection: MediaProjection? = null
    @Volatile private var projectionCallback: MediaProjection.Callback? = null
    @Volatile private var bypassLocalOutputForSource: Boolean = false
    @Volatile private var lastSenderIp: String? = null
    @Volatile private var projectorStatus: ProjectorStatus? = null

    @Volatile var localOutputEnabled: Boolean = true
    @Volatile var wifiBroadcastEnabled: Boolean = true
    @Volatile var multicastEnabled: Boolean = true
    @Volatile var surroundMode: SurroundMode = SurroundMode.STEREO
    @Volatile var streamQuality: StreamQuality = StreamQuality.HIGH
    @Volatile var localChannelRole: ChannelRole = ChannelRole.FULL_STEREO
    @Volatile var gain: Float = 1.0f
    @Volatile var isMuted: Boolean = false
    @Volatile private var latestLeftLevel: Float = 0f
    @Volatile private var latestRightLevel: Float = 0f
    @Volatile private var activeInputLabel: String = "Idle"
    @Volatile private var statusMessage: String = "Ready"
    @Volatile private var isRunning: Boolean = false

    @Volatile private var multicastGroup: InetAddress? = null
    @Volatile private var broadcastAddress: InetAddress? = null

    fun getAvailableInputDevices(): List<AudioInputDeviceInfo> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return emptyList()
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS).mapNotNull { device ->
            val typeLabel = when (device.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB Audio"
                AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Headset"
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired Aux/Headset"
                AudioDeviceInfo.TYPE_LINE_ANALOG -> "Line-In (Analog)"
                AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line-In (Digital)"
                AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI Input"
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT A2DP Sink"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT SCO Mic"
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in Mic"
                else -> return@mapNotNull null
            }
            val isExternal = device.type != AudioDeviceInfo.TYPE_BUILTIN_MIC
            val name = device.productName?.toString()?.takeIf { it.isNotBlank() } ?: typeLabel
            AudioInputDeviceInfo(
                id = device.id,
                name = name,
                typeLabel = typeLabel,
                isExternal = isExternal
            )
        }.sortedByDescending { it.isExternal }
    }

    fun start(
        inputSource: InputSource,
        udpInputPort: Int,
        latencyPreset: LatencyPreset,
        selectedAudioInputId: Int?,
        a2dpSinkBound: Boolean,
        mediaProjection: MediaProjection? = null
    ) {
        stop()
        isRunning = true
        bypassLocalOutputForSource = (inputSource == InputSource.PHONE_AUDIO)
        activeMediaProjection = mediaProjection
        packetsIn.set(0)
        packetsOut.set(0)
        bytesInWindow.set(0)
        sequence.set(0)
        activeInputLabel = inputSource.shortLabel
        statusMessage = "Starting ${inputSource.label}..."

        // Open TX/multicast sockets off the main thread to avoid NetworkOnMainThreadException.
        acquireRelayWifiLocks()
        socketInitJob = scope.launch {
            val lanIf = NetworkUtils.findLanNetworkInterface()
            try {
                broadcastAddress = InetAddress.getByName("255.255.255.255")
                txSocket = DatagramSocket().apply {
                    broadcast = true
                    // Compact send buffer prevents stale audio backlog across 2+ receivers.
                    sendBufferSize = 16 * 1024
                    // DSCP EF (0xB8) places audio in Wi-Fi WMM Voice queue for lower jitter/lag.
                    runCatching { trafficClass = 0xB8 }
                }
            } catch (e: Exception) {
                val msg = "Unable to open Wi-Fi unicast socket: ${e.message}"
                Log.w(tag, msg)
                onError(msg)
            }

            try {
                multicastGroup = InetAddress.getByName(AudioProtocol.MULTICAST_GROUP)
                multicastTxSocket = MulticastSocket().apply {
                    timeToLive = 2
                    sendBufferSize = 64 * 1024
                    runCatching { trafficClass = 0xB8 }
                    if (lanIf != null) {
                        runCatching { networkInterface = lanIf }
                    }
                }
            } catch (e: Exception) {
                Log.w(tag, "Multicast TX unavailable (falling back to unicast): ${e.message}")
                multicastTxSocket = null
                multicastGroup = null
            }

            if (!isRunning || !isActive) {
                try { txSocket?.close() } catch (_: Exception) {}
                try { multicastTxSocket?.close() } catch (_: Exception) {}
                txSocket = null
                multicastTxSocket = null
                return@launch
            }

            if (!bypassLocalOutputForSource && !localPlayer.start(AudioProtocol.SAMPLE_RATE, latencyPreset)) {
                onError("Unable to initialize local audio playback (AudioTrack).")
            }

            controlJob = scope.launch { runControlServer() }
            beaconJob = scope.launch { runDiscoveryBeaconLoop(inputSource.shortLabel) }
            projectorPollJob = scope.launch { runProjectorControlLoop() }
            statsJob = scope.launch { runStatsReporter() }

            captureJob = scope.launch {
                when (inputSource) {
                    InputSource.WIFI_UDP -> runUdpInputLoop(udpInputPort)
                    InputSource.PHONE_AUDIO -> {
                        val proj = activeMediaProjection
                        if (proj == null) {
                            val msg = "Screen/audio capture permission is required to share phone audio."
                            statusMessage = msg
                            onError(msg)
                            onProjectionStopped()
                        } else {
                            runPlaybackCaptureLoop(proj, latencyPreset)
                        }
                    }
                    InputSource.USB_OR_MIC -> runAudioRecordLoop(selectedAudioInputId, latencyPreset, preferBtA2dp = false)
                    InputSource.BT_A2DP_SINK -> {
                        val btA2dpDev = findBtA2dpInputDevice()
                        if (btA2dpDev != null) {
                            statusMessage = "Capturing from Bluetooth A2DP Sink input"
                            runAudioRecordLoop(btA2dpDev.id, latencyPreset, preferBtA2dp = true)
                        } else if (a2dpSinkBound) {
                            statusMessage = "A2DP Sink connected — waiting for TYPE_BLUETOOTH_A2DP audio input (some ROMs route directly to speaker)"
                            while (isActive && isRunning) {
                                val lateDev = findBtA2dpInputDevice()
                                if (lateDev != null) {
                                    statusMessage = "Capturing from Bluetooth A2DP Sink input"
                                    runAudioRecordLoop(lateDev.id, latencyPreset, preferBtA2dp = true)
                                    break
                                }
                                delay(1000)
                            }
                        } else {
                            val msg = "BT A2DP Sink is disabled on this ROM. Enable bluetooth.profile.a2dp.sink.enabled=true on a custom ROM and toggle BT OFF/ON, or switch input to Wi-Fi / USB Audio."
                            statusMessage = msg
                            onError(msg)
                            while (isActive && isRunning) {
                                delay(500)
                            }
                        }
                    }
                    InputSource.TEST_TONE -> runTestToneLoop()
                }
            }
        }
    }

    fun updateMulticastEnabled(enabled: Boolean) {
        multicastEnabled = enabled
        if (!enabled) {
            clients.values.forEach { it.multicastVerified = false }
            emitClients()
        }
    }

    fun updateSurroundMode(mode: SurroundMode) {
        val changed = surroundMode != mode
        surroundMode = mode
        if (changed) {
            splitter.reset()
            beaconWake.trySend(Unit)
            emitClients()
        }
    }

    fun updateLocalChannelRole(role: ChannelRole) {
        localChannelRole = role
    }

    fun updateStreamQuality(quality: StreamQuality) {
        val changed = streamQuality != quality
        streamQuality = quality
        if (changed) {
            sendProjectorCommand("BTPC|RATE|${quality.targetSampleRate}")
        }
    }

    fun sendProjectorCommand(command: String) {
        val ip = projectorStatus?.address ?: lastSenderIp ?: return
        scope.launch {
            runCatching {
                DatagramSocket().use { sock ->
                    sock.soTimeout = 1000
                    val bytes = command.toByteArray(StandardCharsets.UTF_8)
                    sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(ip), 5008))
                    val rx = ByteArray(256)
                    val pkt = DatagramPacket(rx, rx.size)
                    sock.receive(pkt)
                    parseProjectorStatusReply(String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8), ip)?.let {
                        projectorStatus = it
                        onProjectorStatus(it)
                    }
                }
            }
        }
    }

    fun setClientChannelOverride(clientId: String, role: ChannelRole?) {
        clients[clientId]?.let { entry ->
            entry.hostOverrideChannel = role
            emitClients()
        }
    }

    fun setClientMuted(clientId: String, muted: Boolean) {
        clients[clientId]?.let { entry ->
            entry.muted = muted
            emitClients()
        }
    }

    fun removeClient(clientId: String) {
        if (clients.remove(clientId) != null) {
            emitClients()
        }
    }

    fun stop() {
        isRunning = false
        socketInitJob?.cancel()
        captureJob?.cancel()
        controlJob?.cancel()
        beaconJob?.cancel()
        projectorPollJob?.cancel()
        statsJob?.cancel()
        socketInitJob = null
        captureJob = null
        controlJob = null
        beaconJob = null
        projectorPollJob = null
        statsJob = null

        try { inputSocket?.close() } catch (_: Exception) {}
        try { controlSocket?.close() } catch (_: Exception) {}
        try { txSocket?.close() } catch (_: Exception) {}
        try { multicastTxSocket?.close() } catch (_: Exception) {}
        inputSocket = null
        controlSocket = null
        txSocket = null
        multicastTxSocket = null

        try {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            }
        } catch (_: Exception) {}
        audioRecord = null

        val proj = activeMediaProjection
        val cb = projectionCallback
        activeMediaProjection = null
        projectionCallback = null
        if (proj != null) {
            if (cb != null) {
                runCatching { proj.unregisterCallback(cb) }
            }
            runCatching { proj.stop() }
        }
        bypassLocalOutputForSource = false

        localPlayer.stop()
        releaseRelayWifiLocks()
        splitter.reset()
        projectorStatus = null
        onProjectorStatus(null)
        latestLeftLevel = 0f
        latestRightLevel = 0f
        activeInputLabel = "Idle"
        statusMessage = "Stopped"
        onStats(
            AudioStats(
                leftLevel = 0f,
                rightLevel = 0f,
                packetsIn = packetsIn.get(),
                packetsOut = packetsOut.get(),
                bitrateKbps = 0,
                activeInputLabel = "Idle",
                statusMessage = "Stopped"
            )
        )
    }

    private fun runUdpInputLoop(port: Int) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                // Tight 16 KB buffer (~85 ms cap) prevents permanent multi-hundred-ms UDP lag on 2.4 GHz bursts.
                receiveBufferSize = 16 * 1024
                runCatching { trafficClass = 0xB8 }
                bind(InetSocketAddress(port))
            }
            inputSocket = socket
            statusMessage = "Listening for TV/PC audio on UDP :$port"
            val rxBuf = ByteArray(4096)
            val udpPcmBuf = ByteArray(4096)
            val pkt = DatagramPacket(rxBuf, rxBuf.size)

            while (isRunning) {
                pkt.length = rxBuf.size
                socket.receive(pkt)
                val len = pkt.length
                if (len <= 0) continue
                pkt.address?.hostAddress?.let { srcIp ->
                    if (!NetworkUtils.isLocalIpv4Address(srcIp)) lastSenderIp = srcIp
                }

                // Zero-allocation header parse straight from rxBuf (eliminates 141 GC allocs/sec!).
                val sampleRate: Int
                val payloadOffset: Int
                val payloadLen: Int
                if (AudioProtocol.hasMagicHeader(rxBuf, len)) {
                    val rawPayloadLen = len - AudioProtocol.HEADER_SIZE
                    val rawCh = rxBuf[10].toInt() and 0xFF
                    val ch = if (rawCh == 1) 1 else AudioProtocol.CHANNELS
                    val flags = rxBuf[11].toInt() and 0xFF
                    val isAdpcm = (flags and AudioProtocol.FLAG_ADPCM) != 0
                    val rate = (((rxBuf[8].toInt() and 0xFF) shl 8) or (rxBuf[9].toInt() and 0xFF)) * 10
                    sampleRate = if (rate in 8_000..192_000) rate else AudioProtocol.SAMPLE_RATE
                    payloadOffset = AudioProtocol.HEADER_SIZE
                    if (isAdpcm) {
                        val decodedBytes = AdpcmCodec.decodeStereo(rxBuf, payloadOffset, rawPayloadLen, udpPcmBuf)
                        if (decodedBytes <= 0) continue
                        packetsIn.incrementAndGet()
                        bytesInWindow.addAndGet(rawPayloadLen.toLong())
                        processAndFanOut(udpPcmBuf, decodedBytes, sampleRate)
                        continue
                    }
                    val frameBytes = ch * AudioProtocol.BYTES_PER_SAMPLE
                    val aligned = rawPayloadLen - (rawPayloadLen % frameBytes)
                    if (aligned <= 0) continue
                    payloadLen = aligned
                    if (ch == 1) {
                        val stereoLen = AudioMath.monoToStereoPcm16(rxBuf, payloadOffset, payloadLen, udpPcmBuf)
                        packetsIn.incrementAndGet()
                        bytesInWindow.addAndGet(payloadLen.toLong())
                        processAndFanOut(udpPcmBuf, stereoLen, sampleRate)
                        continue
                    }
                } else {
                    val aligned = len - (len % AudioProtocol.FRAME_BYTES_PER_SAMPLE_PAIR)
                    if (aligned <= 0) continue
                    sampleRate = AudioProtocol.SAMPLE_RATE
                    payloadOffset = 0
                    payloadLen = aligned
                }
                if (payloadLen > udpPcmBuf.size) continue
                System.arraycopy(rxBuf, payloadOffset, udpPcmBuf, 0, payloadLen)
                packetsIn.incrementAndGet()
                bytesInWindow.addAndGet(payloadLen.toLong())
                processAndFanOut(udpPcmBuf, payloadLen, sampleRate)
            }
        } catch (e: Exception) {
            if (isRunning) {
                val msg = "UDP input error on port $port: ${e.message}"
                statusMessage = msg
                onError(msg)
            }
        } finally {
            try { inputSocket?.close() } catch (_: Exception) {}
            inputSocket = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runAudioRecordLoop(
        preferredDeviceId: Int?,
        latencyPreset: LatencyPreset,
        preferBtA2dp: Boolean
    ) {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val msg = "Microphone / audio input permission is required for USB/Line-In capture."
            statusMessage = msg
            onError(msg)
            return
        }

        // Try 48 kHz first, fall back to 44.1 kHz for budget USB-C capture dongles.
        val candidateRates = intArrayOf(AudioProtocol.SAMPLE_RATE, 44_100)
        var chosenRate = AudioProtocol.SAMPLE_RATE
        var useStereo = true
        var minSize = -1

        for (rate in candidateRates) {
            val stereoMin = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (stereoMin > 0) {
                chosenRate = rate
                useStereo = true
                minSize = stereoMin
                break
            }
            val monoMin = AudioRecord.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (monoMin > 0) {
                chosenRate = rate
                useStereo = false
                minSize = monoMin
                break
            }
        }

        if (minSize <= 0) {
            val msg = "Device does not support 48 kHz or 44.1 kHz PCM audio capture."
            statusMessage = msg
            onError(msg)
            return
        }

        val channelMask = if (useStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val source = if (preferBtA2dp) {
            MediaRecorder.AudioSource.DEFAULT
        } else {
            MediaRecorder.AudioSource.UNPROCESSED.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.N }
                ?: MediaRecorder.AudioSource.MIC
        }

        val bytesPerMs = (chosenRate * 4) / 1000
        val bufSize = (latencyPreset.targetBufferMs * bytesPerMs)
            .coerceAtLeast(minSize)
            .coerceAtLeast(AudioProtocol.PAYLOAD_BYTES_PER_PACKET * 2)

        val record = try {
            AudioRecord(source, chosenRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufSize)
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                ?: AudioRecord(MediaRecorder.AudioSource.MIC, chosenRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        } catch (_: Exception) {
            AudioRecord(MediaRecorder.AudioSource.MIC, chosenRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            val msg = "Could not initialize audio capture device."
            statusMessage = msg
            onError(msg)
            return
        }

        if (preferredDeviceId != null) {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val target = am?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.firstOrNull { it.id == preferredDeviceId }
            if (target != null) {
                record.setPreferredDevice(target)
                statusMessage = "Capturing ${chosenRate / 1000.0} kHz from ${target.productName ?: "external input"}"
            } else {
                statusMessage = "Capturing ${chosenRate / 1000.0} kHz from default audio input"
            }
        } else {
            statusMessage = "Capturing ${chosenRate / 1000.0} kHz from default audio input"
        }

        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        audioRecord = record
        record.startRecording()

        val readBuf = ByteArray(if (useStereo) AudioProtocol.PAYLOAD_BYTES_PER_PACKET else AudioProtocol.PAYLOAD_BYTES_PER_PACKET / 2)
        val stereoOut = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)

        try {
            while (isRunning) {
                val read = record.read(readBuf, 0, readBuf.size)
                if (read > 0) {
                    packetsIn.incrementAndGet()
                    if (useStereo) {
                        val aligned = read - (read % 4)
                        if (aligned > 0) {
                            bytesInWindow.addAndGet(aligned.toLong())
                            processAndFanOut(readBuf, aligned, chosenRate)
                        }
                    } else {
                        val samples = read / 2
                        var outIdx = 0
                        for (i in 0 until samples) {
                            val lo = readBuf[i * 2]
                            val hi = readBuf[i * 2 + 1]
                            stereoOut[outIdx] = lo
                            stereoOut[outIdx + 1] = hi
                            stereoOut[outIdx + 2] = lo
                            stereoOut[outIdx + 3] = hi
                            outIdx += 4
                        }
                        if (outIdx > 0) {
                            bytesInWindow.addAndGet(outIdx.toLong())
                            processAndFanOut(stereoOut, outIdx, chosenRate)
                        }
                    }
                } else if (read < 0) {
                    delay(10)
                }
            }
        } finally {
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
                record.release()
            } catch (_: Exception) {
            }
            if (audioRecord === record) audioRecord = null
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runPlaybackCaptureLoop(
        projection: MediaProjection,
        latencyPreset: LatencyPreset
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val msg = "Sharing phone audio requires Android 10 (API 29) or newer."
            statusMessage = msg
            onError(msg)
            onProjectionStopped()
            return
        }
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            val msg = "Microphone / audio permission is required for internal phone audio capture."
            statusMessage = msg
            onError(msg)
            onProjectionStopped()
            return
        }

        // Android 14+ requires registering a MediaProjection.Callback before capturing.
        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                if (isRunning && activeMediaProjection === projection) {
                    onError("Phone audio capture stopped by system.")
                    onProjectionStopped()
                }
            }
        }
        projectionCallback = callback
        runCatching {
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        }.onFailure {
            val msg = "Failed to register audio capture callback: ${it.message}"
            statusMessage = msg
            onError(msg)
            onProjectionStopped()
            return
        }

        val sampleRate = AudioProtocol.SAMPLE_RATE
        val minSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minSize <= 0) {
            val msg = "Device does not support 48 kHz stereo internal audio capture."
            statusMessage = msg
            onError(msg)
            onProjectionStopped()
            return
        }

        val bytesPerMs = (sampleRate * 4) / 1000
        val bufSize = (latencyPreset.targetBufferMs * bytesPerMs)
            .coerceAtLeast(minSize)
            .coerceAtLeast(AudioProtocol.PAYLOAD_BYTES_PER_PACKET * 2)

        val record = try {
            val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setAudioPlaybackCaptureConfig(captureConfig)
                .build()
        } catch (e: Exception) {
            val msg = "Could not start internal phone audio capture: ${e.message}"
            statusMessage = msg
            onError(msg)
            onProjectionStopped()
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            val msg = "Internal phone audio capture failed to initialize."
            statusMessage = msg
            onError(msg)
            onProjectionStopped()
            return
        }

        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        audioRecord = record
        statusMessage = "Sharing phone audio to Wi-Fi receivers (play media to stream)"
        record.startRecording()

        val readBuf = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
        try {
            while (isRunning) {
                val read = record.read(readBuf, 0, readBuf.size)
                if (read > 0) {
                    val aligned = read - (read % 4)
                    if (aligned > 0) {
                        packetsIn.incrementAndGet()
                        bytesInWindow.addAndGet(aligned.toLong())
                        processAndFanOut(readBuf, aligned, sampleRate)
                    }
                } else if (read == 0) {
                    delay(5)
                } else {
                    delay(10)
                }
            }
        } finally {
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
                record.release()
            } catch (_: Exception) {
            }
            if (audioRecord === record) audioRecord = null
        }
    }

    private suspend fun runTestToneLoop() {
        statusMessage = "Streaming 440/554 Hz stereo test chime"
        val pcm = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
        var sampleOffset = 0L
        val packetDurationNs = (AudioProtocol.FRAMES_PER_UDP_PACKET * 1_000_000_000L) / AudioProtocol.SAMPLE_RATE
        var nextTickNs = System.nanoTime()

        while (isRunning) {
            sampleOffset = AudioMath.fillTestToneStereoPcm(pcm, sampleOffset)
            packetsIn.incrementAndGet()
            bytesInWindow.addAndGet(pcm.size.toLong())
            processAndFanOut(pcm, pcm.size, AudioProtocol.SAMPLE_RATE)

            nextTickNs += packetDurationNs
            val remainingMs = (nextTickNs - System.nanoTime()) / 1_000_000L
            if (remainingMs > 0) {
                delay(remainingMs)
            } else if (remainingMs < -50) {
                nextTickNs = System.nanoTime()
            }
        }
    }

    private fun processAndFanOut(pcm: ByteArray, length: Int, sampleRate: Int) {
        val levels = AudioMath.applyGainAndMeasureStereoRms(pcm, length, gain, isMuted)
        latestLeftLevel = (latestLeftLevel * 0.65f + levels.left * 0.35f).coerceIn(0f, 1f)
        latestRightLevel = (latestRightLevel * 0.65f + levels.right * 0.35f).coerceIn(0f, 1f)

        val mode = surroundMode
        val splitActive = mode != SurroundMode.STEREO
        val playLocal = localOutputEnabled && !bypassLocalOutputForSource
        val tx = txSocket
        val mcastTx = multicastTxSocket
        val mcastGroup = multicastGroup
        val broadcast = wifiBroadcastEnabled

        if (!playLocal && !broadcast && !splitActive) return

        var offset = 0
        while (offset < length) {
            val chunkLen = (length - offset).coerceAtMost(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
            val alignedChunk = chunkLen - (chunkLen % 4)
            if (alignedChunk <= 0) break
            val frameCount = alignedChunk / 4

            if (splitActive) {
                splitter.process(pcm, offset, alignedChunk, sampleRate, mode)
            }

            if (playLocal) {
                val localRole = localChannelRole.resolveFor(mode)
                if (!splitActive || localRole == ChannelRole.FULL_STEREO) {
                    localPlayer.write(pcm, offset, alignedChunk, sampleRate)
                } else {
                    splitter.writeRoleToStereoPcm(localRole, mode, pcm, offset, localRolePcmBuf, frameCount)
                    localPlayer.write(localRolePcmBuf, 0, alignedChunk, sampleRate)
                }
            }

            if (broadcast) {
                val seq = sequence.incrementAndGet()
                val quality = streamQuality
                val baseEncodedLen = encodeForWire(
                    seq = seq,
                    stereoSrc = pcm,
                    stereoOffset = offset,
                    stereoLength = alignedChunk,
                    srcRate = sampleRate,
                    targetRate = quality.targetSampleRate,
                    targetRole = ChannelRole.FULL_STEREO,
                    isMulticast = true
                )

                // Send multicast when enabled, carrying FULL_STEREO. Receivers requesting a discrete
                // 5.1/7.1/Sub channel always receive their exact channel over unicast below.
                val sentMulticast = if (multicastEnabled && mcastTx != null && mcastGroup != null) {
                    try {
                        txDatagram.address = mcastGroup
                        txDatagram.port = AudioProtocol.DEFAULT_STREAM_OUT_PORT
                        txDatagram.length = baseEncodedLen
                        mcastTx.send(txDatagram)
                        packetsOut.incrementAndGet()
                        true
                    } catch (_: Exception) {
                        false
                    }
                } else {
                    false
                }

                if (tx != null && clients.isNotEmpty()) {
                    // Track last encoded role so consecutive clients wanting the same role reuse txPacketBuf.
                    var encodedRole: ChannelRole = ChannelRole.FULL_STEREO
                    var encodedLen = baseEncodedLen
                    // Clear FLAG_MULTICAST so receivers accurately track whether multicast is arriving.
                    txPacketBuf[11] = (txPacketBuf[11].toInt() and AudioProtocol.FLAG_MULTICAST.inv()).toByte()

                    for (client in clients.values) {
                        if (client.muted) continue
                        val targetRole = client.effectiveChannel(mode)
                        if (sentMulticast && client.multicastVerified && targetRole == ChannelRole.FULL_STEREO) {
                            client.packetsSent.incrementAndGet()
                            continue
                        }
                        if (targetRole != encodedRole) {
                            encodedLen = if (targetRole == ChannelRole.FULL_STEREO || !splitActive) {
                                encodeForWire(
                                    seq = seq,
                                    stereoSrc = pcm,
                                    stereoOffset = offset,
                                    stereoLength = alignedChunk,
                                    srcRate = sampleRate,
                                    targetRate = quality.targetSampleRate,
                                    targetRole = ChannelRole.FULL_STEREO,
                                    isMulticast = false
                                )
                            } else {
                                splitter.writeRoleToStereoPcm(targetRole, mode, pcm, offset, rolePcmBuf, frameCount)
                                encodeForWire(
                                    seq = seq,
                                    stereoSrc = rolePcmBuf,
                                    stereoOffset = 0,
                                    stereoLength = alignedChunk,
                                    srcRate = sampleRate,
                                    targetRate = quality.targetSampleRate,
                                    targetRole = targetRole,
                                    isMulticast = false
                                )
                            }
                            encodedRole = targetRole
                        }
                        try {
                            txDatagram.address = client.inetAddress
                            txDatagram.port = client.port
                            txDatagram.length = encodedLen
                            tx.send(txDatagram)
                            packetsOut.incrementAndGet()
                            client.packetsSent.incrementAndGet()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            offset += alignedChunk
        }
    }

    /**
     * Resamples to [targetRate] when needed and packs mono channel roles as 1-channel PCM
     * to halve Wi-Fi bitrate on older devices and busy hotspots.
     */
    private fun encodeForWire(
        seq: Int,
        stereoSrc: ByteArray,
        stereoOffset: Int,
        stereoLength: Int,
        srcRate: Int,
        targetRate: Int,
        targetRole: ChannelRole,
        isMulticast: Boolean
    ): Int {
        val wireRate: Int
        val resampledBuf: ByteArray
        val resampledOffset: Int
        val resampledLen: Int
        if (targetRate < srcRate) {
            wireRate = targetRate
            resampledBuf = resamplePcmBuf
            resampledOffset = 0
            resampledLen = AudioMath.resampleStereoPcm16(
                src = stereoSrc,
                srcOffset = stereoOffset,
                srcLength = stereoLength,
                srcRate = srcRate,
                dstRate = targetRate,
                out = resamplePcmBuf
            )
        } else {
            wireRate = srcRate
            resampledBuf = stereoSrc
            resampledOffset = stereoOffset
            resampledLen = stereoLength
        }

        // Send mono roles (FL, FR, C, LFE, SL, SR, RL, RR) as single-channel PCM (50% less bandwidth).
        return if (!targetRole.isPair && targetRole != ChannelRole.FULL_STEREO) {
            val monoLen = AudioMath.stereoToMonoPcm16(resampledBuf, resampledOffset, resampledLen, monoPcmBuf)
            AudioProtocol.encodeAudioPacket(
                sequence = seq,
                pcm = monoPcmBuf,
                offset = 0,
                length = monoLen,
                isMuted = isMuted,
                outBuffer = txPacketBuf,
                sampleRate = wireRate,
                channels = 1,
                isMulticast = isMulticast,
                channelRole = targetRole
            )
        } else {
            AudioProtocol.encodeAudioPacket(
                sequence = seq,
                pcm = resampledBuf,
                offset = resampledOffset,
                length = resampledLen,
                isMuted = isMuted,
                outBuffer = txPacketBuf,
                sampleRate = wireRate,
                channels = 2,
                isMulticast = isMulticast,
                channelRole = targetRole
            )
        }
    }

    private fun runControlServer() {
        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(AudioProtocol.DEFAULT_CONTROL_PORT))
            }
            controlSocket = socket
            val buf = ByteArray(512)
            val pkt = DatagramPacket(buf, buf.size)

            while (isRunning) {
                pkt.length = buf.size
                socket.receive(pkt)
                val msg = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
                if (msg.startsWith("BTRJ|")) {
                    val parsed = AudioProtocol.parseJoinMessage(msg) ?: continue
                    val addr = pkt.address ?: continue
                    val ip = addr.hostAddress ?: continue
                    val existing = clients[parsed.clientId]
                    if (existing != null && existing.address == ip && existing.port == parsed.listenPort) {
                        existing.lastSeenMs = System.currentTimeMillis()
                        existing.joinedMulticast = parsed.joinedMulticast
                        existing.multicastVerified = parsed.multicastVerified && multicastEnabled
                        existing.requestedChannel = parsed.requestedChannel
                    } else {
                        clients[parsed.clientId] = ClientEntry(
                            id = parsed.clientId,
                            name = parsed.clientName,
                            address = ip,
                            inetAddress = addr,
                            port = parsed.listenPort,
                            joinedMulticast = parsed.joinedMulticast,
                            multicastVerified = parsed.multicastVerified && multicastEnabled,
                            lastSeenMs = System.currentTimeMillis(),
                            muted = existing?.muted ?: false,
                            requestedChannel = parsed.requestedChannel,
                            hostOverrideChannel = existing?.hostOverrideChannel
                        )
                    }
                    emitClients()
                } else if (msg.startsWith("BTRL|")) {
                    val id = msg.removePrefix("BTRL|").trim()
                    if (id.isNotEmpty()) removeClient(id)
                } else if (msg.startsWith("BTRP")) {
                    // Unicast discovery probe reply so Projector/Receivers find Host even on
                    // Android mobile hotspots where subnet UDP broadcasts are dropped.
                    val addr = pkt.address ?: continue
                    val hostName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "BtRelay Host" }
                    val reply = AudioProtocol.buildDiscoveryBeacon(
                        hostName = hostName,
                        streamPort = AudioProtocol.DEFAULT_STREAM_OUT_PORT,
                        controlPort = AudioProtocol.DEFAULT_CONTROL_PORT,
                        inputLabel = activeInputLabel,
                        surroundMode = surroundMode
                    )
                    runCatching {
                        socket.send(DatagramPacket(reply, reply.size, addr, AudioProtocol.DEFAULT_DISCOVERY_PORT))
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            try { controlSocket?.close() } catch (_: Exception) {}
            controlSocket = null
        }
    }

    private suspend fun runDiscoveryBeaconLoop(inputLabel: String) {
        val hostName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "BtRelay Host" }
        while (isRunning) {
            val beaconBytes = AudioProtocol.buildDiscoveryBeacon(
                hostName = hostName,
                streamPort = AudioProtocol.DEFAULT_STREAM_OUT_PORT,
                controlPort = AudioProtocol.DEFAULT_CONTROL_PORT,
                inputLabel = inputLabel,
                surroundMode = surroundMode
            )
            if (wifiBroadcastEnabled) {
                val bcastTargets = NetworkUtils.getBroadcastAddresses().ifEmpty {
                    listOfNotNull(broadcastAddress)
                }
                for (bcast in bcastTargets) {
                    try {
                        txSocket?.send(
                            DatagramPacket(
                                beaconBytes,
                                beaconBytes.size,
                                bcast,
                                AudioProtocol.DEFAULT_DISCOVERY_PORT
                            )
                        )
                    } catch (_: Exception) {
                    }
                }
                if (multicastEnabled) {
                    multicastGroup?.let { group ->
                        try {
                            multicastTxSocket?.send(
                                DatagramPacket(
                                    beaconBytes,
                                    beaconBytes.size,
                                    group,
                                    AudioProtocol.DEFAULT_DISCOVERY_PORT
                                )
                            )
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            val cutoff = System.currentTimeMillis() - 12_000L
            var removed = false
            val iterator = clients.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.value.lastSeenMs < cutoff) {
                    iterator.remove()
                    removed = true
                }
            }
            if (removed) emitClients()
            withTimeoutOrNull(1500L) {
                beaconWake.receive()
            }
        }
    }

    private suspend fun runStatsReporter() {
        var lastRateTime = System.currentTimeMillis()
        var smoothedKbps = 0.0
        var displayedKbps = 0
        var lastClientsEmit = 0L
        while (isRunning) {
            delay(150)
            val now = System.currentTimeMillis()
            // Measure & EMA-smooth bitrate over 1-second windows so the display stays rock-steady
            // instead of jittering wildly every 150 ms.
            val elapsedMs = now - lastRateTime
            if (elapsedMs >= 1000L) {
                val bytes = bytesInWindow.getAndSet(0)
                val instantKbps = (bytes * 8.0) / elapsedMs.toDouble()
                smoothedKbps = if (smoothedKbps <= 0.1 || instantKbps <= 0.1) {
                    instantKbps
                } else {
                    smoothedKbps * 0.65 + instantKbps * 0.35
                }
                displayedKbps = smoothedKbps.toInt()
                lastRateTime = now
            }
            latestLeftLevel *= 0.88f
            latestRightLevel *= 0.88f
            val surroundLevels = when (surroundMode) {
                SurroundMode.STEREO -> emptyList()
                SurroundMode.SUBWOOFER_ONLY -> {
                    val snap = splitter.getLevelsSnapshot()
                    listOf(snap.getOrElse(SurroundSplitter.CH_LFE) { 0f })
                }
                SurroundMode.SURROUND_2_1 -> {
                    val snap = splitter.getLevelsSnapshot()
                    listOf(
                        snap.getOrElse(SurroundSplitter.CH_FL) { 0f },
                        snap.getOrElse(SurroundSplitter.CH_FR) { 0f },
                        snap.getOrElse(SurroundSplitter.CH_LFE) { 0f }
                    )
                }
                SurroundMode.SURROUND_5_1 -> {
                    val snap = splitter.getLevelsSnapshot()
                    List(6) { i -> snap.getOrElse(i) { 0f } }
                }
                SurroundMode.SURROUND_7_1 -> {
                    val snap = splitter.getLevelsSnapshot()
                    List(8) { i -> snap.getOrElse(i) { 0f } }
                }
            }

            onStats(
                AudioStats(
                    leftLevel = latestLeftLevel.coerceIn(0f, 1f),
                    rightLevel = latestRightLevel.coerceIn(0f, 1f),
                    packetsIn = packetsIn.get(),
                    packetsOut = packetsOut.get(),
                    bitrateKbps = displayedKbps,
                    activeInputLabel = activeInputLabel,
                    statusMessage = statusMessage,
                    surroundLevels = surroundLevels,
                    activeChannelRole = localChannelRole.resolveFor(surroundMode)
                )
            )
            // Update client packet counters once per second instead of 7x/sec to reduce UI churn.
            if (now - lastClientsEmit >= 1000L) {
                lastClientsEmit = now
                emitClients()
            }
        }
    }

    private fun acquireRelayWifiLocks() {
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (relayWifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                relayWifiLock = wm.createWifiLock(mode, "BtRelay::HostLowLatencyLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (relayMulticastLock == null) {
                relayMulticastLock = wm.createMulticastLock("BtRelay::HostMcastLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseRelayWifiLocks() {
        runCatching { relayWifiLock?.let { if (it.isHeld) it.release() } }
        runCatching { relayMulticastLock?.let { if (it.isHeld) it.release() } }
        relayWifiLock = null
        relayMulticastLock = null
    }

    private fun findBtA2dpInputDevice(): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
    }

    private suspend fun runProjectorControlLoop() {
        val pingBytes = "BTPC|PING".toByteArray(StandardCharsets.UTF_8)
        while (isRunning) {
            val targetIp = projectorStatus?.address ?: lastSenderIp
            if (targetIp != null) {
                runCatching {
                    DatagramSocket().use { sock ->
                        sock.soTimeout = 900
                        val addr = InetAddress.getByName(targetIp)
                        sock.send(DatagramPacket(pingBytes, pingBytes.size, addr, 5008))
                        val rx = ByteArray(256)
                        val pkt = DatagramPacket(rx, rx.size)
                        sock.receive(pkt)
                        val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8)
                        parseProjectorStatusReply(text, targetIp)?.let {
                            projectorStatus = it
                            onProjectorStatus(it)
                        }
                    }
                }
            }
            val current = projectorStatus
            if (current != null && System.currentTimeMillis() - current.lastSeenMs > 8_000L) {
                projectorStatus = null
                onProjectorStatus(null)
            }
            delay(2000)
        }
    }

    private fun parseProjectorStatusReply(text: String, ip: String): ProjectorStatus? {
        val parts = text.trim().split("|")
        if (parts.size < 8 || parts[0] != "BTPS") return null
        return ProjectorStatus(
            address = ip,
            paused = parts[1] == "1",
            muted = parts[2] == "1",
            sampleRate = parts[3].toIntOrNull() ?: AudioProtocol.SAMPLE_RATE,
            kbps = parts[4].toIntOrNull() ?: 0,
            rms = parts[5].toFloatOrNull() ?: 0f,
            packetsOut = parts[6].toLongOrNull() ?: 0L,
            modeLabel = parts[7].ifBlank { "REMOTE_SUBMIX" },
            lastSeenMs = System.currentTimeMillis()
        )
    }

    private fun emitClients() {
        val mcastActive = multicastEnabled && multicastTxSocket != null && multicastGroup != null
        val mode = surroundMode
        onClientsChanged(
            clients.values
                .map {
                    val effective = it.effectiveChannel(mode)
                    it.toSnapshot(
                        usingMulticast = mcastActive && it.multicastVerified && effective == ChannelRole.FULL_STEREO,
                        mode = mode
                    )
                }
                .sortedBy { it.name.lowercase() }
        )
    }
}

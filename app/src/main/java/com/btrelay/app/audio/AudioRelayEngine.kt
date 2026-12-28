package com.btrelay.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.btrelay.app.model.AudioInputDeviceInfo
import com.btrelay.app.model.AudioStats
import com.btrelay.app.model.InputSource
import com.btrelay.app.model.LatencyPreset
import com.btrelay.app.model.WifiReceiverClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private val onError: (String) -> Unit
) {
    private val tag = "AudioRelayEngine"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val localPlayer = LocalOutputPlayer()
    private val clients = ConcurrentHashMap<String, WifiReceiverClient>()
    private val sequence = AtomicInteger(0)
    private val packetsIn = AtomicLong(0)
    private val packetsOut = AtomicLong(0)
    private val bytesInWindow = AtomicLong(0)

    private var captureJob: Job? = null
    private var controlJob: Job? = null
    private var beaconJob: Job? = null
    private var statsJob: Job? = null

    @Volatile private var inputSocket: DatagramSocket? = null
    @Volatile private var controlSocket: DatagramSocket? = null
    @Volatile private var txSocket: DatagramSocket? = null
    @Volatile private var multicastTxSocket: MulticastSocket? = null
    @Volatile private var audioRecord: AudioRecord? = null

    @Volatile var localOutputEnabled: Boolean = true
    @Volatile var wifiBroadcastEnabled: Boolean = true
    @Volatile var multicastEnabled: Boolean = true
    @Volatile var gain: Float = 1.0f
    @Volatile var isMuted: Boolean = false
    @Volatile private var latestLeftLevel: Float = 0f
    @Volatile private var latestRightLevel: Float = 0f
    @Volatile private var activeInputLabel: String = "Idle"
    @Volatile private var statusMessage: String = "Ready"
    @Volatile private var isRunning: Boolean = false

    private val multicastGroup: InetAddress by lazy {
        InetAddress.getByName(AudioProtocol.MULTICAST_GROUP)
    }

    private val broadcastAddress: InetAddress by lazy {
        InetAddress.getByName("255.255.255.255")
    }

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
        a2dpSinkBound: Boolean
    ) {
        stop()
        isRunning = true
        packetsIn.set(0)
        packetsOut.set(0)
        bytesInWindow.set(0)
        sequence.set(0)
        activeInputLabel = inputSource.shortLabel
        statusMessage = "Starting ${inputSource.label}..."

        localPlayer.start(AudioProtocol.SAMPLE_RATE, latencyPreset)
        try {
            txSocket = DatagramSocket().apply { broadcast = true }
            multicastTxSocket = MulticastSocket().apply { timeToLive = 2 }
        } catch (e: Exception) {
            Log.w(tag, "Unable to open TX sockets: ${e.message}")
        }

        controlJob = scope.launch { runControlServer() }
        beaconJob = scope.launch { runDiscoveryBeaconLoop(inputSource.shortLabel) }
        statsJob = scope.launch { runStatsReporter() }

        captureJob = scope.launch {
            when (inputSource) {
                InputSource.WIFI_UDP -> runUdpInputLoop(udpInputPort)
                InputSource.USB_OR_MIC -> runAudioRecordLoop(selectedAudioInputId, latencyPreset, preferBtA2dp = false)
                InputSource.BT_A2DP_SINK -> {
                    val hasBtA2dpInput = findBtA2dpInputDevice() != null
                    if (hasBtA2dpInput) {
                        statusMessage = "Capturing from Bluetooth A2DP Sink input"
                        runAudioRecordLoop(findBtA2dpInputDevice()?.id, latencyPreset, preferBtA2dp = true)
                    } else if (a2dpSinkBound) {
                        statusMessage = "A2DP Sink profile connected — audio plays via system route; check Audio Capture HAL if not visible as input"
                        // Keep running so Wi-Fi/clients stay active while waiting for an input device.
                        while (isActive && isRunning) {
                            delay(500)
                        }
                    } else {
                        val msg = "BT A2DP Sink is disabled on this ROM. Enable bluetooth.profile.a2dp.sink.enabled=true (Root/Custom ROM) or switch input to Wi-Fi / USB Audio."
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

    fun setClientMuted(clientId: String, muted: Boolean) {
        clients[clientId]?.let { existing ->
            clients[clientId] = existing.copy(muted = muted)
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
        captureJob?.cancel()
        controlJob?.cancel()
        beaconJob?.cancel()
        statsJob?.cancel()
        captureJob = null
        controlJob = null
        beaconJob = null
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

        localPlayer.stop()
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
        try {
            val socket = DatagramSocket(null).apply {
                reuseAddress = true
                receiveBufferSize = 256 * 1024
                bind(InetSocketAddress(port))
            }
            inputSocket = socket
            statusMessage = "Listening for TV/PC audio on UDP :$port"
            val rxBuf = ByteArray(4096)
            val pkt = DatagramPacket(rxBuf, rxBuf.size)

            while (isRunning) {
                socket.receive(pkt)
                val decoded = AudioProtocol.decodeAudioPacket(pkt.data, pkt.length) ?: continue
                packetsIn.incrementAndGet()
                bytesInWindow.addAndGet(decoded.pcmLength.toLong())
                processAndFanOut(decoded.pcmBytes, decoded.pcmLength, decoded.sampleRate)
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

        val sampleRate = AudioProtocol.SAMPLE_RATE
        val stereoMin = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val useStereo = stereoMin > 0
        val channelMask = if (useStereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minSize = if (useStereo) stereoMin else AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )

        if (minSize <= 0) {
            val msg = "Device does not support 48 kHz PCM audio capture."
            statusMessage = msg
            onError(msg)
            return
        }

        val source = if (preferBtA2dp) {
            MediaRecorder.AudioSource.DEFAULT
        } else {
            MediaRecorder.AudioSource.UNPROCESSED.takeIf { Build.VERSION.SDK_INT >= Build.VERSION_CODES.N }
                ?: MediaRecorder.AudioSource.MIC
        }

        val record = try {
            AudioRecord(
                source,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                (minSize * latencyPreset.bufferMultiplier).coerceAtLeast(AudioProtocol.PAYLOAD_BYTES_PER_PACKET * 2)
            )
        } catch (e: Exception) {
            // Fallback to plain MIC source if UNPROCESSED fails on this vendor HAL.
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                (minSize * latencyPreset.bufferMultiplier).coerceAtLeast(AudioProtocol.PAYLOAD_BYTES_PER_PACKET * 2)
            )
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
                statusMessage = "Capturing from ${target.productName ?: "external input"}"
            } else {
                statusMessage = "Capturing from default audio input"
            }
        } else {
            statusMessage = "Capturing from default audio input"
        }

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
                            processAndFanOut(readBuf, aligned, sampleRate)
                        }
                    } else {
                        // Duplicate mono sample to L+R so receivers always get consistent stereo PCM.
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
                            processAndFanOut(stereoOut, outIdx, sampleRate)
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

        if (localOutputEnabled) {
            localPlayer.write(pcm, 0, length, sampleRate)
        }

        if (!wifiBroadcastEnabled) return

        val tx = txSocket
        val mcastTx = multicastTxSocket
        var offset = 0
        val packetBuf = ByteArray(AudioProtocol.HEADER_SIZE + AudioProtocol.PAYLOAD_BYTES_PER_PACKET)

        while (offset < length) {
            val chunkLen = (length - offset).coerceAtMost(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
            val alignedChunk = chunkLen - (chunkLen % 4)
            if (alignedChunk <= 0) break

            val seq = sequence.incrementAndGet()
            val encodedLen = AudioProtocol.encodeAudioPacket(seq, pcm, offset, alignedChunk, isMuted, packetBuf)

            if (multicastEnabled && mcastTx != null) {
                try {
                    val mPacket = DatagramPacket(packetBuf, encodedLen, multicastGroup, AudioProtocol.DEFAULT_STREAM_OUT_PORT)
                    mcastTx.send(mPacket)
                    packetsOut.incrementAndGet()
                } catch (_: Exception) {
                }
            }

            if (tx != null && clients.isNotEmpty()) {
                for ((id, client) in clients) {
                    if (client.muted) continue
                    try {
                        val dest = InetAddress.getByName(client.address)
                        val uPacket = DatagramPacket(packetBuf, encodedLen, dest, client.port)
                        tx.send(uPacket)
                        packetsOut.incrementAndGet()
                        clients[id] = client.copy(packetsSent = client.packetsSent + 1)
                    } catch (_: Exception) {
                    }
                }
            }
            offset += alignedChunk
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
                socket.receive(pkt)
                val msg = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
                val parts = msg.split("|")
                when (parts.firstOrNull()) {
                    "BTRJ" -> if (parts.size >= 4) {
                        val id = parts[1]
                        val name = parts[2].ifBlank { "Receiver Phone" }
                        val listenPort = parts[3].toIntOrNull() ?: AudioProtocol.DEFAULT_STREAM_OUT_PORT
                        val ip = pkt.address.hostAddress ?: continue
                        val prev = clients[id]
                        clients[id] = WifiReceiverClient(
                            id = id,
                            name = name,
                            address = ip,
                            port = listenPort,
                            lastSeenMs = System.currentTimeMillis(),
                            packetsSent = prev?.packetsSent ?: 0L,
                            muted = prev?.muted ?: false
                        )
                        emitClients()
                    }
                    "BTRL" -> if (parts.size >= 2) {
                        removeClient(parts[1])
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
        val beaconBytes = AudioProtocol.buildDiscoveryBeacon(
            hostName = hostName,
            streamPort = AudioProtocol.DEFAULT_STREAM_OUT_PORT,
            controlPort = AudioProtocol.DEFAULT_CONTROL_PORT,
            inputLabel = inputLabel
        )
        while (isRunning) {
            if (wifiBroadcastEnabled) {
                try {
                    txSocket?.send(
                        DatagramPacket(
                            beaconBytes,
                            beaconBytes.size,
                            broadcastAddress,
                            AudioProtocol.DEFAULT_DISCOVERY_PORT
                        )
                    )
                } catch (_: Exception) {
                }
                if (multicastEnabled) {
                    try {
                        multicastTxSocket?.send(
                            DatagramPacket(
                                beaconBytes,
                                beaconBytes.size,
                                multicastGroup,
                                AudioProtocol.DEFAULT_DISCOVERY_PORT
                            )
                        )
                    } catch (_: Exception) {
                    }
                }
            }
            // Prune stale clients that stopped sending keepalives (> 12s).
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
            delay(1500)
        }
    }

    private suspend fun runStatsReporter() {
        var lastTime = System.currentTimeMillis()
        while (isRunning) {
            delay(150)
            val now = System.currentTimeMillis()
            val dtSec = ((now - lastTime).coerceAtLeast(1L)) / 1000.0
            lastTime = now
            val bytes = bytesInWindow.getAndSet(0)
            val kbps = ((bytes * 8.0) / 1000.0 / dtSec).toInt()
            latestLeftLevel *= 0.88f
            latestRightLevel *= 0.88f

            onStats(
                AudioStats(
                    leftLevel = latestLeftLevel.coerceIn(0f, 1f),
                    rightLevel = latestRightLevel.coerceIn(0f, 1f),
                    packetsIn = packetsIn.get(),
                    packetsOut = packetsOut.get(),
                    bitrateKbps = kbps,
                    activeInputLabel = activeInputLabel,
                    statusMessage = statusMessage
                )
            )
            emitClients()
        }
    }

    private fun findBtA2dpInputDevice(): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
    }

    private fun emitClients() {
        onClientsChanged(clients.values.sortedBy { it.name.lowercase() })
    }
}

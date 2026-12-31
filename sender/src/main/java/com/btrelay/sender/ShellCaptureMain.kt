package com.btrelay.sender

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import android.os.Process
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * Dialog-free, root-free, permanent internal audio capture daemon for stripped Android TV/projectors
 * (e.g. Hi3751V350 / ZUI where com.android.systemui and MediaProjection do not exist).
 *
 * Runs under uid=2000 (com.android.shell), which already holds CAPTURE_AUDIO_OUTPUT and is
 * Doze-whitelisted on Android 12. Survives VLC/heavy video players and auto-reconnects to any
 * BtRelay Host phone whenever Wi-Fi connects or changes IP.
 *
 * Host Remote Control (UDP :5008):
 *   BTPC|PING          -> replies BTPS|<paused:0|1>|<muted:0|1>|<rate>|<kbps>|<rms>|<tx>|<mode>
 *   BTPC|PAUSE         -> releases REMOTE_SUBMIX so projector's own built-in speakers play again
 *   BTPC|RESUME        -> re-acquires REMOTE_SUBMIX and resumes streaming to Host
 *   BTPC|MUTE|0|1      -> mutes/unmutes outgoing audio stream
 *   BTPC|RATE|<hz>     -> sets outgoing sample rate (48000 / 32000 / 24000 / 16000)
 */
object ShellCaptureMain {
    private const val CAPTURE_SAMPLE_RATE = 48_000
    private const val CHANNELS = 2
    private const val FRAME_BYTES = 4
    private const val PAYLOAD_BYTES = 340 * FRAME_BYTES // 1360 B (~7.08 ms at 48 kHz)
    private const val HEADER_SIZE = 12
    private const val DEFAULT_HOST_IN_PORT = 5004
    private const val DEFAULT_STREAM_PORT = 5005
    private const val DEFAULT_CONTROL_PORT = 5006
    private const val DEFAULT_DISCOVERY_PORT = 5007
    private const val PROJECTOR_CTRL_PORT = 5008
    private const val STATUS_FILE = "/data/local/tmp/btrelay_shell_status.txt"
    private const val PID_FILE = "/data/local/tmp/btrelay_shell.pid"
    private const val LAST_HOST_FILE = "/data/local/tmp/btrelay_last_host.txt"

    private class DirectReceiver(
        val id: String,
        val address: InetAddress,
        val port: Int,
        @Volatile var lastSeenMs: Long
    )

    private val running = AtomicBoolean(true)
    private val seq = AtomicInteger(0)
    private val packetsOut = AtomicLong(0L)
    private val bytesWindow = AtomicLong(0L)
    private val directReceivers = ConcurrentHashMap<String, DirectReceiver>()

    private fun hasActiveTarget(): Boolean =
        manualHost != null || autoHost != null || directReceivers.isNotEmpty()

    @Volatile private var manualHost: Pair<InetAddress, Int>? = null
    @Volatile private var autoHost: Pair<InetAddress, Int>? = null
    @Volatile private var autoHostName: String? = null
    @Volatile private var autoHostLastSeenMs = 0L
    @Volatile private var activeModeLabel = "init"
    @Volatile private var lastRms = 0f
    @Volatile private var lastKbps = 0

    // Host-controllable options (default PCM so direct receivers & older apps NEVER get static noise)
    @Volatile private var paused = false
    @Volatile private var muted = false
    @Volatile private var useAdpcm = false
    @Volatile private var targetTxSampleRate = CAPTURE_SAMPLE_RATE
    private val adpcmState = IntArray(2) // [idxL, idxR]
    private const val FLAG_ADPCM = 0x40
    private val ADPCM_INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)
    private val ADPCM_STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
        34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
        724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
        3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    @JvmStatic
    fun main(args: Array<String>) {
        println("[BtRelayShell] Starting v1.3.5 on ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT}, uid=${Process.myUid()})")
        writePid()
        val keepSpeaker = args.any { it == "--keep-speaker" }
        if (args.any { it == "--adpcm" }) useAdpcm = true
        if (args.any { it == "--pcm" }) useAdpcm = false
        val hostArg = args.firstOrNull { !it.startsWith("--") && it.isNotBlank() }

        if (hostArg != null) {
            manualHost = parseHost(hostArg)
            println("[BtRelayShell] Manual host target: ${manualHost?.first?.hostAddress}:${manualHost?.second}")
        }

        if (Looper.myLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }

        val shellContext = obtainShellContext()
        if (shellContext == null) {
            println("[BtRelayShell] ERROR: Failed to obtain com.android.shell context")
            writeStatus("ERR: no shell context")
            return
        }
        println("[BtRelayShell] Obtained context: pkg=${shellContext.packageName}")

        // Wait cleanly for Wi-Fi IPv4 when started automatically at boot.
        waitForLanIpv4()

        val txSocket = openTxSocket() ?: run {
            println("[BtRelayShell] ERROR: UDP socket failed")
            writeStatus("ERR: socket failed")
            return
        }

        val audioManager = shellContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

        Runtime.getRuntime().addShutdownHook(Thread {
            running.set(false)
            runCatching { txSocket.close() }
            writeStatus("STOPPED")
            runCatching { File(PID_FILE).delete() }
        })

        startControlThread()
        startProjectorRemoteControlThread()
        startHostDiscoveryThread(txSocket)
        startBeaconThread(txSocket)
        startStatsThread()

        // Outer supervisor loop handles Host-requested Pause/Resume (releasing r_submix so the
        // projector's built-in speaker can play whenever desired) and transient audio resets.
        val pcmBuf = ByteArray(PAYLOAD_BYTES)
        val resampledBuf = ByteArray(PAYLOAD_BYTES)
        val txBuf = ByteArray(HEADER_SIZE + PAYLOAD_BYTES)
        txBuf[0] = 'B'.code.toByte()
        txBuf[1] = 'T'.code.toByte()
        txBuf[2] = 'R'.code.toByte()
        txBuf[3] = '1'.code.toByte()
        txBuf[10] = CHANNELS.toByte()
        val txPkt = DatagramPacket(txBuf, 0)

        try {
            while (running.get()) {
                if (paused) {
                    activeModeLabel = "PAUSED (Projector Speaker)"
                    lastRms = 0f
                    lastKbps = 0
                    try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                    continue
                }

                // Release REMOTE_SUBMIX automatically when no Host/Receiver is connected so the
                // projector's built-in speakers work normally until a device connects!
                if (!hasActiveTarget()) {
                    activeModeLabel = "STANDBY (Projector Speaker)"
                    lastRms = 0f
                    lastKbps = 0
                    try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                    continue
                }

                val capture = openInternalCapture(shellContext, audioManager, keepSpeaker)
                if (capture == null) {
                    activeModeLabel = "Waiting for audio HAL..."
                    writeStatus("ERR: capture retry")
                    try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                    continue
                }

                val (record, policyObj, modeLabel) = capture
                adpcmState[0] = 0
                adpcmState[1] = 0
                activeModeLabel = modeLabel
                println("[BtRelayShell] LIVE capture started: $modeLabel")
                writeStatus("LIVE: $modeLabel")

                try {
                    runCaptureSession(record, txSocket, pcmBuf, resampledBuf, txBuf, txPkt)
                } finally {
                    runCatching { record.stop() }
                    runCatching { record.release() }
                    unregisterAudioPolicy(audioManager, policyObj)
                    if (!hasActiveTarget() && !paused) {
                        println("[BtRelayShell] No active target -> released REMOTE_SUBMIX back to projector speaker")
                    }
                }
            }
        } finally {
            running.set(false)
            runCatching { txSocket.close() }
            writeStatus("STOPPED")
            runCatching { File(PID_FILE).delete() }
            println("[BtRelayShell] Exited cleanly.")
        }
    }

    private fun waitForLanIpv4() {
        var announced = false
        while (running.get()) {
            val hasIp = runCatching {
                NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().any { ni ->
                    ni.isUp && !ni.isLoopback && ni.inetAddresses.toList().any {
                        it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress
                    }
                }
            }.getOrDefault(false)
            if (hasIp) return
            if (!announced) {
                println("[BtRelayShell] Waiting for Wi-Fi IPv4...")
                writeStatus("WAITING: Wi-Fi")
                announced = true
            }
            try { Thread.sleep(2000) } catch (_: InterruptedException) { return }
        }
    }

    private fun openTxSocket(): DatagramSocket? = runCatching {
        DatagramSocket().apply {
            broadcast = true
            // Tight send buffer prevents stale backlog across 2.4 GHz Wi-Fi contention bursts.
            sendBufferSize = 16 * 1024
            runCatching { trafficClass = 0xB8 }
        }
    }.getOrNull()

    private fun writePid() {
        runCatching { File(PID_FILE).writeText(Process.myPid().toString()) }
    }

    @SuppressLint("PrivateApi")
    private fun obtainShellContext(): Context? {
        return runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val systemMain = atClass.getMethod("systemMain").invoke(null)
            val sysCtx = atClass.getMethod("getSystemContext").invoke(systemMain) as Context
            val pkgCtx = runCatching { sysCtx.createPackageContext("com.android.shell", 0) }.getOrDefault(sysCtx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                wrapShellContextApi31(pkgCtx)
            } else {
                object : ContextWrapper(pkgCtx) {
                    override fun getPackageName(): String = "com.android.shell"
                    override fun getOpPackageName(): String = "com.android.shell"
                }
            }
        }.onFailure { e ->
            println("[BtRelayShell] ActivityThread.systemMain failed: ${e.message}")
        }.getOrNull()
    }

    @TargetApi(Build.VERSION_CODES.S)
    private fun wrapShellContextApi31(pkgCtx: Context): Context {
        return object : ContextWrapper(pkgCtx) {
            override fun getPackageName(): String = "com.android.shell"
            override fun getOpPackageName(): String = "com.android.shell"
            override fun getAttributionSource(): AttributionSource {
                return AttributionSource.Builder(Process.myUid())
                    .setPackageName("com.android.shell")
                    .build()
            }
        }
    }

    private data class CaptureHandle(
        val record: AudioRecord,
        val audioPolicy: Any?,
        val label: String
    )

    @SuppressLint("MissingPermission", "PrivateApi")
    private fun openInternalCapture(
        context: Context,
        am: AudioManager?,
        keepSpeaker: Boolean
    ): CaptureHandle? {
        // Direct REMOTE_SUBMIX AudioRecord with explicit com.android.shell AttributionSource.
        return runCatching {
            val minBuf = AudioRecord.getMinBufferSize(
                CAPTURE_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = ((28 * CAPTURE_SAMPLE_RATE * FRAME_BYTES) / 1000)
                .coerceAtLeast(minBuf)
                .coerceAtLeast(PAYLOAD_BYTES * 2)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(CAPTURE_SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val builder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufSize)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    AudioRecord.Builder::class.java
                        .getMethod("setContext", Context::class.java)
                        .invoke(builder, context)
                }
            }
            val rec = builder.build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                println("[BtRelayShell] REMOTE_SUBMIX init failed")
                return@runCatching null
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                rec.release()
                println("[BtRelayShell] REMOTE_SUBMIX startRecording failed")
                return@runCatching null
            }
            CaptureHandle(rec, null, "REMOTE_SUBMIX 48kHz")
        }.onFailure { e ->
            println("[BtRelayShell] REMOTE_SUBMIX failed: ${e.javaClass.simpleName}: ${e.message}")
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun unregisterAudioPolicy(am: AudioManager?, policy: Any?) {
        if (am == null || policy == null) return
        runCatching {
            val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
            AudioManager::class.java.getMethod("unregisterAudioPolicy", policyClass).invoke(am, policy)
        }
    }

    private fun runCaptureSession(
        record: AudioRecord,
        sock: DatagramSocket,
        pcmBuf: ByteArray,
        resampledBuf: ByteArray,
        txBuf: ByteArray,
        txPkt: DatagramPacket
    ) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var consecutiveErrors = 0

        while (running.get() && !paused && hasActiveTarget()) {
            val read = record.read(pcmBuf, 0, pcmBuf.size)
            if (read > 0) {
                consecutiveErrors = 0
                val aligned = read - (read % FRAME_BYTES)
                if (aligned <= 0) continue

                val isMuted = muted
                if (isMuted) {
                    pcmBuf.fill(0, 0, aligned)
                    lastRms = 0f
                } else {
                    var sumSq = 0.0
                    val frames = aligned / 4
                    var i = 0
                    while (i + 3 < aligned) {
                        val l = ((pcmBuf[i + 1].toInt() shl 8) or (pcmBuf[i].toInt() and 0xFF)).toShort().toDouble() / 32768.0
                        sumSq += l * l
                        i += 4
                    }
                    val rms = sqrt(sumSq / frames).toFloat()
                    lastRms = (lastRms * 0.7f + rms * 0.3f).coerceIn(0f, 1f)
                }

                val outRate = targetTxSampleRate.coerceIn(16_000, CAPTURE_SAMPLE_RATE)
                val wireBytes: ByteArray
                val wireLen: Int
                if (outRate < CAPTURE_SAMPLE_RATE) {
                    wireBytes = resampledBuf
                    wireLen = downsampleStereo(pcmBuf, aligned, CAPTURE_SAMPLE_RATE, outRate, resampledBuf)
                } else {
                    wireBytes = pcmBuf
                    wireLen = aligned
                }

                val s = seq.incrementAndGet()
                val scaledRate = outRate / 10
                // Only use ADPCM when explicitly enabled AND no direct receivers are attached.
                val encodeAdpcm = useAdpcm && directReceivers.isEmpty()
                txBuf[4] = ((s ushr 24) and 0xFF).toByte()
                txBuf[5] = ((s ushr 16) and 0xFF).toByte()
                txBuf[6] = ((s ushr 8) and 0xFF).toByte()
                txBuf[7] = (s and 0xFF).toByte()
                txBuf[8] = ((scaledRate ushr 8) and 0xFF).toByte()
                txBuf[9] = (scaledRate and 0xFF).toByte()
                txBuf[11] = ((if (isMuted) 1 else 0) or (if (encodeAdpcm) FLAG_ADPCM else 0)).toByte()
                val payloadLen = if (encodeAdpcm) {
                    encodeAdpcmStereo(wireBytes, wireLen, txBuf, HEADER_SIZE)
                } else {
                    System.arraycopy(wireBytes, 0, txBuf, HEADER_SIZE, wireLen)
                    wireLen
                }
                val pktLen = HEADER_SIZE + payloadLen
                var sentAny = false

                val host = manualHost ?: autoHost
                if (host != null) {
                    try {
                        txPkt.address = host.first
                        txPkt.port = host.second
                        txPkt.length = pktLen
                        sock.send(txPkt)
                        packetsOut.incrementAndGet()
                        sentAny = true
                    } catch (_: Exception) {
                    }
                }
                for (r in directReceivers.values) {
                    try {
                        txPkt.address = r.address
                        txPkt.port = r.port
                        txPkt.length = pktLen
                        sock.send(txPkt)
                        packetsOut.incrementAndGet()
                        sentAny = true
                    } catch (_: Exception) {
                    }
                }
                if (sentAny) {
                    bytesWindow.addAndGet(payloadLen.toLong())
                }
            } else if (read == 0) {
                try { Thread.sleep(5) } catch (_: InterruptedException) { break }
            } else {
                consecutiveErrors++
                println("[BtRelayShell] record.read() returned $read")
                if (consecutiveErrors >= 15) return
                try { Thread.sleep(25) } catch (_: InterruptedException) { break }
            }
        }
    }

    private fun downsampleStereo(
        src: ByteArray,
        srcLen: Int,
        srcRate: Int,
        dstRate: Int,
        out: ByteArray
    ): Int {
        val srcFrames = srcLen / 4
        if (srcFrames <= 0) return 0
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val dstFrames = (srcFrames / ratio).toInt().coerceIn(1, out.size / 4)
        var outIdx = 0
        for (i in 0 until dstFrames) {
            val startF = (i * ratio).toInt().coerceIn(0, srcFrames - 1)
            val endF = (((i + 1) * ratio).toInt()).coerceIn(startF + 1, srcFrames)
            var sumL = 0
            var sumR = 0
            var count = 0
            for (j in startF until endF) {
                val p = j * 4
                sumL += ((src[p + 1].toInt() shl 8) or (src[p].toInt() and 0xFF)).toShort().toInt()
                sumR += ((src[p + 3].toInt() shl 8) or (src[p + 2].toInt() and 0xFF)).toShort().toInt()
                count++
            }
            val avgL = (sumL / count).coerceIn(-32768, 32767)
            val avgR = (sumR / count).coerceIn(-32768, 32767)
            out[outIdx] = (avgL and 0xFF).toByte()
            out[outIdx + 1] = ((avgL ushr 8) and 0xFF).toByte()
            out[outIdx + 2] = (avgR and 0xFF).toByte()
            out[outIdx + 3] = ((avgR ushr 8) and 0xFF).toByte()
            outIdx += 4
        }
        return outIdx
    }

    private fun startControlThread() {
        Thread({
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DEFAULT_CONTROL_PORT))
                }
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                while (running.get()) {
                    pkt.length = buf.size
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
                    if (msg.startsWith("BTRJ|")) {
                        val parts = msg.split("|")
                        if (parts.size >= 4) {
                            val id = parts[1].trim()
                            val port = parts[3].toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_STREAM_PORT
                            val addr = pkt.address ?: continue
                            if (id.isNotEmpty()) {
                                directReceivers[id] = DirectReceiver(id, addr, port, System.currentTimeMillis())
                            }
                        }
                    } else if (msg.startsWith("BTRL|")) {
                        val id = msg.removePrefix("BTRL|").trim()
                        if (id.isNotEmpty()) directReceivers.remove(id)
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { sock?.close() }
            }
        }, "BtRelayShellCtrl").apply { isDaemon = true; start() }
    }

    /**
     * Dedicated Host-to-Projector remote control channel (UDP :5008) so the Host phone
     * controls streaming vs projector speaker, mute, and capture sample rate live.
     */
    private fun startProjectorRemoteControlThread() {
        Thread({
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PROJECTOR_CTRL_PORT))
                }
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                while (running.get()) {
                    pkt.length = buf.size
                    sock.receive(pkt)
                    val msg = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
                    if (!msg.startsWith("BTPC|")) continue
                    val parts = msg.split("|")
                    val cmd = parts.getOrNull(1)?.uppercase().orEmpty()
                    when (cmd) {
                        "PAUSE" -> {
                            paused = true
                            println("[BtRelayShell] Host paused stream -> Projector speaker active")
                        }
                        "RESUME" -> {
                            paused = false
                            println("[BtRelayShell] Host resumed stream -> REMOTE_SUBMIX active")
                        }
                        "MUTE" -> {
                            muted = parts.getOrNull(2) == "1"
                            println("[BtRelayShell] Host set mute=$muted")
                        }
                        "ADPCM" -> {
                            useAdpcm = parts.getOrNull(2) != "0"
                            println("[BtRelayShell] Host set ADPCM=$useAdpcm")
                        }
                        "RATE" -> {
                            val reqRate = parts.getOrNull(2)?.toIntOrNull()
                            if (reqRate != null && reqRate in intArrayOf(16_000, 24_000, 32_000, 48_000)) {
                                targetTxSampleRate = reqRate
                                println("[BtRelayShell] Host set TX sampleRate=$reqRate")
                            }
                        }
                    }
                    val reply = buildStatusPayload().toByteArray(StandardCharsets.UTF_8)
                    val sender = pkt.address ?: continue
                    runCatching { sock.send(DatagramPacket(reply, reply.size, sender, pkt.port)) }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { sock?.close() }
            }
        }, "BtRelayShellRemote").apply { isDaemon = true; start() }
    }

    private fun buildStatusPayload(): String {
        val pFlag = if (paused) 1 else 0
        val mFlag = if (muted) 1 else 0
        val rmsStr = "%.3f".format(lastRms)
        val safeMode = activeModeLabel.replace("|", " ")
        return "BTPS|$pFlag|$mFlag|$targetTxSampleRate|$lastKbps|$rmsStr|${packetsOut.get()}|$safeMode"
    }

    private fun startHostDiscoveryThread(tx: DatagramSocket) {
        val probe = "BTRP".toByteArray(StandardCharsets.UTF_8)
        Thread({
            var sock: MulticastSocket? = null
            try {
                sock = MulticastSocket(null).apply {
                    reuseAddress = true
                    soTimeout = 1500
                    bind(InetSocketAddress(DEFAULT_DISCOVERY_PORT))
                }
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                var lastProbeMs = 0L
                while (running.get()) {
                    val now = System.currentTimeMillis()
                    if (manualHost == null && autoHost == null && now - lastProbeMs >= 2000L) {
                        lastProbeMs = now
                        val candidates = linkedSetOf<String>()
                        getGatewayFromProc()?.let { candidates.add(it) }
                        runCatching {
                            val f = File(LAST_HOST_FILE)
                            if (f.exists()) f.readText().trim().takeIf { it.contains(".") }?.let { candidates.add(it) }
                        }
                        for (ip in candidates) {
                            runCatching {
                                tx.send(DatagramPacket(probe, probe.size, InetAddress.getByName(ip), DEFAULT_CONTROL_PORT))
                            }
                        }
                        for (bcast in getBroadcastAddresses()) {
                            runCatching {
                                tx.send(DatagramPacket(probe, probe.size, bcast, DEFAULT_CONTROL_PORT))
                            }
                        }
                    }
                    pkt.length = buf.size
                    try {
                        sock.receive(pkt)
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    }
                    val addr = pkt.address ?: continue
                    val ip = addr.hostAddress ?: continue
                    if (isLocalIpv4(ip)) continue
                    val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
                    val parts = text.split("|")
                    if (parts.size < 5 || parts[0] != "BTRD") continue
                    if (parts[4].trim().equals("Projector", ignoreCase = true)) continue
                    val prevIp = autoHost?.first?.hostAddress
                    autoHost = addr to DEFAULT_HOST_IN_PORT
                    autoHostName = parts[1].ifBlank { "BtRelay Host" }
                    autoHostLastSeenMs = System.currentTimeMillis()
                    if (prevIp != ip) {
                        println("[BtRelayShell] Auto-connected Host: $autoHostName ($ip:5004)")
                        runCatching { File(LAST_HOST_FILE).writeText(ip) }
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { sock?.close() }
            }
        }, "BtRelayShellHostDisc").apply { isDaemon = true; start() }
    }

    private fun startBeaconThread(tx: DatagramSocket) {
        val name = "${Build.MANUFACTURER} ${Build.MODEL}".trim().replace("|", " ").take(32).ifBlank { "Projector" }
        val beacon = "BTRD|$name|$DEFAULT_STREAM_PORT|$DEFAULT_CONTROL_PORT|Projector|2.0"
            .toByteArray(StandardCharsets.UTF_8)
        Thread({
            while (running.get()) {
                for (bcast in getBroadcastAddresses()) {
                    runCatching { tx.send(DatagramPacket(beacon, beacon.size, bcast, DEFAULT_DISCOVERY_PORT)) }
                }
                val now = System.currentTimeMillis()
                directReceivers.entries.removeIf { now - it.value.lastSeenMs > 8_000L }
                if (autoHost != null && now - autoHostLastSeenMs > 8_000L) {
                    println("[BtRelayShell] Host beacon timed out — re-scanning Wi-Fi")
                    autoHost = null
                    autoHostName = null
                }
                try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
            }
        }, "BtRelayShellBeacon").apply { isDaemon = true; start() }
    }

    private fun startStatsThread() {
        Thread({
            var lastTs = System.currentTimeMillis()
            while (running.get()) {
                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                val now = System.currentTimeMillis()
                val dt = ((now - lastTs).coerceAtLeast(1L)) / 1000.0
                lastTs = now
                val kbps = ((bytesWindow.getAndSet(0L) * 8.0) / 1000.0 / dt).toInt()
                lastKbps = kbps
                val host = manualHost ?: autoHost
                val targetDesc = if (host != null) {
                    "host=${autoHostName ?: host.first.hostAddress} (${host.first.hostAddress}:${host.second})"
                } else {
                    "host=searching"
                }
                val rateLabel = "${targetTxSampleRate / 1000}k${if (useAdpcm) " ADPCM" else " PCM"}"
                val statePrefix = if (!paused && hasActiveTarget()) "LIVE" else if (paused) "PAUSED" else "STANDBY"
                val line = "$statePrefix [$activeModeLabel tx=$rateLabel] $targetDesc | directRx=${directReceivers.size} | kbps=$kbps | rms=${"%.3f".format(lastRms)} | tx=${packetsOut.get()}"
                println("[BtRelayShell] $line")
                writeStatus(line)
            }
        }, "BtRelayShellStats").apply { isDaemon = true; start() }
    }

    private fun writeStatus(text: String) {
        runCatching { File(STATUS_FILE).writeText(text) }
    }

    private fun encodeAdpcmStereo(pcm: ByteArray, pcmLen: Int, out: ByteArray, outOffset: Int): Int {
        val frames = pcmLen / 4
        if (frames <= 0 || outOffset + 6 + frames > out.size) return 0
        var predL = ((pcm[1].toInt() shl 8) or (pcm[0].toInt() and 0xFF)).toShort().toInt()
        var predR = ((pcm[3].toInt() shl 8) or (pcm[2].toInt() and 0xFF)).toShort().toInt()
        var idxL = adpcmState[0].coerceIn(0, 88)
        var idxR = adpcmState[1].coerceIn(0, 88)
        out[outOffset] = (predL and 0xFF).toByte()
        out[outOffset + 1] = ((predL ushr 8) and 0xFF).toByte()
        out[outOffset + 2] = (predR and 0xFF).toByte()
        out[outOffset + 3] = ((predR ushr 8) and 0xFF).toByte()
        out[outOffset + 4] = idxL.toByte()
        out[outOffset + 5] = idxR.toByte()
        var inPos = 0
        var outPos = outOffset + 6
        for (i in 0 until frames) {
            val sL = ((pcm[inPos + 1].toInt() shl 8) or (pcm[inPos].toInt() and 0xFF)).toShort().toInt()
            val sR = ((pcm[inPos + 3].toInt() shl 8) or (pcm[inPos + 2].toInt() and 0xFF)).toShort().toInt()
            inPos += 4

            var dL = sL - predL
            var cL = 0
            if (dL < 0) { cL = 8; dL = -dL }
            val stepL = ADPCM_STEP_TABLE[idxL]
            var vpL = stepL ushr 3
            if (dL >= stepL) { cL = cL or 4; dL -= stepL; vpL += stepL }
            if (dL >= stepL ushr 1) { cL = cL or 2; dL -= stepL ushr 1; vpL += stepL ushr 1 }
            if (dL >= stepL ushr 2) { cL = cL or 1; vpL += stepL ushr 2 }
            predL = (if ((cL and 8) != 0) predL - vpL else predL + vpL).coerceIn(-32768, 32767)
            idxL = (idxL + ADPCM_INDEX_TABLE[cL]).coerceIn(0, 88)

            var dR = sR - predR
            var cR = 0
            if (dR < 0) { cR = 8; dR = -dR }
            val stepR = ADPCM_STEP_TABLE[idxR]
            var vpR = stepR ushr 3
            if (dR >= stepR) { cR = cR or 4; dR -= stepR; vpR += stepR }
            if (dR >= stepR ushr 1) { cR = cR or 2; dR -= stepR ushr 1; vpR += stepR ushr 1 }
            if (dR >= stepR ushr 2) { cR = cR or 1; vpR += stepR ushr 2 }
            predR = (if ((cR and 8) != 0) predR - vpR else predR + vpR).coerceIn(-32768, 32767)
            idxR = (idxR + ADPCM_INDEX_TABLE[cR]).coerceIn(0, 88)

            out[outPos++] = (cL or (cR shl 4)).toByte()
        }
        adpcmState[0] = idxL
        adpcmState[1] = idxR
        return 6 + frames
    }

    private fun parseHost(raw: String): Pair<InetAddress, Int>? = runCatching {
        val t = raw.trim()
        val colon = t.lastIndexOf(':')
        if (colon > 0 && t.indexOf(':') == colon) {
            val h = t.substring(0, colon)
            val p = t.substring(colon + 1).toInt()
            InetAddress.getByName(h) to p
        } else {
            InetAddress.getByName(t) to DEFAULT_HOST_IN_PORT
        }
    }.getOrNull()

    private fun getGatewayFromProc(): String? {
        return runCatching {
            val lines = File("/proc/net/route").readLines().drop(1)
            for (line in lines) {
                val cols = line.trim().split(Regex("\\s+"))
                if (cols.size >= 3 && cols[1] == "00000000" && cols[2] != "00000000") {
                    val hex = cols[2]
                    val b1 = hex.substring(6, 8).toInt(16)
                    val b2 = hex.substring(4, 6).toInt(16)
                    val b3 = hex.substring(2, 4).toInt(16)
                    val b4 = hex.substring(0, 2).toInt(16)
                    return@runCatching "$b1.$b2.$b3.$b4"
                }
            }
            null
        }.getOrNull()
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val map = LinkedHashMap<String, InetAddress>()
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val b = ia.broadcast
                    if (b is Inet4Address) b.hostAddress?.let { map[it] = b }
                }
            }
        }
        runCatching { map.putIfAbsent("255.255.255.255", InetAddress.getByName("255.255.255.255")) }
        return map.values.toList()
    }

    private fun isLocalIpv4(ip: String): Boolean {
        return runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()) {
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && addr.hostAddress == ip) return true
                }
            }
            false
        }.getOrDefault(false)
    }
}

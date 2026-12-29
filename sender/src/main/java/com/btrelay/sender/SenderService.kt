package com.btrelay.sender

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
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
import kotlin.math.sin

/**
 * Ultra-lightweight headless Android TV / projector audio sender compatible with BtRelay.
 * Zero Compose/AndroidX/Bluetooth overhead to survive low-RAM projector firmware.
 *
 * Wire protocol:
 *  - Auto-discovers a BtRelay Host phone via BTRD beacons on UDP :5007 (skips other "Projector" beacons)
 *    and immediately pushes full stereo BTR1 audio directly to <HOST_IP>:5004 so the Host can split it
 *    into Virtual 5.1 / 7.1 for all receiver devices.
 *  - Broadcasts BTRD beacons on UDP :5007 so BtRelay Receiver phones can also join directly.
 *  - Accepts BTRJ / BTRL join/leave messages on UDP :5006.
 *  - Sends low-latency Unicast BTR1 48 kHz 16-bit stereo PCM to joined receivers on UDP :5005.
 */
class SenderService : Service() {

    data class Snapshot(
        val running: Boolean = false,
        val status: String = "Idle",
        val localIp: String = "-",
        val targetInfo: String = "Auto-detecting BtRelay Host...",
        val hostName: String? = null,
        val receivers: Int = 0,
        val kbps: Int = 0,
        val packetsOut: Long = 0L
    )

    private class ReceiverEntry(
        val id: String,
        val address: InetAddress,
        val port: Int,
        @Volatile var lastSeenMs: Long
    )

    companion object {
        const val CHANNEL_ID = "btrelay_sender_channel"
        const val NOTIF_ID = 2001
        const val ACTION_START = "com.btrelay.sender.START"
        const val ACTION_START_SUBMIX = "com.btrelay.sender.START_SUBMIX"
        const val ACTION_START_MIC = "com.btrelay.sender.START_MIC"
        const val ACTION_START_TONE = "com.btrelay.sender.START_TONE"
        const val ACTION_STOP = "com.btrelay.sender.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "result_data"
        const val EXTRA_TARGET = "target_host"
        const val PREFS_NAME = "btrelay_sender_prefs"
        const val PREF_LAST_HOST_IP = "last_host_ip"
        const val PREF_LAST_MODE = "last_capture_mode"
        private const val MODE_NONE = "none"
        private const val MODE_SUBMIX = "submix"
        private const val MODE_MIC = "mic"
        private const val MODE_TONE = "tone"

        private const val SAMPLE_RATE = 48_000
        private const val CHANNELS = 2
        private const val FRAME_BYTES = 4
        // 340 stereo frames = 1360 B (+12 B header = 1372 B): fits inside 1500 B MTU with zero
        // fragmentation while cutting Wi-Fi packet rate by ~25% for multi-device streaming.
        private const val PAYLOAD_BYTES = 340 * FRAME_BYTES // 1360 B (~7.08 ms)
        private const val HEADER_SIZE = 12
        private const val DEFAULT_HOST_IN_PORT = 5004
        private const val DEFAULT_STREAM_PORT = 5005
        private const val DEFAULT_CONTROL_PORT = 5006
        private const val DEFAULT_DISCOVERY_PORT = 5007

        @Volatile
        var snapshot: Snapshot = Snapshot()
            private set

        @Volatile
        var listener: ((Snapshot) -> Unit)? = null

        fun getLocalIpv4(): String {
            return runCatching {
                val nis = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                val candidates = mutableListOf<Pair<Int, String>>()
                for (ni in nis) {
                    if (!ni.isUp || ni.isLoopback) continue
                    val prio = when {
                        ni.name.startsWith("wlan") -> 0
                        ni.name.startsWith("eth") -> 1
                        ni.name.startsWith("ap") || ni.name.startsWith("swlan") -> 2
                        else -> 4
                    }
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            addr.hostAddress?.let { candidates.add(prio to it) }
                        }
                    }
                }
                candidates.minByOrNull { it.first }?.second ?: "No Wi-Fi IP"
            }.getOrDefault("No Wi-Fi IP")
        }

        private fun getBroadcastAddresses(): List<InetAddress> {
            val map = LinkedHashMap<String, InetAddress>()
            runCatching {
                val nis = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                for (ni in nis) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ia in ni.interfaceAddresses) {
                        val b = ia.broadcast
                        if (b is Inet4Address) {
                            b.hostAddress?.let { map[it] = b }
                        }
                    }
                }
            }
            runCatching {
                map.putIfAbsent("255.255.255.255", InetAddress.getByName("255.255.255.255"))
            }
            return map.values.toList()
        }

        private fun getGatewayIpv4(context: Context): String? {
            return runCatching {
                val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val gw = wm?.dhcpInfo?.gateway ?: 0
                if (gw == 0) return@runCatching null
                val b1 = gw and 0xFF
                val b2 = (gw ushr 8) and 0xFF
                val b3 = (gw ushr 16) and 0xFF
                val b4 = (gw ushr 24) and 0xFF
                "$b1.$b2.$b3.$b4"
            }.getOrNull()
        }

        private fun isLocalIpv4(ip: String): Boolean {
            return runCatching {
                val nis = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                for (ni in nis) {
                    for (addr in ni.inetAddresses) {
                        if (addr is Inet4Address && addr.hostAddress == ip) return true
                    }
                }
                false
            }.getOrDefault(false)
        }

        private fun parseTarget(raw: String): Pair<String, Int>? {
            val t = raw.trim()
            if (t.isEmpty()) return null
            val colon = t.lastIndexOf(':')
            if (colon > 0 && t.indexOf(':') == colon) {
                val host = t.substring(0, colon).trim()
                val port = t.substring(colon + 1).trim().toIntOrNull()
                if (host.isNotEmpty() && port != null && port in 1024..65535) {
                    return host to port
                }
            }
            return t to DEFAULT_HOST_IN_PORT
        }

        private fun emit(s: Snapshot) {
            snapshot = s
            listener?.invoke(s)
        }
    }

    private val running = AtomicBoolean(false)
    private val seq = AtomicInteger(0)
    private val packetsOut = AtomicLong(0L)
    private val bytesWindow = AtomicLong(0L)
    private val receivers = ConcurrentHashMap<String, ReceiverEntry>()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var audioRecord: AudioRecord? = null

    @Volatile private var txSocket: DatagramSocket? = null
    @Volatile private var controlSocket: DatagramSocket? = null
    @Volatile private var hostDiscoverySocket: MulticastSocket? = null
    @Volatile private var directTarget: Pair<InetAddress, Int>? = null
    @Volatile private var discoveredHostTarget: Pair<InetAddress, Int>? = null
    @Volatile private var discoveredHostName: String? = null
    @Volatile private var discoveredHostLastSeenMs: Long = 0L
    @Volatile private var statusText: String = "Idle"

    private var captureThread: Thread? = null
    private var controlThread: Thread? = null
    private var hostDiscoveryThread: Thread? = null
    private var beaconThread: Thread? = null
    private var statsThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        val channel = NotificationChannel(
            CHANNEL_ID,
            "BtRelay Projector Sender",
            NotificationManager.IMPORTANCE_LOW
        ).apply { setShowBadge(false) }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun saveMode(mode: String) {
        runCatching {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_LAST_MODE, mode)
                .apply()
        }
    }

    private fun getSavedMode(): String =
        runCatching {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_LAST_MODE, MODE_NONE) ?: MODE_NONE
        }.getOrDefault(MODE_NONE)

    private fun startFgsSafe(text: String, preferredType: Int) {
        runCatching {
            startForeground(NOTIF_ID, buildNotification(text), preferredType)
        }.onFailure {
            runCatching {
                startForeground(NOTIF_ID, buildNotification(text), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            }.onFailure {
                runCatching { startForeground(NOTIF_ID, buildNotification(text)) }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // If Android's low-memory killer restarts the service while VLC was running,
        // auto-resume the last non-MediaProjection mode cleanly.
        if (intent == null) {
            val savedMode = getSavedMode()
            val savedTarget = runCatching {
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .getString(PREF_LAST_HOST_IP, "").orEmpty()
            }.getOrDefault("")
            return when (savedMode) {
                MODE_SUBMIX -> {
                    startAudioRecordMode(savedTarget, allowMicFallback = false)
                    START_STICKY
                }
                MODE_MIC -> {
                    startAudioRecordMode(savedTarget, allowMicFallback = true)
                    START_STICKY
                }
                MODE_TONE -> {
                    startToneMode(savedTarget)
                    START_STICKY
                }
                else -> START_NOT_STICKY
            }
        }

        if (intent.action == ACTION_STOP) {
            saveMode(MODE_NONE)
            stopStreaming("Stopped")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent.action == ACTION_START_SUBMIX) {
            val rawTarget = intent.getStringExtra(EXTRA_TARGET).orEmpty()
            return startAudioRecordMode(rawTarget, allowMicFallback = false)
        }

        if (intent.action == ACTION_START_MIC) {
            val rawTarget = intent.getStringExtra(EXTRA_TARGET).orEmpty()
            return startAudioRecordMode(rawTarget, allowMicFallback = true)
        }

        if (intent.action == ACTION_START_TONE) {
            val rawTarget = intent.getStringExtra(EXTRA_TARGET).orEmpty()
            return startToneMode(rawTarget)
        }

        if (intent.action != ACTION_START) {
            return START_NOT_STICKY
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DATA)
        }
        val rawTarget = intent.getStringExtra(EXTRA_TARGET).orEmpty()

        stopStreaming("Starting...")
        acquireLocks()
        val notif = buildNotification("Starting projector audio sender...")
        try {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (e: SecurityException) {
            updateStatusAndEmit("Failed to start foreground projection: ${e.message}", false)
            releaseLocks()
            stopSelf()
            return START_NOT_STICKY
        }

        if (data == null) {
            updateStatusAndEmit("Missing capture permission token.", false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            releaseLocks()
            stopSelf()
            return START_NOT_STICKY
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val projection = runCatching { mpm?.getMediaProjection(resultCode, data) }.getOrNull()
        if (projection == null) {
            updateStatusAndEmit("Could not obtain MediaProjection.", false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            releaseLocks()
            stopSelf()
            return START_NOT_STICKY
        }

        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            runCatching { projection.stop() }
            updateStatusAndEmit("RECORD_AUDIO permission required.", false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            releaseLocks()
            stopSelf()
            return START_NOT_STICKY
        }

        mediaProjection = projection
        running.set(true)
        packetsOut.set(0L)
        bytesWindow.set(0L)
        seq.set(0)
        receivers.clear()

        val cb = object : MediaProjection.Callback() {
            override fun onStop() {
                if (running.get() && mediaProjection === projection) {
                    stopStreaming("Stopped by system (screen off or revoked)")
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        projectionCallback = cb
        runCatching {
            projection.registerCallback(cb, Handler(Looper.getMainLooper()))
        }.onFailure { e ->
            stopStreaming("Callback error: ${e.message}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        startNetworkAndLoop(rawTarget, projection = projection, mode = "projection")
        return START_STICKY
    }

    private fun startToneMode(rawTarget: String): Int {
        stopStreaming("Starting test tone...")
        saveMode(MODE_TONE)
        acquireLocks()
        startFgsSafe("Sending Wi-Fi test tone...", ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        running.set(true)
        packetsOut.set(0L)
        bytesWindow.set(0L)
        seq.set(0)
        receivers.clear()
        startNetworkAndLoop(rawTarget, projection = null, mode = MODE_TONE)
        return START_STICKY
    }

    private fun startAudioRecordMode(rawTarget: String, allowMicFallback: Boolean): Int {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            updateStatusAndEmit("RECORD_AUDIO permission required.", false)
            stopSelf()
            return START_NOT_STICKY
        }
        stopStreaming(if (allowMicFallback) "Starting mic fallback..." else "Probing internal submix/loopback...")
        saveMode(if (allowMicFallback) MODE_MIC else MODE_SUBMIX)
        acquireLocks()
        startFgsSafe(
            if (allowMicFallback) "Streaming via mic fallback..." else "Streaming projector internal audio...",
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            }
        )
        running.set(true)
        packetsOut.set(0L)
        bytesWindow.set(0L)
        seq.set(0)
        receivers.clear()
        startNetworkAndLoop(rawTarget, projection = null, mode = if (allowMicFallback) MODE_MIC else MODE_SUBMIX)
        return START_STICKY
    }

    private fun startNetworkAndLoop(rawTarget: String, projection: MediaProjection?, mode: String) {
        val parsedTarget = parseTarget(rawTarget)
        val targetThread = Thread({
            directTarget = parsedTarget?.let { (host, port) ->
                runCatching { InetAddress.getByName(host) to port }.getOrNull()
            }
            if (parsedTarget != null && directTarget == null) {
                statusText = "Invalid target IP '${parsedTarget.first}' — auto-detecting Host"
            } else if (parsedTarget != null && directTarget != null) {
                runCatching {
                    getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putString(PREF_LAST_HOST_IP, parsedTarget.first)
                        .apply()
                }
            }

            txSocket = runCatching {
                DatagramSocket().apply {
                    broadcast = true
                    sendBufferSize = 32 * 1024
                    runCatching { trafficClass = 0xB8 }
                }
            }.getOrNull()

            if (!running.get() || txSocket == null) {
                stopStreaming("Unable to open UDP socket.")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return@Thread
            }

            startControlThread()
            startHostDiscoveryThread()
            startBeaconThread()
            startStatsThread()
            when (mode) {
                MODE_TONE -> runTestToneLoop()
                MODE_SUBMIX -> runAudioRecordLoop(allowMicFallback = false)
                MODE_MIC -> runAudioRecordLoop(allowMicFallback = true)
                else -> {
                    if (projection != null) runCaptureLoop(projection)
                    else runAudioRecordLoop(allowMicFallback = false)
                }
            }
        }, "BtRelaySenderCapture")
        captureThread = targetThread
        targetThread.start()
    }

    private fun runTestToneLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        statusText = "LIVE (Test Tone 440/554 Hz)"
        updateNotification(statusText)
        val frames = PAYLOAD_BYTES / FRAME_BYTES
        val pcmBuf = ByteArray(PAYLOAD_BYTES)
        val txBuf = ByteArray(HEADER_SIZE + PAYLOAD_BYTES)
        txBuf[0] = 'B'.code.toByte()
        txBuf[1] = 'T'.code.toByte()
        txBuf[2] = 'R'.code.toByte()
        txBuf[3] = '1'.code.toByte()
        val scaledRate = SAMPLE_RATE / 10
        txBuf[8] = ((scaledRate ushr 8) and 0xFF).toByte()
        txBuf[9] = (scaledRate and 0xFF).toByte()
        txBuf[10] = CHANNELS.toByte()
        txBuf[11] = 0
        val txPkt = DatagramPacket(txBuf, 0)

        var sampleOffset = 0L
        val packetNs = (frames * 1_000_000_000L) / SAMPLE_RATE
        var nextTickNs = System.nanoTime()
        val twoPi = Math.PI * 2.0

        while (running.get()) {
            var idx = 0
            for (i in 0 until frames) {
                val t = sampleOffset.toDouble() / SAMPLE_RATE.toDouble()
                val env = 0.25 + 0.15 * sin(twoPi * 0.5 * t)
                val sL = (sin(twoPi * 440.0 * t) * env * 22000.0).toInt().coerceIn(-32768, 32767)
                val sR = (sin(twoPi * 554.37 * t) * env * 22000.0).toInt().coerceIn(-32768, 32767)
                pcmBuf[idx] = (sL and 0xFF).toByte()
                pcmBuf[idx + 1] = ((sL ushr 8) and 0xFF).toByte()
                pcmBuf[idx + 2] = (sR and 0xFF).toByte()
                pcmBuf[idx + 3] = ((sR ushr 8) and 0xFF).toByte()
                idx += 4
                sampleOffset++
            }
            val s = seq.incrementAndGet()
            txBuf[4] = ((s ushr 24) and 0xFF).toByte()
            txBuf[5] = ((s ushr 16) and 0xFF).toByte()
            txBuf[6] = ((s ushr 8) and 0xFF).toByte()
            txBuf[7] = (s and 0xFF).toByte()
            System.arraycopy(pcmBuf, 0, txBuf, HEADER_SIZE, PAYLOAD_BYTES)
            val pktLen = HEADER_SIZE + PAYLOAD_BYTES
            val sock = txSocket ?: break
            bytesWindow.addAndGet(PAYLOAD_BYTES.toLong())

            val primaryHost = directTarget ?: discoveredHostTarget
            primaryHost?.let { (addr, port) ->
                try {
                    txPkt.address = addr
                    txPkt.port = port
                    txPkt.length = pktLen
                    sock.send(txPkt)
                    packetsOut.incrementAndGet()
                } catch (_: Exception) {}
            }
            for (r in receivers.values) {
                try {
                    txPkt.address = r.address
                    txPkt.port = r.port
                    txPkt.length = pktLen
                    sock.send(txPkt)
                    packetsOut.incrementAndGet()
                } catch (_: Exception) {}
            }
            nextTickNs += packetNs
            val waitMs = (nextTickNs - System.nanoTime()) / 1_000_000L
            if (waitMs > 0) {
                try { Thread.sleep(waitMs) } catch (_: InterruptedException) { break }
            } else if (waitMs < -50) {
                nextTickNs = System.nanoTime()
            }
        }
    }

    /**
     * Dialog-free capture path for stripped Android TV/projector ROMs (like Hi3751V350/ZUI):
     * 1. Probes MediaRecorder.AudioSource.REMOTE_SUBMIX (8) — works on permissive/debug builds.
     * 2. Probes non-mic hardware loopback/line/HDMI/USB input devices via AudioManager.
     * 3. Only uses microphone if [allowMicFallback] is explicitly true.
     */
    @SuppressLint("MissingPermission")
    private fun runAudioRecordLoop(allowMicFallback: Boolean) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val errors = mutableListOf<String>()

        data class Candidate(val label: String, val audioSource: Int, val device: AudioDeviceInfo?)
        val candidates = mutableListOf<Candidate>()

        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val inputs = am?.getDevices(AudioManager.GET_DEVICES_INPUTS).orEmpty()

        if (!allowMicFallback) {
            // 1. Direct REMOTE_SUBMIX (integer 8) captures all internal media without MediaProjection.
            val submixDev = inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_REMOTE_SUBMIX }
            candidates.add(Candidate("REMOTE_SUBMIX", MediaRecorder.AudioSource.REMOTE_SUBMIX, submixDev))

            // 2. Hardware loopback / line-in / HDMI / USB capture devices exposed by projector HAL.
            inputs.filter {
                it.type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                    it.type == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
                    it.type == AudioDeviceInfo.TYPE_HDMI ||
                    it.type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                    it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }.forEach { dev ->
                candidates.add(Candidate("Input:${dev.productName ?: dev.type}", MediaRecorder.AudioSource.DEFAULT, dev))
            }
        } else {
            candidates.add(Candidate("MIC (fallback)", MediaRecorder.AudioSource.MIC, null))
            candidates.add(Candidate("DEFAULT (fallback)", MediaRecorder.AudioSource.DEFAULT, null))
        }

        var chosenRecord: AudioRecord? = null
        var chosenLabel = ""
        var chosenRate = SAMPLE_RATE
        var chosenChannels = CHANNELS

        outer@ for (cand in candidates) {
            for (rate in intArrayOf(SAMPLE_RATE, 44_100)) {
                for (ch in intArrayOf(CHANNELS, 1)) {
                    val chMask = if (ch == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
                    val minBuf = AudioRecord.getMinBufferSize(rate, chMask, AudioFormat.ENCODING_PCM_16BIT)
                    if (minBuf <= 0) continue
                    val bufSize = ((64 * rate * ch * 2) / 1000).coerceAtLeast(minBuf).coerceAtLeast(PAYLOAD_BYTES * 2)
                    val rec = try {
                        AudioRecord(cand.audioSource, rate, chMask, AudioFormat.ENCODING_PCM_16BIT, bufSize)
                    } catch (e: Exception) {
                        errors.add("${cand.label}: ${e.javaClass.simpleName}")
                        continue
                    }
                    if (rec.state != AudioRecord.STATE_INITIALIZED) {
                        rec.release()
                        errors.add("${cand.label} ${rate / 1000}k/${ch}ch: init failed")
                        continue
                    }
                    if (cand.device != null) {
                        runCatching { rec.setPreferredDevice(cand.device) }
                    }
                    val started = try {
                        rec.startRecording()
                        rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
                    } catch (e: Exception) {
                        errors.add("${cand.label}: ${e.javaClass.simpleName}")
                        false
                    }
                    if (!started) {
                        runCatching { rec.release() }
                        continue
                    }
                    chosenRecord = rec
                    chosenLabel = cand.label
                    chosenRate = rate
                    chosenChannels = ch
                    break@outer
                }
            }
        }

        val record = chosenRecord
        if (record == null) {
            val detail = errors.distinct().take(3).joinToString(" | ").ifBlank { "no internal capture source available" }
            saveMode(MODE_NONE)
            stopStreaming("Submix blocked ($detail)")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        audioRecord = record
        statusText = "LIVE ($chosenLabel • ${chosenRate / 1000} kHz)"
        updateNotification(statusText)

        val readBuf = ByteArray(if (chosenChannels == 2) PAYLOAD_BYTES else PAYLOAD_BYTES / 2)
        val stereoBuf = ByteArray(PAYLOAD_BYTES)
        val txBuf = ByteArray(HEADER_SIZE + PAYLOAD_BYTES)
        txBuf[0] = 'B'.code.toByte()
        txBuf[1] = 'T'.code.toByte()
        txBuf[2] = 'R'.code.toByte()
        txBuf[3] = '1'.code.toByte()
        val scaledRate = chosenRate / 10
        txBuf[8] = ((scaledRate ushr 8) and 0xFF).toByte()
        txBuf[9] = (scaledRate and 0xFF).toByte()
        txBuf[10] = CHANNELS.toByte()
        txBuf[11] = 0
        val txPkt = DatagramPacket(txBuf, 0)

        var consecutiveReadErrors = 0
        try {
            while (running.get()) {
                val read = record.read(readBuf, 0, readBuf.size)
                if (read > 0) {
                    consecutiveReadErrors = 0
                    val srcPcm: ByteArray
                    val aligned: Int
                    if (chosenChannels == 2) {
                        srcPcm = readBuf
                        aligned = read - (read % FRAME_BYTES)
                    } else {
                        val samples = read / 2
                        var outIdx = 0
                        for (i in 0 until samples) {
                            val lo = readBuf[i * 2]
                            val hi = readBuf[i * 2 + 1]
                            stereoBuf[outIdx] = lo
                            stereoBuf[outIdx + 1] = hi
                            stereoBuf[outIdx + 2] = lo
                            stereoBuf[outIdx + 3] = hi
                            outIdx += 4
                        }
                        srcPcm = stereoBuf
                        aligned = outIdx
                    }
                    if (aligned <= 0) continue

                    val s = seq.incrementAndGet()
                    txBuf[4] = ((s ushr 24) and 0xFF).toByte()
                    txBuf[5] = ((s ushr 16) and 0xFF).toByte()
                    txBuf[6] = ((s ushr 8) and 0xFF).toByte()
                    txBuf[7] = (s and 0xFF).toByte()
                    System.arraycopy(srcPcm, 0, txBuf, HEADER_SIZE, aligned)
                    val pktLen = HEADER_SIZE + aligned

                    val sock = txSocket ?: break
                    bytesWindow.addAndGet(aligned.toLong())

                    val primaryHost = directTarget ?: discoveredHostTarget
                    primaryHost?.let { (addr, port) ->
                        try {
                            txPkt.address = addr
                            txPkt.port = port
                            txPkt.length = pktLen
                            sock.send(txPkt)
                            packetsOut.incrementAndGet()
                        } catch (_: Exception) {
                        }
                    }

                    for (r in receivers.values) {
                        try {
                            txPkt.address = r.address
                            txPkt.port = r.port
                            txPkt.length = pktLen
                            sock.send(txPkt)
                            packetsOut.incrementAndGet()
                        } catch (_: Exception) {
                        }
                    }
                } else if (read == 0) {
                    try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                } else {
                    consecutiveReadErrors++
                    if (consecutiveReadErrors >= 15) {
                        saveMode(MODE_NONE)
                        stopStreaming("Audio read failed ($chosenLabel err=$read)")
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return
                    }
                    try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                }
            }
        } finally {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                record.release()
            }
            if (audioRecord === record) audioRecord = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop(projection: MediaProjection) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            stopStreaming("Device does not support 48 kHz stereo capture.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val bytesPerMs = (SAMPLE_RATE * FRAME_BYTES) / 1000
        val bufSize = (64 * bytesPerMs).coerceAtLeast(minBuf).coerceAtLeast(PAYLOAD_BYTES * 2)

        val record = try {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid())
                .build()
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            AudioRecord.Builder()
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufSize)
                .setAudioPlaybackCaptureConfig(cfg)
                .build()
        } catch (e: Exception) {
            stopStreaming("Capture init error: ${e.message}")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            stopStreaming("AudioRecord failed to initialize.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        audioRecord = record
        statusText = "LIVE — play media on projector"
        updateNotification(statusText)
        record.startRecording()

        val pcmBuf = ByteArray(PAYLOAD_BYTES)
        val txBuf = ByteArray(HEADER_SIZE + PAYLOAD_BYTES)
        txBuf[0] = 'B'.code.toByte()
        txBuf[1] = 'T'.code.toByte()
        txBuf[2] = 'R'.code.toByte()
        txBuf[3] = '1'.code.toByte()
        val scaledRate = SAMPLE_RATE / 10
        txBuf[8] = ((scaledRate ushr 8) and 0xFF).toByte()
        txBuf[9] = (scaledRate and 0xFF).toByte()
        txBuf[10] = CHANNELS.toByte()
        txBuf[11] = 0
        // Single reusable DatagramPacket eliminates hundreds of allocations/sec with 2+ receivers.
        val txPkt = DatagramPacket(txBuf, 0)

        try {
            while (running.get()) {
                val read = record.read(pcmBuf, 0, pcmBuf.size)
                if (read > 0) {
                    val aligned = read - (read % FRAME_BYTES)
                    if (aligned <= 0) continue
                    val s = seq.incrementAndGet()
                    txBuf[4] = ((s ushr 24) and 0xFF).toByte()
                    txBuf[5] = ((s ushr 16) and 0xFF).toByte()
                    txBuf[6] = ((s ushr 8) and 0xFF).toByte()
                    txBuf[7] = (s and 0xFF).toByte()
                    System.arraycopy(pcmBuf, 0, txBuf, HEADER_SIZE, aligned)
                    val pktLen = HEADER_SIZE + aligned

                    val sock = txSocket ?: break
                    bytesWindow.addAndGet(aligned.toLong())

                    val primaryHost = directTarget ?: discoveredHostTarget
                    primaryHost?.let { (addr, port) ->
                        try {
                            txPkt.address = addr
                            txPkt.port = port
                            txPkt.length = pktLen
                            sock.send(txPkt)
                            packetsOut.incrementAndGet()
                        } catch (_: Exception) {
                        }
                    }

                    for (r in receivers.values) {
                        try {
                            txPkt.address = r.address
                            txPkt.port = r.port
                            txPkt.length = pktLen
                            sock.send(txPkt)
                            packetsOut.incrementAndGet()
                        } catch (_: Exception) {
                        }
                    }
                } else if (read == 0) {
                    try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                } else {
                    try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                }
            }
        } finally {
            runCatching {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
                record.release()
            }
            if (audioRecord === record) audioRecord = null
        }
    }

    private fun startControlThread() {
        controlThread = Thread({
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DEFAULT_CONTROL_PORT))
                }
                controlSocket = sock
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
                                receivers[id] = ReceiverEntry(id, addr, port, System.currentTimeMillis())
                            }
                        }
                    } else if (msg.startsWith("BTRL|")) {
                        val id = msg.removePrefix("BTRL|").trim()
                        if (id.isNotEmpty()) receivers.remove(id)
                    }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { controlSocket?.close() }
                controlSocket = null
            }
        }, "BtRelaySenderCtrl").also { it.start() }
    }

    private fun startHostDiscoveryThread() {
        val probeBytes = "BTRP".toByteArray(StandardCharsets.UTF_8)
        hostDiscoveryThread = Thread({
            try {
                val sock = MulticastSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(DEFAULT_DISCOVERY_PORT))
                }
                hostDiscoverySocket = sock
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                var lastProbeMs = 0L
                sock.soTimeout = 1500
                while (running.get()) {
                    val now = System.currentTimeMillis()
                    if (discoveredHostTarget == null && directTarget == null && now - lastProbeMs >= 2000L) {
                        lastProbeMs = now
                        val tx = txSocket
                        if (tx != null) {
                            // Probe gateway (Android hotspot host), saved IP, and subnet broadcasts
                            // so Projector finds Host even when hotspot AP blocks UDP broadcasts.
                            val candidates = linkedSetOf<String>()
                            getGatewayIpv4(this@SenderService)?.let { candidates.add(it) }
                            runCatching {
                                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                    .getString(PREF_LAST_HOST_IP, null)
                                    ?.takeIf { it.isNotBlank() }
                                    ?.let { candidates.add(it) }
                            }
                            for (ip in candidates) {
                                runCatching {
                                    val addr = InetAddress.getByName(ip)
                                    tx.send(DatagramPacket(probeBytes, probeBytes.size, addr, DEFAULT_CONTROL_PORT))
                                }
                            }
                            for (bcast in getBroadcastAddresses()) {
                                runCatching {
                                    tx.send(DatagramPacket(probeBytes, probeBytes.size, bcast, DEFAULT_CONTROL_PORT))
                                }
                            }
                        }
                    }
                    pkt.length = buf.size
                    try {
                        sock.receive(pkt)
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    }
                    val senderAddr = pkt.address ?: continue
                    val ip = senderAddr.hostAddress ?: continue
                    if (isLocalIpv4(ip)) continue
                    val text = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8).trim()
                    val parts = text.split("|")
                    if (parts.size < 5 || parts[0] != "BTRD") continue
                    val inputLabel = parts[4].trim()
                    // Ignore other projector senders so projectors never loop audio to each other.
                    if (inputLabel.equals("Projector", ignoreCase = true)) continue
                    val hostName = parts[1].ifBlank { "BtRelay Host" }
                    discoveredHostTarget = senderAddr to DEFAULT_HOST_IN_PORT
                    discoveredHostName = hostName
                    discoveredHostLastSeenMs = System.currentTimeMillis()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { hostDiscoverySocket?.close() }
                hostDiscoverySocket = null
            }
        }, "BtRelaySenderHostDisc").also { it.start() }
    }

    private fun startBeaconThread() {
        val name = "${Build.MANUFACTURER} ${Build.MODEL}".trim().replace("|", " ").take(32).ifBlank { "Projector" }
        val beacon = "BTRD|$name|$DEFAULT_STREAM_PORT|$DEFAULT_CONTROL_PORT|Projector|2.0"
            .toByteArray(StandardCharsets.UTF_8)
        beaconThread = Thread({
            while (running.get()) {
                val sock = txSocket
                if (sock != null) {
                    for (bcast in getBroadcastAddresses()) {
                        try {
                            sock.send(DatagramPacket(beacon, beacon.size, bcast, DEFAULT_DISCOVERY_PORT))
                        } catch (_: Exception) {
                        }
                    }
                }
                val now = System.currentTimeMillis()
                val cutoff = now - 8_000L
                receivers.entries.removeIf { it.value.lastSeenMs < cutoff }
                if (discoveredHostTarget != null && now - discoveredHostLastSeenMs > 10_000L) {
                    discoveredHostTarget = null
                    discoveredHostName = null
                }
                try { Thread.sleep(1500) } catch (_: InterruptedException) { break }
            }
        }, "BtRelaySenderBeacon").also { it.start() }
    }

    private fun startStatsThread() {
        statsThread = Thread({
            var lastTs = System.currentTimeMillis()
            while (running.get()) {
                try { Thread.sleep(500) } catch (_: InterruptedException) { break }
                val now = System.currentTimeMillis()
                val dtSec = ((now - lastTs).coerceAtLeast(1L)) / 1000.0
                lastTs = now
                val kbps = ((bytesWindow.getAndSet(0L) * 8.0) / 1000.0 / dtSec).toInt()
                val dt = directTarget
                val autoHost = discoveredHostTarget
                val autoName = discoveredHostName
                val gwHint = getGatewayIpv4(this@SenderService)
                val targetDesc = when {
                    dt != null -> "Manual Host ${dt.first.hostAddress}:${dt.second} + ${receivers.size} direct Rx"
                    autoHost != null -> "Auto Host ${autoName ?: ""} (${autoHost.first.hostAddress}:${autoHost.second}) + ${receivers.size} direct Rx".trim()
                    gwHint != null -> "Searching for Host (Relay tab) • ${receivers.size} direct Rx • Hotspot tip: $gwHint"
                    else -> "Searching for BtRelay Host (UDP :5004) • ${receivers.size} direct Rx"
                }
                val totalTargets = receivers.size + if (dt != null || autoHost != null) 1 else 0
                emit(
                    Snapshot(
                        running = true,
                        status = statusText,
                        localIp = getLocalIpv4(),
                        targetInfo = targetDesc,
                        hostName = if (dt != null) dt.first.hostAddress else autoName,
                        receivers = totalTargets,
                        kbps = kbps,
                        packetsOut = packetsOut.get()
                    )
                )
            }
        }, "BtRelaySenderStats").also { it.start() }
    }

    private fun stopStreaming(reason: String) {
        running.set(false)
        captureThread?.interrupt()
        controlThread?.interrupt()
        hostDiscoveryThread?.interrupt()
        beaconThread?.interrupt()
        statsThread?.interrupt()
        captureThread = null
        controlThread = null
        hostDiscoveryThread = null
        beaconThread = null
        statsThread = null

        runCatching { txSocket?.close() }
        runCatching { controlSocket?.close() }
        runCatching { hostDiscoverySocket?.close() }
        txSocket = null
        controlSocket = null
        hostDiscoverySocket = null
        directTarget = null
        discoveredHostTarget = null
        discoveredHostName = null
        discoveredHostLastSeenMs = 0L

        runCatching {
            audioRecord?.let { r ->
                if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop()
                r.release()
            }
        }
        audioRecord = null

        val proj = mediaProjection
        val cb = projectionCallback
        mediaProjection = null
        projectionCallback = null
        if (proj != null) {
            if (cb != null) runCatching { proj.unregisterCallback(cb) }
            runCatching { proj.stop() }
        }
        releaseLocks()
        updateStatusAndEmit(reason, false)
    }

    private fun updateStatusAndEmit(msg: String, isRunning: Boolean) {
        statusText = msg
        emit(
            Snapshot(
                running = isRunning,
                status = msg,
                localIp = getLocalIpv4(),
                receivers = if (isRunning) receivers.size else 0,
                kbps = 0,
                packetsOut = packetsOut.get()
            )
        )
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SenderService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIcon = Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel)
        val stopAction = Notification.Action.Builder(stopIcon, "Stop", stopIntent).build()
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("BtRelay Projector Sender")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(stopAction)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, buildNotification(text))
        }
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BtRelaySender::WakeLock")
                ?.apply { acquire(6 * 60 * 60 * 1000L) }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "BtRelaySender::WifiLock")
                ?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wifiLock = null
    }

    override fun onDestroy() {
        stopStreaming("Stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

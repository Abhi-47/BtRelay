package com.btrelay.sender

import android.annotation.SuppressLint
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
 * Dialog-free, root-free internal audio capture daemon for stripped Android TV/projectors
 * (e.g. Hi3751V350 / ZUI where com.android.systemui and MediaProjection do not exist).
 *
 * Runs via `adb shell` under uid=2000 (com.android.shell), which already holds
 * android.permission.CAPTURE_AUDIO_OUTPUT and is Doze-whitelisted on Android 12.
 *
 * Usage:
 *   APK=$(pm path com.btrelay.sender | cut -d: -f2 | tr -d '\r')
 *   CLASSPATH="$APK" setsid /system/bin/app_process / com.btrelay.sender.ShellCaptureMain [host_ip] [--keep-speaker]
 */
object ShellCaptureMain {
    private const val SAMPLE_RATE = 48_000
    private const val CHANNELS = 2
    private const val FRAME_BYTES = 4
    private const val PAYLOAD_BYTES = 340 * FRAME_BYTES // 1360 B (~7.08 ms)
    private const val HEADER_SIZE = 12
    private const val DEFAULT_HOST_IN_PORT = 5004
    private const val DEFAULT_STREAM_PORT = 5005
    private const val DEFAULT_CONTROL_PORT = 5006
    private const val DEFAULT_DISCOVERY_PORT = 5007
    private const val STATUS_FILE = "/data/local/tmp/btrelay_shell_status.txt"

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

    @Volatile private var manualHost: Pair<InetAddress, Int>? = null
    @Volatile private var autoHost: Pair<InetAddress, Int>? = null
    @Volatile private var autoHostName: String? = null
    @Volatile private var autoHostLastSeenMs = 0L
    @Volatile private var activeModeLabel = "init"
    @Volatile private var lastRms = 0f

    @JvmStatic
    fun main(args: Array<String>) {
        println("[BtRelayShell] Starting v1.2.4 on ${Build.MANUFACTURER} ${Build.MODEL} (API ${Build.VERSION.SDK_INT}, uid=${Process.myUid()})")
        val keepSpeaker = args.any { it == "--keep-speaker" }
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

        val txSocket = try {
            DatagramSocket().apply {
                broadcast = true
                sendBufferSize = 32 * 1024
                runCatching { trafficClass = 0xB8 }
            }
        } catch (e: Exception) {
            println("[BtRelayShell] ERROR: UDP socket failed: ${e.message}")
            writeStatus("ERR: socket ${e.message}")
            return
        }

        val audioManager = shellContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val capture = openInternalCapture(shellContext, audioManager, keepSpeaker)
        if (capture == null) {
            println("[BtRelayShell] ERROR: No internal audio capture method succeeded.")
            writeStatus("ERR: capture failed")
            txSocket.close()
            return
        }

        val (record, policyObj, modeLabel) = capture
        activeModeLabel = modeLabel
        println("[BtRelayShell] LIVE capture started: $modeLabel")
        writeStatus("LIVE: $modeLabel")

        Runtime.getRuntime().addShutdownHook(Thread {
            running.set(false)
            runCatching { record.stop() }
            runCatching { record.release() }
            unregisterAudioPolicy(audioManager, policyObj)
            runCatching { txSocket.close() }
            writeStatus("STOPPED")
        })

        startControlThread()
        startHostDiscoveryThread(txSocket)
        startBeaconThread(txSocket)
        startStatsThread()

        try {
            runStreamingLoop(record, txSocket)
        } finally {
            running.set(false)
            runCatching { record.stop() }
            runCatching { record.release() }
            unregisterAudioPolicy(audioManager, policyObj)
            runCatching { txSocket.close() }
            writeStatus("STOPPED")
            println("[BtRelayShell] Exited cleanly.")
        }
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

    @android.annotation.TargetApi(Build.VERSION_CODES.S)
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

    /**
     * Tries:
     *  1. Hidden AudioPolicy loopback mix (captures all playback apps incl. VLC/AAudio).
     *     With keepSpeaker=true uses ROUTE_FLAG_LOOP_BACK_RENDER (3), else ROUTE_FLAG_LOOP_BACK (1).
     *  2. Direct AudioRecord(REMOTE_SUBMIX, 48 kHz, stereo).
     */
    @SuppressLint("MissingPermission", "PrivateApi")
    private fun openInternalCapture(
        context: Context,
        am: AudioManager?,
        keepSpeaker: Boolean
    ): CaptureHandle? {
        if (am != null) {
            // AudioMix.ROUTE_FLAG_RENDER = 1, ROUTE_FLAG_LOOP_BACK = 2, LOOP_BACK_RENDER = 3.
            val flagsOrder = if (keepSpeaker) intArrayOf(3, 2) else intArrayOf(2, 3)
            for (routeFlag in flagsOrder) {
                try {
                    val ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule\$Builder")
                    val ruleBuilder = ruleBuilderClass.getConstructor().newInstance()
                    val addRuleMethod = ruleBuilderClass.getMethod(
                        "addRule",
                        AudioAttributes::class.java,
                        Int::class.javaPrimitiveType
                    )
                    val ruleMatch = 0x1 // RULE_MATCH_ATTRIBUTE_USAGE
                    for (usage in intArrayOf(
                        AudioAttributes.USAGE_MEDIA,
                        AudioAttributes.USAGE_GAME,
                        AudioAttributes.USAGE_UNKNOWN
                    )) {
                        val attr = AudioAttributes.Builder().setUsage(usage).build()
                        addRuleMethod.invoke(ruleBuilder, attr, ruleMatch)
                    }
                    val rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder)

                    val mixFormat = AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()

                    val mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix\$Builder")
                    val ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule")
                    val mixBuilder = mixBuilderClass.getConstructor(ruleClass).newInstance(rule)
                    mixBuilderClass.getMethod("setFormat", AudioFormat::class.java).invoke(mixBuilder, mixFormat)
                    mixBuilderClass.getMethod("setRouteFlags", Int::class.javaPrimitiveType).invoke(mixBuilder, routeFlag)
                    val mix = mixBuilderClass.getMethod("build").invoke(mixBuilder)

                    val policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy\$Builder")
                    val policyBuilder = policyBuilderClass.getConstructor(Context::class.java).newInstance(context)
                    val mixClass = Class.forName("android.media.audiopolicy.AudioMix")
                    policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix)
                    val policy = policyBuilderClass.getMethod("build").invoke(policyBuilder)

                    val policyClass = Class.forName("android.media.audiopolicy.AudioPolicy")
                    val regResult = AudioManager::class.java
                        .getMethod("registerAudioPolicy", policyClass)
                        .invoke(am, policy) as Int
                    println("[BtRelayShell] registerAudioPolicy(flag=$routeFlag) -> $regResult")
                    if (regResult != 0) continue

                    val rec = policyClass.getMethod("createAudioRecordSink", mixClass)
                        .invoke(policy, mix) as? AudioRecord
                    if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                        rec.startRecording()
                        if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            val modeTag = if (routeFlag == 3) "AudioPolicy LOOPBACK+RENDER" else "AudioPolicy LOOPBACK"
                            return CaptureHandle(rec, policy, "$modeTag 48kHz")
                        }
                        runCatching { rec.release() }
                    }
                    unregisterAudioPolicy(am, policy)
                } catch (e: Exception) {
                    val cause = e.cause ?: e
                    println("[BtRelayShell] AudioPolicy(flag=$routeFlag) failed: ${cause.javaClass.simpleName}: ${cause.message}")
                }
            }
        }

        // Fallback: direct REMOTE_SUBMIX AudioRecord with explicit com.android.shell Context
        // (required on API 31+ so AttributionSource matches uid=2000 instead of "android").
        return runCatching {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = ((64 * SAMPLE_RATE * FRAME_BYTES) / 1000)
                .coerceAtLeast(minBuf)
                .coerceAtLeast(PAYLOAD_BYTES * 2)
            val fmt = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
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
                }.onFailure {
                    println("[BtRelayShell] setContext failed: ${it.message}")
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

    private fun runStreamingLoop(record: AudioRecord, sock: DatagramSocket) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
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

        while (running.get()) {
            val read = record.read(pcmBuf, 0, pcmBuf.size)
            if (read > 0) {
                val aligned = read - (read % FRAME_BYTES)
                if (aligned <= 0) continue

                // Track RMS for diagnostics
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

                val s = seq.incrementAndGet()
                txBuf[4] = ((s ushr 24) and 0xFF).toByte()
                txBuf[5] = ((s ushr 16) and 0xFF).toByte()
                txBuf[6] = ((s ushr 8) and 0xFF).toByte()
                txBuf[7] = (s and 0xFF).toByte()
                System.arraycopy(pcmBuf, 0, txBuf, HEADER_SIZE, aligned)
                val pktLen = HEADER_SIZE + aligned
                bytesWindow.addAndGet(aligned.toLong())

                val host = manualHost ?: autoHost
                if (host != null) {
                    try {
                        txPkt.address = host.first
                        txPkt.port = host.second
                        txPkt.length = pktLen
                        sock.send(txPkt)
                        packetsOut.incrementAndGet()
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
                    } catch (_: Exception) {
                    }
                }
            } else if (read == 0) {
                try { Thread.sleep(5) } catch (_: InterruptedException) { break }
            } else {
                println("[BtRelayShell] record.read() returned $read")
                try { Thread.sleep(20) } catch (_: InterruptedException) { break }
            }
        }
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
                        getGatewayFromProc()?.let { gw ->
                            runCatching {
                                tx.send(DatagramPacket(probe, probe.size, InetAddress.getByName(gw), DEFAULT_CONTROL_PORT))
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
                    autoHost = addr to DEFAULT_HOST_IN_PORT
                    autoHostName = parts[1].ifBlank { "BtRelay Host" }
                    autoHostLastSeenMs = System.currentTimeMillis()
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
                if (autoHost != null && now - autoHostLastSeenMs > 10_000L) {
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
                val host = manualHost ?: autoHost
                val targetDesc = if (host != null) {
                    "host=${autoHostName ?: host.first.hostAddress} (${host.first.hostAddress}:${host.second})"
                } else {
                    "host=searching"
                }
                val line = "LIVE [$activeModeLabel] $targetDesc | directRx=${directReceivers.size} | kbps=$kbps | rms=${"%.3f".format(lastRms)} | tx=${packetsOut.get()}"
                println("[BtRelayShell] $line")
                writeStatus(line)
            }
        }, "BtRelayShellStats").apply { isDaemon = true; start() }
    }

    private fun writeStatus(text: String) {
        runCatching { File(STATUS_FILE).writeText(text) }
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

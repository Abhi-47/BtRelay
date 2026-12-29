package com.btrelay.app.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Wire protocol for BtRelay low-latency LAN audio distribution.
 *
 * Audio packet ("BTR1" header, 12 bytes + PCM16LE stereo payload):
 *   0..3   ASCII "BTR1"
 *   4..7   uint32 sequence number (big-endian)
 *   8..9   uint16 sample rate / 10 (e.g., 4800 => 48000 Hz, 4410 => 44100 Hz)
 *   10     uint8 channels (2 = stereo)
 *   11     uint8 flags (bit 0 = muted, bit 1 = sent via multicast, bits 2..5 = ChannelRole wireId)
 *   12..N  interleaved signed 16-bit little-endian PCM samples
 *
 * Incoming TV/PC UDP streams may either use BTR1 headers OR raw PCM16LE stereo bytes
 * (so standard ffmpeg output works without a custom wrapper).
 *
 * Discovery beacon (UDP broadcast/multicast on DISCOVERY_PORT):
 *   "BTRD|<hostName>|<streamPort>|<controlPort>|<inputLabel>|<surroundMode>"
 *
 * Control message from receiver -> host (UDP on CONTROL_PORT):
 *   "BTRJ|<clientId>|<clientName>|<listenPort>|<joinedMulticast:0|1>|<multicastVerified:0|1>|<channelRole>" (join / keepalive)
 *   "BTRL|<clientId>"                                                                                       (leave)
 */
object AudioProtocol {
    const val SAMPLE_RATE = 48_000
    const val CHANNELS = 2
    const val BYTES_PER_SAMPLE = 2
    const val FRAME_BYTES_PER_SAMPLE_PAIR = CHANNELS * BYTES_PER_SAMPLE // 4 bytes

    // Default ports
    const val DEFAULT_TV_INPUT_PORT = 5004
    const val DEFAULT_STREAM_OUT_PORT = 5005
    const val DEFAULT_CONTROL_PORT = 5006
    const val DEFAULT_DISCOVERY_PORT = 5007
    const val MULTICAST_GROUP = "239.255.42.99"

    const val HEADER_SIZE = 12
    const val FLAG_MUTED = 1
    const val FLAG_MULTICAST = 2
    const val FLAG_CHANNEL_SHIFT = 2
    const val FLAG_CHANNEL_MASK = 0x3C // 4 bits (0..15) in bits 2..5
    const val FLAG_ADPCM = 0x40        // bit 6 = zero-lookahead stereo IMA-ADPCM 4:1 payload
    val MAGIC_BYTES: ByteArray = byteArrayOf('B'.code.toByte(), 'T'.code.toByte(), 'R'.code.toByte(), '1'.code.toByte())

    // 340 stereo frames = 1360 bytes (~7.08 ms at 48 kHz) — exact 1:1 match with Projector
    // ShellCaptureMain so packets are never split into 2 on the wire (1400 B total < 1500 MTU).
    const val FRAMES_PER_UDP_PACKET = 340
    const val PAYLOAD_BYTES_PER_PACKET = FRAMES_PER_UDP_PACKET * FRAME_BYTES_PER_SAMPLE_PAIR // 1360 bytes

    data class DecodedAudioPacket(
        val sequence: Int,
        val sampleRate: Int,
        val channels: Int,
        val isMuted: Boolean,
        val isMulticast: Boolean = false,
        val channelRole: com.btrelay.app.model.ChannelRole = com.btrelay.app.model.ChannelRole.FULL_STEREO,
        val pcmBytes: ByteArray,
        val pcmLength: Int
    )

    /**
     * GC-free ring buffer to reject duplicate BTR1 sequence numbers when unicast fallback
     * and multicast briefly overlap. Raw PCM packets (seq < 0) are always accepted.
     */
    class SequenceDeduplicator(private val windowSize: Int = 64) {
        private val ring = IntArray(windowSize) { Int.MIN_VALUE }
        private var writeIndex = 0

        fun accept(sequence: Int): Boolean {
            if (sequence < 0) return true
            for (i in 0 until windowSize) {
                if (ring[i] == sequence) return false
            }
            ring[writeIndex] = sequence
            writeIndex = (writeIndex + 1) % windowSize
            return true
        }

        fun reset() {
            ring.fill(Int.MIN_VALUE)
            writeIndex = 0
        }
    }

    fun encodeAudioPacket(
        sequence: Int,
        pcm: ByteArray,
        offset: Int,
        length: Int,
        isMuted: Boolean,
        outBuffer: ByteArray,
        sampleRate: Int = SAMPLE_RATE,
        channels: Int = CHANNELS,
        isMulticast: Boolean = false,
        channelRole: com.btrelay.app.model.ChannelRole = com.btrelay.app.model.ChannelRole.FULL_STEREO
    ): Int {
        require(outBuffer.size >= HEADER_SIZE + length) { "Output buffer too small" }
        outBuffer[0] = MAGIC_BYTES[0]
        outBuffer[1] = MAGIC_BYTES[1]
        outBuffer[2] = MAGIC_BYTES[2]
        outBuffer[3] = MAGIC_BYTES[3]

        outBuffer[4] = ((sequence ushr 24) and 0xFF).toByte()
        outBuffer[5] = ((sequence ushr 16) and 0xFF).toByte()
        outBuffer[6] = ((sequence ushr 8) and 0xFF).toByte()
        outBuffer[7] = (sequence and 0xFF).toByte()

        val scaledRate = (sampleRate.coerceIn(8_000, 192_000)) / 10
        outBuffer[8] = ((scaledRate ushr 8) and 0xFF).toByte()
        outBuffer[9] = (scaledRate and 0xFF).toByte()
        outBuffer[10] = channels.coerceIn(1, 2).toByte()
        val flags = (if (isMuted) FLAG_MUTED else 0) or
            (if (isMulticast) FLAG_MULTICAST else 0) or
            ((channelRole.wireId shl FLAG_CHANNEL_SHIFT) and FLAG_CHANNEL_MASK)
        outBuffer[11] = flags.toByte()

        System.arraycopy(pcm, offset, outBuffer, HEADER_SIZE, length)
        return HEADER_SIZE + length
    }

    fun hasMagicHeader(data: ByteArray, length: Int): Boolean {
        return length >= HEADER_SIZE &&
            data[0] == MAGIC_BYTES[0] &&
            data[1] == MAGIC_BYTES[1] &&
            data[2] == MAGIC_BYTES[2] &&
            data[3] == MAGIC_BYTES[3]
    }

    fun decodeAudioPacket(data: ByteArray, length: Int): DecodedAudioPacket? {
        if (length <= 0) return null
        return if (hasMagicHeader(data, length)) {
            val payloadLen = length - HEADER_SIZE
            val bb = ByteBuffer.wrap(data, 4, 8).order(ByteOrder.BIG_ENDIAN)
            val seq = bb.int
            val sampleRate = (bb.short.toInt() and 0xFFFF) * 10
            val rawChannels = bb.get().toInt() and 0xFF
            val channels = if (rawChannels in 1..2) rawChannels else CHANNELS
            val frameBytes = channels * BYTES_PER_SAMPLE
            val alignedPayload = payloadLen - (payloadLen % frameBytes)
            if (alignedPayload <= 0) return null
            val flags = bb.get().toInt() and 0xFF
            val channelRole = com.btrelay.app.model.ChannelRole.fromWireId((flags and FLAG_CHANNEL_MASK) ushr FLAG_CHANNEL_SHIFT)
            val payload = ByteArray(alignedPayload)
            System.arraycopy(data, HEADER_SIZE, payload, 0, alignedPayload)
            DecodedAudioPacket(
                sequence = seq,
                sampleRate = if (sampleRate in 8_000..192_000) sampleRate else SAMPLE_RATE,
                channels = channels,
                isMuted = (flags and FLAG_MUTED) != 0,
                isMulticast = (flags and FLAG_MULTICAST) != 0,
                channelRole = channelRole,
                pcmBytes = payload,
                pcmLength = alignedPayload
            )
        } else {
            // Raw PCM16LE stereo fallback (for direct ffmpeg / TV sender streams).
            val alignedLen = length - (length % FRAME_BYTES_PER_SAMPLE_PAIR)
            if (alignedLen <= 0) return null
            val payload = ByteArray(alignedLen)
            System.arraycopy(data, 0, payload, 0, alignedLen)
            DecodedAudioPacket(
                sequence = -1,
                sampleRate = SAMPLE_RATE,
                channels = CHANNELS,
                isMuted = false,
                pcmBytes = payload,
                pcmLength = alignedLen
            )
        }
    }

    fun buildDiscoveryBeacon(
        hostName: String,
        streamPort: Int,
        controlPort: Int,
        inputLabel: String,
        surroundMode: com.btrelay.app.model.SurroundMode = com.btrelay.app.model.SurroundMode.STEREO
    ): ByteArray {
        val safeHost = hostName.replace("|", " ").take(32)
        val safeInput = inputLabel.replace("|", " ").take(24)
        return "BTRD|$safeHost|$streamPort|$controlPort|$safeInput|${surroundMode.code}"
            .toByteArray(StandardCharsets.UTF_8)
    }

    data class ParsedBeacon(
        val hostName: String,
        val streamPort: Int,
        val controlPort: Int,
        val inputLabel: String,
        val surroundMode: com.btrelay.app.model.SurroundMode = com.btrelay.app.model.SurroundMode.STEREO
    )

    fun parseDiscoveryBeacon(data: ByteArray, length: Int): ParsedBeacon? {
        val text = String(data, 0, length, StandardCharsets.UTF_8).trim()
        val parts = text.split("|")
        if (parts.size < 5 || parts[0] != "BTRD") return null
        val streamPort = parts[2].toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
        val controlPort = parts[3].toIntOrNull()?.takeIf { it in 1024..65535 } ?: return null
        val surroundMode = com.btrelay.app.model.SurroundMode.fromCode(parts.getOrNull(5))
        return ParsedBeacon(
            hostName = parts[1].ifBlank { "BtRelay Host" },
            streamPort = streamPort,
            controlPort = controlPort,
            inputLabel = parts[4].ifBlank { "Audio" },
            surroundMode = surroundMode
        )
    }

    fun buildJoinMessage(
        clientId: String,
        clientName: String,
        listenPort: Int,
        joinedMulticast: Boolean = false,
        multicastVerified: Boolean = false,
        requestedChannel: com.btrelay.app.model.ChannelRole = com.btrelay.app.model.ChannelRole.FULL_STEREO
    ): ByteArray {
        val safeId = clientId.replace("|", "").take(24)
        val safeName = clientName.replace("|", " ").take(28)
        val mcastFlag = if (joinedMulticast) 1 else 0
        val verifiedFlag = if (multicastVerified) 1 else 0
        return "BTRJ|$safeId|$safeName|$listenPort|$mcastFlag|$verifiedFlag|${requestedChannel.code}"
            .toByteArray(StandardCharsets.UTF_8)
    }

    data class ParsedJoin(
        val clientId: String,
        val clientName: String,
        val listenPort: Int,
        val joinedMulticast: Boolean,
        val multicastVerified: Boolean = false,
        val requestedChannel: com.btrelay.app.model.ChannelRole = com.btrelay.app.model.ChannelRole.FULL_STEREO
    )

    fun parseJoinMessage(text: String): ParsedJoin? {
        val parts = text.trim().split("|")
        if (parts.size < 4 || parts[0] != "BTRJ") return null
        val id = parts[1].trim().takeIf { it.isNotEmpty() } ?: return null
        val name = parts[2].ifBlank { "Receiver Phone" }
        val listenPort = parts[3].toIntOrNull()?.takeIf { it in 1024..65535 } ?: DEFAULT_STREAM_OUT_PORT
        val joinedMulticast = parts.getOrNull(4)?.trim() == "1"
        val multicastVerified = parts.getOrNull(5)?.trim() == "1"
        val requestedChannel = com.btrelay.app.model.ChannelRole.fromCode(parts.getOrNull(6))
        return ParsedJoin(
            clientId = id,
            clientName = name,
            listenPort = listenPort,
            joinedMulticast = joinedMulticast,
            multicastVerified = multicastVerified,
            requestedChannel = requestedChannel
        )
    }

    fun buildLeaveMessage(clientId: String): ByteArray {
        val safeId = clientId.replace("|", "").take(24)
        return "BTRL|$safeId".toByteArray(StandardCharsets.UTF_8)
    }
}

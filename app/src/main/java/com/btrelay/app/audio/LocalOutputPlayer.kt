package com.btrelay.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.btrelay.app.model.LatencyPreset

class LocalOutputPlayer {
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var currentSampleRate: Int = AudioProtocol.SAMPLE_RATE
    @Volatile
    private var currentLatencyPreset: LatencyPreset = LatencyPreset.BALANCED

    @Synchronized
    fun start(
        sampleRate: Int = AudioProtocol.SAMPLE_RATE,
        latencyPreset: LatencyPreset = LatencyPreset.BALANCED
    ): Boolean {
        stop()
        val safeRate = sampleRate.coerceIn(8_000, 192_000)
        currentSampleRate = safeRate
        currentLatencyPreset = latencyPreset
        val channelConfig = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(safeRate, channelConfig, encoding)
        if (minBuf <= 0) return false
        // Size directly in milliseconds rather than multiplying an already-large minBuf by 3x-6x
        // (which previously caused 250-900 ms of playback delay on Qualcomm/MediaTek phones).
        val bytesPerMs = (safeRate * 4) / 1000
        val desiredBuf = latencyPreset.targetBufferMs * bytesPerMs
        val targetBuf = desiredBuf
            .coerceAtLeast(minBuf)
            .coerceAtLeast(AudioProtocol.PAYLOAD_BYTES_PER_PACKET * 2)

        return try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()

            val format = AudioFormat.Builder()
                .setSampleRate(safeRate)
                .setChannelMask(channelConfig)
                .setEncoding(encoding)
                .build()

            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()

            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                return false
            }

            track.play()
            audioTrack = track
            true
        } catch (_: Exception) {
            false
        }
    }

    fun write(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size, sampleRate: Int = AudioProtocol.SAMPLE_RATE) {
        if (length <= 0) return
        if (sampleRate != currentSampleRate) {
            // Preserve the user's selected latency preset across sample-rate switches (e.g., 44.1 <-> 48 kHz).
            if (!start(sampleRate, currentLatencyPreset)) return
        }
        val track = audioTrack ?: return
        try {
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                track.play()
            }
            val written = track.write(pcm, offset, length, AudioTrack.WRITE_NON_BLOCKING)
            if (written == AudioTrack.ERROR_DEAD_OBJECT || written == AudioTrack.ERROR_INVALID_OPERATION) {
                // Recover seamlessly after Bluetooth audio route change / AudioFlinger restart.
                if (start(sampleRate, currentLatencyPreset)) {
                    audioTrack?.write(pcm, offset, length, AudioTrack.WRITE_NON_BLOCKING)
                }
            }
        } catch (_: IllegalStateException) {
            // Track released concurrently during stop.
        }
    }

    @Synchronized
    fun stop() {
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
                track.release()
            } catch (_: Exception) {
            }
        }
    }
}

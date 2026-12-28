package com.btrelay.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.btrelay.app.model.LatencyPreset

class LocalOutputPlayer {
    @Volatile
    private var audioTrack: AudioTrack? = null
    private var currentSampleRate: Int = AudioProtocol.SAMPLE_RATE

    @Synchronized
    fun start(
        sampleRate: Int = AudioProtocol.SAMPLE_RATE,
        latencyPreset: LatencyPreset = LatencyPreset.BALANCED
    ) {
        stop()
        currentSampleRate = sampleRate
        val channelConfig = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelConfig, encoding)
            .coerceAtLeast(AudioProtocol.PAYLOAD_BYTES_PER_PACKET * 2)
        val targetBuf = (minBuf * latencyPreset.bufferMultiplier).coerceAtLeast(minBuf)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .setEncoding(encoding)
            .build()

        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(format)
            .setBufferSizeInBytes(targetBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        track.play()
        audioTrack = track
    }

    fun write(pcm: ByteArray, offset: Int = 0, length: Int = pcm.size, sampleRate: Int = AudioProtocol.SAMPLE_RATE) {
        val track = audioTrack ?: return
        if (sampleRate != currentSampleRate) {
            // Re-init cleanly if an incoming stream switches sample rate (e.g. 44.1 kHz <-> 48 kHz).
            start(sampleRate)
        }
        try {
            track.write(pcm, offset, length, AudioTrack.WRITE_NON_BLOCKING)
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

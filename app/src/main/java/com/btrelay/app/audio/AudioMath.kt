package com.btrelay.app.audio

import kotlin.math.sqrt

object AudioMath {
    data class StereoLevels(val left: Float, val right: Float)

    /**
     * Applies gain/mute in place on interleaved signed 16-bit little-endian stereo PCM
     * and returns normalized RMS levels [0f..1f] for left and right channels.
     */
    fun applyGainAndMeasureStereoRms(
        pcm: ByteArray,
        length: Int,
        gain: Float,
        muted: Boolean,
        offset: Int = 0
    ): StereoLevels {
        val frameCount = length / 4
        if (frameCount <= 0) return StereoLevels(0f, 0f)
        val end = (offset + length).coerceAtMost(pcm.size)
        if (muted || gain <= 0.0001f) {
            pcm.fill(0, offset, end)
            return StereoLevels(0f, 0f)
        }

        var sumSqL = 0.0
        var sumSqR = 0.0
        var idx = offset
        val scale = gain.coerceIn(0f, 2.0f)

        while (idx + 3 < end) {
            val rawL = ((pcm[idx + 1].toInt() shl 8) or (pcm[idx].toInt() and 0xFF)).toShort().toInt()
            val rawR = ((pcm[idx + 3].toInt() shl 8) or (pcm[idx + 2].toInt() and 0xFF)).toShort().toInt()

            val outL = if (scale == 1.0f) rawL else (rawL * scale).toInt().coerceIn(-32768, 32767)
            val outR = if (scale == 1.0f) rawR else (rawR * scale).toInt().coerceIn(-32768, 32767)

            if (scale != 1.0f) {
                pcm[idx] = (outL and 0xFF).toByte()
                pcm[idx + 1] = ((outL ushr 8) and 0xFF).toByte()
                pcm[idx + 2] = (outR and 0xFF).toByte()
                pcm[idx + 3] = ((outR ushr 8) and 0xFF).toByte()
            }

            val nl = outL / 32768.0
            val nr = outR / 32768.0
            sumSqL += nl * nl
            sumSqR += nr * nr
            idx += 4
        }

        // Boost visual response slightly so normal TV dialogue reads comfortably mid-scale.
        val rmsL = (sqrt(sumSqL / frameCount) * 2.4).toFloat().coerceIn(0f, 1f)
        val rmsR = (sqrt(sumSqR / frameCount) * 2.4).toFloat().coerceIn(0f, 1f)
        return StereoLevels(rmsL, rmsR)
    }

    /**
     * Generates a gentle dual-tone stereo chime (440 Hz L / 554.37 Hz R major third)
     * so users can clearly verify left/right channels and multi-device sync.
     */
    fun fillTestToneStereoPcm(
        buffer: ByteArray,
        sampleOffset: Long,
        sampleRate: Int = AudioProtocol.SAMPLE_RATE
    ): Long {
        val frames = buffer.size / 4
        val twoPi = Math.PI * 2.0
        var offset = sampleOffset
        var idx = 0
        for (i in 0 until frames) {
            val t = offset.toDouble() / sampleRate.toDouble()
            // Subtle breathing envelope so it's pleasant and obviously live.
            val env = 0.25 + 0.15 * kotlin.math.sin(twoPi * 0.5 * t)
            val sL = (kotlin.math.sin(twoPi * 440.0 * t) * env * 22000.0).toInt().coerceIn(-32768, 32767)
            val sR = (kotlin.math.sin(twoPi * 554.37 * t) * env * 22000.0).toInt().coerceIn(-32768, 32767)
            buffer[idx] = (sL and 0xFF).toByte()
            buffer[idx + 1] = ((sL ushr 8) and 0xFF).toByte()
            buffer[idx + 2] = (sR and 0xFF).toByte()
            buffer[idx + 3] = ((sR ushr 8) and 0xFF).toByte()
            idx += 4
            offset++
        }
        return offset
    }
}

package com.btrelay.app.audio

import kotlin.math.abs
import kotlin.math.sqrt

object AudioMath {
    data class StereoLevels(val left: Float, val right: Float)

    /**
     * Smooth soft-knee limiter (normalized [-1f..1f]) that prevents harsh digital clipping
     * on older Android DACs, Bluetooth speakers, or boosted gain.
     */
    fun softLimit(sample: Float): Float {
        if (sample.isNaN()) return 0f
        val knee = 0.78f
        val ceiling = 0.94f
        val a = abs(sample)
        if (a <= knee) return sample
        val excess = a - knee
        val span = ceiling - knee
        val compressed = knee + span * (excess / (excess + span))
        return if (sample < 0f) -compressed else compressed
    }

    /**
     * Applies gain/mute with soft-knee anti-clipping in place on interleaved signed 16-bit
     * little-endian stereo PCM and returns normalized RMS levels [0f..1f] for left and right channels.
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

            val outL: Int
            val outR: Int
            if (scale == 1.0f) {
                outL = rawL
                outR = rawR
            } else {
                outL = (softLimit((rawL / 32768f) * scale) * 32767f).toInt().coerceIn(-32768, 32767)
                outR = (softLimit((rawR / 32768f) * scale) * 32767f).toInt().coerceIn(-32768, 32767)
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
     * Zero-allocation stereo PCM16LE linear downsampler (e.g. 48 kHz -> 32/24/16 kHz)
     * with averaging across skipped samples to reduce aliasing and Wi-Fi bitrate on older devices.
     * Returns bytes written into [out].
     */
    fun resampleStereoPcm16(
        src: ByteArray,
        srcOffset: Int,
        srcLength: Int,
        srcRate: Int,
        dstRate: Int,
        out: ByteArray
    ): Int {
        val srcFrames = srcLength / 4
        if (srcFrames <= 0) return 0
        if (dstRate >= srcRate || dstRate <= 0) {
            val copyLen = srcLength.coerceAtMost(out.size)
            System.arraycopy(src, srcOffset, out, 0, copyLen)
            return copyLen
        }
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val maxOutFrames = out.size / 4
        val dstFrames = (srcFrames / ratio).toInt().coerceIn(1, maxOutFrames)
        var outIdx = 0
        for (i in 0 until dstFrames) {
            val startF = (i * ratio).toInt().coerceIn(0, srcFrames - 1)
            val endF = (((i + 1) * ratio).toInt()).coerceIn(startF + 1, srcFrames)
            var sumL = 0
            var sumR = 0
            var count = 0
            for (j in startF until endF) {
                val p = srcOffset + j * 4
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

    /**
     * Packs interleaved stereo PCM16LE into mono PCM16LE by averaging (L+R)/2
     * (used to halve Wi-Fi bitrate when sending mono speaker roles like C/LFE/FL/FR/SL/SR).
     * Returns bytes written into [out].
     */
    fun stereoToMonoPcm16(
        src: ByteArray,
        srcOffset: Int,
        srcLength: Int,
        out: ByteArray
    ): Int {
        val frames = (srcLength / 4).coerceAtMost(out.size / 2)
        var inIdx = srcOffset
        var outIdx = 0
        for (i in 0 until frames) {
            val l = ((src[inIdx + 1].toInt() shl 8) or (src[inIdx].toInt() and 0xFF)).toShort().toInt()
            val r = ((src[inIdx + 3].toInt() shl 8) or (src[inIdx + 2].toInt() and 0xFF)).toShort().toInt()
            val m = ((l + r) / 2).coerceIn(-32768, 32767)
            out[outIdx] = (m and 0xFF).toByte()
            out[outIdx + 1] = ((m ushr 8) and 0xFF).toByte()
            inIdx += 4
            outIdx += 2
        }
        return outIdx
    }

    /**
     * Expands mono PCM16LE into interleaved stereo PCM16LE (L=R) so AudioTrack plays cleanly.
     * Returns bytes written into [out].
     */
    fun monoToStereoPcm16(
        src: ByteArray,
        srcOffset: Int,
        srcLength: Int,
        out: ByteArray
    ): Int {
        val frames = (srcLength / 2).coerceAtMost(out.size / 4)
        var inIdx = srcOffset
        var outIdx = 0
        for (i in 0 until frames) {
            val lo = src[inIdx]
            val hi = src[inIdx + 1]
            out[outIdx] = lo
            out[outIdx + 1] = hi
            out[outIdx + 2] = lo
            out[outIdx + 3] = hi
            inIdx += 2
            outIdx += 4
        }
        return outIdx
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

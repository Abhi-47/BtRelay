package com.btrelay.app.audio

import com.btrelay.app.model.ChannelRole
import com.btrelay.app.model.SurroundMode
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lightweight, zero-allocation real-time matrix upmixer that splits incoming stereo PCM16LE
 * audio into virtual 5.1 (FL, FR, C, LFE, SL, SR) or 7.1 (+ RL, RR) discrete speaker channels.
 *
 * Channel index layout used by [getLevels] / [SurroundLevelSnapshot]:
 *   0 = FL, 1 = FR, 2 = C, 3 = LFE, 4 = SL, 5 = SR, 6 = RL, 7 = RR
 *
 * Note: Because standard Wi-Fi/projector capture delivers 2.0 stereo PCM, this uses
 * phase/frequency/delay steering (Mid/Side + Butterworth LFE/Center crossover + Haas rear delay)
 * rather than true discrete movie-track stems.
 */
class SurroundSplitter {
    companion object {
        const val CH_FL = 0
        const val CH_FR = 1
        const val CH_C = 2
        const val CH_LFE = 3
        const val CH_SL = 4
        const val CH_SR = 5
        const val CH_RL = 6
        const val CH_RR = 7
        const val CHANNEL_COUNT = 8

        private const val INITIAL_BUFFER_FRAMES = 2048
        private const val SIDE_DELAY_MS = 14
        private const val REAR_DELAY_MS = 28
        private const val MAX_SAMPLE_RATE = 192_000
    }

    private class Biquad {
        private var b0 = 1f
        private var b1 = 0f
        private var b2 = 0f
        private var a1 = 0f
        private var a2 = 0f
        private var z1 = 0f
        private var z2 = 0f

        fun configureLowPass(sampleRate: Int, cutoffHz: Float, q: Float = 0.70710677f) {
            val w0 = 2.0 * PI * cutoffHz.coerceIn(20f, sampleRate * 0.45f) / sampleRate
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = (((1.0 - cosW0) * 0.5) / a0).toFloat()
            b1 = ((1.0 - cosW0) / a0).toFloat()
            b2 = b0
            a1 = ((-2.0 * cosW0) / a0).toFloat()
            a2 = ((1.0 - alpha) / a0).toFloat()
        }

        fun configureHighPass(sampleRate: Int, cutoffHz: Float, q: Float = 0.70710677f) {
            val w0 = 2.0 * PI * cutoffHz.coerceIn(20f, sampleRate * 0.45f) / sampleRate
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val a0 = 1.0 + alpha
            b0 = (((1.0 + cosW0) * 0.5) / a0).toFloat()
            b1 = (-(1.0 + cosW0) / a0).toFloat()
            b2 = b0
            a1 = ((-2.0 * cosW0) / a0).toFloat()
            a2 = ((1.0 - alpha) / a0).toFloat()
        }

        fun process(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        fun reset() {
            z1 = 0f
            z2 = 0f
        }
    }

    private var flBuf = ShortArray(INITIAL_BUFFER_FRAMES)
    private var frBuf = ShortArray(INITIAL_BUFFER_FRAMES)
    private var cBuf = ShortArray(INITIAL_BUFFER_FRAMES)
    private var lfeBuf = ShortArray(INITIAL_BUFFER_FRAMES)
    private var slBuf = ShortArray(INITIAL_BUFFER_FRAMES)
    private var srBuf = ShortArray(INITIAL_BUFFER_FRAMES)
    private var rlBuf = ShortArray(INITIAL_BUFFER_FRAMES)
    private var rrBuf = ShortArray(INITIAL_BUFFER_FRAMES)

    // Delay rings sized for 28 ms at up to 192 kHz (power-of-two friendly simple modulo).
    private val maxDelaySamples = (REAR_DELAY_MS * MAX_SAMPLE_RATE) / 1000 + 8
    private val delayL = FloatArray(maxDelaySamples)
    private val delayR = FloatArray(maxDelaySamples)
    private var delayWritePos = 0
    private var sideDelaySamples = (SIDE_DELAY_MS * AudioProtocol.SAMPLE_RATE) / 1000
    private var rearDelaySamples = (REAR_DELAY_MS * AudioProtocol.SAMPLE_RATE) / 1000

    private val lfeLpf = Biquad()
    private val centerHpf = Biquad()
    private val centerLpf = Biquad()
    private val flHpf = Biquad()
    private val frHpf = Biquad()
    private val slHpf = Biquad()
    private val srHpf = Biquad()
    private val slLpf = Biquad()
    private val srLpf = Biquad()
    private val rlLpf = Biquad()
    private val rrLpf = Biquad()

    private var envMid = 0f
    private var envSide = 0f
    private var envAlpha = 0.004f
    private var configuredRate = -1

    private val levelAccum = DoubleArray(CHANNEL_COUNT)
    @Volatile private var levelsSnapshot: FloatArray = FloatArray(CHANNEL_COUNT)

    init {
        configureForSampleRate(AudioProtocol.SAMPLE_RATE)
    }

    fun reset() {
        lfeLpf.reset()
        centerHpf.reset()
        centerLpf.reset()
        flHpf.reset()
        frHpf.reset()
        slHpf.reset()
        srHpf.reset()
        slLpf.reset()
        srLpf.reset()
        rlLpf.reset()
        rrLpf.reset()
        delayL.fill(0f)
        delayR.fill(0f)
        delayWritePos = 0
        envMid = 0f
        envSide = 0f
        levelsSnapshot = FloatArray(CHANNEL_COUNT)
    }

    private fun configureForSampleRate(sampleRate: Int) {
        val sr = sampleRate.coerceIn(8_000, MAX_SAMPLE_RATE)
        if (sr == configuredRate) return
        configuredRate = sr
        lfeLpf.configureLowPass(sr, 120f)
        centerHpf.configureHighPass(sr, 120f)
        centerLpf.configureLowPass(sr, 6500f)
        flHpf.configureHighPass(sr, 100f)
        frHpf.configureHighPass(sr, 100f)
        slHpf.configureHighPass(sr, 200f)
        srHpf.configureHighPass(sr, 200f)
        slLpf.configureLowPass(sr, 6500f)
        srLpf.configureLowPass(sr, 6500f)
        rlLpf.configureLowPass(sr, 4800f)
        rrLpf.configureLowPass(sr, 4800f)
        sideDelaySamples = ((SIDE_DELAY_MS * sr) / 1000).coerceIn(1, maxDelaySamples - 2)
        rearDelaySamples = ((REAR_DELAY_MS * sr) / 1000).coerceIn(sideDelaySamples + 1, maxDelaySamples - 1)
        envAlpha = (1f - kotlin.math.exp((-1.0 / (sr * 0.005)).toFloat())).coerceIn(0.0005f, 0.05f)
        reset()
    }

    private fun ensureCapacity(frameCount: Int) {
        if (frameCount <= flBuf.size) return
        val next = frameCount.coerceAtLeast(flBuf.size * 2)
        flBuf = ShortArray(next)
        frBuf = ShortArray(next)
        cBuf = ShortArray(next)
        lfeBuf = ShortArray(next)
        slBuf = ShortArray(next)
        srBuf = ShortArray(next)
        rlBuf = ShortArray(next)
        rrBuf = ShortArray(next)
    }

    /**
     * Splits interleaved signed 16-bit LE stereo PCM into discrete virtual surround buffers.
     * Call [writeRoleToStereoPcm] right afterward for each target role (local or remote).
     */
    fun process(
        stereoPcm: ByteArray,
        offset: Int,
        length: Int,
        sampleRate: Int,
        mode: SurroundMode
    ): Int {
        val frameCount = length / 4
        if (frameCount <= 0 || mode == SurroundMode.STEREO) return 0
        configureForSampleRate(sampleRate)
        ensureCapacity(frameCount)
        levelAccum.fill(0.0)

        var idx = offset
        val alpha = envAlpha
        val delayCap = maxDelaySamples
        val is7_1 = mode == SurroundMode.SURROUND_7_1
        val isSubOnly = mode == SurroundMode.SUBWOOFER_ONLY
        val is2_1 = mode == SurroundMode.SURROUND_2_1

        for (i in 0 until frameCount) {
            val rawL = ((stereoPcm[idx + 1].toInt() shl 8) or (stereoPcm[idx].toInt() and 0xFF)).toShort().toInt()
            val rawR = ((stereoPcm[idx + 3].toInt() shl 8) or (stereoPcm[idx + 2].toInt() and 0xFF)).toShort().toInt()
            idx += 4

            val l = rawL / 32768f
            val r = rawR / 32768f
            val mid = 0.5f * (l + r)

            // LFE: low-passed mono bass (120 Hz Butterworth) with soft-knee limiter to prevent clipping.
            val lfe = softLimit(lfeLpf.process(mid) * 1.1f)
            if (isSubOnly) {
                lfeBuf[i] = floatToShort(lfe)
                levelAccum[CH_LFE] += lfe * lfe
                continue
            }
            if (is2_1) {
                val fl21 = softLimit(flHpf.process(l))
                val fr21 = softLimit(frHpf.process(r))
                flBuf[i] = floatToShort(fl21)
                frBuf[i] = floatToShort(fr21)
                lfeBuf[i] = floatToShort(lfe)
                levelAccum[CH_FL] += fl21 * fl21
                levelAccum[CH_FR] += fr21 * fr21
                levelAccum[CH_LFE] += lfe * lfe
                continue
            }

            val side = 0.5f * (l - r)

            envMid += alpha * (abs(mid) - envMid)
            envSide += alpha * (abs(side) - envSide)
            val centerMask = (envMid / (envMid + envSide + 0.0005f)).coerceIn(0.1f, 1.0f)

            // Center: crossover high-pass above 120 Hz, gently steered toward correlated mid/dialogue.
            val midVocal = centerLpf.process(centerHpf.process(mid))
            val c = softLimit(midVocal * (0.32f + 0.78f * centerMask))

            // Front L / R: gently trimmed below 100 Hz and minus part of steered center for wider stage.
            val lHp = flHpf.process(l)
            val rHp = frHpf.process(r)
            val fl = softLimit(lHp - 0.45f * c)
            val fr = softLimit(rHp - 0.45f * c)

            // Surround ambience derived from side/difference energy + slight directional anchor.
            val sDriveL = slLpf.process(slHpf.process(side * 1.0f + 0.15f * lHp * (1f - centerMask)))
            val sDriveR = srLpf.process(srHpf.process(-side * 1.0f + 0.15f * rHp * (1f - centerMask)))

            delayL[delayWritePos] = sDriveL
            delayR[delayWritePos] = sDriveR

            var sideRead = delayWritePos - sideDelaySamples
            if (sideRead < 0) sideRead += delayCap
            val sl = softLimit(delayL[sideRead])
            val sr = softLimit(delayR[sideRead])

            var rl = 0f
            var rr = 0f
            if (is7_1) {
                var rearRead = delayWritePos - rearDelaySamples
                if (rearRead < 0) rearRead += delayCap
                rl = softLimit(rlLpf.process(delayL[rearRead]) * 0.9f)
                rr = softLimit(rrLpf.process(delayR[rearRead]) * 0.9f)
            }

            delayWritePos++
            if (delayWritePos >= delayCap) delayWritePos = 0

            flBuf[i] = floatToShort(fl)
            frBuf[i] = floatToShort(fr)
            cBuf[i] = floatToShort(c)
            lfeBuf[i] = floatToShort(lfe)
            slBuf[i] = floatToShort(sl)
            srBuf[i] = floatToShort(sr)
            rlBuf[i] = floatToShort(rl)
            rrBuf[i] = floatToShort(rr)

            levelAccum[CH_FL] += fl * fl
            levelAccum[CH_FR] += fr * fr
            levelAccum[CH_C] += c * c
            levelAccum[CH_LFE] += lfe * lfe
            levelAccum[CH_SL] += sl * sl
            levelAccum[CH_SR] += sr * sr
            levelAccum[CH_RL] += rl * rl
            levelAccum[CH_RR] += rr * rr
        }

        val nextLevels = FloatArray(CHANNEL_COUNT)
        val invFrames = 1.0 / frameCount
        for (ch in 0 until CHANNEL_COUNT) {
            nextLevels[ch] = (sqrt(levelAccum[ch] * invFrames) * 2.4).toFloat().coerceIn(0f, 1f)
        }
        levelsSnapshot = nextLevels
        return frameCount
    }

    /**
     * Writes the requested [ChannelRole] mix as interleaved signed 16-bit LE stereo PCM into [outStereoPcm].
     * Mono roles are duplicated to both L and R so a single phone or Bluetooth speaker plays them cleanly.
     */
    fun writeRoleToStereoPcm(
        role: ChannelRole,
        mode: SurroundMode,
        srcStereoPcm: ByteArray,
        srcOffset: Int,
        outStereoPcm: ByteArray,
        frameCount: Int
    ) {
        if (frameCount <= 0) return
        val resolved = role.resolveFor(mode)
        val byteCount = frameCount * 4
        if (resolved == ChannelRole.FULL_STEREO || mode == SurroundMode.STEREO) {
            System.arraycopy(srcStereoPcm, srcOffset, outStereoPcm, 0, byteCount)
            return
        }

        val leftSrc: ShortArray
        val rightSrc: ShortArray
        when (resolved) {
            ChannelRole.FRONT_LEFT -> { leftSrc = flBuf; rightSrc = flBuf }
            ChannelRole.FRONT_RIGHT -> { leftSrc = frBuf; rightSrc = frBuf }
            ChannelRole.CENTER -> { leftSrc = cBuf; rightSrc = cBuf }
            ChannelRole.LFE -> { leftSrc = lfeBuf; rightSrc = lfeBuf }
            ChannelRole.SURROUND_LEFT -> { leftSrc = slBuf; rightSrc = slBuf }
            ChannelRole.SURROUND_RIGHT -> { leftSrc = srBuf; rightSrc = srBuf }
            ChannelRole.REAR_LEFT -> { leftSrc = rlBuf; rightSrc = rlBuf }
            ChannelRole.REAR_RIGHT -> { leftSrc = rrBuf; rightSrc = rrBuf }
            ChannelRole.FRONT_PAIR -> { leftSrc = flBuf; rightSrc = frBuf }
            ChannelRole.SURROUND_PAIR -> { leftSrc = slBuf; rightSrc = srBuf }
            ChannelRole.REAR_PAIR -> { leftSrc = rlBuf; rightSrc = rrBuf }
            ChannelRole.FULL_STEREO -> {
                System.arraycopy(srcStereoPcm, srcOffset, outStereoPcm, 0, byteCount)
                return
            }
        }

        var outIdx = 0
        for (i in 0 until frameCount) {
            val l = leftSrc[i].toInt()
            val r = rightSrc[i].toInt()
            outStereoPcm[outIdx] = (l and 0xFF).toByte()
            outStereoPcm[outIdx + 1] = ((l ushr 8) and 0xFF).toByte()
            outStereoPcm[outIdx + 2] = (r and 0xFF).toByte()
            outStereoPcm[outIdx + 3] = ((r ushr 8) and 0xFF).toByte()
            outIdx += 4
        }
    }

    fun getLevelsSnapshot(): FloatArray = levelsSnapshot

    private fun softLimit(v: Float): Float = AudioMath.softLimit(v)

    private fun floatToShort(v: Float): Short = (v * 32767f).toInt().coerceIn(-32768, 32767).toShort()
}

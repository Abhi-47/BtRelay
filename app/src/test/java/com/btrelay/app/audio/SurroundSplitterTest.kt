package com.btrelay.app.audio

import com.btrelay.app.model.ChannelRole
import com.btrelay.app.model.SurroundMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt

class SurroundSplitterTest {

    private fun generateStereoTone(
        frames: Int,
        freqL: Double,
        ampL: Double,
        freqR: Double,
        ampR: Double,
        sampleRate: Int = 48_000
    ): ByteArray {
        val pcm = ByteArray(frames * 4)
        var idx = 0
        for (i in 0 until frames) {
            val t = i.toDouble() / sampleRate.toDouble()
            val sL = (sin(2.0 * PI * freqL * t) * ampL * 32767.0).toInt().coerceIn(-32768, 32767)
            val sR = (sin(2.0 * PI * freqR * t) * ampR * 32767.0).toInt().coerceIn(-32768, 32767)
            pcm[idx] = (sL and 0xFF).toByte()
            pcm[idx + 1] = ((sL ushr 8) and 0xFF).toByte()
            pcm[idx + 2] = (sR and 0xFF).toByte()
            pcm[idx + 3] = ((sR ushr 8) and 0xFF).toByte()
            idx += 4
        }
        return pcm
    }

    private fun rmsOfChannel(pcm: ByteArray, chOffsetBytes: Int): Double {
        val frames = pcm.size / 4
        var sumSq = 0.0
        for (i in 0 until frames) {
            val idx = i * 4 + chOffsetBytes
            val sample = ((pcm[idx + 1].toInt() shl 8) or (pcm[idx].toInt() and 0xFF)).toShort().toDouble() / 32768.0
            sumSq += sample * sample
        }
        return sqrt(sumSq / frames)
    }

    @Test
    fun stereoModeCopiesInputUnchanged() {
        val splitter = SurroundSplitter()
        val src = generateStereoTone(256, 440.0, 0.5, 880.0, 0.3)
        val out = ByteArray(src.size)
        splitter.writeRoleToStereoPcm(
            role = ChannelRole.CENTER,
            mode = SurroundMode.STEREO,
            srcStereoPcm = src,
            srcOffset = 0,
            outStereoPcm = out,
            frameCount = 256
        )
        assertTrue(src.contentEquals(out))
    }

    @Test
    fun monoDialogueSteersToCenterOverSurrounds() {
        val splitter = SurroundSplitter()
        // Feed 100 ms of centered 1 kHz mono dialogue so envelopes & delays settle.
        val frames = 4800
        val src = generateStereoTone(frames, 1000.0, 0.6, 1000.0, 0.6)
        val outCenter = ByteArray(256 * 4)
        val outSl = ByteArray(256 * 4)
        var lastOffset = 0
        while (lastOffset + 256 * 4 <= src.size) {
            splitter.process(src, lastOffset, 256 * 4, 48_000, SurroundMode.SURROUND_5_1)
            lastOffset += 256 * 4
        }
        splitter.writeRoleToStereoPcm(ChannelRole.CENTER, SurroundMode.SURROUND_5_1, src, lastOffset - 256 * 4, outCenter, 256)
        splitter.writeRoleToStereoPcm(ChannelRole.SURROUND_LEFT, SurroundMode.SURROUND_5_1, src, lastOffset - 256 * 4, outSl, 256)

        val centerRms = rmsOfChannel(outCenter, 0)
        val surroundRms = rmsOfChannel(outSl, 0)
        assertTrue("Center RMS ($centerRms) should be strongly higher than SL ($surroundRms)", centerRms > surroundRms * 2.5)
        // Mono role duplicates cleanly to both L and R outputs.
        assertEquals(rmsOfChannel(outCenter, 0), rmsOfChannel(outCenter, 2), 1e-6)
    }

    @Test
    fun lowBassRoutesStrongerToLfeThanHighTone() {
        val bassSplitter = SurroundSplitter()
        val bass = generateStereoTone(4800, 60.0, 0.6, 60.0, 0.6)
        val highSplitter = SurroundSplitter()
        val high = generateStereoTone(4800, 2000.0, 0.6, 2000.0, 0.6)

        val chunk = 256 * 4
        var off = 0
        while (off + chunk <= bass.size) {
            bassSplitter.process(bass, off, chunk, 48_000, SurroundMode.SURROUND_5_1)
            highSplitter.process(high, off, chunk, 48_000, SurroundMode.SURROUND_5_1)
            off += chunk
        }
        val bassLfe = bassSplitter.getLevelsSnapshot()[SurroundSplitter.CH_LFE]
        val highLfe = highSplitter.getLevelsSnapshot()[SurroundSplitter.CH_LFE]
        assertTrue("60 Hz LFE ($bassLfe) should greatly exceed 2 kHz LFE ($highLfe)", bassLfe > highLfe * 4f)
    }

    @Test
    fun hardLeftSeparatesFrontLeftFromFrontRight() {
        val splitter = SurroundSplitter()
        val leftOnly = generateStereoTone(4800, 700.0, 0.7, 700.0, 0.0)
        val outPair = ByteArray(256 * 4)
        val chunk = 256 * 4
        var off = 0
        while (off + chunk <= leftOnly.size) {
            splitter.process(leftOnly, off, chunk, 48_000, SurroundMode.SURROUND_5_1)
            off += chunk
        }
        splitter.writeRoleToStereoPcm(ChannelRole.FRONT_PAIR, SurroundMode.SURROUND_5_1, leftOnly, off - chunk, outPair, 256)
        val fl = rmsOfChannel(outPair, 0)
        val fr = rmsOfChannel(outPair, 2)
        assertTrue("FL ($fl) should be much louder than FR ($fr) on hard-left input", fl > fr * 2.5)
    }

    @Test
    fun mode7_1PopulatesRearChannelsAnd5_1FallsBackCleanly() {
        val splitter = SurroundSplitter()
        // Anti-phase stereo ambience drives surround & rear channels clearly.
        val ambient = generateStereoTone(4800, 800.0, 0.6, 800.0, -0.6)
        val chunk = 256 * 4
        var off = 0
        while (off + chunk <= ambient.size) {
            splitter.process(ambient, off, chunk, 48_000, SurroundMode.SURROUND_7_1)
            off += chunk
        }
        val lv = splitter.getLevelsSnapshot()
        assertTrue("SL should be active in 7.1, was ${lv[SurroundSplitter.CH_SL]}", lv[SurroundSplitter.CH_SL] > 0.1f)
        assertTrue("RL should be active in 7.1, was ${lv[SurroundSplitter.CH_RL]}", lv[SurroundSplitter.CH_RL] > 0.1f)
        assertEquals(ChannelRole.SURROUND_LEFT, ChannelRole.REAR_LEFT.resolveFor(SurroundMode.SURROUND_5_1))
        assertEquals(ChannelRole.FULL_STEREO, ChannelRole.CENTER.resolveFor(SurroundMode.STEREO))
        assertEquals(ChannelRole.REAR_RIGHT, ChannelRole.REAR_RIGHT.resolveFor(SurroundMode.SURROUND_7_1))
    }

    @Test
    fun subwooferOnlyModeIsolatesLowBassAndMapsAllRolesToLfe() {
        val bassSplitter = SurroundSplitter()
        val highSplitter = SurroundSplitter()
        val bass = generateStereoTone(4800, 60.0, 0.7, 60.0, 0.7)
        val high = generateStereoTone(4800, 2000.0, 0.7, 2000.0, 0.7)
        val chunk = 256 * 4
        var off = 0
        while (off + chunk <= bass.size) {
            bassSplitter.process(bass, off, chunk, 48_000, SurroundMode.SUBWOOFER_ONLY)
            highSplitter.process(high, off, chunk, 48_000, SurroundMode.SUBWOOFER_ONLY)
            off += chunk
        }
        val bassLfe = bassSplitter.getLevelsSnapshot()[SurroundSplitter.CH_LFE]
        val highLfe = highSplitter.getLevelsSnapshot()[SurroundSplitter.CH_LFE]
        assertTrue("Subwoofer Only 60 Hz ($bassLfe) should greatly exceed 2 kHz ($highLfe)", bassLfe > highLfe * 4f)
        assertEquals(ChannelRole.LFE, ChannelRole.FULL_STEREO.resolveFor(SurroundMode.SUBWOOFER_ONLY))
        assertEquals(ChannelRole.LFE, ChannelRole.CENTER.resolveFor(SurroundMode.SUBWOOFER_ONLY))
        assertEquals(listOf(ChannelRole.LFE), ChannelRole.availableFor(SurroundMode.SUBWOOFER_ONLY))
    }

    @Test
    fun mode2_1SeparatesFrontLeftFrontRightAndLfe() {
        val splitter = SurroundSplitter()
        val leftBass = generateStereoTone(4800, 60.0, 0.6, 800.0, 0.0)
        val chunk = 256 * 4
        var off = 0
        while (off + chunk <= leftBass.size) {
            splitter.process(leftBass, off, chunk, 48_000, SurroundMode.SURROUND_2_1)
            off += chunk
        }
        val lv = splitter.getLevelsSnapshot()
        assertTrue("2.1 LFE should respond to 60 Hz bass, was ${lv[SurroundSplitter.CH_LFE]}", lv[SurroundSplitter.CH_LFE] > 0.1f)
        assertEquals(ChannelRole.FRONT_LEFT, ChannelRole.SURROUND_LEFT.resolveFor(SurroundMode.SURROUND_2_1))
        assertEquals(ChannelRole.FRONT_RIGHT, ChannelRole.REAR_RIGHT.resolveFor(SurroundMode.SURROUND_2_1))
        assertEquals(ChannelRole.FULL_STEREO, ChannelRole.CENTER.resolveFor(SurroundMode.SURROUND_2_1))
        assertEquals(5, ChannelRole.availableFor(SurroundMode.SURROUND_2_1).size)
    }
}

package com.btrelay.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioMathTest {

    @Test
    fun muteZerosBufferAndLevels() {
        val buf = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
        AudioMath.fillTestToneStereoPcm(buf, 0L)
        val levels = AudioMath.applyGainAndMeasureStereoRms(buf, buf.size, gain = 1.0f, muted = true)
        assertEquals(0f, levels.left, 0f)
        assertEquals(0f, levels.right, 0f)
        assertTrue(buf.all { it == 0.toByte() })
    }

    @Test
    fun testToneProducesBalancedStereoLevels() {
        val buf = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
        val next = AudioMath.fillTestToneStereoPcm(buf, 0L)
        assertEquals(AudioProtocol.FRAMES_PER_UDP_PACKET.toLong(), next)

        val levels = AudioMath.applyGainAndMeasureStereoRms(buf, buf.size, gain = 1.0f, muted = false)
        assertTrue("Left RMS should be audible, was ${levels.left}", levels.left > 0.1f)
        assertTrue("Right RMS should be audible, was ${levels.right}", levels.right > 0.1f)
    }

    @Test
    fun gainScalingSoftLimitsWithoutClipping() {
        val buf = byteArrayOf(0x00, 0x60, 0x00, 0xA0.toByte()) // +24576 L, -24576 R
        AudioMath.applyGainAndMeasureStereoRms(buf, buf.size, gain = 2.0f, muted = false)
        val outL = ((buf[1].toInt() shl 8) or (buf[0].toInt() and 0xFF)).toShort().toInt()
        val outR = ((buf[3].toInt() shl 8) or (buf[2].toInt() and 0xFF)).toShort().toInt()
        assertTrue("Expected soft-limited positive L below 32767, got $outL", outL in 28000..31000)
        assertTrue("Expected soft-limited negative R above -32768, got $outR", outR in -31000..-28000)
    }

    @Test
    fun resampleAndMonoConversionProduceExpectedLengths() {
        val frames = AudioProtocol.FRAMES_PER_UDP_PACKET
        val src = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET) // 340 stereo frames at 48 kHz
        AudioMath.fillTestToneStereoPcm(src, 0L, 48_000)
        val out24 = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
        val bytes24 = AudioMath.resampleStereoPcm16(src, 0, src.size, 48_000, 24_000, out24)
        assertEquals((frames / 2) * 4, bytes24)

        val out16 = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
        val bytes16 = AudioMath.resampleStereoPcm16(src, 0, src.size, 48_000, 16_000, out16)
        val exp16 = frames / 3
        assertTrue("Expected ~$exp16 frames at 16 kHz, got ${bytes16 / 4}", bytes16 / 4 in (exp16 - 2)..(exp16 + 2))

        val mono = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET / 2)
        val monoBytes = AudioMath.stereoToMonoPcm16(src, 0, src.size, mono)
        assertEquals(frames * 2, monoBytes)

        val backStereo = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET)
        val backBytes = AudioMath.monoToStereoPcm16(mono, 0, monoBytes, backStereo)
        assertEquals(src.size, backBytes)
    }

    @Test
    fun adpcmCompressesFourToOneWithAccurateRoundTrip() {
        val frames = AudioProtocol.FRAMES_PER_UDP_PACKET
        val pcm = ByteArray(frames * 4)
        AudioMath.fillTestToneStereoPcm(pcm, 0L, 48_000)
        val adpcm = ByteArray(AdpcmCodec.STATE_HEADER_BYTES + frames)
        val state = intArrayOf(0, 0)
        // Warm up step-size index on first packet (real streams keep stepState across packets)
        AdpcmCodec.encodeStereo(pcm, 0, pcm.size, adpcm, 0, state)
        val encLen = AdpcmCodec.encodeStereo(pcm, 0, pcm.size, adpcm, 0, state)
        assertEquals(AdpcmCodec.STATE_HEADER_BYTES + frames, encLen)
        assertTrue("Expected ~4:1 compression, enc=$encLen vs pcm=${pcm.size}", encLen * 3 < pcm.size)

        val decoded = ByteArray(pcm.size)
        val decLen = AdpcmCodec.decodeStereo(adpcm, 0, encLen, decoded)
        assertEquals(pcm.size, decLen)

        // Verify correlation / RMS error is low
        var errSq = 0.0
        var sigSq = 0.0
        var i = 0
        while (i + 3 < pcm.size) {
            val orig = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble()
            val dec = ((decoded[i + 1].toInt() shl 8) or (decoded[i].toInt() and 0xFF)).toShort().toDouble()
            val d = orig - dec
            errSq += d * d
            sigSq += orig * orig
            i += 4
        }
        val relErr = kotlin.math.sqrt(errSq / sigSq.coerceAtLeast(1.0))
        assertTrue("Expected low ADPCM error < 0.08, got $relErr", relErr < 0.08)
    }
}

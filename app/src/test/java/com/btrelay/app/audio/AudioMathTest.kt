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
    fun gainScalingClampsWithoutOverflow() {
        val buf = byteArrayOf(0x00, 0x60, 0x00, 0xA0.toByte()) // +24576 L, -24576 R
        AudioMath.applyGainAndMeasureStereoRms(buf, buf.size, gain = 2.0f, muted = false)
        val outL = ((buf[1].toInt() shl 8) or (buf[0].toInt() and 0xFF)).toShort().toInt()
        val outR = ((buf[3].toInt() shl 8) or (buf[2].toInt() and 0xFF)).toShort().toInt()
        assertEquals(32767, outL)
        assertEquals(-32768, outR)
    }
}

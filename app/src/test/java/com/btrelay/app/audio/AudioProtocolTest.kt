package com.btrelay.app.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioProtocolTest {

    @Test
    fun encodeAndDecodeBtr1RoundTrip48kAnd44k() {
        val pcm = ByteArray(AudioProtocol.PAYLOAD_BYTES_PER_PACKET) { i -> (i % 127).toByte() }
        val out = ByteArray(AudioProtocol.HEADER_SIZE + pcm.size)

        val len48 = AudioProtocol.encodeAudioPacket(
            sequence = 42,
            pcm = pcm,
            offset = 0,
            length = pcm.size,
            isMuted = true,
            outBuffer = out,
            sampleRate = 48_000,
            channels = 2
        )
        assertEquals(AudioProtocol.HEADER_SIZE + pcm.size, len48)
        val dec48 = AudioProtocol.decodeAudioPacket(out, len48)
        assertNotNull(dec48)
        assertEquals(42, dec48!!.sequence)
        assertEquals(48_000, dec48.sampleRate)
        assertEquals(2, dec48.channels)
        assertTrue(dec48.isMuted)
        assertArrayEquals(pcm, dec48.pcmBytes)

        val len44 = AudioProtocol.encodeAudioPacket(
            sequence = 7,
            pcm = pcm,
            offset = 0,
            length = pcm.size,
            isMuted = false,
            outBuffer = out,
            sampleRate = 44_100,
            channels = 2,
            isMulticast = true,
            channelRole = com.btrelay.app.model.ChannelRole.CENTER
        )
        val dec44 = AudioProtocol.decodeAudioPacket(out, len44)
        assertNotNull(dec44)
        assertEquals(44_100, dec44!!.sampleRate)
        assertFalse(dec44.isMuted)
        assertTrue(dec44.isMulticast)
        assertEquals(com.btrelay.app.model.ChannelRole.CENTER, dec44.channelRole)

        val monoPcm = ByteArray(256 * 2) { i -> (i % 97).toByte() }
        val monoLen = AudioProtocol.encodeAudioPacket(
            sequence = 99,
            pcm = monoPcm,
            offset = 0,
            length = monoPcm.size,
            isMuted = false,
            outBuffer = out,
            sampleRate = 24_000,
            channels = 1,
            channelRole = com.btrelay.app.model.ChannelRole.LFE
        )
        val decMono = AudioProtocol.decodeAudioPacket(out, monoLen)
        assertNotNull(decMono)
        assertEquals(1, decMono!!.channels)
        assertEquals(24_000, decMono.sampleRate)
        assertEquals(com.btrelay.app.model.ChannelRole.LFE, decMono.channelRole)
        assertArrayEquals(monoPcm, decMono.pcmBytes)
    }

    @Test
    fun decodeRawPcmFallbackAlignsToStereoFrame() {
        val raw = ByteArray(103) { 0x11 } // 103 -> aligned down to 100 bytes
        val decoded = AudioProtocol.decodeAudioPacket(raw, raw.size)
        assertNotNull(decoded)
        assertEquals(-1, decoded!!.sequence)
        assertEquals(AudioProtocol.SAMPLE_RATE, decoded.sampleRate)
        assertEquals(100, decoded.pcmLength)
        assertFalse(decoded.isMuted)
        assertFalse(decoded.isMulticast)
    }

    @Test
    fun discoveryBeaconRoundTripAndValidation() {
        val beacon = AudioProtocol.buildDiscoveryBeacon(
            hostName = "Moto|Edge 50 Pro",
            streamPort = 5005,
            controlPort = 5006,
            inputLabel = "BT|Sink",
            surroundMode = com.btrelay.app.model.SurroundMode.SURROUND_7_1
        )
        val parsed = AudioProtocol.parseDiscoveryBeacon(beacon, beacon.size)
        assertNotNull(parsed)
        assertEquals("Moto Edge 50 Pro", parsed!!.hostName)
        assertEquals(5005, parsed.streamPort)
        assertEquals(5006, parsed.controlPort)
        assertEquals("BT Sink", parsed.inputLabel)
        assertEquals(com.btrelay.app.model.SurroundMode.SURROUND_7_1, parsed.surroundMode)

        val legacy5 = "BTRD|OldHost|5005|5006|Wi-Fi".toByteArray()
        val parsedLegacy = AudioProtocol.parseDiscoveryBeacon(legacy5, legacy5.size)
        assertNotNull(parsedLegacy)
        assertEquals(com.btrelay.app.model.SurroundMode.STEREO, parsedLegacy!!.surroundMode)

        val bad = "BTRD|Host|99|5006|Test".toByteArray()
        assertNull(AudioProtocol.parseDiscoveryBeacon(bad, bad.size))
    }

    @Test
    fun joinMessageSupportsMulticastVerificationAndLegacyFormats() {
        val msg = String(
            AudioProtocol.buildJoinMessage(
                clientId = "abc123",
                clientName = "Pixel",
                listenPort = 5005,
                joinedMulticast = true,
                multicastVerified = true,
                requestedChannel = com.btrelay.app.model.ChannelRole.SURROUND_LEFT
            )
        )
        val parsed = AudioProtocol.parseJoinMessage(msg)
        assertNotNull(parsed)
        assertEquals("abc123", parsed!!.clientId)
        assertEquals("Pixel", parsed.clientName)
        assertEquals(5005, parsed.listenPort)
        assertTrue(parsed.joinedMulticast)
        assertTrue(parsed.multicastVerified)
        assertEquals(com.btrelay.app.model.ChannelRole.SURROUND_LEFT, parsed.requestedChannel)

        val legacy6 = AudioProtocol.parseJoinMessage("BTRJ|old6|Phone B|5005|1|1")
        assertNotNull(legacy6)
        assertEquals(com.btrelay.app.model.ChannelRole.FULL_STEREO, legacy6!!.requestedChannel)

        val legacy5 = AudioProtocol.parseJoinMessage("BTRJ|old5|Phone B|5005|1")
        assertNotNull(legacy5)
        assertTrue(legacy5!!.joinedMulticast)
        assertFalse(legacy5.multicastVerified)

        val legacy4 = AudioProtocol.parseJoinMessage("BTRJ|old1|Phone B|5005")
        assertNotNull(legacy4)
        assertFalse(legacy4!!.joinedMulticast)
        assertFalse(legacy4.multicastVerified)
    }

    @Test
    fun sequenceDeduplicatorRejectsDuplicatesAndHandlesRestart() {
        val dedup = AudioProtocol.SequenceDeduplicator(windowSize = 4)
        assertTrue(dedup.accept(-1)) // raw PCM always accepted
        assertTrue(dedup.accept(-1))
        assertTrue(dedup.accept(10))
        assertFalse(dedup.accept(10))
        assertTrue(dedup.accept(11))
        assertTrue(dedup.accept(12))
        assertTrue(dedup.accept(13))
        assertFalse(dedup.accept(11))
        // Window rotated past 10 -> host restart/wrap accepts old values cleanly
        assertTrue(dedup.accept(14))
        assertTrue(dedup.accept(10))
        dedup.reset()
        assertTrue(dedup.accept(10))
    }

    @Test
    fun parseHostAndPortHandlesOptionalPort() {
        val plain = NetworkUtils.parseHostAndPort(" 192.168.1.42 ", 5005)
        assertEquals("192.168.1.42", plain.host)
        assertEquals(5005, plain.port)

        val withPort = NetworkUtils.parseHostAndPort("192.168.1.42:5100", 5005)
        assertEquals("192.168.1.42", withPort.host)
        assertEquals(5100, withPort.port)

        val badPort = NetworkUtils.parseHostAndPort("192.168.1.42:99", 5005)
        assertEquals("192.168.1.42:99", badPort.host)
        assertEquals(5005, badPort.port)
    }
}

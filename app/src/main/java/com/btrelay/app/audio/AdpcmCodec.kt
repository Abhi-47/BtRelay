package com.btrelay.app.audio

/**
 * Zero-lookahead (0.00 ms algorithmic delay) self-contained stereo IMA-ADPCM 4:1 codec.
 *
 * Wire layout per packet (all little-endian, completely self-contained so packet loss never drifts):
 *   bytes 0..1 : predL (int16)
 *   bytes 2..3 : predR (int16)
 *   byte  4    : indexL (0..88)
 *   byte  5    : indexR (0..88)
 *   bytes 6..  : 1 byte per stereo frame -> low nibble = L code (0..15), high nibble = R code (0..15)
 *
 * Compresses 48 kHz stereo PCM (1536 kbps, 1360 B/packet) -> ~390 kbps (346 B/packet) to slash
 * 2.4 GHz Wi-Fi airtime & jitter bursts by 4x without adding any buffering delay.
 */
object AdpcmCodec {
    const val STATE_HEADER_BYTES = 6

    private val INDEX_TABLE = intArrayOf(
        -1, -1, -1, -1, 2, 4, 6, 8,
        -1, -1, -1, -1, 2, 4, 6, 8
    )

    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
        34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
        724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
        3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )

    private fun encodeSample(sample: Int, state: IntArray, idxOffset: Int): Int {
        var pred = state[idxOffset]
        var index = state[idxOffset + 1]
        var diff = sample - pred
        var code = 0
        if (diff < 0) {
            code = 8
            diff = -diff
        }
        val step = STEP_TABLE[index]
        var vpdiff = step ushr 3
        if (diff >= step) {
            code = code or 4
            diff -= step
            vpdiff += step
        }
        val step2 = step ushr 1
        if (diff >= step2) {
            code = code or 2
            diff -= step2
            vpdiff += step2
        }
        val step4 = step ushr 2
        if (diff >= step4) {
            code = code or 1
            vpdiff += step4
        }
        pred = if ((code and 8) != 0) pred - vpdiff else pred + vpdiff
        pred = pred.coerceIn(-32768, 32767)
        index = (index + INDEX_TABLE[code]).coerceIn(0, 88)
        state[idxOffset] = pred
        state[idxOffset + 1] = index
        return code and 0x0F
    }

    private fun decodeSample(code: Int, state: IntArray, idxOffset: Int): Int {
        var pred = state[idxOffset]
        var index = state[idxOffset + 1]
        val step = STEP_TABLE[index]
        var vpdiff = step ushr 3
        if ((code and 4) != 0) vpdiff += step
        if ((code and 2) != 0) vpdiff += step ushr 1
        if ((code and 1) != 0) vpdiff += step ushr 2
        pred = if ((code and 8) != 0) pred - vpdiff else pred + vpdiff
        pred = pred.coerceIn(-32768, 32767)
        index = (index + INDEX_TABLE[code and 0x0F]).coerceIn(0, 88)
        state[idxOffset] = pred
        state[idxOffset + 1] = index
        return pred
    }

    /**
     * Decodes a self-contained stereo IMA-ADPCM payload from [src] at [srcOffset] into [outPcm]
     * as interleaved PCM16LE stereo. Returns number of PCM bytes written (0 if malformed).
     */
    fun decodeStereo(src: ByteArray, srcOffset: Int, srcLen: Int, outPcm: ByteArray): Int {
        val frames = srcLen - STATE_HEADER_BYTES
        if (frames <= 0 || frames * 4 > outPcm.size) return 0

        val predL = ((src[srcOffset + 1].toInt() shl 8) or (src[srcOffset].toInt() and 0xFF)).toShort().toInt()
        val predR = ((src[srcOffset + 3].toInt() shl 8) or (src[srcOffset + 2].toInt() and 0xFF)).toShort().toInt()
        val idxL = (src[srcOffset + 4].toInt() and 0xFF).coerceIn(0, 88)
        val idxR = (src[srcOffset + 5].toInt() and 0xFF).coerceIn(0, 88)
        val state = intArrayOf(predL, idxL, predR, idxR)

        var inPos = srcOffset + STATE_HEADER_BYTES
        var outPos = 0
        for (i in 0 until frames) {
            val packed = src[inPos++].toInt() and 0xFF
            val sL = decodeSample(packed and 0x0F, state, 0)
            val sR = decodeSample((packed ushr 4) and 0x0F, state, 2)
            outPcm[outPos] = (sL and 0xFF).toByte()
            outPcm[outPos + 1] = ((sL ushr 8) and 0xFF).toByte()
            outPcm[outPos + 2] = (sR and 0xFF).toByte()
            outPcm[outPos + 3] = ((sR ushr 8) and 0xFF).toByte()
            outPos += 4
        }
        return outPos
    }

    /**
     * Encodes interleaved PCM16LE stereo into a self-contained IMA-ADPCM payload.
     * Note: first frame initializes predictor exactly, keeping step state across packets.
     */
    fun encodeStereo(
        pcm: ByteArray,
        pcmOffset: Int,
        pcmLen: Int,
        outAdpcm: ByteArray,
        outOffset: Int,
        stepState: IntArray // [idxL, idxR], mutated across calls for smooth step adaptation
    ): Int {
        val frames = pcmLen / 4
        if (frames <= 0 || outOffset + STATE_HEADER_BYTES + frames > outAdpcm.size) return 0

        val initL = ((pcm[pcmOffset + 1].toInt() shl 8) or (pcm[pcmOffset].toInt() and 0xFF)).toShort().toInt()
        val initR = ((pcm[pcmOffset + 3].toInt() shl 8) or (pcm[pcmOffset + 2].toInt() and 0xFF)).toShort().toInt()
        val initIdxL = stepState[0].coerceIn(0, 88)
        val initIdxR = stepState[1].coerceIn(0, 88)

        outAdpcm[outOffset] = (initL and 0xFF).toByte()
        outAdpcm[outOffset + 1] = ((initL ushr 8) and 0xFF).toByte()
        outAdpcm[outOffset + 2] = (initR and 0xFF).toByte()
        outAdpcm[outOffset + 3] = ((initR ushr 8) and 0xFF).toByte()
        outAdpcm[outOffset + 4] = initIdxL.toByte()
        outAdpcm[outOffset + 5] = initIdxR.toByte()

        val state = intArrayOf(initL, initIdxL, initR, initIdxR)
        var inPos = pcmOffset
        var outPos = outOffset + STATE_HEADER_BYTES
        for (i in 0 until frames) {
            val sL = ((pcm[inPos + 1].toInt() shl 8) or (pcm[inPos].toInt() and 0xFF)).toShort().toInt()
            val sR = ((pcm[inPos + 3].toInt() shl 8) or (pcm[inPos + 2].toInt() and 0xFF)).toShort().toInt()
            inPos += 4
            val cL = encodeSample(sL, state, 0)
            val cR = encodeSample(sR, state, 2)
            outAdpcm[outPos++] = (cL or (cR shl 4)).toByte()
        }
        stepState[0] = state[1]
        stepState[1] = state[3]
        return STATE_HEADER_BYTES + frames
    }
}

package com.example.btchat.core

import kotlin.math.max
import kotlin.math.min

/**
 * IMA ADPCM, 4 bits per sample, mono. Used for the sound of a shared screen: 16 kHz becomes
 * about 8 KB/s, which fits next to the video on a Bluetooth link.
 *
 * Every block starts with the coder's state (predictor + step index), so a block can be
 * decoded on its own and one lost block never damages the next one.
 *
 * Block layout: [predictor hi][predictor lo][step index] + BLOCK_SAMPLES / 2 bytes of nibbles.
 */
object Adpcm {
    const val SAMPLE_RATE = 16_000
    const val BLOCK_SAMPLES = 512
    const val HEADER = 3
    const val BLOCK_BYTES = HEADER + BLOCK_SAMPLES / 2

    private val STEP = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
        19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
        50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
        130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
        337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
        876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
        2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
        5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    )
    private val ADJUST = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

    class Encoder {
        private var pred = 0
        private var index = 0

        /** Encodes exactly BLOCK_SAMPLES samples from [pcm] into [out] (at least BLOCK_BYTES long). Returns the bytes written. */
        fun encode(pcm: ShortArray, out: ByteArray): Int {
            require(pcm.size >= BLOCK_SAMPLES && out.size >= BLOCK_BYTES)
            out[0] = (pred shr 8).toByte()
            out[1] = pred.toByte()
            out[2] = index.toByte()
            var o = HEADER
            var i = 0
            while (i < BLOCK_SAMPLES) {
                val lo = nibble(pcm[i].toInt())
                val hi = nibble(pcm[i + 1].toInt())
                out[o++] = (lo or (hi shl 4)).toByte()
                i += 2
            }
            return o
        }

        private fun nibble(sample: Int): Int {
            var diff = sample - pred
            var code = 0
            if (diff < 0) {
                code = 8
                diff = -diff
            }
            var step = STEP[index]
            var vp = step shr 3
            if (diff >= step) {
                code = code or 4
                diff -= step
                vp += step
            }
            step = step shr 1
            if (diff >= step) {
                code = code or 2
                diff -= step
                vp += step
            }
            step = step shr 1
            if (diff >= step) {
                code = code or 1
                vp += step
            }
            pred = clamp16(if (code and 8 != 0) pred - vp else pred + vp)
            index = min(88, max(0, index + ADJUST[code and 7]))
            return code
        }
    }

    /** Decodes one block into [out]. Returns the number of samples written, or 0 if the block is malformed. */
    fun decode(data: ByteArray, len: Int, out: ShortArray): Int {
        if (len < HEADER || len > data.size) return 0
        val samples = (len - HEADER) * 2
        if (samples > out.size) return 0
        var pred = (data[0].toInt() shl 8) or (data[1].toInt() and 0xFF)
        var index = min(88, max(0, data[2].toInt() and 0xFF))
        var n = 0
        for (k in HEADER until len) {
            val b = data[k].toInt() and 0xFF
            for (half in 0..1) {
                val code = if (half == 0) b and 0x0F else b shr 4
                val step = STEP[index]
                var vp = step shr 3
                if (code and 4 != 0) vp += step
                if (code and 2 != 0) vp += step shr 1
                if (code and 1 != 0) vp += step shr 2
                pred = clamp16(if (code and 8 != 0) pred - vp else pred + vp)
                index = min(88, max(0, index + ADJUST[code and 7]))
                out[n++] = pred.toShort()
            }
        }
        return n
    }

    private fun clamp16(v: Int): Int = min(32767, max(-32768, v))
}

object ShareMath {
    /**
     * Size of the video we send for a screen of [w] x [h] pixels: never bigger than [maxEdge] on the long side,
     * never upscaled, and a multiple of 16 on both sides because that is what every phone's encoder accepts.
     */
    fun encodedSize(w: Int, h: Int, maxEdge: Int): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 16 to 16
        val scale = min(1.0, maxEdge.toDouble() / max(w, h))
        val ew = max(16, ((w * scale).toInt() / 16) * 16)
        val eh = max(16, ((h * scale).toInt() / 16) * 16)
        return ew to eh
    }
}

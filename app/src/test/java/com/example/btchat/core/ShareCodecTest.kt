package com.example.btchat.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin

class ShareCodecTest {
    private val n = Adpcm.BLOCK_SAMPLES

    private fun tone(blocks: Int) = ShortArray(n * blocks) { (sin(it * 2 * PI * 440 / Adpcm.SAMPLE_RATE) * 12000).toInt().toShort() }

    /** Encodes [src] block by block; returns the encoded blocks. */
    private fun encodeAll(src: ShortArray): List<ByteArray> {
        val enc = Adpcm.Encoder()
        val block = ShortArray(n)
        val out = ByteArray(Adpcm.BLOCK_BYTES)
        return (0 until src.size / n).map { b ->
            src.copyInto(block, 0, b * n, (b + 1) * n)
            val len = enc.encode(block, out)
            assertEquals(Adpcm.BLOCK_BYTES, len)
            out.copyOf(len)
        }
    }

    @Test
    fun soundSurvivesTheRoundTrip() {
        val src = tone(8)
        val dec = ShortArray(src.size)
        val tmp = ShortArray(n)
        encodeAll(src).forEachIndexed { b, bytes ->
            assertEquals(n, Adpcm.decode(bytes, bytes.size, tmp))
            tmp.copyInto(dec, b * n)
        }
        var signal = 0.0
        var noise = 0.0
        for (i in src.indices) {
            signal += src[i].toDouble() * src[i]
            val e = (src[i] - dec[i]).toDouble()
            noise += e * e
        }
        val snr = 10 * log10(signal / noise)
        assertTrue("signal-to-noise was $snr dB", snr > 20)
    }

    @Test
    fun everyBlockDecodesOnItsOwn() {
        val src = tone(8)
        val blocks = encodeAll(src)
        val inSequence = ShortArray(n)
        val alone = ShortArray(n)
        // Decoding block 5 without ever having seen blocks 0..4 must give the same samples as decoding it in order.
        Adpcm.decode(blocks[5], blocks[5].size, alone)
        val dec = ShortArray(src.size)
        blocks.forEachIndexed { b, bytes ->
            Adpcm.decode(bytes, bytes.size, inSequence)
            inSequence.copyInto(dec, b * n)
        }
        assertTrue(alone.contentEquals(dec.copyOfRange(5 * n, 6 * n)))
    }

    @Test
    fun brokenBlocksAreRejectedNotCrashed() {
        val out = ShortArray(n)
        assertEquals(0, Adpcm.decode(ByteArray(2), 2, out))
        assertEquals(0, Adpcm.decode(ByteArray(Adpcm.BLOCK_BYTES), Adpcm.BLOCK_BYTES + 1, out))
        assertEquals(0, Adpcm.decode(ByteArray(Adpcm.BLOCK_BYTES), Adpcm.BLOCK_BYTES, ShortArray(10)))
    }

    @Test
    fun silenceStaysSilent() {
        val blocks = encodeAll(ShortArray(n * 2))
        val out = ShortArray(n)
        Adpcm.decode(blocks[1], blocks[1].size, out)
        assertTrue(out.all { it.toInt() in -8..8 })
    }

    @Test
    fun videoSizeFitsTheLinkAndTheEncoder() {
        assertEquals(432 to 960, ShareMath.encodedSize(1080, 2400, 960))
        assertEquals(960 to 432, ShareMath.encodedSize(2400, 1080, 960))
        // Never upscaled, always a multiple of 16.
        assertEquals(96 to 192, ShareMath.encodedSize(100, 200, 960))
        for ((w, h) in listOf(1080 to 2340, 720 to 1600, 1440 to 3200, 1200 to 1920, 1600 to 2560)) {
            val (ew, eh) = ShareMath.encodedSize(w, h, 960)
            assertTrue(ew % 16 == 0 && eh % 16 == 0)
            assertTrue(maxOf(ew, eh) <= 960)
        }
        assertEquals(16 to 16, ShareMath.encodedSize(0, 0, 960))
    }
}

package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.math.log2
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What the FLAC encoder makes of audio that needs more than the usual parts of the format. */
class FlacEncodeTest {

    private val efforts = intArrayOf(0, 5, 8)

    @Test
    fun loudNoiseTakesAboutAsManyBitsAsItHolds() {
        // Even noise of so many bits cannot be stored in fewer. A Rice code takes up to half a bit more.
        for (depth in intArrayOf(16, 24)) for (bits in 8..depth) for (effort in efforts) {
            val random = Random(bits)
            val half = 1 shl (bits - 1)
            val samples = IntArray(20_000) { random.nextInt(-half, half) }
            val size = audioBytes(samples, 1, depth, effort)
            val least = samples.size / 8.0 * log2(2.0 * half)
            assertTrue(size < least + samples.size / 8.0 * 0.55 + 200, "$bits bits of noise in $depth at effort $effort: $size bytes for $least")
            assertTrue(size < samples.size * depth / 8 + 200, "$bits bits of noise in $depth at effort $effort grew to $size")
        }
    }

    @Test
    fun zeroLowBitsCostNothing() {
        val random = Random(336)
        for (channels in 1..2) {
            val samples = IntArray(20_000) { (9_000 * sin(it / channels * 0.031 + it % channels) + random.nextInt(-40, 40)).toInt() }
            for (effort in efforts) {
                val plain = audioBytes(samples, channels, 16, effort)
                val shifted = audioBytes(IntArray(samples.size) { samples[it] shl 8 }, channels, 24, effort)
                assertTrue(shifted < plain * 1.02, "$channels channels at effort $effort: $shifted bytes for $plain")
            }
        }
    }

    @Test
    fun oneOddSampleKeepsTheLowBitsOfItsBlock() {
        val samples = IntArray(3 * 4_096) { (100_000 * sin(it * 0.05)).toInt() shl 5 }
        samples[4_096 + 1_234]++
        for (effort in efforts) {
            val bytes = encode(samples, 1, 24, effort)
            // Six bytes of frame header, then a subframe header that ends in the flag, then the count less one in unary.
            val frames = FlacContainerFixtures.frames(bytes)
            assertEquals(listOf(1, 0, 1), frames.map { it[6].toInt() and 1 }, "effort $effort")
            assertEquals(5, frames[0][7].countLeadingZeroBits() + 1)
            assertDecodes(samples, bytes, 1)
        }
    }

    @Test
    fun everyNumberOfWastedBitsComesBack() {
        val random = Random(23)
        for (depth in intArrayOf(8, 16, 24)) for (wasted in 0 until depth) for (channels in 1..3) for (effort in efforts) {
            val half = 1 shl (depth - wasted - 1)
            val samples = IntArray(600) { random.nextInt(-half, half) shl wasted }
            assertDecodes(samples, encode(samples, channels, depth, effort), channels)
        }
    }

    /** Encodes [samples], checks that they come back, and returns the size of the frames. */
    private fun audioBytes(samples: IntArray, channels: Int, depth: Int, effort: Int): Int {
        val bytes = encode(samples, channels, depth, effort)
        assertDecodes(samples, bytes, channels)
        return bytes.size - AudioKodec.probe(bytes).dataOffset.toInt()
    }

    private fun encode(samples: IntArray, channels: Int, depth: Int, effort: Int): ByteArray =
        AudioKodec.encode(samples.asIntPcmSource(AudioFormat(44_100, channels), depth), EncodeTarget.flac(depth, effort))

    private fun assertDecodes(samples: IntArray, bytes: ByteArray, channels: Int) {
        AudioKodec.open(bytes).use { decoder ->
            val access = assertIs<IntPcmAccess>(decoder)
            var at = 0
            while (true) {
                val block = access.nextIntFrame() ?: break
                for (i in 0 until block.frameCount * channels) assertEquals(samples[at++], block.samples[i], "sample ${at - 1}")
            }
            assertEquals(samples.size, at)
        }
        assertEquals(true, AudioKodec.verifyFlacMd5(bytes))
    }
}

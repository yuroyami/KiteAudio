package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.math.log2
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

    /** Encodes [samples], checks that they come back, and returns the size of the frames. */
    private fun audioBytes(samples: IntArray, channels: Int, depth: Int, effort: Int): Int {
        val bytes = AudioKodec.encode(samples.asIntPcmSource(AudioFormat(44_100, channels), depth), EncodeTarget.flac(depth, effort))
        AudioKodec.open(bytes).use { decoder ->
            val access = assertIs<IntPcmAccess>(decoder)
            var at = 0
            while (true) {
                val block = access.nextIntFrame() ?: break
                for (i in 0 until block.frameCount * channels) assertEquals(samples[at], block.samples[i], "sample ${at++}")
            }
            assertEquals(samples.size, at)
        }
        return bytes.size - AudioKodec.probe(bytes).dataOffset.toInt()
    }
}

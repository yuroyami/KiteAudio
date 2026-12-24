package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.codec.G711Codec
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals

class G711EncodeTest {

    @Test
    fun muLawTreatsBothSignsAlike() {
        for (x in 1..32_767) {
            assertEquals(G711Codec.encodeMuLaw(x) xor 0x80, G711Codec.encodeMuLaw(-x), "$x")
        }
    }

    @Test
    fun muLawTakesTheNearestOfItsValues() {
        val levels = (0..255).map { G711Codec.decodeMuLaw(it) }.distinct().sorted()
        assertEquals(255, levels.size)
        var next = 0
        for (x in -32_768..32_767) {
            while (next < levels.size && levels[next] < x) next++
            val nearest = minOf(
                if (next < levels.size) levels[next] - x else Int.MAX_VALUE,
                if (next > 0) x - levels[next - 1] else Int.MAX_VALUE,
            )
            assertEquals(nearest, abs(G711Codec.decodeMuLaw(G711Codec.encodeMuLaw(x)) - x), "$x")
        }
    }

    @Test
    fun everyMuLawCodeSurvivesDecodingAndEncoding() {
        for (code in 0..255) {
            // 0x7F is the second zero, and a decoded zero has no sign to keep.
            val expected = if (code == 0x7F) 0xFF else code
            assertEquals(expected, G711Codec.encodeMuLaw(G711Codec.decodeMuLaw(code)), "$code")
        }
    }

    @Test
    fun floatsRoundToTheNearest16BitSampleFirst() {
        fun roundTrip(steps: Float, target: EncodeTarget): Float =
            AudioKodec.decode(AudioKodec.encode(floatArrayOf(steps / 32_768f), AudioFormat(8_000, 1), target)).samples[0] * 32_768f
        // The mu-law decision between 0 and 8 is at 4, and the A-law one between 8 and 24 is at 16.
        for ((sample, expected) in listOf(3.4f to 0f, 3.6f to 8f, -3.4f to 0f, -3.6f to -8f)) {
            assertEquals(expected, roundTrip(sample, EncodeTarget.wavMuLaw()), "$sample in mu-law")
        }
        for ((sample, expected) in listOf(15.4f to 8f, 15.6f to 24f, -16.4f to -8f, -16.6f to -24f)) {
            assertEquals(expected, roundTrip(sample, EncodeTarget.wavALaw()), "$sample in A-law")
        }
        assertEquals(0f, roundTrip(Float.NaN, EncodeTarget.wavMuLaw()))
        assertEquals(32_124f, roundTrip(Float.POSITIVE_INFINITY, EncodeTarget.wavMuLaw()))
        assertEquals(-32_124f, roundTrip(Float.NEGATIVE_INFINITY, EncodeTarget.wavMuLaw()))
    }
}

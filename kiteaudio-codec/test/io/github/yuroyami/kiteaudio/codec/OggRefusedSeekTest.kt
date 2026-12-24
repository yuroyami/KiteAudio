package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/** A seek that `allowSlowSeek = false` refuses leaves the decoder playing where it was. */
class OggRefusedSeekTest {

    @Test
    fun opusPlaysOnAfterARefusedSeek() = checkRefusal(AudioKodec.encode(tone(), FORMAT, EncodeTarget.opus()))

    @Test
    fun vorbisPlaysOnAfterARefusedSeek() = checkRefusal(AudioKodec.encode(tone(), FORMAT, EncodeTarget.vorbis()))

    @Test
    fun speexPlaysOnAfterARefusedSeek() = checkRefusal(OggSpeexTimingTest.onSeveralPages())

    private fun checkRefusal(stated: ByteArray) {
        val bytes = withoutPositions(stated)
        val options = DecodeOptions(allowSlowSeek = false)
        AudioKodec.open(bytes, options).use { decoder ->
            AudioKodec.open(bytes, options).use { untouched ->
                repeat(3) {
                    decoder.nextFrame()
                    untouched.nextFrame()
                }
                val far = assertNotNull(decoder.info.durationFrames) - 1
                assertFailsWith<UnsupportedFeatureException> { decoder.seek(far) }
                assertEquals(untouched.positionFrames, decoder.positionFrames, "the position after a refused seek")
                while (true) {
                    val expected = untouched.nextFrame()
                    val actual = decoder.nextFrame()
                    assertEquals(expected?.positionFrames, actual?.positionFrames)
                    if (expected == null || actual == null) break
                    assertContentEquals(expected.samples, actual.samples, "samples at ${expected.positionFrames}")
                }
            }
        }
    }

    /**
     * The stream with a position on its last page only, and 360 KB of another
     * stream behind its first audio page, so that only a long scan can seek.
     */
    private fun withoutPositions(stated: ByteArray): ByteArray {
        val pages = OggPageTools.split(stated)
        val firstAudio = pages.indexOfFirst { page -> (6 until 14).any { page[it].toInt() != 0 } }
        val out = ArrayList<ByteArray>()
        pages.forEachIndexed { index, page ->
            if (index >= firstAudio && index < pages.lastIndex) {
                page.fill(-1, 6, 14)
                OggPageTools.fix(page)
            }
            out += page
            if (index == 0) out += otherPage(sequence = 0, flags = 2, size = 40)
            if (index == firstAudio) for (i in 1..6) out += otherPage(sequence = i, flags = 0, size = 60_000)
        }
        out.add(out.size - 1, otherPage(sequence = 7, flags = 4, size = 40))
        return OggPageTools.join(out)
    }

    private fun otherPage(sequence: Int, flags: Int, size: Int): ByteArray =
        OggBuilder().page(OTHER_SERIAL, sequence, 0, flags, listOf(ByteArray(size) { 0x55 })).build()

    private fun tone(): FloatArray = FloatArray(4 * 48_000 * 2) { (0.3 * sin(it / 2 * 0.05 + it % 2)).toFloat() }

    private companion object {
        val FORMAT = AudioFormat(48_000, 2)
        const val OTHER_SERIAL = 0x0BAD
    }
}

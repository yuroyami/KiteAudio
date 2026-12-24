package io.github.yuroyami.kiteaudio.codec

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** RFC 3533 lets a stream end with a page that holds no packet and states no position. */
class OggFinalPageTest {

    @Test
    fun anEmptyLastPageChangesNeitherTheLengthNorTheSamples() {
        val files = mapOf(
            "Vorbis" to OggGranuleFixtures.vorbis(),
            "Vorbis on one page" to VorbisTest().file(),
            "FLAC" to OggGranuleFixtures.flac(),
            "Opus" to OggDamageFixtures.opus(),
            "Opus on one page with an end trim" to opusOnOnePage(),
            "Speex" to SpeexTest().narrowband(),
            "Speex on several pages" to OggSpeexTimingTest.onSeveralPages(),
        )
        for ((name, original) in files) {
            val info = AudioKodec.probe(original)
            val duration = assertNotNull(info.durationFrames, name)
            val expected = AudioKodec.decode(original)
            for ((ending, changed) in listOf(
                "no position" to OggPageTools.endOnAnEmptyPage(original),
                "the final position again" to OggPageTools.endOnAnEmptyPage(original, finalGranule(original)),
            )) {
                val what = "$name, an empty last page with $ending"
                for (tolerant in listOf(false, true)) {
                    val options = DecodeOptions(tolerant = tolerant)
                    val probed = AudioKodec.probe(changed, options)
                    assertEquals(duration, probed.durationFrames, what)
                    AudioKodec.open(changed, options).use { decoder ->
                        assertEquals(duration, decoder.durationFrames, what)
                        assertEquals(probed.bitrate, decoder.info.bitrate, what)
                        // The page adds 27 bytes to the audio.
                        val added = 27 * 8.0 * info.format.sampleRate / duration
                        val grown = assertNotNull(probed.bitrate, what) - assertNotNull(info.bitrate, what)
                        assertTrue(abs(grown - added) <= 1.0, "$what: the bitrate grew by $grown, not $added")
                        assertEquals(duration, decoder.seek(duration + 10_000), what)
                        assertNull(decoder.nextFrame(), what)
                    }
                    assertContentEquals(expected.samples, AudioKodec.decode(changed, options).samples, what)
                }
            }
        }
    }

    @Test
    fun aChainWithSuchALinkKeepsItsTotalLength() {
        val one = OggDamageFixtures.opus()
        val frames = assertNotNull(AudioKodec.probe(one).durationFrames)
        val chain = OggPageTools.endOnAnEmptyPage(one) + one
        assertEquals(2 * frames, AudioKodec.probe(chain).durationFrames)
        assertEquals((2 * frames).toInt(), AudioKodec.decode(chain).frames)
    }

    @Test
    fun aFlacStreamWithoutPositionsTakesItsLengthFromTheStreamHeader() {
        val pages = OggPageTools.split(OggGranuleFixtures.flac()).mapIndexed { index, page ->
            if (index < 2) page else page.copyOf().also { it.fill(-1, 6, 14) }.let(OggPageTools::fix)
        }
        val bytes = OggPageTools.join(pages)
        assertEquals(8192L, AudioKodec.probe(bytes).durationFrames)
        AudioKodec.open(bytes).use { decoder ->
            assertEquals(8192L, decoder.durationFrames)
            assertEquals(AudioKodec.probe(bytes).bitrate, decoder.info.bitrate)
        }
        assertEquals(8192, AudioKodec.decode(bytes).frames)
    }

    /** Eight packets of 960 samples on one page that ends 500 samples early. */
    private fun opusOnOnePage(): ByteArray {
        val packets = OggPageTools.packets(OggDamageFixtures.opus())
        return OggBuilder().page(31, 0, 0, 2, listOf(packets[0])).page(31, 1, 0, 0, listOf(packets[1]))
            .page(31, 2, 7_180, 4, packets.drop(2)).build()
    }

    private fun finalGranule(bytes: ByteArray): Long =
        OggDamageFixtures.granule(bytes, OggDamageFixtures.pages(bytes).last())
}

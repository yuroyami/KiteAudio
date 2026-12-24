package io.github.yuroyami.kiteaudio.codec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class OggSpeexTimingTest {

    /** The first page after the Speex headers belongs to the other stream here. */
    @Test
    fun anotherStreamInTheFileChangesNeitherTheTrimNorTheLength() {
        val alone = onSeveralPages()
        val muxed = OggPageTools.interleave(alone, OggDamageFixtures.opus())
        val expected = AudioKodec.decode(alone)
        assertEquals(7_920L, AudioKodec.probe(alone).durationFrames)
        assertEquals(7_920L, AudioKodec.probe(muxed).durationFrames)
        assertContentEquals(expected.samples, AudioKodec.decode(muxed).samples)
        for (target in listOf(0L, 1L, 3_000L, 7_900L)) {
            val (wanted, actual) = listOf(alone, muxed).map { bytes ->
                AudioKodec.open(bytes).use { decoder ->
                    assertEquals(target, decoder.seek(target))
                    assertNotNull(decoder.nextFrame()).let { it.samples.copyOf(it.sampleCount) }
                }
            }
            assertContentEquals(wanted, actual, "a seek to $target")
        }
    }

    companion object {
        /**
         * The narrowband fixture's packets of 160 samples, ten to a page, with
         * each position 40 samples before the end of the decoded audio. The
         * decoder drops those and its own lookahead of 40 at the start.
         */
        fun onSeveralPages(): ByteArray {
            val packets = OggPageTools.packets(SpeexTest().narrowband())
            val builder = OggBuilder().page(77, 0, 0, 2, listOf(packets[0])).page(77, 1, 0, 0, listOf(packets[1]))
            val groups = packets.drop(2).take(50).chunked(10)
            groups.forEachIndexed { index, group ->
                val last = index == groups.lastIndex
                builder.page(77, index + 2, (index + 1) * 1_600L - 40, if (last) 4 else 0, group)
            }
            return builder.build()
        }
    }
}

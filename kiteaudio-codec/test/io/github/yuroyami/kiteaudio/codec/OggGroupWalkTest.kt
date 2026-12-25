package io.github.yuroyami.kiteaudio.codec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The streams beside the audio in one Ogg group are checked in one walk, however many there are. */
class OggGroupWalkTest {
    @Test
    fun manyStreamsInAGroupDoNotMultiplyTheReads() {
        for (extra in listOf(1, 16, 255)) {
            val file = group(extra) + OggChainFixtures.opus(9_000, 0, 2_880)
            val source = MeteredSource(file)
            assertEquals(PAGES * 960L + 2_880, AudioKodec.probe(source).durationFrames)
            HostileFileTools.assertReadAtMost(3.0, file.size, source, "$extra extra streams")
        }
    }

    @Test
    fun everyOneOfThemHasToEndInOrder() {
        val next = OggChainFixtures.opus(9_000, 0, 2_880)
        assertFailsWith<CorruptStreamException> { AudioKodec.probe(group(16, unended = 5) + next) }
        assertFailsWith<CorruptStreamException> { AudioKodec.probe(group(16, skipped = 5) + next) }
    }

    /** One Opus stream among [extra] others, of which [unended] has no last page and [skipped] a gap in front of it. */
    private fun group(extra: Int, unended: Int = -1, skipped: Int = -1): ByteArray {
        val head = "OpusHead".encodeToByteArray() + byteArrayOf(1, 1, 0, 0) + byteArrayOf(0x80.toByte(), 0xBB.toByte(), 0, 0, 0, 0, 0)
        val builder = OggBuilder().page(1, 0, 0, 2, listOf(head))
        for (i in 0 until extra) builder.page(100 + i, 0, 0, 2, listOf("Unknown".encodeToByteArray()))
        builder.page(1, 1, 0, 0, listOf("OpusTags".encodeToByteArray() + ByteArray(8)))
        for (i in 0 until PAGES) builder.page(1, i + 2, (i + 1) * 960L, if (i == PAGES - 1) 4 else 0, listOf(PADDED))
        for (i in 0 until extra) if (i != unended) builder.page(100 + i, if (i == skipped) 2 else 1, 0, 4, listOf(byteArrayOf(0)))
        return builder.build()
    }

    private companion object {
        const val PAGES = 200

        /** A 20 ms packet of one silent frame and 10,160 bytes of padding, RFC 6716 section 3.2.5. */
        val PADDED = byteArrayOf(0xFB.toByte(), 0x41) + ByteArray(40) { -1 } + ByteArray(1) + ByteArray(40 * 254)
    }
}

package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.vorbis.VorbisBitReader
import io.github.yuroyami.kiteaudio.codec.internal.vorbis.VorbisCodebook
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** An ordered codebook states millions of entries in a few bytes, so the setup as a whole has a limit. */
class VorbisSetupLimitTest {
    @Test
    fun aSetupOfMoreEntriesThanAnyEncoderWritesIsProbedButNotOpened() {
        for (bits in listOf(19, 22)) {
            val file = link(1, bits)
            assertTrue(file.size < 300)
            for (options in HostileFileTools.MODES) {
                assertEquals(AudioCodec.VORBIS, AudioKodec.probe(file, options).codec)
                val failure = assertFailsWith<UnsupportedFeatureException> { AudioKodec.open(file, options) }
                assertTrue("codebook entries" in failure.message.orEmpty(), failure.message)
            }
        }
    }

    @Test
    fun theLargestSetupAllowedStillOpens() {
        AudioKodec.open(link(1, 17)).close()
    }

    @Test
    fun aChainOfLargeSetupsDoesNoWorkForThem() {
        val file = (1..64).map { link(it, 22) }.reduce { a, b -> a + b }
        for (options in HostileFileTools.MODES) {
            HostileFileTools.failureOf("probe") { AudioKodec.probe(file, options) }
            HostileFileTools.failureOf("open") { AudioKodec.open(file, options).close() }
            HostileFileTools.failureOf("decode") { AudioKodec.decode(file, options) }
        }
    }

    @Test
    fun theReadyVectorsOfAllBooksShareTheAllocationLimit() {
        val book = VorbisFloor0Fixtures.Bits().write(0x564342, 24).write(65_535, 16).write(1, 24).write(0, 1).write(0, 1).write(0, 5)
            .write(1, 4).write(0, 32).write(0, 32).write(0, 4).write(0, 1).write(1, 1).bytes()
        for (limit in listOf(1L shl 20, 1L shl 30)) {
            val options = DecodeOptions(maxAllocationBytes = limit)
            val budget = VorbisCodebook.Budget(options)
            val books = List(254) { VorbisCodebook.parse(VorbisBitReader(book), options, 0L, budget) }
            assertTrue(books.first().expandedBytes > 0)
            assertTrue(books.sumOf { it.expandedBytes } <= minOf(limit, 4L shl 20))
        }
    }

    /** One link of a stream whose second codebook has 2^[bits] entries, all of [bits] bits, written as one run. */
    private fun link(serial: Int, bits: Int): ByteArray {
        val entries = 1 shl bits
        val setup = VorbisFloor0Fixtures.Bits()
        for (c in "\u0005vorbis") setup.write(c.code, 8)
        setup.write(1, 8)
        setup.write(0x564342, 24).write(1, 16).write(2, 24).write(0, 2).write(0, 5).write(0, 5).write(0, 4)
        setup.write(0x564342, 24).write(1, 16).write(entries, 24).write(1, 1).write(bits - 1, 5).write(entries, bits + 1).write(0, 4)
        setup.write(0, 6).write(0, 16)
        setup.write(0, 6).write(1, 16).write(0, 5).write(1, 2).write(7, 4)
        setup.write(0, 6).write(1, 16).write(0, 24).write(128, 24).write(15, 24).write(0, 6).write(0, 8).write(0, 4)
        setup.write(0, 6).write(0, 16).write(0, 4).write(0, 24)
        setup.write(0, 6).write(0L, 33).write(0, 8).write(1, 1)
        val identification = "\u0001vorbis".encodeToByteArray() + HostileFileTools.le(0, 4) + 1 + HostileFileTools.le(8_000, 4) +
            ByteArray(12) + byteArrayOf(0x88.toByte(), 1)
        val comments = "\u0003vorbis".encodeToByteArray() + ByteArray(8) + 1
        return OggBuilder().page(serial, 0, 0, 2, listOf(identification)).page(serial, 1, 0, 0, listOf(comments))
            .page(serial, 2, 0, 0, listOf(setup.bytes())).page(serial, 3, 0, 0, listOf(byteArrayOf(0)))
            .page(serial, 4, 128, 4, listOf(byteArrayOf(0))).build()
    }
}

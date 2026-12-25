package io.github.yuroyami.kiteaudio.codec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** The tables of an MP4 file can state far more packets, chapters and references than its bytes can hold. */
class Mp4IndexLimitTest {
    @Test
    fun aChapterTrackOfTooManyChaptersIsIgnored() {
        for ((chunks, perChunk) in listOf(200 to 2_000, 3_000 to 16_000)) {
            val file = withChapters(chunks, perChunk)
            for (options in HostileFileTools.MODES) {
                assertEquals(480, AudioKodec.probe(file, options).durationFrames)
                assertEquals(480, AudioKodec.decode(file, options).frames)
                assertTrue(AudioKodec.readTags(file, options).chapters.isEmpty())
            }
        }
        assertEquals(4_000, AudioKodec.readTags(withChapters(2, 2_000)).chapters.size)
    }

    @Test
    fun manyChapterReferencesAndTracksTakeLinearTime() {
        val references = u32(*LongArray(300_000) { 9 })
        val small = box("trak", box("tkhd", u32(0, 0, 0, 3)), box("mdia", box("mdhd", u32(0, 0, 0, 1_000))))
        val tracks = ByteArray(small.size * 12_000) { small[it % small.size] }
        val file = box("mdat", ByteArray(960)) + box("moov", MOVIE, pcm(references), tracks)
        val time = measureTime {
            assertEquals(480, AudioKodec.probe(file).durationFrames)
            assertTrue(AudioKodec.readTags(file).chapters.isEmpty())
        }
        assertTrue(time < 15.seconds, "took $time")
    }

    @Test
    fun aPacketCountThatTheChunksDoNotBearOutReservesNothing() {
        // The limit is far below an index of the stated count, so reserving one would fail differently.
        val limit = 64L * 1024
        for (stated in listOf(1_000_000L, 53_000_000L)) {
            val file = amr(stated, chunks = 1, perChunk = 100)
            assertFailsWith<CorruptStreamException> { AudioKodec.probe(file, DecodeOptions(maxAllocationBytes = limit)) }
            assertEquals(16_000, AudioKodec.probe(file, DecodeOptions(maxAllocationBytes = limit, tolerant = true)).durationFrames)
        }
        assertEquals(16_000, AudioKodec.probe(amr(100, chunks = 1, perChunk = 100), DecodeOptions(maxAllocationBytes = limit)).durationFrames)
    }

    @Test
    fun millionsOfPacketsCannotShareAFewBytes() {
        val file = amr(50_000_000, chunks = 2_500, perChunk = 20_000)
        for (options in HostileFileTools.MODES) assertFailsWith<CorruptStreamException> { AudioKodec.probe(file, options) }
    }

    @Test
    fun aLongRecordingCutShortKeepsWhatIsLeft() {
        // 1.5 million packets of a byte, whose index comes first, and an `mdat` without a size that lost most of them.
        val packets = 1_500_000
        fun file(dataAt: Long) = amr(packets.toLong(), chunks = 1, perChunk = packets, media = ByteArray(0), dataAt = dataAt)
        // Packets of one byte say that there is no speech in them.
        val cut = file(file(0).size + 8L) + u32(0) + "mdat".encodeToByteArray() + ByteArray(100_000) { 0x7C }
        for (options in HostileFileTools.MODES) {
            assertEquals(packets * 160L, AudioKodec.probe(cut, options).durationFrames)
            AudioKodec.open(cut, options).use { assertEquals(160, it.nextFrame()?.frameCount) }
        }
    }

    // Building files.

    /** 480 frames of silence, and a chapter track whose chunks all lie on the same [perChunk] bytes, one byte a chapter. */
    private fun withChapters(chunks: Int, perChunk: Int): ByteArray {
        val chapters = chunks.toLong() * perChunk
        val text = track(
            2, "text", 1_000,
            box("stsd", u32(0, 1), box("text", ByteArray(8))) + box("stts", u32(0, 1, chapters, 1)) +
                box("stsc", u32(0, 1, 1, perChunk.toLong(), 1)) + box("stsz", u32(0, 1, chapters)) +
                box("stco", u32(0, chunks.toLong()), u32(*LongArray(chunks) { 968 })),
        )
        return box("mdat", ByteArray(960 + perChunk)) + box("moov", MOVIE, pcm(u32(2)), text)
    }

    private fun pcm(chapterReferences: ByteArray) = track(
        1, "soun", 48_000,
        box("stsd", u32(0, 1), box("sowt", ByteArray(7), byteArrayOf(1), ByteArray(8), byteArrayOf(0, 1, 0, 16), ByteArray(4), u32(48_000L shl 16))) +
            box("stts", u32(0, 1, 480, 1)) + box("stsc", u32(0, 1, 1, 480, 1)) + box("stsz", u32(0, 2, 480)) + box("stco", u32(0, 1, 8)),
        box("tref", box("chap", chapterReferences)),
    )

    /** An AMR track that states [packets] packets of one byte, in chunks that all lie on the same bytes. */
    private fun amr(
        packets: Long,
        chunks: Int,
        perChunk: Int,
        media: ByteArray = box("mdat", ByteArray(perChunk)),
        dataAt: Long = 8,
    ): ByteArray {
        val entry = box(
            "samr", ByteArray(7), byteArrayOf(1), ByteArray(8), byteArrayOf(0, 1, 0, 16), ByteArray(4), u32(8_000L shl 16), box("damr", ByteArray(9)),
        )
        val tables = box("stsd", u32(0, 1), entry) + box("stts", u32(0, 1, packets, 160)) + box("stsc", u32(0, 1, 1, perChunk.toLong(), 1)) +
            box("stsz", u32(0, 1, packets)) + box("stco", u32(0, chunks.toLong()), u32(*LongArray(chunks) { dataAt }))
        return media + box("moov", MOVIE, track(1, "soun", 8_000, tables))
    }

    /** An AMR track of [packets] packets with a size stated for each, a hundred to a chunk. */
    internal fun long(packets: Int): ByteArray {
        val entry = box(
            "samr", ByteArray(7), byteArrayOf(1), ByteArray(8), byteArrayOf(0, 1, 0, 16), ByteArray(4), u32(8_000L shl 16), box("damr", ByteArray(9)),
        )
        val chunks = packets / 100
        val sizes = ByteArray(packets * 4) { if (it % 4 == 3) 1 else 0 }
        val tables = box("stsd", u32(0, 1), entry) + box("stts", u32(0, 1, packets.toLong(), 160)) + box("stsc", u32(0, 1, 1, 100, 1)) +
            box("stsz", u32(0, 0, packets.toLong()), sizes) + box("stco", u32(0, chunks.toLong()), u32(*LongArray(chunks) { 8 }))
        return box("mdat", ByteArray(100)) + box("moov", MOVIE, track(1, "soun", 8_000, tables))
    }

    private fun track(id: Long, handler: String, timescale: Long, tables: ByteArray, references: ByteArray = ByteArray(0)) = box(
        "trak", box("tkhd", u32(7, 0, 0, id), ByteArray(68)), references,
        box(
            "mdia", box("mdhd", u32(0, 0, 0, timescale, 0, 0)), box("hdlr", u32(0, 0), handler.encodeToByteArray(), ByteArray(13)),
            box("minf", box("stbl", tables)),
        ),
    )

    private companion object {
        fun u32(vararg values: Long) = ByteArray(values.size * 4) { (values[it / 4] ushr (24 - 8 * (it % 4))).toByte() }

        fun box(type: String, vararg body: ByteArray): ByteArray {
            val all = body.fold(ByteArray(0)) { a, b -> a + b }
            return u32(8L + all.size) + type.encodeToByteArray() + all
        }

        val MOVIE = box("mvhd", u32(0, 0, 0, 1_000))
    }
}

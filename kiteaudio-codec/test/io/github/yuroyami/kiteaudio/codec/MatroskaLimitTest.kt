package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.HostileFileTools.be
import io.github.yuroyami.kiteaudio.codec.internal.io.Inflate
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Small Matroska files that state deep, long or huge things. */
class MatroskaLimitTest {
    @Test
    fun deeplyNestedTagsAreSkippedAndTheOthersRead() {
        for (levels in listOf(10_000, 100_000)) {
            // The outermost of the nested tags has the title, behind the ones inside it.
            val name = element(TAG_NAME, "TITLE".encodeToByteArray()) + element(TAG_STRING, "Deep".encodeToByteArray())
            val nested = ByteArray(levels * 10)
            for (level in 0 until levels) {
                (be(SIMPLE_TAG, 2) + byteArrayOf(1) + be((levels - level - 1) * 10L, 7)).copyInto(nested, level * 10)
            }
            val file = file(pcmTrack(), tags = element(SIMPLE_TAG, nested, name))
            for (options in HostileFileTools.MODES) {
                assertEquals("Deep", AudioKodec.readTags(file, options)[TagField.TITLE])
                assertEquals(0, AudioKodec.probe(file, options).durationFrames)
            }
        }
    }

    @Test
    fun aTagWithAnEmptyNameIsSkippedButNotTheTagsInIt() {
        val inner = element(SIMPLE_TAG, element(TAG_NAME, "TITLE".encodeToByteArray()), element(TAG_STRING, "Inner".encodeToByteArray()))
        val outer = element(SIMPLE_TAG, element(TAG_NAME), element(TAG_STRING, "Nameless".encodeToByteArray()), inner)
        val tags = AudioKodec.readTags(file(pcmTrack(), tags = outer))
        assertEquals("Inner", tags[TagField.TITLE])
        assertEquals(1, tags.raw.blocks.single().entries.size)
    }

    @Test
    fun aDurationThatSaysNothingIsUnknown() {
        val dts = track("A_DTS")
        for (value in listOf(null, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 1e300)) {
            val info = AudioKodec.probe(file(dts, duration = value))
            assertNull(info.durationFrames, "Duration $value")
        }
        // In units of the default timestamp scale, a millisecond.
        assertEquals(240_000, AudioKodec.probe(file(dts, duration = 5_000.0)).durationFrames)
    }

    @Test
    fun emptyLacedFramesTakeNoRoomInTheIndex() {
        // 256 frames of no bytes in each block, by fixed lacing.
        val block = element(SIMPLE_BLOCK, byteArrayOf(0x81.toByte(), 0, 0, 4, -1))
        val blocks = ByteArray(block.size * 4_000) { block[it % block.size] }
        val sound = element(SIMPLE_BLOCK, byteArrayOf(0x81.toByte(), 0, 0, 0) + ByteArray(40))
        val options = DecodeOptions(maxAllocationBytes = 16L * 1024)
        assertEquals(20, AudioKodec.probe(file(pcmTrack(), cluster = blocks + sound), options).durationFrames)
        assertEquals(0, AudioKodec.probe(file(pcmTrack(), cluster = blocks), options).durationFrames)
    }

    @Test
    fun aCompressedFrameInflatesToAFewMegabytesAtMost() {
        val track = pcmTrack(zlib = true)
        val small = simpleBlock(zeros(1 shl 20))
        assertEquals(4L shl 19, AudioKodec.probe(file(track, cluster = small + small + small + small)).durationFrames)
        val large = file(track, cluster = simpleBlock(zeros(16 shl 20)))
        assertFailsWith<CorruptStreamException> { AudioKodec.probe(large) }
        HostileFileTools.failureOf("tolerant probe") { AudioKodec.probe(large, DecodeOptions(tolerant = true)) }
    }

    @Test
    fun compressedMpegFramesAreCountedFromTheirHeaders() {
        val frame = byteArrayOf(-1, -5, -112, 0) + ByteArray(413)
        val blocks = List(4) { frame }
        val plain = file(track("A_MPEG/L3", rate = 44_100.0), cluster = blocks.map(::simpleBlock).reduce { a, b -> a + b })
        val packed = file(track("A_MPEG/L3", zlib = true, rate = 44_100.0), cluster = blocks.map { simpleBlock(stored(it)) }.reduce { a, b -> a + b })
        assertEquals(4 * 1_152, AudioKodec.probe(plain).durationFrames)
        assertEquals(AudioKodec.probe(plain).durationFrames, AudioKodec.probe(packed).durationFrames)
        assertContentEquals(AudioKodec.decode(plain).samples, AudioKodec.decode(packed).samples)
    }

    @Test
    fun aSizeAndAHeadAgreeWithTheWholeOutput() {
        val data = ByteArray(100_000) { (it * 31 ushr 5).toByte() }
        for ((stream, whole) in listOf(stored(data) to data, zeros(100_000) to ByteArray(100_000))) {
            assertContentEquals(whole, Inflate.zlib(stream, 0, stream.size, 1 shl 20))
            assertEquals(whole.size, Inflate.zlibSize(stream, 0, stream.size, 1 shl 20))
            for (wanted in listOf(1, 16, 5_000)) assertContentEquals(whole.copyOf(wanted), Inflate.zlibHead(stream, 0, stream.size, wanted))
            assertContentEquals(whole.copyOf(16), Inflate.zlibHead(stream, 0, 64, 16))
            assertFailsWith<CorruptStreamException> { Inflate.zlibSize(stream, 0, stream.size, whole.size - 1) }
            val damaged = stream.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
            assertFailsWith<CorruptStreamException> { Inflate.zlibSize(damaged, 0, damaged.size, 1 shl 20) }
        }
        assertTrue(Inflate.zlibHead(stored(ByteArray(0)), 0, stored(ByteArray(0)).size, 4).isEmpty())
    }

    // Building files.

    /** [data] as a zlib stream of stored blocks. */
    private fun stored(data: ByteArray): ByteArray {
        var out = byteArrayOf(0x78, 1)
        var at = 0
        do {
            val count = minOf(data.size - at, 65_535)
            val last = at + count == data.size
            out += byteArrayOf(if (last) 1 else 0) + HostileFileTools.le(count.toLong(), 2) + HostileFileTools.le(count.inv().toLong(), 2) +
                data.copyOfRange(at, at + count)
            at += count
        } while (at < data.size)
        var a = 1L
        var b = 0L
        for (byte in data) {
            a = (a + (byte.toInt() and 0xFF)) % 65_521
            b = (b + a) % 65_521
        }
        return out + be((b shl 16) or a, 4)
    }

    /** At least [count] zeros as a zlib stream: one literal, then copies of up to 258 bytes with the fixed codes. */
    private fun zeros(count: Int): ByteArray {
        val bits = VorbisFloor0Fixtures.Bits().write(0x78, 8).write(1, 8).write(1, 1).write(1, 2)
        fun code(value: Int, length: Int) { for (i in length - 1 downTo 0) bits.write((value ushr i) and 1, 1) }
        var left = count
        while (left % 258 != 0) { code(0b00110000, 8); left-- }
        // A copy needs a byte to copy.
        if (left == count) { repeat(258) { code(0b00110000, 8) }; left -= 258 }
        repeat(left / 258) { code(0b11000101, 8); code(0, 5) }
        code(0, 7)
        return bits.bytes() + be(((count % 65_521).toLong() shl 16) or 1L, 4)
    }

    private fun simpleBlock(frame: ByteArray) = element(SIMPLE_BLOCK, byteArrayOf(0x81.toByte(), 0, 0, 0) + frame)

    private fun file(track: ByteArray, cluster: ByteArray = ByteArray(0), tags: ByteArray? = null, duration: Double? = null): ByteArray =
        element(0x1A45DFA3, element(0x4282, "matroska".encodeToByteArray())) + element(
            0x18538067,
            element(0x1549A966, duration?.let { element(0x4489, be(it.toRawBits(), 8)) } ?: ByteArray(0)),
            element(0x1654AE6B, track),
            tags?.let { element(0x1254C367, element(0x7373, it)) } ?: ByteArray(0),
            element(0x1F43B675, element(0xE7, byteArrayOf(0)), cluster),
        )

    /** A 16-bit mono PCM track. */
    private fun pcmTrack(zlib: Boolean = false) = track("A_PCM/INT/LIT", zlib)

    private fun track(codec: String, zlib: Boolean = false, rate: Double = 48_000.0) = element(
        0xAE, element(0xD7, byteArrayOf(1)), element(0x73C5, byteArrayOf(1)), element(0x83, byteArrayOf(2)), element(0x86, codec.encodeToByteArray()),
        if (zlib) element(0x6D80, element(0x6240, element(0x5034, element(0x4254, byteArrayOf(0))))) else ByteArray(0),
        element(0xE1, element(0xB5, be(rate.toRawBits(), 8)), element(0x9F, byteArrayOf(1)), element(0x6264, byteArrayOf(16))),
    )

    private fun element(id: Long, vararg body: ByteArray): ByteArray {
        var length = 1
        while (length < 4 && id ushr (8 * length) != 0L) length++
        return be(id, length) + byteArrayOf(1) + be(body.sumOf { it.size }.toLong(), 7) + body.fold(ByteArray(0)) { a, b -> a + b }
    }

    private companion object {
        const val SIMPLE_TAG = 0x67C8L
        const val TAG_NAME = 0x45A3L
        const val TAG_STRING = 0x4487L
        const val SIMPLE_BLOCK = 0xA3L
    }
}

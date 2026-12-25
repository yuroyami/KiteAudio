package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.HostileFileTools.be
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** An Opus header of 22 bytes can state 255 streams, each with a decoder of its own. */
class OpusStreamLimitTest {
    private val tags = "OpusTags".encodeToByteArray() + ByteArray(8)

    /** One channel, taken from the first of [streams] streams. */
    private fun head(streams: Int) = "OpusHead".encodeToByteArray() + byteArrayOf(1, 1, 0, 0) + byteArrayOf(0x80.toByte(), 0xBB.toByte(), 0, 0, 0, 0, -1) +
        byteArrayOf(streams.toByte(), 0, 0)

    /** A packet of [streams] silent 20 ms frames, one for each stream. All but the last state their length. */
    private fun packet(streams: Int): ByteArray {
        val toc = (31 shl 3).toByte()
        return ByteArray(2 * (streams - 1)) { if (it % 2 == 0) toc else 0 } + toc
    }

    private fun ogg(serial: Int, streams: Int): ByteArray = OggBuilder().page(serial, 0, 0, 2, listOf(head(streams)))
        .page(serial, 1, 0, 0, listOf(tags)).page(serial, 2, 960, 4, listOf(packet(streams))).build()

    private fun matroska(streams: Int): ByteArray {
        fun element(id: Long, idBytes: Int, vararg body: ByteArray): ByteArray =
            be(id, idBytes) + byteArrayOf(1) + be(body.sumOf { it.size }.toLong(), 7) + body.fold(ByteArray(0)) { a, b -> a + b }
        val track = element(
            0xAE, 1, element(0xD7, 1, byteArrayOf(1)), element(0x83, 1, byteArrayOf(2)), element(0x86, 1, "A_OPUS".encodeToByteArray()),
            element(0x63A2, 2, head(streams)), element(0xE1, 1, element(0xB5, 1, be(48_000.0.toRawBits(), 8)), element(0x9F, 1, byteArrayOf(1))),
        )
        return element(0x1A45DFA3, 4, element(0x4282, 2, "matroska".encodeToByteArray())) + element(
            0x18538067, 4, element(0x1654AE6B, 4, track),
            element(0x1F43B675, 4, element(0xE7, 1, byteArrayOf(0)), element(0xA3, 1, byteArrayOf(0x81.toByte(), 0, 0, 0) + packet(streams))),
        )
    }

    private fun mp4(streams: Int): ByteArray {
        val dops = byteArrayOf(0, 0, 0, 21) + "dOps".encodeToByteArray() + byteArrayOf(0, 1) + be(0, 2) + be(48_000, 4) + be(0, 2) +
            byteArrayOf(-1, streams.toByte(), 0, 0)
        return Mp4Test().build(3, 1, 3, format = "Opus", sampleEntryBoxes = dops.also { be(it.size.toLong(), 4).copyInto(it) })
    }

    @Test
    fun theStateOfAllStreamsIsHeldToTheAllocationLimit() {
        val limit = DecodeOptions(maxAllocationBytes = 1L shl 20)
        for ((name, file) in listOf("Ogg" to ogg(7, 255), "Matroska" to matroska(255), "MP4" to mp4(255))) {
            assertFailsWith<AllocationGuardException>(name) { AudioKodec.open(file, limit).close() }
            AudioKodec.open(file).close()
        }
        for ((name, file) in listOf("Ogg" to ogg(7, 2), "Matroska" to matroska(2))) assertEquals(960, AudioKodec.decode(file, limit).frames, name)
    }

    @Test
    fun aStreamOf255StreamsDecodes() {
        assertContentEquals(FloatArray(960), AudioKodec.decode(ogg(7, 255)).samples)
        assertContentEquals(FloatArray(960), AudioKodec.decode(matroska(255)).samples)
    }

    @Test
    fun emptyLinksOfAChainBuildNoDecoders() {
        val links = 3_000
        val empty = List(links) {
            OggBuilder().page(it, 0, 0, 2, listOf(head(255))).page(it, 1, 0, 4, listOf(tags)).build()
        }
        val file = ByteArrayAudioSink().also { sink -> empty.forEach(sink::write); sink.write(ogg(links, 1)) }.toByteArray()
        val source = MeteredSource(file)
        val time = measureTime { assertEquals(960, AudioKodec.decode(source).frames) }
        assertTrue(time < 20.seconds, "took $time")
        // The search for where a link starts must end with the link, and not read all the links behind it.
        HostileFileTools.assertReadAtMost(4.0, file.size, source, "a chain of $links empty links")
    }
}

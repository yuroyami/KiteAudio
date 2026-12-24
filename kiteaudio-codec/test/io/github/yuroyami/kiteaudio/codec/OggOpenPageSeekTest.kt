package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.internal.ogg.OggPageWriter
import io.github.yuroyami.kiteaudio.codec.internal.ogg.OggReader
import io.github.yuroyami.kiteaudio.core.AudioFormat
import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RFC 3533 gives a page that finishes a packet a position, even when it ends
 * inside the next packet. Seeks have to use such pages.
 */
class OggOpenPageSeekTest {

    @Test
    fun theFirstPacketAfterAnOpenPageIsTheOneThatPageLeavesOpen() {
        val packets = List(6) { index -> ByteArray(600) { (index * 40 + it % 7).toByte() } }
        val sink = ByteArrayAudioSink()
        val writer = OggPageWriter(sink, serialNumber = 5, pageTarget = 1_000)
        packets.forEachIndexed { index, packet -> writer.writePacket(packet, index + 1L, endOfStream = index == 5) }
        val bytes = sink.toByteArray()
        val options = DecodeOptions.DEFAULT
        val ogg = OggReader(SourceReader(bytes.asAudioSource(), options), options)
        var openPages = 0
        for (range in OggDamageFixtures.pages(bytes)) {
            val page = assertNotNull(ogg.pageAt(range.first.toLong()))
            if (!page.finishesAPacket) continue
            if (page.leavesPacketOpen) openPages++
            val reader = ogg.packetsAfter(5, page.offset, bytes.size.toLong())
            for (next in page.granulePosition.toInt() until packets.size) {
                val packet = assertNotNull(reader.next())
                assertContentEquals(packets[next], packet.bytes, "packet $next after the page at ${page.offset}")
                if (packet.granule >= 0) assertEquals(next + 1L, packet.granule)
            }
            assertNull(reader.next())
        }
        assertTrue(openPages >= 2, "only $openPages pages end inside a packet")
    }

    /**
     * 80 ms of run-up brings the decoder close to the state of a continuous decode, not onto it. The signal is
     * noise up to 0.25, which one sample of offset would change by far more than the tolerance.
     */
    @Test
    fun opusSeeksLandOnTheRightSampleWhenPagesEndInsidePackets() = checkSeeks(opus(), 0.05f)

    @Test
    fun vorbisSeeksLandOnTheRightSampleWhenPagesEndInsidePackets() = checkSeeks(vorbis(), 1e-4f)

    private fun checkSeeks(bytes: ByteArray, tolerance: Float) {
        val whole = AudioKodec.decode(bytes)
        val open = OggDamageFixtures.pages(bytes).count { bytes[it.first + 26 + (bytes[it.first + 26].toInt() and 0xFF)].toInt() == -1 }
        assertTrue(open > 10, "only $open pages end inside a packet")
        AudioKodec.open(bytes, DecodeOptions(allowSlowSeek = false)).use { decoder ->
            for (target in listOf(40_000, 0, 1, 12_345, whole.frames / 2, whole.frames - 1_000, 9_600)) {
                assertEquals(target.toLong(), decoder.seek(target.toLong()))
                val frame = assertNotNull(decoder.nextFrame())
                assertEquals(target.toLong(), frame.positionFrames)
                for (i in 0 until frame.sampleCount) {
                    val difference = abs(whole.samples[target * frame.format.channels + i] - frame.samples[i])
                    assertTrue(difference <= tolerance, "a seek to $target, sample $i: off by $difference")
                }
            }
        }
    }

    private fun noise(): FloatArray {
        val random = Random(7)
        return FloatArray(FRAMES * 2) { random.nextFloat() * 0.5f - 0.25f }
    }

    /** Packets of 320 bytes on pages of about 700. */
    @OptIn(ExperimentalKiteAudioApi::class)
    private fun opus(): ByteArray {
        val encoder = OpusPacketEncoder(channels = 2, bitrate = 128_000, frameSamples = 960, vbr = false)
        val samples = noise()
        val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
        val packets = List(FRAMES / 960) { packet.copyOf(encoder.encode(samples, it * 960 * 2, packet)) }
        val headers = OggPageTools.packets(AudioKodec.encode(samples.copyOf(1_920), AudioFormat(48_000, 2), EncodeTarget.opus())).take(2)
        return paged(headers, packets, LongArray(packets.size) { (it + 1) * 960L })
    }

    private fun vorbis(): ByteArray {
        val packets = OggPageTools.packets(AudioKodec.encode(noise(), AudioFormat(48_000, 2), EncodeTarget.vorbis(8f)))
        // The encoder's two modes are its two block sizes, and the mode is the packet's second bit.
        val blocks = packets.drop(3).map { if (it[0].toInt() and 2 != 0) 2_048 else 256 }
        var granule = 0L
        val granules = LongArray(blocks.size) { index ->
            if (index > 0) granule += (blocks[index - 1] + blocks[index]) / 4
            minOf(granule, FRAMES.toLong())
        }
        return paged(packets.take(3), packets.drop(3), granules)
    }

    private fun paged(headers: List<ByteArray>, packets: List<ByteArray>, granules: LongArray): ByteArray {
        val sink = ByteArrayAudioSink()
        val writer = OggPageWriter(sink, pageTarget = 700)
        headers.forEachIndexed { index, header -> writer.writePacket(header, 0, flush = index == 0 || index == headers.lastIndex) }
        packets.forEachIndexed { index, packet ->
            writer.writePacket(packet, granules[index], endOfStream = index == packets.lastIndex)
        }
        return sink.toByteArray()
    }

    private companion object {
        const val FRAMES = 96_000
    }
}

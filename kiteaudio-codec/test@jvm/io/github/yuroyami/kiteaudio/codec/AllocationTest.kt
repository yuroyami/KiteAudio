package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.opus.OpusDecoder
import io.github.yuroyami.kiteaudio.codec.internal.opus.OpusMultistreamDecoder
import io.github.yuroyami.kiteaudio.core.AudioFormat
import java.lang.management.ManagementFactory
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Measures what whole-file decoding allocates, against the size of what it
 * returns.
 *
 * A buffer that grows by one block at a time still returns the right samples,
 * so no correctness test notices it. It shows up only as gigabytes of
 * temporary arrays, which is what this counts.
 */
class AllocationTest {

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun wholeFileDecodingAllocatesAConstantMultipleOfItsResult() {
        val format = AudioFormat(48_000, 1)
        val warmUp = AudioKodec.encode(FloatArray(20_000), format, EncodeTarget.wav())
        repeat(10) { AudioKodec.decode(warmUp) }
        for (frames in intArrayOf(2_097_152, 4_194_304)) {
            val bytes = AudioKodec.encode(FloatArray(frames), format, EncodeTarget.wav())
            val thread = Thread.currentThread().threadId()
            val before = threads.getThreadAllocatedBytes(thread)
            val decoded = AudioKodec.decode(bytes)
            val allocated = threads.getThreadAllocatedBytes(thread) - before
            assertEquals(frames, decoded.frames)
            val result = frames.toLong() * 4
            // The result, the buffers it outgrew before an eighth of it was
            // there, and the decoder's own block. Growing by one block at a
            // time measured 96 and 481 times.
            assertTrue(
                allocated < result * 7 / 4,
                "decoding $frames frames allocated $allocated bytes for a $result-byte result",
            )
        }
    }

    @Test
    fun aMinuteOfWavAllocatesLittleMoreThanItsSamples() {
        val format = AudioFormat(44_100, 2)
        val bytes = AudioKodec.encode(FloatArray(60 * 44_100 * 2), format, EncodeTarget.wav())
        val thread = Thread.currentThread().threadId()
        val before = threads.getThreadAllocatedBytes(thread)
        val decoded = AudioKodec.decode(bytes)
        val allocated = threads.getThreadAllocatedBytes(thread) - before
        val result = decoded.samples.size * 4L
        assertTrue(allocated < result * 3 / 2, "$allocated bytes for a $result-byte result")
    }

    @Test
    fun theIndexOfALongMp4FileTakesTwentyBytesAPacket() {
        val small = Mp4IndexLimitTest().long(1_000)
        repeat(20) { AudioKodec.probe(small) }
        // Ten hours in packets of 1,024 frames at 44.1 kHz. The tables in the file take four bytes a packet.
        val packets = 1_550_000
        val file = Mp4IndexLimitTest().long(packets)
        val allocated = allocatedBy { assertEquals(packets * 160L, AudioKodec.probe(file).durationFrames) }
        assertTrue(allocated < packets * 26L, "probing $packets packets allocated $allocated bytes")
    }

    @Test
    fun theStateOfAnOpusStreamIsAsLargeAsTheLimitCounts() {
        fun counted(coupled: Int): Long {
            var bytes = 0L
            try {
                OpusMultistreamDecoder.checkState(1, coupled, DecodeOptions(maxAllocationBytes = 1))
            } catch (failure: AllocationGuardException) {
                bytes = failure.requested
            }
            return bytes
        }
        for (channels in 1..2) {
            // The first ones also count what loading classes allocates.
            val allocated = List(20) { allocatedBy { OpusDecoder(48_000, channels) } }.min()
            assertTrue(allocated in counted(channels - 1) * 3 / 4..counted(channels - 1), "$channels channels allocated $allocated bytes")
        }
    }

    private fun allocatedBy(block: () -> Unit): Long {
        val thread = Thread.currentThread().threadId()
        val before = threads.getThreadAllocatedBytes(thread)
        block()
        return threads.getThreadAllocatedBytes(thread) - before
    }

    @Test
    fun decodingAc3IntoReusedBuffersAllocatesLittle() {
        val fixture = Ac3Fixtures.SURROUND
        val bytes = List(60) { fixture.bytes }.fold(ByteArray(0)) { all, part -> all + part }
        AudioKodec.open(bytes, DecodeOptions(reuseBuffers = true)).use { decoder ->
            repeat(30) { decoder.nextFrame() }
            val thread = Thread.currentThread().threadId()
            val before = threads.getThreadAllocatedBytes(thread)
            var frames = 0L
            while (true) frames += (decoder.nextFrame() ?: break).frameCount
            val perSecond = (threads.getThreadAllocatedBytes(thread) - before) * fixture.rate / frames
            assertTrue(frames > 100_000 && perSecond < 20_000, "$perSecond bytes for a second of audio")
        }
    }

    @Test
    fun opusDecodingWithReusedBuffersMakesLittleGarbage() {
        // Tones and noise, so that every band is coded, in stereo at 128 kbit/s.
        val rate = 48_000
        val random = Random(229)
        val music = FloatArray(4 * rate * 2) { i ->
            val t = i / 2
            (0.2 * sin(t * 0.05) + 0.1 * sin(t * (0.31 + 0.02 * (i % 2)))).toFloat() + (random.nextFloat() - 0.5f) * 0.1f
        }
        val bytes = AudioKodec.encode(music, AudioFormat(rate, 2), EncodeTarget.opus(128_000))
        val thread = Thread.currentThread().threadId()
        var perSecond = 0L
        // The first passes also count what loading classes and compiling allocate.
        repeat(4) {
            AudioKodec.open(bytes, DecodeOptions(reuseBuffers = true)).use { decoder ->
                decoder.nextFrame()
                var frames = 0L
                val before = threads.getThreadAllocatedBytes(thread)
                while (true) frames += (decoder.nextFrame() ?: break).frameCount
                perSecond = (threads.getThreadAllocatedBytes(thread) - before) * rate / frames
            }
        }
        // It was 1.4 MB while every packet had its own spectrum and folding buffers.
        assertTrue(perSecond < 100 * 1024, "decoding a second of Opus allocated $perSecond bytes")
    }
}

package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat
import java.lang.management.ManagementFactory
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
}

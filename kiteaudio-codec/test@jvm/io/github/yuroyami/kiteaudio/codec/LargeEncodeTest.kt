package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat
import io.github.yuroyami.kiteaudio.core.PcmSource
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Encodes that pass 4 GiB from a source that does not say so in advance. */
class LargeEncodeTest {

    private val format = AudioFormat(48_000, 8)
    private val frames = (4L shl 30) / 32 + 100_000

    @Test
    fun aLongWavBecomesRf64WhereverItStarts() {
        for (before in listOf(0, 100)) {
            val sink = CountingSink(before)
            AudioKodec.encode(Silence(format, frames), EncodeTarget.wavFloat(), sink)
            assertEquals("RF64", sink.text(before))
            assertEquals("ds64", sink.text(before + 12))
            assertContentEquals(ByteArray(before) { 0x55 }, sink.head.copyOf(before), "bytes in front of the file")
            assertEquals(frames, AudioKodec.probe(sink.file()).durationFrames)
        }
    }

    @Test
    fun anAiffStopsAtTheLastFrameThatFits() {
        for (before in listOf(0, 100)) {
            val sink = CountingSink(before)
            val failure = assertFailsWith<AudioKodecException> {
                AudioKodec.encode(Silence(format, frames), EncodeTarget.aiffFloat(), sink)
            }
            assertTrue("an AIFF file cannot be larger than 4 GiB" in failure.message.orEmpty(), failure.message)
            val written = sink.position - before
            assertTrue(written <= 0xFFFF_FFFFL + 8 && written > 0xFFFF_FFFFL + 8 - 32, "$written bytes")
            val info = AudioKodec.probe(sink.file())
            assertEquals(written, info.dataOffset + info.dataSize)
            assertEquals(info.dataSize / 32, info.durationFrames)
            AudioKodec.open(sink.file()).use { decoder ->
                decoder.seek(info.durationFrames!! - 10)
                assertEquals(10, decoder.nextFrame()?.frameCount)
            }
        }
    }

    /** Keeps the first bytes, counts the rest, and starts behind [before] bytes that are not its own. */
    private class CountingSink(private val before: Int) : AudioSink {
        val head = ByteArray(400) { if (it < before) 0x55 else 0 }
        override var position = before.toLong()
        override val canPatch = true

        override fun write(bytes: ByteArray, offset: Int, count: Int) {
            if (position < head.size) patchAt(position, bytes, offset, count)
            position += count
        }

        override fun patchAt(position: Long, bytes: ByteArray, offset: Int, count: Int) {
            for (i in 0 until count) if (position + i < head.size) head[(position + i).toInt()] = bytes[offset + i]
        }

        override fun close() = Unit

        fun text(at: Int): String = String(head, at, 4, Charsets.ISO_8859_1)

        /** The file as written, whose audio is silence. */
        fun file(): AudioSource = object : AudioSource {
            override val size: Long = position - before
            override fun readAt(position: Long, into: ByteArray, offset: Int, count: Int): Int {
                if (position >= size) return -1
                val length = minOf(count.toLong(), size - position).toInt()
                for (i in 0 until length) into[offset + i] = head.getOrElse((minOf(position + i + before, 1L shl 30)).toInt()) { 0 }
                return length
            }
            override fun close() = Unit
        }
    }

    private class Silence(override val format: AudioFormat, private var left: Long) : PcmSource {
        override val frameCount: Long? = null
        override fun read(into: FloatArray, offset: Int, frames: Int): Int {
            val count = minOf(left, frames.toLong()).toInt()
            left -= count
            return count
        }
    }
}

package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagChapter
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class TagSourceFailureTest {
    private val failure = AudioKodecException("the disk went away")

    /** Fails one read, counting from zero. */
    private inner class Failing(private val bytes: ByteArray, private val failAt: Int) : AudioSource {
        var reads = 0
        override val size: Long = bytes.size.toLong()
        override fun readAt(position: Long, into: ByteArray, offset: Int, count: Int): Int {
            if (reads++ == failAt) throw failure
            // Short reads make many of them, so every step of a reader gets its turn.
            return bytes.asAudioSource().readAt(position, into, offset, minOf(count, 700))
        }
        override fun close() = Unit
    }

    private val title = TagBundle(mapOf(TagField.TITLE to listOf("Song")))
    private val changed = TagBundle(mapOf(TagField.TITLE to listOf("Other")))
    private val format = AudioFormat(44100, 1)

    private fun files(): Map<String, ByteArray> {
        val audio = FloatArray(4410) { (it % 60) / 100f }
        val chapters = title.edit { setChapters(listOf(TagChapter("a", 0, 50, "One"), TagChapter("b", 50, 100, "Two"))) }
        val out = LinkedHashMap<String, ByteArray>()
        out["wav"] = AudioKodec.encode(audio, format, EncodeTarget.wav(), title)
        out["aiff"] = AudioKodec.encode(audio, format, EncodeTarget.aiff(), title)
        out["flac"] = AudioKodec.encode(audio, format, EncodeTarget.flac(16), title)
        out["vorbis"] = AudioKodec.encode(audio, format, EncodeTarget.vorbis(), title)
        out["opus"] = AudioKodec.encode(FloatArray(4800), AudioFormat(48000, 1), EncodeTarget.opus(), title)
        out["mp4"] = AudioKodec.encode(audio, format, EncodeTarget.alac(16), chapters)
        out["wavpack"] = AudioKodec.encode(audio, format, EncodeTarget.wavPack(16), title)
        out["mp3"] = AudioKodec.writeTags(
            TagBytes.mp3Audio, title, TagWriteOptions(formats = setOf(TagFormat.ID3V2_3, TagFormat.APEV2)),
        )
        return out
    }

    @Test
    fun noFailedReadLooksLikeAFileWithoutTags() {
        for ((name, bytes) in files()) {
            assertEquals("Song", AudioKodec.readTags(bytes)[TagField.TITLE], name)
            val whole = Failing(bytes, -1)
            val expected = AudioKodec.readTags(whole)
            assertTrue(whole.reads > 0)
            for (at in 0 until whole.reads) {
                val got = try {
                    AudioKodec.readTags(Failing(bytes, at))
                } catch (error: AudioSourceException) {
                    assertEquals(failure, error.cause)
                    continue
                }
                assertEquals(expected, got, "$name, read $at")
            }

            val written = Failing(bytes, -1)
            val target = ByteArrayAudioSink().also { AudioKodec.writeTags(written, changed, it) }.toByteArray()
            for (at in 0 until written.reads) {
                val sink = ByteArrayAudioSink()
                try {
                    AudioKodec.writeTags(Failing(bytes, at), changed, sink)
                } catch (_: AudioSourceException) {
                    continue
                }
                assertContentEquals(target, sink.toByteArray(), "$name, read $at")
            }
        }
    }

    @Test
    fun aLimitReachedWhileReadingTagsIsNotSwallowed() {
        val picture = ByteArray(300_000)
        val flac = TagBytes.flac(6 to TagBytes.be32(3) + TagBytes.be32(9) + TagBytes.latin1("image/png") + ByteArray(20) + TagBytes.be32(picture.size) + picture)
        assertFailsWith<AllocationGuardException> { AudioKodec.readTags(flac, DecodeOptions(maxAllocationBytes = 200_000)) }
    }
}

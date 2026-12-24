package io.github.yuroyami.kiteaudio.codec.io

import io.github.yuroyami.kiteaudio.codec.AudioKodec
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.ByteArrayAudioSink
import io.github.yuroyami.kiteaudio.codec.EncodeTarget
import io.github.yuroyami.kiteaudio.codec.asIntPcmSource
import io.github.yuroyami.kiteaudio.codec.asPcmSource
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.core.AudioChannel
import io.github.yuroyami.kiteaudio.core.AudioFormat
import io.github.yuroyami.kiteaudio.core.ChannelLayout
import io.github.yuroyami.kiteaudio.core.PcmSource
import kotlinx.io.buffered
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AudioFileTest {
    private val oldBytes = ByteArray(4_096) { (it * 37).toByte() }
    private val format = AudioFormat(44_100, 2)
    private val samples = FloatArray(4_000) { (it % 100) / 200f - 0.25f }

    @Test
    fun unusedAndInvalidSinksPreserveAnExistingFile() = withDirectory { directory ->
        val path = Path(directory, "existing.wav")
        write(path, oldBytes)
        val sink = path.asAudioSink()
        assertEquals(0L, sink.position)
        assertTrue(sink.canPatch)
        assertContentEquals(oldBytes, read(path), "constructing a sink changed the file")
        sink.write(ByteArray(0), 0, 0)
        assertFailsWith<IllegalArgumentException> { sink.write(ByteArray(4), 3, 2) }
        assertFailsWith<IllegalArgumentException> { sink.write(ByteArray(4), 0, -1) }
        assertFailsWith<IllegalArgumentException> { sink.patchAt(0, ByteArray(1), 0, 1) }
        assertContentEquals(oldBytes, read(path), "a rejected write changed the file")
        sink.close()
        sink.close()
        assertContentEquals(oldBytes, read(path), "closing an unused sink changed the file")
        assertFailsWith<IllegalStateException> { sink.write(byteArrayOf(1), 0, 1) }

        val absent = Path(directory, "absent.wav")
        absent.asAudioSink().use { it.write(ByteArray(0), 0, 0) }
        assertFalse(SystemFileSystem.exists(absent))
    }

    @Test
    fun rejectedLayoutsDoNotTruncateTheDestination() = withDirectory { directory ->
        val path = Path(directory, "existing.wav")
        val layout = ChannelLayout.of(AudioChannel.FRONT_RIGHT, AudioChannel.FRONT_LEFT)
        val custom = AudioFormat(44_100, layout)
        for (target in listOf(EncodeTarget.au(), EncodeTarget.aiff(), EncodeTarget.flac())) {
            write(path, oldBytes)
            path.asAudioSink().use { sink ->
                assertFailsWith<IllegalArgumentException>(target.toString()) {
                    AudioKodec.encode(samples.asPcmSource(custom), target, sink)
                }
            }
            assertContentEquals(oldBytes, read(path), target.toString())
        }
    }

    @Test
    fun everyTargetWritesToAFileWhatItWritesInMemory() = withDirectory { directory ->
        val format = AudioFormat(48_000, 2)
        // Long enough that the first bytes have left the sink's own buffer when they are patched.
        val samples = FloatArray(2 * 48_000) { ((it * 7_919) % 1_000) / 2_000f - 0.25f }
        val targets = listOf(
            EncodeTarget.wav(), EncodeTarget.wavFloat(), EncodeTarget.wavMuLaw(), EncodeTarget.wavALaw(),
            EncodeTarget.wavImaAdpcm(), EncodeTarget.wavMsAdpcm(), EncodeTarget.aiff(24), EncodeTarget.aiffFloat(),
            EncodeTarget.aiffMuLaw(), EncodeTarget.aiffALaw(), EncodeTarget.au(), EncodeTarget.auFloat(),
            EncodeTarget.auMuLaw(), EncodeTarget.auALaw(), EncodeTarget.flac(), EncodeTarget.wavPack(),
            EncodeTarget.alac(), EncodeTarget.mp3(), EncodeTarget.mp3Vbr(), EncodeTarget.opus(), EncodeTarget.vorbis(),
        )
        for (target in targets) for (known in listOf(true, false)) {
            fun source() = object : PcmSource {
                private val whole = samples.asPcmSource(format)
                override val format: AudioFormat = whole.format
                override val frameCount: Long? = if (known) whole.frameCount else null
                override fun read(into: FloatArray, offset: Int, frames: Int): Int = whole.read(into, offset, frames)
            }
            val expected = ByteArrayAudioSink().also { AudioKodec.encode(source(), target, it) }.toByteArray()
            val atomic = Path(directory, "atomic")
            atomic.writeAudioAtomically { AudioKodec.encode(source(), target, it) }
            assertContentEquals(expected, read(atomic), "$target, known length $known, atomic")
            val direct = Path(directory, "direct")
            direct.asAudioSink().use { AudioKodec.encode(source(), target, it) }
            assertContentEquals(expected, read(direct), "$target, known length $known, direct")
        }
    }

    @Test
    fun patchesReachTheFileAndStayInsideWhatWasWritten() = withDirectory { directory ->
        val path = Path(directory, "patched")
        val expected = ByteArray(200_000) { it.toByte() }
        path.asAudioSink().use { sink ->
            sink.write(expected.copyOf(), 0, 150_000)
            for (at in listOf(0, 65_530, 149_997)) {
                byteArrayOf(9, 8, 7).copyInto(expected, at)
                sink.patchAt(at.toLong(), byteArrayOf(1, 9, 8, 7), 1, 3)
            }
            assertFailsWith<IllegalArgumentException> { sink.patchAt(149_998, ByteArray(3), 0, 3) }
            assertFailsWith<IllegalArgumentException> { sink.patchAt(-1, ByteArray(3), 0, 3) }
            sink.write(expected, 150_000, 50_000)
            // More than one write of the file handle.
            ByteArray(100_000) { 5 }.copyInto(expected, 20_000)
            sink.patchAt(20_000, ByteArray(100_000) { 5 }, 0, 100_000)
            assertEquals(200_000L, sink.position)
        }
        assertContentEquals(expected, read(path))
    }

    @Test
    fun aSuccessfulDirectEncodeReplacesTheFile() = withDirectory { directory ->
        val path = Path(directory, "existing.wav")
        write(path, oldBytes)
        path.asAudioSink().use { sink ->
            AudioKodec.encode(samples.asPcmSource(format), EncodeTarget.wav(), sink)
            assertTrue(sink.position > 0)
        }
        assertContentEquals(AudioKodec.encode(samples, format, EncodeTarget.wav()), read(path))
    }

    @Test
    fun atomicEncodesReplaceOnlyAfterTheOutputIsComplete() = withDirectory { directory ->
        val path = Path(directory, "existing.wav")
        for (existing in listOf(false, true)) {
            if (existing) write(path, oldBytes)
            path.writeAudioAtomically { sink ->
                AudioKodec.encode(samples.asPcmSource(format), EncodeTarget.wav(), sink)
                if (existing) assertContentEquals(oldBytes, read(path))
                else assertFalse(SystemFileSystem.exists(path))
            }
            assertContentEquals(AudioKodec.encode(samples, format, EncodeTarget.wav()), read(path))
            assertEquals(listOf(path.name), SystemFileSystem.list(directory).map { it.name })
        }
    }

    @Test
    fun failedAtomicEncodesPreserveTheOriginalAndRemoveTemporaryFiles() = withDirectory { directory ->
        val path = Path(directory, "existing.wav")
        write(path, oldBytes)
        val pcm = object : PcmSource {
            override val format: AudioFormat = this@AudioFileTest.format
            override val frameCount: Long = 40_000
            private var produced = 0
            override fun read(into: FloatArray, offset: Int, frames: Int): Int {
                if (produced >= 20_000) throw IllegalStateException("source failed after partial output")
                val count = minOf(frames, 20_000 - produced)
                into.fill(0f, offset, offset + count * format.channels)
                produced += count
                return count
            }
        }
        val failure = assertFailsWith<IllegalStateException> {
            path.writeAudioAtomically { AudioKodec.encode(pcm, EncodeTarget.wav(), it) }
        }
        assertEquals("source failed after partial output", failure.message)
        assertContentEquals(oldBytes, read(path))
        assertEquals(listOf(path.name), SystemFileSystem.list(directory).map { it.name })
        val custom = AudioFormat(44_100, ChannelLayout.of(AudioChannel.FRONT_RIGHT, AudioChannel.FRONT_LEFT))
        assertFailsWith<IllegalArgumentException> {
            path.writeAudioAtomically { AudioKodec.encode(samples.asPcmSource(custom), EncodeTarget.au(), it) }
        }
        assertContentEquals(oldBytes, read(path))
        assertEquals(listOf(path.name), SystemFileSystem.list(directory).map { it.name })
    }

    @Test
    fun failedAtomicReplacementPreservesTheDestinationDirectory() = withDirectory { directory ->
        val destination = Path(directory, "existing")
        SystemFileSystem.createDirectories(destination)
        val child = Path(destination, "retained")
        write(child, oldBytes)
        assertFailsWith<IOException> {
            destination.writeAudioAtomically { AudioKodec.encode(samples.asPcmSource(format), EncodeTarget.wav(), it) }
        }
        assertContentEquals(oldBytes, read(child))
        assertEquals(listOf(destination.name), SystemFileSystem.list(directory).map { it.name })
    }

    @Test
    fun oneCallEncodesAndTagsAFile() = withDirectory { directory ->
        val path = Path(directory, "one-call.flac")
        val tags = TagBundle(mapOf(TagField.TITLE to listOf("first")))
        path.encodeAudioAtomically(samples.asPcmSource(format), EncodeTarget.flac(), tags)
        assertContentEquals(AudioKodec.encode(samples, format, EncodeTarget.flac(), tags), read(path))
        path.writeTagsAtomically(tags.edit { set(TagField.TITLE, "second") })
        assertEquals("second", AudioKodec.readTags(read(path))[TagField.TITLE])
        assertEquals(samples.size / 2, AudioKodec.decode(read(path)).frames)

        val integers = IntArray(200) { it * 9 }
        path.encodeAudioAtomically(integers.asIntPcmSource(format, 16), EncodeTarget.wav())
        assertContentEquals(AudioKodec.encode(integers, format, 16, EncodeTarget.wav()), read(path))
        assertEquals(listOf(path.name), SystemFileSystem.list(directory).map { it.name }, "a temporary file is left")

        write(path, oldBytes)
        assertFailsWith<AudioKodecException> { path.writeTagsAtomically(tags) }
        assertContentEquals(oldBytes, read(path))
    }

    @Test
    fun atomicWritesRequireAnExistingParent() = withDirectory { directory ->
        val missing = Path(directory, "missing", "out.wav")
        assertFailsWith<IOException> { missing.writeAudioAtomically { error("the parent must be checked first") } }
        assertEquals(emptyList(), SystemFileSystem.list(directory).toList())
    }

    private fun read(path: Path): ByteArray = SystemFileSystem.source(path).buffered().use { it.readByteArray() }

    private fun write(path: Path, bytes: ByteArray) {
        SystemFileSystem.sink(path).buffered().use { it.write(bytes) }
    }

    private inline fun withDirectory(block: (Path) -> Unit) {
        val directory = Path(".kiteaudio-codec-io-test-${Random.nextLong().toULong().toString(16)}")
        SystemFileSystem.createDirectories(directory, mustCreate = true)
        try {
            block(directory)
        } finally {
            remove(directory)
        }
    }

    private fun remove(path: Path) {
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            for (child in SystemFileSystem.list(path)) remove(child)
        }
        SystemFileSystem.delete(path, mustExist = false)
    }
}

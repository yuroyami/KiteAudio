package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.TagBytes.comments
import io.github.yuroyami.kiteaudio.codec.TagBytes.frame
import io.github.yuroyami.kiteaudio.codec.TagBytes.frame22
import io.github.yuroyami.kiteaudio.codec.TagBytes.id3
import io.github.yuroyami.kiteaudio.codec.TagBytes.text
import io.github.yuroyami.kiteaudio.codec.tag.ReplayGain
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import io.github.yuroyami.kiteaudio.core.AudioFormat
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/** Other programs read the tags an edit carried over. The programs run as they are; no source of theirs is used. */
class TagPreservationOracleTest {
    private val format = AudioFormat(48_000, 1)

    @Test
    fun ffmpegTagsInWavPackAndMatroskaAreReadAndEditedInPlace() {
        val ffmpeg = tool("ffmpeg")
        for (extension in listOf("wv", "mka")) {
            val file = File(directory, "ffmpeg.$extension")
            run(
                ffmpeg, "-y", "-v", "error", "-f", "lavfi", "-i", "sine=duration=0.2", "-metadata", "album_artist=Various",
                "-metadata", "disc=1/2", "-metadata", "track=3/12", "-c:a", if (extension == "wv") "wavpack" else "flac", file.path,
            )
            val tags = AudioKodec.readTags(file.readBytes())
            assertEquals(
                listOf("Various", "1", "2", "3", "12"),
                listOf(TagField.ALBUM_ARTIST, TagField.DISC_NUMBER, TagField.DISC_TOTAL, TagField.TRACK_NUMBER, TagField.TRACK_TOTAL).map { tags[it] },
                extension,
            )
            if (extension == "mka") continue
            val edited = AudioKodec.writeTags(file.readBytes(), tags.edit { set(TagField.ALBUM_ARTIST, "Someone") })
            val output = probe("edited.wv", edited)
            assertEquals(1, Regex("(?i)album.?artist=").findAll(output).count(), output)
            assertTrue("=Someone" in output, output)
        }
    }

    @Test
    fun flacPaddingAndLoudnessAgreeWithTheReferenceTools() {
        val flac = tool("flac")
        val metaflac = tool("metaflac")
        val source = AudioKodec.encode(FloatArray(9_600) { (it % 100) / 200f }, format, EncodeTarget.flac(16))
        for (padding in listOf(0, 1_024, 100_000)) {
            val tags = AudioKodec.readTags(source).edit { setReplayGain(ReplayGain(trackGainDb = -12.0, isR128 = true)) }
            val file = File(directory, "padding.flac")
            file.writeBytes(AudioKodec.writeTags(source, tags, TagWriteOptions(padding = padding)))
            run(flac, "-t", "-s", file.path)
            val list = run(metaflac, "--list", "--block-type=PADDING", file.path)
            assertEquals(if (padding == 0) 0 else 1, Regex("length: $padding\\b").findAll(list).count(), list)
            assertEquals("REPLAYGAIN_TRACK_GAIN=-7.00 dB\n", run(metaflac, "--show-tag=REPLAYGAIN_TRACK_GAIN", file.path))
        }
    }

    @Test
    fun opusinfoAcceptsAConvertedGain() {
        val opusinfo = tool("opusinfo")
        val source = AudioKodec.encode(FloatArray(9_600), format, EncodeTarget.opus())
        val file = File(directory, "gain.opus")
        file.writeBytes(AudioKodec.writeTags(source, TagBundle(emptyMap(), replayGain = ReplayGain(trackGainDb = -7.0))))
        val output = run(opusinfo, file.path)
        assertTrue("R128_TRACK_GAIN=-3072" in output, output)
        assertTrue("WARNING" !in output && "REPLAYGAIN" !in output, output)
    }

    @Test
    fun ffprobeSeesTheTrackPairOfAWavFileAfterEachEdit() {
        val base = AudioKodec.encode(FloatArray(4_800), format, EncodeTarget.wav(16))
        val source = TagBytes.withChunks(
            base, TagBytes.chunk("LIST", "INFO".encodeToByteArray() + TagBytes.chunk("IPRT", "3/12\u0000".encodeToByteArray())),
        )
        for (field in listOf(TagField.GENRE, TagField.ALBUM_ARTIST)) {
            val edited = AudioKodec.writeTags(source, AudioKodec.readTags(source).edit { set(field, "Value") })
            val output = probe("pair.wav", edited)
            assertTrue("track=3/12" in output, output)
        }
    }

    @Test
    fun ffprobeSeesTheTitleOfAnMp4FileThatHadZerosAtTheEndOfItsBoxes() {
        val source = AudioKodec.encode(FloatArray(4_800), format, EncodeTarget.alac(16))
        var moov = 0
        fun size(at: Int) = (0..3).fold(0) { value, index -> (value shl 8) or (source[at + index].toInt() and 255) }
        while (source.decodeToString(moov + 4, moov + 8) != "moov") moov += size(moov)
        assumeTrue("the movie box is not last", moov + size(moov) == source.size)
        val padded = source + ByteArray(16)
        TagBytes.be32(size(moov) + 16).copyInto(padded, moov)
        val output = probe("zeros.m4a", AudioKodec.writeTags(padded, TagBundle(mapOf(TagField.TITLE to listOf("My title")))))
        assertTrue("title=My title" in output, output)
    }

    @Test
    fun mutagenReadsTheUpgradedSortFramesAndTheGroup() {
        val python = python()
        val source = id3(2, *listOf("TSP", "TSA", "TS2", "TST", "TSC").map { frame22(it, text(it)) }.toTypedArray()) + TagBytes.mp3Audio
        for (version in 3..4) {
            val file = File(directory, "sort.mp3")
            file.writeBytes(AudioKodec.writeTags(source, AudioKodec.readTags(source).edit { set(TagField.TITLE, "T") }, TagWriteOptions(id3Version = version)))
            val names = run(python, "-c", LIST_ID3, file.path)
            assertEquals("TIT2=T TSO2=TS2 TSOA=TSA TSOC=TSC TSOP=TSP TSOT=TST", names.trim())
        }
        val group = id3(4, frame("GRP1", text("My group"))) + TagBytes.mp3Audio
        val file = File(directory, "group.mp3")
        file.writeBytes(AudioKodec.writeTags(group, AudioKodec.readTags(group).edit { set(TagField.TITLE, "T") }))
        assertEquals("GRP1=My group TIT2=T", run(python, "-c", LIST_ID3, file.path).trim())
    }

    @Test
    fun mutagenReadsBothCommentsThatSharedOneIdentity() {
        val python = python()
        fun comment(value: String) = frame("COMM", byteArrayOf(0) + "eng\u0000$value".encodeToByteArray())
        val source = id3(4, comment("first"), comment("second")) + TagBytes.mp3Audio
        val file = File(directory, "comments.mp3")
        file.writeBytes(AudioKodec.writeTags(source, AudioKodec.readTags(source).edit { set(TagField.TITLE, "T") }))
        assertEquals("COMM:2:eng=second COMM::eng=first TIT2=T", run(python, "-c", LIST_ID3, file.path).trim())
    }

    @Test
    fun metaflacSeesEveryCommentThatWasNotTouched() {
        val metaflac = tool("metaflac")
        val stored = listOf("LABEL=Lab", "TITLE=T", "YEAR=2001", "REPLAYGAIN_TRACK_GAIN=-7,35 dB")
        val source = TagBytes.flac(4 to comments(*stored.toTypedArray()))
        val file = File(directory, "names.flac")
        file.writeBytes(AudioKodec.writeTags(source, AudioKodec.readTags(source).edit { set(TagField.GENRE, "Rock") }))
        assertEquals((stored + "GENRE=Rock").joinToString("\n", postfix = "\n"), run(metaflac, "--export-tags-to=-", file.path))
    }

    @Test
    fun anOggFileCutAtAPageKeepsItsAudioForFfmpeg() {
        val ffmpeg = tool("ffmpeg")
        val whole = AudioKodec.encode(FloatArray(48_000 * 6) { (it % 100) / 200f }, format, EncodeTarget.vorbis())
        val last = (whole.size - 4 downTo 0).first { whole.decodeToString(it, it + 4) == "OggS" }
        val cut = whole.copyOf(last)
        val edited = AudioKodec.writeTags(
            cut, TagBundle(mapOf(TagField.TITLE to listOf("T"))), decodeOptions = DecodeOptions(tolerant = true),
        )
        val hashes = listOf(cut, edited).map { bytes ->
            val file = File(directory, "cut.ogg").also { it.writeBytes(bytes) }
            run(ffmpeg, "-v", "error", "-i", file.path, "-map", "0:a", "-c", "copy", "-f", "md5", "-")
        }
        assertEquals(hashes[0], hashes[1])
        assertContentEquals(cut.copyOf(4), edited.copyOf(4))
    }

    private fun probe(name: String, bytes: ByteArray): String {
        val file = File(directory, name).also { it.writeBytes(bytes) }
        return run(tool("ffprobe"), "-v", "error", "-show_entries", "format_tags:stream_tags", "-of", "default=nw=1", file.path)
            .replace("TAG:", "")
    }

    private fun python(): String {
        val executable = System.getenv("AUDIOKODEC_MUTAGEN_PYTHON") ?: findOnPath("python3")
        assumeTrue("Python with Mutagen is required", executable != null && runCatching { run(executable, "-c", "import mutagen") }.isSuccess)
        return executable!!
    }

    private fun tool(name: String): String {
        val path = findOnPath(name)
        assumeTrue("$name is required", path != null)
        return path!!
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).oracleStart()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "${command.first()} did not finish")
        assertEquals(0, process.exitValue(), output)
        return output
    }

    private fun findOnPath(name: String): String? = System.getenv("PATH")?.split(File.pathSeparator)
        ?.map { File(it, name) }?.firstOrNull { it.canExecute() }?.absolutePath

    private companion object {
        val directory: File by lazy {
            File(System.getProperty("java.io.tmpdir"), "tag-preservation-${ProcessHandle.current().pid()}").apply { mkdirs(); deleteOnExit() }
        }
        const val LIST_ID3 = """
import sys
from mutagen.id3 import ID3
tag = ID3(sys.argv[1], translate=False)
print(' '.join(sorted(key + '=' + str(tag[key]) for key in tag)))
"""
    }
}

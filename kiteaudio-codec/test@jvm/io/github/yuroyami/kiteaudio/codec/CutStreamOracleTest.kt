package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Files other tools cut, join and write, and damage done to them: MPEG audio
 * and AAC whose frames lean on frames that are gone, are of another shape,
 * or cannot be read. FFmpeg gives the lengths and samples to compare with.
 */
class CutStreamOracleTest {
    @Test
    fun losslessCutsPlayInFullInEveryContainer() {
        val ffmpeg = tool("ffmpeg")
        val lame = tool("lame")
        val wave = noise("cut", 44_100, 2, 6)
        val full = file("full.mp3")
        run(listOf(lame, "--silent", "-b", "128", wave.path, full.path))
        val cuts = listOf("cut.mp3" to emptyList(), "cut-noxing.mp3" to listOf("-write_xing", "0"), "cut.mkv" to emptyList(), "cut.mp4" to emptyList())
        val files = cuts.map { (name, extra) ->
            file(name).also { run(listOf(ffmpeg, "-v", "error", "-y", "-ss", "2", "-i", full.path, "-c", "copy") + extra + it.path) }
        } + listOfNotNull(find("mkvmerge")?.let { mkvmerge ->
            file("part.mkv").also { run(listOf(mkvmerge, "-q", "--split", "parts:2s-4s", "-o", it.path, full.path)) }
        })
        for (cut in files) {
            val bytes = cut.readBytes()
            val decoded = AudioKodec.decode(bytes)
            assertEquals(AudioKodec.probe(bytes).durationFrames, decoded.frames.toLong(), cut.name)
            val reference = floats(ffmpeg, cut)
            assertTrue(abs(reference.size / 2 - decoded.frames) <= 1152, "${cut.name}: ${decoded.frames} frames, ${reference.size / 2} in ffmpeg")
            // What the missing frames leave behind differs; after five frames everything is as coded.
            val from = 5 * 2304
            val to = minOf(reference.size, decoded.samples.size)
            TestSignals.assertClose(reference.copyOfRange(from, to), decoded.samples.copyOfRange(from, to), 1e-4f, cut.name)
            seeks(bytes, decoded.samples, 2, 40, cut.name)
        }
    }

    @Test
    fun seeksInTheSmallestFramesMatchAContinuousDecode() {
        val lame = tool("lame")
        for (rate in listOf(8_000, 11_025, 12_000, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000)) for (channels in 1..2) {
            val wave = noise("low", rate, channels, 6)
            for (bitrate in if (rate >= 32_000) listOf(32, 40) else listOf(8, 16, 32)) {
                val name = "low_${rate}_${channels}_$bitrate"
                val low = file("$name.mp3")
                run(listOf(lame, "--silent", "-b", "$bitrate", "--resample", "$rate", "-m", if (channels == 1) "m" else "j", wave.path, low.path))
                val bytes = low.readBytes()
                val decoded = AudioKodec.decode(bytes)
                assertEquals(rate, decoded.format.sampleRate)
                seeks(bytes, decoded.samples, channels, 40, name)
                // The same packets in MP4, without the frame that describes the file.
                val packets = MpegMp4Fixtures.packets(bytes).drop(1)
                val mp4 = MpegMp4Fixtures.file(packets, "mp4a", if (rate >= 32_000) 0x6B else 0x69)
                seeks(mp4, AudioKodec.decode(mp4).samples, channels, 25, "$name.mp4")
            }
        }
    }

    @Test
    fun aDamagedHeaderNeverEndsATolerantDecodeOfALameFile() {
        val lame = tool("lame")
        val wave = noise("header", 44_100, 2, 6)
        val whole = file("header.mp3")
        run(listOf(lame, "--silent", "-b", "128", wave.path, whole.path))
        val bytes = whole.readBytes()
        val packets = MpegMp4Fixtures.packets(bytes)
        val frames = AudioKodec.decode(bytes).frames
        var at = packets.take(4).sumOf { it.size }
        for (lost in 4 until packets.size - 1) {
            val damaged = bytes.copyOf().also { it.fill(0, at, at + 4) }
            for (tolerant in listOf(false, true)) {
                assertTrue(AudioKodec.decode(damaged, DecodeOptions(tolerant = tolerant)).frames >= frames - 1152, "header $lost")
            }
            at += packets[lost].size
        }
    }

    @Test
    fun aChangeOfShapeIsReportedWhereItHappens() {
        val ffmpeg = tool("ffmpeg")
        fun tone(name: String, frequency: Int, seconds: Int, channels: Int, coding: List<String>): ByteArray {
            val out = file(name)
            run(listOf(ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "sine=$frequency:r=48000:d=$seconds", "-ac", "$channels") + coding + out.path)
            return out.readBytes()
        }
        val cases = listOf(
            tone("a.ac3", 440, 2, 6, listOf("-c:a", "ac3", "-b:a", "384k")) to tone("m.ac3", 880, 1, 2, listOf("-c:a", "ac3", "-b:a", "192k")),
            tone("a.aac", 440, 2, 2, listOf("-c:a", "aac")) to tone("m.aac", 880, 1, 1, listOf("-c:a", "aac")),
            tone("a.mp3", 440, 2, 2, listOf("-c:a", "libmp3lame", "-write_xing", "0", "-id3v2_version", "0")) to
                tone("m.mp3", 880, 1, 1, listOf("-c:a", "libmp3lame", "-write_xing", "0", "-id3v2_version", "0")),
        )
        for ((long, short) in cases) {
            val file = long + short + long
            for (action in listOf<(ByteArray) -> Any>({ AudioKodec.probe(it) }, { AudioKodec.decode(it) })) {
                val failure = assertFailsWith<CorruptStreamException> { action(file) }
                assertEquals(long.size.toLong(), failure.offset, failure.message)
                assertTrue("changes from" in failure.message.orEmpty(), failure.message)
            }
            assertEquals(AudioKodec.decode(long).frames, AudioKodec.decode(file, DecodeOptions(tolerant = true)).frames)
        }
    }

    @Test
    fun aDamagedByteInAnAacFileKeepsThePrefix() {
        val ffmpeg = tool("ffmpeg")
        val random = Random(5)
        for ((name, channels, bitrate) in listOf(Triple("damage.m4a", 2, 128), Triple("damage.aac", 2, 128), Triple("mono.m4a", 1, 64))) {
            val file = file(name)
            run(listOf(ffmpeg, "-v", "error", "-y", "-i", noise("aac$channels", 44_100, channels, 6).path, "-c:a", "aac", "-b:a", "${bitrate}k", file.path))
            val bytes = file.readBytes()
            val whole = AudioKodec.decode(bytes)
            repeat(300) {
                val at = bytes.size / 4 + random.nextInt(bytes.size / 2)
                val damaged = bytes.copyOf().also { it[at] = (it[at] + 1 + random.nextInt(255)).toByte() }
                val kept = AudioKodec.decode(damaged, DecodeOptions(tolerant = true))
                assertTrue(kept.frames in whole.frames / 5..whole.frames, "$name with byte $at changed keeps ${kept.frames} frames")
            }
        }
    }

    @Test
    fun seeksInAacWithNoiseSubstitutionMatchAContinuousDecode() {
        val ffmpeg = tool("ffmpeg")
        for ((rate, channels, bitrate) in listOf(Triple(44_100, 2, 64), Triple(44_100, 2, 128), Triple(48_000, 1, 32))) for (extension in listOf("m4a", "aac", "mkv")) {
            val file = file("noise_${rate}_$bitrate.$extension")
            // The default coder of ffmpeg 9 writes no noise into stereo files.
            run(listOf(ffmpeg, "-v", "error", "-y", "-f", "lavfi", "-i", "anoisesrc=d=6:c=pink:r=$rate:a=0.3:seed=1", "-ac", "$channels",
                "-c:a", "aac", "-aac_coder", "twoloop", "-b:a", "${bitrate}k", file.path))
            val bytes = file.readBytes()
            seeks(bytes, AudioKodec.decode(bytes).samples, channels, 40, file.name)
        }
    }

    @Test
    fun aacInChannelConfigurationsElevenAndTwelvePlaysAtFfmpegsSpeakers() {
        val ffmpeg = tool("ffmpeg")
        for ((configuration, layout) in listOf(6 to "5.1", 11 to "6.1(back)", 12 to "7.1")) {
            val file = file("configuration_$configuration.mp4").also { it.writeBytes(AacToneFixtures.mp4(configuration)) }
            val stated = run(listOf(tool("ffprobe"), "-v", "error", "-show_entries", "stream=channel_layout", "-of", "csv=p=0", file.path)).trim()
            assertEquals(layout, stated)
            val ours = AudioKodec.decode(file.readBytes())
            val theirs = floats(ffmpeg, file)
            // Both list these speakers in the order of the WAVE channel mask.
            assertEquals(theirs.size, ours.samples.size)
            assertTrue(theirs.maxOf { abs(it) } > 1e-3f)
            TestSignals.assertClose(theirs, ours.samples, 1e-7f, layout)
        }
    }

    /** Seeks on a new decoder and on one that has played must give what [whole] has at the target. */
    private fun seeks(bytes: ByteArray, whole: FloatArray, channels: Int, count: Int, name: String) {
        val random = Random(name.hashCode().toLong())
        val frames = whole.size / channels
        val targets = List(count) { random.nextInt(frames) } + listOf(0, frames - 1)
        AudioKodec.open(bytes).use { used ->
            for (target in targets) AudioKodec.open(bytes).use { fresh ->
                for (decoder in listOf(used, fresh)) {
                    assertEquals(target.toLong(), decoder.seek(target.toLong()), name)
                    var at = target
                    repeat(2) {
                        val block = decoder.nextFrame() ?: return@repeat
                        assertContentEquals(whole.copyOfRange(at * channels, (at + block.frameCount) * channels), block.samples, "$name: seek to $target")
                        at += block.frameCount
                    }
                    assertTrue(at > target, "$name: nothing plays at $target")
                }
            }
        }
    }

    /** Colored noise whose level swings twice a second, which makes encoders fill and drain their reservoir. */
    private fun noise(name: String, rate: Int, channels: Int, seconds: Int): File {
        val random = Random(3)
        val state = DoubleArray(channels)
        val samples = FloatArray(rate * seconds * channels) { i ->
            val c = i % channels
            state[c] = 0.9 * state[c] + 0.1 * random.nextGaussian()
            (state[c] * (0.6 + 0.5 * sin(4 * PI * (i / channels) / rate))).toFloat().coerceIn(-1f, 1f)
        }
        return file("${name}_${rate}_$channels.wav").also { it.writeBytes(AudioKodec.encode(samples, AudioFormat(rate, channels), EncodeTarget.wav(16))) }
    }

    private fun floats(ffmpeg: String, input: File): FloatArray {
        val raw = file("${input.name}.f32")
        run(listOf(ffmpeg, "-v", "error", "-y", "-i", input.path, "-f", "f32le", raw.path))
        val buffer = ByteBuffer.wrap(raw.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        return FloatArray(buffer.remaining()).also { buffer.get(it) }
    }

    private fun run(command: List<String>): String {
        val process = ProcessBuilder(command).redirectErrorStream(true).oracleStart()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "$command did not finish")
        assertEquals(0, process.exitValue(), "$command\n$output")
        return output
    }

    private fun file(name: String): File = File(directory, name)

    private fun find(name: String): String? = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .map { File(it, name) }.firstOrNull { it.isFile && it.canExecute() }?.path

    private fun tool(name: String): String {
        val path = find(name)
        assumeTrue("$name is required for the cut stream oracle", path != null)
        return path!!
    }

    private companion object {
        val directory: File = File(System.getProperty("java.io.tmpdir"), "kiteaudio-codec-cut-stream-oracle").also { it.mkdirs() }
    }
}

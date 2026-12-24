package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.core.AudioFormat
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks the FLAC encoder against the reference decoder.
 *
 * Two things have to be true of a lossless encoder, and they are different
 * claims. The file has to be valid, which `flac --test` answers by checking
 * every frame's checksums and the stream's MD5. And it has to hold the audio
 * that went in, which `flac --decode` answers by giving the samples back.
 *
 * Every test skips itself when the `flac` binary is missing.
 */
class FlacEncodeOracleTest {

    private val flac: String? by lazy { findOnPath("flac") }

    @Test
    fun theReferenceDecoderAcceptsWhatAudioKodecWrites() {
        val flac = flac ?: return skip()
        for (depth in intArrayOf(8, 16, 24)) {
            for (channels in intArrayOf(1, 2, 6)) {
                for (effort in intArrayOf(0, 5, 8)) {
                    val what = "$depth-bit, $channels channels, effort $effort"
                    val frames = 9_000
                    val original = TestSignals.quantise(
                        TestSignals.sine(frames, channels, amplitude = 0.8f), depth,
                    )
                    val file = temp("written_${depth}_${channels}_$effort.flac")
                    file.writeBytes(
                        AudioKodec.encode(
                            original,
                            AudioFormat(44_100, channels),
                            EncodeTarget.flac(depth, effort),
                        ),
                    )
                    // The reference decoder verifies both frame checksums and
                    // the stream MD5, so a pass here means the file is valid
                    // and the MD5 we wrote describes the audio we wrote.
                    run(listOf(flac, "--silent", "--test", file.absolutePath), what)
                }
            }
        }
    }

    @Test
    fun theReferenceDecoderGivesBackTheSamplesThatWentIn() {
        val flac = flac ?: return skip()
        for (depth in intArrayOf(8, 16, 24)) {
            for (channels in intArrayOf(1, 2)) {
                val what = "$depth-bit, $channels channels"
                val frames = 7_000
                val original = TestSignals.quantise(
                    TestSignals.sine(frames, channels, amplitude = 0.85f), depth,
                )
                val encoded = temp("roundtrip_${depth}_$channels.flac")
                encoded.writeBytes(
                    AudioKodec.encode(
                        original, AudioFormat(44_100, channels), EncodeTarget.flac(depth, 5),
                    ),
                )
                val back = temp("roundtrip_${depth}_$channels.wav")
                back.delete()
                run(
                    listOf(
                        flac, "--silent", "--force", "--decode",
                        "-o", back.absolutePath, encoded.absolutePath,
                    ),
                    what,
                )
                val decoded = AudioKodec.decode(back.readBytes())
                assertEquals(frames, decoded.frames, "$what: frame count")
                TestSignals.assertExact(original, decoded.samples, what)
            }
        }
    }

    @Test
    fun theReferenceDecoderReadsEveryRepeatedEncodingOfADecodedValue() {
        val flac = flac ?: return skip()
        for (depth in intArrayOf(16, 24)) {
            for (channels in 1..2) {
                val frames = 7_003
                val original = TestSignals.quantise(TestSignals.sine(frames, channels, amplitude = 0.7f), depth)
                val decoded = AudioKodec.decode(
                    AudioKodec.encode(original, AudioFormat(44_100, channels), EncodeTarget.wav(depth)),
                )
                val prefix = FloatArray(channels * 3)
                assertEquals(3, decoded.read(prefix, 0, 3))
                var first: ByteArray? = null
                repeat(2) { attempt ->
                    val what = "repeated $depth-bit, $channels channels, attempt $attempt"
                    val bytes = AudioKodec.encode(decoded, EncodeTarget.flac(depth))
                    if (attempt == 0) first = bytes else assertContentEquals(first, bytes, what)
                    val encoded = temp("repeated_${depth}_${channels}_$attempt.flac")
                    encoded.writeBytes(bytes)
                    run(listOf(flac, "--silent", "--test", encoded.absolutePath), what)
                    val back = temp("repeated_${depth}_${channels}_$attempt.wav")
                    back.delete()
                    run(listOf(flac, "--silent", "--force", "--decode", "-o", back.absolutePath, encoded.absolutePath), what)
                    val actual = AudioKodec.decode(back.readBytes())
                    assertEquals(frames, actual.frames, what)
                    TestSignals.assertExact(original, actual.samples, what)
                }
                assertEquals(3, decoded.read(prefix, 0, 3))
                assertContentEquals(original.copyOfRange(3 * channels, 6 * channels), prefix)
            }
        }
    }

    @Test
    fun whatAudioKodecWritesItCanReadBackItself() {
        // No oracle needed for this one, and it is worth having on every
        // target rather than only where the reference decoder is installed.
        for (depth in intArrayOf(8, 16, 24)) {
            for (channels in intArrayOf(1, 2, 6)) {
                val what = "$depth-bit, $channels channels"
                val original = TestSignals.quantise(
                    TestSignals.sine(5_000, channels, amplitude = 0.7f), depth,
                )
                val encoded = AudioKodec.encode(
                    original, AudioFormat(48_000, channels), EncodeTarget.flac(depth, 5),
                )
                val decoded = AudioKodec.decode(encoded)
                assertEquals(5_000, decoded.frames, "$what: frame count")
                TestSignals.assertExact(original, decoded.samples, what)
                assertEquals(true, AudioKodec.verifyFlacMd5(encoded), "$what: our own MD5")
            }
        }
    }

    @Test
    fun theEncoderActuallyCompresses() {
        // A sine wave is what a predictor handles best, so this is a floor
        // rather than a boast. If a change makes the encoder fall back to
        // storing samples whole, this is what notices.
        val frames = 20_000
        val original = TestSignals.quantise(TestSignals.sine(frames, 2), 16)
        val raw = frames * 2 * 2
        for (effort in intArrayOf(0, 5, 8)) {
            val encoded = AudioKodec.encode(
                original, AudioFormat(44_100, 2), EncodeTarget.flac(16, effort),
            )
            val ratio = encoded.size.toDouble() / raw
            assertTrue(
                ratio < 0.75,
                "effort $effort compressed to ${(ratio * 100).toInt()}% of raw, which is too little",
            )
        }
    }

    @Test
    fun higherEffortIsNotLargerThanLowerEffort() {
        val original = TestSignals.quantise(TestSignals.sine(20_000, 2, amplitude = 0.9f), 16)
        val cheap = AudioKodec.encode(original, AudioFormat(44_100, 2), EncodeTarget.flac(16, 0))
        val dear = AudioKodec.encode(original, AudioFormat(44_100, 2), EncodeTarget.flac(16, 8))
        assertTrue(
            dear.size <= cheap.size,
            "effort 8 produced ${dear.size} bytes where effort 0 produced ${cheap.size}",
        )
    }

    @Test
    fun silenceAndFullScaleAreBothWrittenCorrectly() {
        val flac = flac ?: return skip()
        val cases = mapOf(
            "silence" to FloatArray(8_000),
            "square" to FloatArray(8_000) { if ((it / 50) % 2 == 0) 0.99f else -0.99f },
            "alternating" to FloatArray(8_000) { if (it % 2 == 0) 1f else -1f },
        )
        for ((name, samples) in cases) {
            val original = TestSignals.quantise(samples, 16)
            val encoded = temp("$name-written.flac")
            encoded.writeBytes(
                AudioKodec.encode(original, AudioFormat(44_100, 1), EncodeTarget.flac(16, 8)),
            )
            run(listOf(flac, "--silent", "--test", encoded.absolutePath), name)
            TestSignals.assertExact(original, AudioKodec.decode(encoded.readBytes()).samples, name)
        }
    }

    @Test
    fun loudTwentyFourBitAudioIsAboutAsSmallAsTheReferenceMakesIt() {
        val flac = flac ?: return skip()
        // Noise at these levels needs Rice parameters past 14.
        for (level in intArrayOf(-48, -36, -24, -12)) {
            val random = java.util.Random(335)
            val scale = 8_388_608.0 * 10.0.pow(level / 20.0)
            assertAboutAsSmallAsTheReference(flac, "noise at $level dBFS", 24) {
                (random.nextGaussian() * scale).toInt().coerceIn(-8_388_608, 8_388_607)
            }
        }
    }

    @Test
    fun audioWithZeroLowBitsIsAboutAsSmallAsTheReferenceMakesIt() {
        val flac = flac ?: return skip()
        val random = java.util.Random(336)
        for ((depth, wasted) in listOf(24 to 8, 24 to 4, 16 to 3, 24 to 23)) {
            val top = if (depth - wasted == 1) 0.9 else 0.4 * (1 shl (depth - wasted - 1))
            assertAboutAsSmallAsTheReference(flac, "$wasted empty bits of $depth", depth) {
                val t = it / 2
                val value = top * sin(t * 0.031 + (it and 1)) * 0.7 + top * sin(t * 0.11) * 0.3 + top * 0.003 * random.nextGaussian()
                floor(value).toInt() shl wasted
            }
        }
    }

    private fun assertAboutAsSmallAsTheReference(flac: String, what: String, depth: Int, sample: (Int) -> Int) {
        val samples = IntArray(200_000, sample)
        val format = AudioFormat(44_100, 2)
        val wave = temp("$what.wav")
        wave.writeBytes(AudioKodec.encode(samples.asIntPcmSource(format, depth), EncodeTarget.wav(depth)))
        for (effort in intArrayOf(0, 5, 8)) {
            val ours = temp("$what $effort ours.flac")
            ours.writeBytes(AudioKodec.encode(samples.asIntPcmSource(format, depth), EncodeTarget.flac(depth, effort)))
            run(listOf(flac, "--silent", "--test", ours.absolutePath), what)
            val back = temp("$what $effort back.wav")
            run(listOf(flac, "--silent", "--force", "--decode", "-o", back.absolutePath, ours.absolutePath), what)
            assertContentEquals(samples, integers(back.readBytes()), "$what, effort $effort")
            assertContentEquals(samples, integers(ours.readBytes()), "$what, effort $effort")
            val theirs = temp("$what $effort theirs.flac")
            run(listOf(flac, "--silent", "--force", "--no-padding", "-$effort", "-o", theirs.absolutePath, wave.absolutePath), what)
            assertTrue(ours.length() - 4_096 < theirs.length() * 1.02, "$what, effort $effort: ${ours.length()} bytes to ${theirs.length()}")
        }
    }

    private fun integers(bytes: ByteArray): IntArray = AudioKodec.open(bytes).use { decoder ->
        val access = decoder as IntPcmAccess
        val blocks = generateSequence { access.nextIntFrame()?.let { it.samples.copyOf(it.frameCount * decoder.format.channels) } }.toList()
        IntArray(blocks.sumOf { it.size }).also { all ->
            var at = 0
            for (block in blocks) {
                block.copyInto(all, at)
                at += block.size
            }
        }
    }

    @Test
    fun aVeryShortFileIsStillValid() {
        val flac = flac ?: return skip()
        // A file shorter than one block exercises the explicit block size in
        // the frame header, which the common sizes never reach.
        for (frames in intArrayOf(1, 2, 17, 191, 193, 4_095, 4_097)) {
            val original = TestSignals.quantise(TestSignals.sine(frames, 1), 16)
            val encoded = temp("short-$frames.flac")
            encoded.writeBytes(
                AudioKodec.encode(original, AudioFormat(44_100, 1), EncodeTarget.flac(16, 5)),
            )
            run(listOf(flac, "--silent", "--test", encoded.absolutePath), "$frames frames")
            val decoded = AudioKodec.decode(encoded.readBytes())
            assertEquals(frames, decoded.frames, "$frames frames: count")
            TestSignals.assertExact(original, decoded.samples, "$frames frames")
        }
    }

    @Test
    fun anOddSampleRateSurvives() {
        val flac = flac ?: return skip()
        // Rates outside the coded list go in the frame header explicitly.
        for (rate in intArrayOf(8_000, 11_025, 37_800, 44_100, 64_000, 192_000)) {
            val original = TestSignals.quantise(TestSignals.sine(5_000, 1), 16)
            val encoded = temp("rate-$rate.flac")
            encoded.writeBytes(
                AudioKodec.encode(original, AudioFormat(rate, 1), EncodeTarget.flac(16, 5)),
            )
            run(listOf(flac, "--silent", "--test", encoded.absolutePath), "$rate Hz")
            assertEquals(rate, AudioKodec.probe(encoded.readBytes()).format.sampleRate, "$rate Hz")
        }
    }

    @Test
    fun tagsWrittenWithTheAudioAreReadBackByBothSides() {
        val flac = flac ?: return skip()
        val tags = TagBundle(
            mapOf(
                TagField.TITLE to listOf("Encoded Title"),
                TagField.ARTIST to listOf("Encoded Artist"),
                TagField.ALBUM to listOf("Encoded Album"),
                TagField.TRACK_NUMBER to listOf("2"),
                TagField.GENRE to listOf("Ambient"),
            ),
        )
        val encoded = temp("with-tags.flac")
        encoded.writeBytes(
            AudioKodec.encode(
                TestSignals.quantise(TestSignals.sine(4_000, 2), 16),
                AudioFormat(44_100, 2),
                EncodeTarget.flac(16, 5),
                tags,
            ),
        )
        run(listOf(flac, "--silent", "--test", encoded.absolutePath), "tagged file")

        val read = AudioKodec.readTags(encoded.readBytes())
        assertEquals("Encoded Title", read[TagField.TITLE])
        assertEquals("Encoded Artist", read[TagField.ARTIST])
        assertEquals("Encoded Album", read[TagField.ALBUM])
        assertEquals("2", read[TagField.TRACK_NUMBER])
        assertEquals("Ambient", read[TagField.GENRE])

        // And the reference metadata tool agrees the comments are there.
        val metaflac = findOnPath("metaflac")
        if (metaflac != null) {
            val listed = capture(
                listOf(metaflac, "--list", "--block-type=VORBIS_COMMENT", encoded.absolutePath),
            )
            assertTrue(
                listed.contains("Encoded Title"),
                "the reference tool did not see the title:\n$listed",
            )
            assertTrue(
                listed.contains("Encoded Artist"),
                "the reference tool did not see the artist:\n$listed",
            )
        }
    }

    @Test
    fun editingTheTagsOfAFlacFileLeavesTheAudioUntouched() {
        val flac = flac ?: return skip()
        val original = TestSignals.quantise(TestSignals.sine(9_000, 2), 16)
        val first = temp("edit-before.flac")
        first.writeBytes(
            AudioKodec.encode(
                original,
                AudioFormat(44_100, 2),
                EncodeTarget.flac(16, 5),
                TagBundle(mapOf(TagField.TITLE to listOf("Before"))),
            ),
        )

        val edited = AudioKodec.writeTags(
            first.readBytes(),
            AudioKodec.readTags(first.readBytes()).edit {
                set(TagField.TITLE, "After, which is a good deal longer than before")
                set(TagField.ARTIST, "Someone")
            },
        )
        val second = temp("edit-after.flac")
        second.writeBytes(edited)

        // The file is still valid, which means the stream MD5 still describes
        // the audio: proof that the audio came through untouched.
        run(listOf(flac, "--silent", "--test", second.absolutePath), "after editing")
        assertEquals(true, AudioKodec.verifyFlacMd5(edited), "the stored MD5 after editing")
        TestSignals.assertExact(
            original, AudioKodec.decode(edited).samples, "audio changed while tagging",
        )

        val read = AudioKodec.readTags(edited)
        assertEquals("After, which is a good deal longer than before", read[TagField.TITLE])
        assertEquals("Someone", read[TagField.ARTIST])
    }

    @Test
    fun aPictureCanBeAddedToAFlacFile() {
        val flac = flac ?: return skip()
        val image = ByteArray(3_000) { ((it * 17) and 0xFF).toByte() }
        image[0] = 0x89.toByte()
        image[1] = 'P'.code.toByte()
        val plain = AudioKodec.encode(
            TestSignals.quantise(TestSignals.sine(3_000, 1), 16),
            AudioFormat(44_100, 1),
            EncodeTarget.flac(16, 5),
        )
        val withPicture = AudioKodec.writeTags(
            plain,
            AudioKodec.readTags(plain).edit {
                set(TagField.TITLE, "Has art")
                addPicture(
                    io.github.yuroyami.kiteaudio.codec.tag.TagPicture(
                        mimeType = "image/png",
                        description = "Cover",
                        bytes = image,
                        width = 64,
                        height = 64,
                    ),
                )
            },
        )
        val file = temp("flac-with-picture.flac")
        file.writeBytes(withPicture)
        run(listOf(flac, "--silent", "--test", file.absolutePath), "with a picture")

        val read = AudioKodec.readTags(withPicture)
        assertEquals("Has art", read[TagField.TITLE])
        val cover = read.cover
        assertTrue(cover != null, "the picture was not stored")
        assertEquals("image/png", cover.mimeType)
        assertEquals(64, cover.width)
        assertEquals(image.size, cover.bytes.size)
    }

    private fun run(command: List<String>, what: String) {
        val output = capture(command, what)
        if (output.isNotBlank() && output.contains("ERROR", ignoreCase = true)) {
            throw AssertionError("$what: ${command.first()} reported a problem:\n$output")
        }
    }

    private fun capture(command: List<String>, what: String = ""): String {
        val process = ProcessBuilder(command).redirectErrorStream(true).oracleStart()
        val output = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(180, TimeUnit.SECONDS)
        assertTrue(finished, "${command.first()} did not finish within three minutes")
        assertEquals(
            0, process.exitValue(),
            "$what: ${command.joinToString(" ")} failed:\n$output",
        )
        return output
    }

    private fun temp(name: String): File = File(workDirectory, name)

    private fun skip() {
        org.junit.Assume.assumeTrue("the flac binary is not on the path, so the encoder was not checked against it", false)
    }

    private companion object {
        val workDirectory: File = File(
            System.getProperty("java.io.tmpdir"), "kiteaudio-codec-flac-encode",
        ).also { it.mkdirs() }

        fun findOnPath(tool: String): String? {
            val path = System.getenv("PATH") ?: return null
            for (directory in path.split(File.pathSeparator)) {
                val candidate = File(directory, tool)
                if (candidate.canExecute()) return candidate.absolutePath
            }
            return null
        }
    }
}

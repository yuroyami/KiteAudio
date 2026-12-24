package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.core.AudioChannel
import io.github.yuroyami.kiteaudio.core.AudioFormat
import io.github.yuroyami.kiteaudio.core.ChannelLayout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Sizes, counts and speaker fields that writers other than this one leave in uncompressed files. */
class ContainerSizeTest {

    internal fun hostileFixtures(): List<Pair<String, ByteArray>> {
        val audio = ByteArray(24) { (it * 37).toByte() }
        val speakers = "CHAN".encodeToByteArray() + ByteArray(16).also { be(it, 0, 12, 4); be(it, 4, (116L shl 16) or 4, 4) }
        return listOf(
            "AIFF speakers behind the audio" to aiff(audio, 16, 4, tail = speakers),
            "WAV never finished" to wave(audio).also { le(it, 4, 36, 4); le(it, 40, 0, 4) },
            "WAV from a pipe" to wave(audio).also { le(it, 4, 0x7FFF_F024, 4); le(it, 40, 0x7FFF_F000, 4) },
            "Wave64 without padding" to wave64(1, audio.copyOf(21)),
        )
    }

    // Wave64.

    @Test
    fun aWave64FileMayEndWithoutPadding() {
        for (bytes in 1..4) for (frames in 99..107) {
            val file = wave64(bytes, ByteArray(frames * bytes) { it.toByte() })
            check(file, frames, "$bytes bytes a sample, $frames frames")
            // Half of the padding, with a form size that counts all of it.
            val padded = file.copyOf((file.size + 7) / 8 * 8)
            le(padded, 16, padded.size.toLong(), 8)
            check(padded, frames, "padded")
            if (padded.size - file.size > 1) check(padded.copyOf(file.size + 1), frames, "part of the padding")
            assertFailsWith<TruncatedStreamException> { AudioKodec.decode(file.copyOf(file.size - bytes)) }
        }
    }

    @Test
    fun wave64AudioPastItsFormIsStillRefused() {
        val file = wave64(2, ByteArray(202))
        le(file, 16, file.size - 1L, 8)
        assertFailsWith<CorruptStreamException> { AudioKodec.probe(file) }
    }

    @Test
    fun alignmentCountedAsAudioIsNotAPartOfABlock() {
        // 24-bit mono, 303 bytes of audio stated as 304.
        val counted = wave64(3, ByteArray(304))
        check(counted, 101, "Wave64")
        check(wave(ByteArray(304), bits = 24), 101, "RIFF")
        // Two bytes are more than RIFF aligns to.
        assertFailsWith<TruncatedStreamException> { AudioKodec.decode(wave(ByteArray(305), bits = 24)) }
        // Neither is it alignment with another chunk behind it, nor when the file is cut.
        val more = wave(ByteArray(304), bits = 24, tail = "LIST".encodeToByteArray() + ByteArray(4))
        assertFailsWith<TruncatedStreamException> { AudioKodec.decode(more) }
        val stereo = wave(ByteArray(600), channels = 2, bits = 24)
        assertFailsWith<TruncatedStreamException> { AudioKodec.decode(stereo.copyOf(stereo.size - 3)) }
    }

    // AU.

    @Test
    fun anAuFileMayStartItsAudioAtAnyOffset() {
        val audio = ByteArray(404) { it.toByte() }
        for (offset in listOf(24, 25, 28, 44)) check(au(offset, audio), 101, "offset $offset")
        for (offset in listOf(0, 23, 500)) {
            assertFailsWith<AudioKodecException>("offset $offset") { AudioKodec.probe(au(24, audio).also { be(it, 4, offset.toLong(), 4) }) }
        }
    }

    @Test
    fun aShortG726BlockCountsEverywhere() {
        for ((encoding, bits) in listOf(23 to 4, 25 to 3, 26 to 5)) for (bytes in 300..310) {
            val file = au(24, ByteArray(bytes) { (it * 7).toByte() }, encoding, 8_000)
            val frames = AudioKodec.decode(file).frames.toLong()
            assertEquals(bytes * 8L / bits, frames, "$bits bits, $bytes bytes")
            assertEquals(frames, AudioKodec.probe(file).durationFrames, "$bits bits, $bytes bytes")
            AudioKodec.open(file).use { assertEquals(frames, it.info.durationFrames); assertEquals(frames, it.durationFrames) }
            // The same with a size that was never written.
            be(file, 8, 0xFFFF_FFFFL, 4)
            assertEquals(frames, AudioKodec.probe(file).durationFrames, "$bits bits, $bytes bytes, unknown size")
            assertEquals(frames.toInt(), AudioKodec.decode(file).frames)
        }
    }

    // CAF.

    @Test
    fun aCafFileMayEndWithBytesThatAreNoChunk() {
        val file = caf(ByteArray(101) { it.toByte() })
        for (extra in 0..11) check(file + ByteArray(extra), 101, "$extra bytes")
        for (known in listOf(true, false)) for (length in 53..63) {
            assertFailsWith<TruncatedStreamException> { AudioKodec.probe(OggDamageFixtures.source(file.copyOf(length), known)) }
        }
        assertEquals(101, AudioKodec.decode(OggDamageFixtures.source(file + ByteArray(5), false)).frames)
    }

    // WAV.

    @Test
    fun aWaveFileThatWasNeverFinishedPlaysToItsEnd() {
        val whole = wave(ByteArray(400) { (it * 7).toByte() })
        val sizes = listOf(
            436L to 400L, 0L to 0L, 36L to 0L, 0L to 400L, 36L to 400L, 436L to 0L,
            0xFFFF_FFFFL to 0xFFFF_FFFFL, 0x7FFF_F024L to 0x7FFF_F000L,
        )
        for ((riff, data) in sizes) {
            val file = whole.copyOf().also { le(it, 4, riff, 4); le(it, 40, data, 4) }
            check(file, 200, "sizes $riff and $data")
            for (known in listOf(true, false)) {
                assertContentEquals(AudioKodec.decode(whole).samples, AudioKodec.decode(OggDamageFixtures.source(file, known)).samples)
            }
        }
    }

    @Test
    fun taggingAnUnfinishedFileNeverLosesItsAudio() {
        val sizes = listOf(
            436L to 400L, 0L to 0L, 36L to 0L, 0L to 400L, 36L to 400L, 436L to 0L,
            0xFFFF_FFFFL to 0xFFFF_FFFFL, 0x7FFF_F024L to 0x7FFF_F000L,
        )
        val tags = TagBundle(mapOf(TagField.TITLE to listOf("a title")))
        for (audio in listOf(ByteArray(400) { (it * 7 + 1).toByte() }, ByteArray(400) { if (it < 300) 0 else it.toByte() })) {
            for ((riff, data) in sizes) for (known in listOf(true, false)) {
                val file = wave(audio).also { le(it, 4, riff, 4); le(it, 40, data, 4) }
                val what = "sizes $riff and $data, known source size $known"
                val sink = ByteArrayAudioSink()
                try {
                    AudioKodec.writeTags(OggDamageFixtures.source(file, known), tags, sink)
                } catch (refused: UnsupportedFeatureException) {
                    assertEquals(0L, sink.position, what)
                    assertEquals(false, riff == 436L && data == 400L, what)
                    continue
                }
                val tagged = sink.toByteArray()
                assertContentEquals(AudioKodec.decode(wave(audio)).samples, AudioKodec.decode(tagged).samples, what)
                assertEquals("a title", AudioKodec.readTags(tagged)[TagField.TITLE], what)
            }
        }
        val piped = aiff(ByteArray(400), 16, 1).also { be(it, 4, 0x7F00_002EL, 4); be(it, 42, 0x7F00_0008L, 4) }
        val sink = ByteArrayAudioSink()
        assertFailsWith<AudioKodecException> { AudioKodec.writeTags(piped.asAudioSource(), tags, sink) }
        assertEquals(0L, sink.position)
    }

    @Test
    fun anEmptyWaveFileStaysEmpty() {
        assertEquals(0L, AudioKodec.probe(wave(ByteArray(0))).durationFrames)
        val chunk = "LIST".encodeToByteArray() + byteArrayOf(4, 0, 0, 0) + "INFO".encodeToByteArray()
        assertEquals(0L, AudioKodec.probe(wave(ByteArray(0), tail = chunk)).durationFrames)
    }

    @Test
    fun aCutFileIsRefusedAndProbedForWhatItHolds() {
        val file = wave(ByteArray(400))
        val cut = file.copyOf(file.size - 100)
        assertFailsWith<TruncatedStreamException> { AudioKodec.decode(cut) }
        val info = AudioKodec.probe(cut)
        assertEquals(150L, info.durationFrames)
        assertEquals(300L, info.dataSize)
        assertEquals(150, AudioKodec.decode(cut, DecodeOptions(tolerant = true)).frames)
    }

    @Test
    fun soxSizesInAPipedAiffAreUnknown() {
        for ((bits, stated) in listOf(8 to 0x7F00_0000L, 16 to 0x7F00_0000L, 24 to 0x7EFF_FFFFL, 32 to 0x7F00_0000L)) {
            val audio = ByteArray(202 * bits / 8) { it.toByte() }
            val file = aiff(audio, bits, 1).also {
                be(it, 4, 46 + stated, 4)
                be(it, 22, stated / (bits / 8), 4)
                be(it, 42, stated + 8, 4)
            }
            check(file, 202, "$bits bits")
        }
    }

    @Test
    fun aStatedCountOnlyShortensPaddedBlocks() {
        for ((id, count) in listOf("RF64" to 200L, "RF64" to 0L, "RF64" to 7L, "BW64" to 7L, "BW64" to 400L)) {
            check(rf64(id, count), 200, "$id with a count of $count")
        }
        for (count in listOf(400L, 0L, 7L)) {
            val fact = "fact".encodeToByteArray() + byteArrayOf(4, 0, 0, 0) + ByteArray(4).also { le(it, 0, count, 4) }
            check(wave(ByteArray(400), tag = 7, bits = 8, head = fact), 400, "mu-law with a count of $count")
        }
        val samples = FloatArray(1_500) { (it % 50) / 100f }
        val adpcm = AudioKodec.encode(samples, AudioFormat(8_000, 1), EncodeTarget.wavImaAdpcm())
        check(adpcm, 1_500, "IMA ADPCM")
        val fact = adpcm.indexOfChunk("fact") + 8
        val held = AudioKodec.decode(adpcm.copyOf().also { le(it, fact, 0, 4) }).frames
        assertEquals(true, held >= 1_500, "a count of 0 in front of audio is not stated")
    }

    @Test
    fun everyChannelMaskReads() {
        val stereo = ChannelLayout.STEREO.channels
        val unknown = AudioChannel.UNKNOWN
        val cases = listOf(
            Triple(6, 0x3F, ChannelLayout.SURROUND_5_1.channels),
            Triple(6, 0, ChannelLayout.SURROUND_5_1.channels),
            Triple(2, 0x4, listOf(AudioChannel.FRONT_CENTER, unknown)),
            Triple(1, 0x3, listOf(AudioChannel.FRONT_LEFT)),
            Triple(4, 0x3, stereo + listOf(unknown, unknown)),
            Triple(2, 0x3F, stereo),
            Triple(2, Int.MIN_VALUE, listOf(unknown, unknown)),
            Triple(2, 0x4_0003, stereo),
        )
        for ((channels, mask, expected) in cases) {
            val body = ByteArray(40)
            le(body, 0, 0xFFFE, 2); le(body, 2, channels.toLong(), 2); le(body, 4, 48_000, 4)
            le(body, 8, 96_000L * channels, 4); le(body, 12, channels * 2L, 2); le(body, 14, 16, 2)
            le(body, 16, 22, 2); le(body, 18, 16, 2); le(body, 20, mask.toLong() and 0xFFFF_FFFFL, 4)
            byteArrayOf(1, 0, 0, 0, 0, 0, 0x10, 0, 0x80.toByte(), 0, 0, 0xAA.toByte(), 0, 0x38, 0x9B.toByte(), 0x71).copyInto(body, 24)
            val audio = ByteArray(channels * 2) { it.toByte() }
            for (file in listOf(riff(body, audio), wave64(2, audio, body))) {
                assertEquals(expected, AudioKodec.probe(file).format.channelLayout.channels, "$channels channels, mask $mask")
                assertEquals(1, AudioKodec.decode(file).frames)
            }
        }
    }

    // AIFF speakers.

    @Test
    fun aiffReadsItsSpeakersOnEitherSideOfTheAudio() {
        val c = AudioChannel.FRONT_CENTER
        val l = AudioChannel.FRONT_LEFT
        val r = AudioChannel.FRONT_RIGHT
        val lfe = AudioChannel.LOW_FREQUENCY
        // Tag, bitmap, and the stored channels each output channel comes from.
        val cases = listOf(
            Triple((115L shl 16) or 4, 0, listOf(l to 1, r to 2, c to 3, AudioChannel.BACK_CENTER to 4)),
            Triple((116L shl 16) or 4, 0, listOf(l to 2, r to 3, c to 1, AudioChannel.BACK_CENTER to 4)),
            Triple(1L shl 16, 0xF, listOf(l to 1, r to 2, c to 3, lfe to 4)),
            Triple(
                (128L shl 16) or 8, 0,
                listOf(
                    l to 1, r to 2, c to 3, lfe to 4, AudioChannel.BACK_LEFT to 7, AudioChannel.BACK_RIGHT to 8,
                    AudioChannel.SIDE_LEFT to 5, AudioChannel.SIDE_RIGHT to 6,
                ),
            ),
            // ffmpeg and Apple disagree on the order under this one.
            Triple((126L shl 16) or 8, 0, List(8) { AudioChannel.UNKNOWN to it + 1 }),
        )
        for ((tag, bitmap, expected) in cases) for (behind in listOf(false, true)) {
            val chunk = "CHAN".encodeToByteArray() + ByteArray(16).also { be(it, 0, 12, 4); be(it, 4, tag, 4); be(it, 8, bitmap.toLong(), 4) }
            val audio = ByteArray(expected.size * 2).also { for (i in expected.indices) be(it, i * 2, (i + 1) * 1000L, 2) }
            val file = aiff(audio, 16, expected.size, if (behind) ByteArray(0) else chunk, if (behind) chunk else ByteArray(0))
            val decoded = AudioKodec.decode(file)
            assertEquals(expected.map { it.first }, decoded.format.channelLayout.channels, "tag $tag, behind $behind")
            assertEquals(expected.map { it.second }, decoded.samples.map { (it * 32768 / 1000).toInt() }, "tag $tag, behind $behind")
        }
    }

    @Test
    fun aiffWithoutUsableSpeakersCallsThemUnknown() {
        val unknown = ChannelLayout.unknown(4)
        assertEquals(unknown, AudioKodec.probe(aiff(ByteArray(8), 16, 4)).format.channelLayout)
        val odd = "CHAN".encodeToByteArray() + ByteArray(16).also { be(it, 0, 12, 4); be(it, 4, 0x7FFF_0004, 4) }
        assertEquals(unknown, AudioKodec.probe(aiff(ByteArray(8), 16, 4, odd)).format.channelLayout)
        // Damage behind the audio costs the speakers and nothing else.
        for (tail in listOf("CHAN".encodeToByteArray() + byteArrayOf(0x7F, 0, 0, 0), "COMM".encodeToByteArray() + ByteArray(4))) {
            check(aiff(ByteArray(8), 16, 4, tail = tail), 1, "damage")
        }
    }

    @Test
    fun aiffWritesTheSpeakersOfThreeOrMoreChannels() {
        for (channels in 1..8) for (target in listOf(EncodeTarget.aiff(24), EncodeTarget.aiffFloat())) {
            val format = AudioFormat(48_000, channels)
            val samples = FloatArray(channels * 11) { it / 256f }
            val file = AudioKodec.encode(samples, format, target)
            val decoded = AudioKodec.decode(file)
            assertEquals(format, decoded.format)
            assertContentEquals(samples, decoded.samples)
            assertEquals(if (channels > 2 && format.channelLayout.isPositional) 1 else 0, file.decodeToString(throwOnInvalidSequence = false).split("CHAN").size - 1)
        }
    }

    // Helpers.

    private fun check(file: ByteArray, frames: Int, what: String) {
        assertEquals(frames.toLong(), AudioKodec.probe(file).durationFrames, "probe, $what")
        for (tolerant in listOf(false, true)) {
            assertEquals(frames, AudioKodec.decode(file, DecodeOptions(tolerant = tolerant)).frames, "tolerant $tolerant, $what")
        }
    }

    private fun le(out: ByteArray, at: Int, value: Long, bytes: Int) {
        for (i in 0 until bytes) out[at + i] = (value ushr (8 * i)).toByte()
    }

    private fun be(out: ByteArray, at: Int, value: Long, bytes: Int) {
        for (i in 0 until bytes) out[at + i] = (value ushr (8 * (bytes - 1 - i))).toByte()
    }

    private fun formatBody(tag: Int, channels: Int, bits: Int): ByteArray = ByteArray(16).also {
        le(it, 0, tag.toLong(), 2)
        le(it, 2, channels.toLong(), 2)
        le(it, 4, 8_000, 4)
        le(it, 8, 8_000L * channels * bits / 8, 4)
        le(it, 12, channels * bits / 8L, 2)
        le(it, 14, bits.toLong(), 2)
    }

    private fun wave(
        audio: ByteArray, tag: Int = 1, channels: Int = 1, bits: Int = 16,
        head: ByteArray = ByteArray(0), tail: ByteArray = ByteArray(0),
    ): ByteArray = riff(formatBody(tag, channels, bits), audio, head, tail)

    private fun riff(format: ByteArray, audio: ByteArray, head: ByteArray = ByteArray(0), tail: ByteArray = ByteArray(0)): ByteArray {
        val start = ByteArray(4).also { le(it, 0, format.size.toLong(), 4) }
        val size = ByteArray(4).also { le(it, 0, audio.size.toLong(), 4) }
        val out = "RIFF".encodeToByteArray() + ByteArray(4) + "WAVEfmt ".encodeToByteArray() + start + format + head +
            "data".encodeToByteArray() + size + audio + ByteArray(audio.size % 2) + tail
        le(out, 4, out.size - 8L, 4)
        return out
    }

    private fun rf64(id: String, count: Long): ByteArray {
        val ds64 = ByteArray(28).also { le(it, 0, 472, 8); le(it, 8, 400, 8); le(it, 16, count, 8) }
        val unknown = ByteArray(4) { -1 }
        return id.encodeToByteArray() + unknown + "WAVEds64".encodeToByteArray() + byteArrayOf(28, 0, 0, 0) + ds64 +
            "fmt ".encodeToByteArray() + byteArrayOf(16, 0, 0, 0) + formatBody(1, 1, 16) +
            "data".encodeToByteArray() + unknown + ByteArray(400)
    }

    /** A Wave64 file as sox writes one: no padding after the audio, which the form size leaves out too. */
    private fun wave64(bytes: Int, audio: ByteArray, format: ByteArray = formatBody(1, 1, bytes * 8)): ByteArray {
        val rest = byteArrayOf(0xF3.toByte(), 0xAC.toByte(), 0xD3.toByte(), 0x11, 0x8C.toByte(), 0xD1.toByte(), 0, 0xC0.toByte(), 0x4F, 0x8E.toByte(), 0xDB.toByte(), 0x8A.toByte())
        fun size(value: Int) = ByteArray(8).also { le(it, 0, value.toLong(), 8) }
        val riff = "riff".encodeToByteArray() + byteArrayOf(0x2E, 0x91.toByte(), 0xCF.toByte(), 0x11, 0xA5.toByte(), 0xD6.toByte(), 0x28, 0xDB.toByte(), 4, 0xC1.toByte(), 0, 0)
        val out = riff + size(0) + "wave".encodeToByteArray() + rest +
            "fmt ".encodeToByteArray() + rest + size(24 + format.size) + format +
            "data".encodeToByteArray() + rest + size(24 + audio.size) + audio
        le(out, 16, out.size.toLong(), 8)
        return out
    }

    private fun au(offset: Int, audio: ByteArray, encoding: Int = 5, rate: Int = 8_000): ByteArray {
        val head = ByteArray(offset)
        ".snd".encodeToByteArray().copyInto(head)
        for ((i, value) in listOf(offset, audio.size, encoding, rate, 1).withIndex()) be(head, 4 + i * 4, value.toLong(), 4)
        return head + audio
    }

    /** An 8-bit mono CAF file; its header is 64 bytes. */
    private fun caf(audio: ByteArray): ByteArray {
        val desc = ByteArray(32)
        be(desc, 0, 8_000.0.toRawBits(), 8)
        "lpcm".encodeToByteArray().copyInto(desc, 8)
        for ((i, value) in listOf(0, 1, 1, 1, 8).withIndex()) be(desc, 12 + i * 4, value.toLong(), 4)
        fun size(value: Int) = ByteArray(8).also { be(it, 0, value.toLong(), 8) }
        return "caff".encodeToByteArray() + byteArrayOf(0, 1, 0, 0) + "desc".encodeToByteArray() + size(32) + desc +
            "data".encodeToByteArray() + size(audio.size + 4) + ByteArray(4) + audio
    }

    private fun aiff(audio: ByteArray, bits: Int, channels: Int, head: ByteArray = ByteArray(0), tail: ByteArray = ByteArray(0)): ByteArray {
        val common = ByteArray(18)
        be(common, 0, channels.toLong(), 2)
        be(common, 2, audio.size * 8L / bits / channels, 4)
        be(common, 6, bits.toLong(), 2)
        // 8000 as an 80-bit float.
        be(common, 8, 0x400B, 2)
        be(common, 10, 0xFA00L shl 48, 8)
        val sound = ByteArray(12).also { be(it, 0, audio.size + 8L, 4) }
        val out = "FORM".encodeToByteArray() + ByteArray(4) + "AIFF".encodeToByteArray() + "COMM".encodeToByteArray() + byteArrayOf(0, 0, 0, 18) +
            common + head + "SSND".encodeToByteArray() + sound + audio + ByteArray(audio.size % 2) + tail
        be(out, 4, out.size - 8L, 4)
        return out
    }
}

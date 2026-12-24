package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.TagBytes.be32
import io.github.yuroyami.kiteaudio.codec.TagBytes.comments
import io.github.yuroyami.kiteaudio.codec.TagBytes.latin1
import io.github.yuroyami.kiteaudio.codec.tag.PictureType
import io.github.yuroyami.kiteaudio.codec.tag.ReplayGain
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagEditor
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** An edit of one field leaves every other comment and picture of a FLAC or Ogg file as it was. */
class CommentPreservationTest {
    private val image = byteArrayOf(-1, -40, -1, -32) + ByteArray(396) { it.toByte() }

    private fun edit(file: ByteArray, change: TagEditor.() -> Unit = { set(TagField.GENRE, "Rock") }): ByteArray =
        AudioKodec.writeTags(file, AudioKodec.readTags(file).edit(change))

    private fun ogg(body: ByteArray): ByteArray = OggHeaderEdits.withComment(
        AudioKodec.encode(FloatArray(4800), AudioFormat(48000, 1), EncodeTarget.vorbis()),
    ) { byteArrayOf(3) + latin1("vorbis") + body + 1 }

    /** The comments of a FLAC or an Ogg Vorbis file as text, without the vendor. */
    private fun stored(file: ByteArray): List<String> {
        val body = if (file[0] == 'f'.code.toByte()) {
            TagBytes.flacBlocks(file).first.single { it.type == 4 }.body
        } else {
            OggHeaderEdits.packets(file)[1].let { it.copyOfRange(7, it.size) }
        }
        return TagBytes.commentsOf(body).map { it.decodeToString() }
    }

    private fun assertAudioUnchanged(before: ByteArray, after: ByteArray) {
        val (_, from) = TagBytes.flacBlocks(before)
        val (_, to) = TagBytes.flacBlocks(after)
        assertContentEquals(before.copyOfRange(from, before.size), after.copyOfRange(to, after.size), "the audio changed")
    }

    private fun picture(mime: ByteArray, description: ByteArray, image: ByteArray, extra: Int = 0): ByteArray =
        be32(3) + be32(mime.size) + mime + be32(description.size) + description +
            be32(1) + be32(1) + be32(24) + be32(0) + be32(image.size) + image + ByteArray(extra)

    @Test
    fun aFieldKeepsTheNameTheFileUsedForIt() {
        val names = listOf("LABEL", "UNSYNCEDLYRICS", "INITIALKEY", "TOTALTRACKS", "YEAR", "URL", "ENCODED-BY", "ALBUM ARTIST", "Organization")
        val items = names.map { "$it=1" }.toTypedArray()
        for (file in listOf(TagBytes.flac(4 to comments(*items)), ogg(comments(*items)))) {
            assertEquals(items.toList() + "GENRE=Rock", stored(edit(file)))
            assertEquals(
                items.map { if (it == "YEAR=1") "YEAR=2001" else it }, stored(edit(file) { set(TagField.DATE, "2001") }),
            )
        }
        val label = TagBytes.flac(4 to comments("LABEL=Lab", "X=1"))
        assertEquals(listOf("LABEL=New", "X=1"), stored(edit(label) { set(TagField.PUBLISHER, "New") }))
        val two = TagBytes.flac(4 to comments("LABEL=Lab", "ORGANIZATION=Org"))
        assertEquals(
            listOf("LABEL=Lab", "LABEL=More", "ORGANIZATION=Org"), stored(edit(two) { add(TagField.PUBLISHER, "More") }),
        )
    }

    @Test
    fun aTotalStaysWhereTheFileKeptIt() {
        val file = TagBytes.flac(4 to comments("TRACKNUMBER=3/12", "TITLE=T"))
        assertEquals(listOf("TRACKNUMBER=3/12", "TITLE=T", "GENRE=Rock"), stored(edit(file)))
        assertEquals(listOf("TRACKNUMBER=4/12", "TITLE=T"), stored(edit(file) { set(TagField.TRACK_NUMBER, 4) }))
    }

    @Test
    fun commentsThatAreNoNameAndValueAreKept() {
        val items = arrayOf("TITLE=T", "ripped with care", "K\u00dcNSTLER=Name", "=value", "")
        for (file in listOf(TagBytes.flac(4 to comments(*items)), ogg(comments(*items)))) {
            val out = edit(file)
            assertEquals(items.toList() + "GENRE=Rock", stored(out))
            val raw = AudioKodec.readTags(file).raw.blocks.single().entries.drop(1)
            assertEquals(5, raw.size)
            assertEquals("ripped with care", raw[1].text)
            assertEquals("K\u00dcNSTLER" to "Name", raw[2].key to raw[2].text)
            assertEquals(mapOf(TagField.TITLE to listOf("T")), AudioKodec.readTags(file).fields)
        }
    }

    @Test
    fun loudnessThatWasNotChangedStaysAsItIs() {
        val cases = listOf(
            arrayOf("REPLAYGAIN_TRACK_GAIN=-7,35 dB", "REPLAYGAIN_TRACK_PEAK=0,98"),
            arrayOf("REPLAYGAIN_TRACK_GAIN=-2.00 dB", "R128_TRACK_GAIN=-1792"),
            arrayOf("R128_TRACK_GAIN=-1792", "REPLAYGAIN_TRACK_GAIN=-2.00 dB"),
            arrayOf("replaygain_track_gain=unknown"),
        )
        for (items in cases) for (file in listOf(TagBytes.flac(4 to comments(*items)), ogg(comments(*items)))) {
            assertEquals(items.toList() + "TITLE=T", stored(edit(file) { set(TagField.TITLE, "T") }))
            assertEquals(emptyList(), stored(edit(file) { setReplayGain(null) }))
            assertEquals(
                listOf("REPLAYGAIN_TRACK_GAIN=-3.00 dB"),
                stored(edit(file) { setReplayGain(ReplayGain(trackGainDb = -3.0)) }),
            )
        }
    }

    @Test
    fun loudnessUsesTheNamesOfTheTarget() {
        val format = AudioFormat(48000, 1)
        val gain = ReplayGain(trackGainDb = -7.0, trackPeak = 0.9)
        val r128 = ReplayGain(trackGainDb = -12.0, albumGainDb = -11.0, isR128 = true)
        fun names(target: EncodeTarget, gain: ReplayGain): List<String> =
            AudioKodec.readTags(AudioKodec.encode(FloatArray(4800), format, target, TagBundle(emptyMap(), replayGain = gain)))
                .raw.blocks.flatMap { it.entries }.filter { !it.key.equals("VENDOR", true) }.map { "${it.key}=${it.text}" }
        assertEquals(listOf("R128_TRACK_GAIN=-3072"), names(EncodeTarget.opus(), gain))
        assertEquals(listOf("R128_TRACK_GAIN=-3072", "R128_ALBUM_GAIN=-2816"), names(EncodeTarget.opus(), r128))
        for (target in listOf(EncodeTarget.flac(16), EncodeTarget.vorbis())) {
            assertEquals(listOf("REPLAYGAIN_TRACK_GAIN=-7.00 dB", "REPLAYGAIN_TRACK_PEAK=0.900000"), names(target, gain))
            assertEquals(listOf("REPLAYGAIN_TRACK_GAIN=-7.00 dB", "REPLAYGAIN_ALBUM_GAIN=-6.00 dB"), names(target, r128))
        }
        // The tags of one file written into another.
        val opus = AudioKodec.encode(FloatArray(4800), format, EncodeTarget.opus(), TagBundle(emptyMap(), replayGain = r128))
        val flac = TagBytes.flac(4 to comments("REPLAYGAIN_TRACK_GAIN=-2.00 dB"))
        assertEquals(
            listOf("REPLAYGAIN_TRACK_GAIN=-7.00 dB", "REPLAYGAIN_ALBUM_GAIN=-6.00 dB"),
            stored(AudioKodec.writeTags(flac, AudioKodec.readTags(opus))),
        )
        val moved = AudioKodec.readTags(AudioKodec.writeTags(opus, AudioKodec.readTags(flac)))
        assertEquals(listOf("R128_TRACK_GAIN=-1792"), moved.raw.blocks.single().entries.drop(1).map { "${it.key}=${it.text}" })
        val loud = TagBundle(emptyMap(), replayGain = ReplayGain(trackGainDb = 140.0))
        assertFailsWith<UnsupportedFeatureException> { AudioKodec.writeTags(opus, loud) }
    }

    @Test
    fun aPictureBlockWithAMistakeIsReadAndKept() {
        val jpeg = latin1("image/jpeg")
        val rows = listOf(
            picture(jpeg, latin1("Caf\u00e9"), image), picture(ByteArray(0), ByteArray(0), image),
            picture(jpeg, ByteArray(0), image, extra = 1),
        )
        for (body in rows) {
            val file = TagBytes.flac(6 to body)
            val read = AudioKodec.readTags(file).pictures.single()
            assertContentEquals(image, read.bytes)
            assertEquals("image/jpeg", read.mimeType)
            val out = edit(file)
            assertContentEquals(body, TagBytes.flacBlocks(out).first.single { it.type == 6 }.body)
            assertAudioUnchanged(file, out)
            assertTrue(TagBytes.flacBlocks(edit(file) { removePictures() }).first.none { it.type == 6 })
        }
        assertEquals("Caf\u00e9", AudioKodec.readTags(TagBytes.flac(6 to rows[0])).cover?.description)
    }

    @Test
    fun aPictureBlockThatCannotBeReadIsKeptUntilPicturesAreRemoved() {
        for (body in listOf(byteArrayOf(1, 2, 3), picture(latin1("-->"), ByteArray(0), latin1("http://example.com/a.jpg")))) {
            val file = TagBytes.flac(6 to body)
            assertTrue(AudioKodec.readTags(file).pictures.isEmpty())
            val added = edit(file) { addPicture(TagPicture(PictureType.BACK_COVER, "image/jpeg", bytes = image)) }
            for (out in listOf(edit(file), added)) {
                assertTrue(TagBytes.flacBlocks(out).first.any { it.type == 6 && it.body.contentEquals(body) })
                assertAudioUnchanged(file, out)
            }
            assertTrue(TagBytes.flacBlocks(edit(file) { removePictures() }).first.none { it.type == 6 })
        }
        val item = "METADATA_BLOCK_PICTURE=not base64!"
        assertEquals(listOf(item, "GENRE=Rock"), stored(edit(ogg(comments(item)))))
        assertEquals(emptyList(), stored(edit(ogg(comments(item))) { removePictures() }))
    }

    @Test
    fun aDamagedCommentBlockKeepsWhatCouldBeRead() {
        val whole = comments("TITLE=T", "ARTIST=Name")
        val cut = whole.copyOf(whole.size - 1)
        val file = TagBytes.flac(4 to cut)
        assertEquals("T", AudioKodec.readTags(file)[TagField.TITLE])
        val out = edit(file)
        assertEquals(listOf("TITLE=T", "ARTIST=Nam", "GENRE=Rock"), stored(out))
        assertEquals("v", AudioKodec.readTags(out).raw.blocks.single().entries.first().text)
        assertAudioUnchanged(file, out)

        val hopeless = TagBytes.flac(4 to byteArrayOf(-1, -1, -1, 127, 1, 2))
        val sink = ByteArrayAudioSink()
        assertFailsWith<UnsupportedFeatureException> {
            AudioKodec.writeTags(hopeless.asAudioSource(), AudioKodec.readTags(hopeless).edit { set(TagField.TITLE, "T") }, sink)
        }
        assertEquals(0, sink.position)
        assertEquals("T", AudioKodec.readTags(edit(hopeless) { clear(); set(TagField.TITLE, "T") })[TagField.TITLE])
    }

    @Test
    fun thePaddingOptionSetsTheFlacPaddingBlock() {
        val file = TagBytes.flac(4 to comments("TITLE=T"), 1 to ByteArray(20_010))
        for (padding in listOf(0, 1024, 100_000)) {
            val out = AudioKodec.writeTags(file, AudioKodec.readTags(file), TagWriteOptions(padding = padding))
            assertEquals(listOf(padding).filter { it > 0 }, TagBytes.flacBlocks(out).first.filter { it.type == 1 }.map { it.body.size })
            assertAudioUnchanged(file, out)
        }
        val capped = AudioKodec.writeTags(file, AudioKodec.readTags(file), TagWriteOptions(padding = 1 shl 25))
        assertEquals(0xFF_FFFF, TagBytes.flacBlocks(capped).first.single { it.type == 1 }.body.size)
    }

    // Interrupted recordings.

    private fun lastPage(file: ByteArray): Int = (file.size - 4 downTo 0).first {
        file[it] == 'O'.code.toByte() && file[it + 1] == 'g'.code.toByte() && file[it + 2] == 'g'.code.toByte() && file[it + 3] == 'S'.code.toByte()
    }

    @Test
    fun anOggFileWithoutAMarkedEndCanBeTagged() {
        for (target in listOf(EncodeTarget.opus(), EncodeTarget.vorbis())) {
            val whole = AudioKodec.encode(FloatArray(48000 * 6) { it % 100 / 200f }, AudioFormat(48000, 1), target)
            val file = whole.copyOf(lastPage(whole))
            val tolerant = DecodeOptions(tolerant = true)
            val tags = TagBundle(mapOf(TagField.TITLE to listOf("T")))
            val out = AudioKodec.writeTags(file, tags, decodeOptions = tolerant)
            assertEquals("T", AudioKodec.readTags(out)[TagField.TITLE])
            assertContentEquals(AudioKodec.decode(file, tolerant).samples, AudioKodec.decode(out, tolerant).samples)
            // Strict options refuse it as they refuse to decode it, and a
            // page that is cut short is refused either way.
            for ((bytes, options) in listOf(file to DecodeOptions.DEFAULT, whole.copyOf(whole.size - 5) to tolerant)) {
                val sink = ByteArrayAudioSink()
                assertFailsWith<TruncatedStreamException> {
                    AudioKodec.writeTags(bytes.asAudioSource(), tags, sink, decodeOptions = options)
                }
                assertEquals(0, sink.position)
            }
        }
    }
}

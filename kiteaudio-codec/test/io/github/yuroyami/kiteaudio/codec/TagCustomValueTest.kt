package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.TagBytes.frame
import io.github.yuroyami.kiteaudio.codec.TagBytes.id3
import io.github.yuroyami.kiteaudio.codec.TagBytes.latin1
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Named values without a field, and the parts of an edit that remove one thing out of several. */
class TagCustomValueTest {
    private val format = AudioFormat(48000, 1)
    private fun encode(target: EncodeTarget) = AudioKodec.encode(FloatArray(4800), format, target)
    private val files = mapOf(
        "MP3" to TagBytes.mp3Audio, "FLAC" to encode(EncodeTarget.flac(16)), "Vorbis" to encode(EncodeTarget.vorbis()),
        "Opus" to encode(EncodeTarget.opus()), "MP4" to encode(EncodeTarget.alac(16)), "WavPack" to encode(EncodeTarget.wavPack()),
        "WAV" to encode(EncodeTarget.wav(16)), "AIFF" to encode(EncodeTarget.aiff(16)),
    )

    @Test
    fun oneCallStoresACustomValueInEveryFormat() {
        for ((name, file) in files) {
            val out = AudioKodec.writeTags(file, AudioKodec.readTags(file).edit { setCustom("MyApp_Id", listOf("42", "43")) })
            val tags = AudioKodec.readTags(out)
            assertEquals(listOf("42", "43"), tags.custom("myapp_id"), name)
            assertEquals(listOf("42", "43"), tags.custom["MyApp_Id"], name)
            assertTrue(tags.fields.keys.none { it != TagField.ENCODER }, "$name ${tags.fields}")
            val unrelated = AudioKodec.readTags(AudioKodec.writeTags(out, tags.edit { set(TagField.TITLE, "T") }))
            assertEquals(listOf("42", "43"), unrelated.custom("MYAPP_ID"), name)
            val changed = AudioKodec.readTags(AudioKodec.writeTags(out, tags.edit { setCustom("MYAPP_ID", "44") }))
            assertEquals(mapOf("MYAPP_ID" to listOf("44")), changed.custom.filterKeys { it.equals("myapp_id", true) }, name)
            val removed = AudioKodec.readTags(AudioKodec.writeTags(out, tags.edit { removeCustom("MYAPP_ID") }))
            assertEquals(emptyList(), removed.custom("MYAPP_ID"), name)
        }
    }

    @Test
    fun anEncoderStoresACustomValueAlone() {
        val tags = TagBundle.EMPTY.edit { setCustom("MYAPP_ID", "42") }
        assertTrue(!tags.isEmpty)
        for (target in listOf(EncodeTarget.flac(16), EncodeTarget.opus(), EncodeTarget.alac(16), EncodeTarget.wavPack(), EncodeTarget.wav(16), EncodeTarget.aiff(16))) {
            assertEquals("42", AudioKodec.readTags(AudioKodec.encode(FloatArray(4800), format, target, tags)).custom("MYAPP_ID").singleOrNull(), "$target")
        }
    }

    @Test
    fun aCustomNameMustBeUsableEverywhere() {
        for (name in listOf("", "x", "a=b", "K\u00dcNSTLER", "TAG", "TITLE", "album artist", "replaygain_track_gain", "METADATA_BLOCK_PICTURE", "TRACKNUMBER")) {
            assertFailsWith<IllegalArgumentException>(name) { TagBundle.EMPTY.edit { setCustom(name, "x") } }
        }
        assertFailsWith<IllegalArgumentException> { TagBundle.EMPTY.edit { setCustom("MYAPP", "") } }
        assertFailsWith<IllegalArgumentException> { TagBundle.EMPTY.edit { setCustom("MYAPP", "a\u0000b") } }
    }

    @Test
    fun removingARawEntryLetsTheVersionChange() {
        val file = id3(4, frame("PRIV", latin1("own") + 0 + 1, flags = 0x0004), frame("TIT2", TagBytes.text("T"))) + TagBytes.mp3Audio
        val tags = AudioKodec.readTags(file)
        val three = TagWriteOptions(id3Version = 3)
        assertFailsWith<UnsupportedFeatureException> { AudioKodec.writeTags(file, tags, three) }
        val out = AudioKodec.writeTags(file, tags.edit { removeRaw { it.key == "PRIV" } }, three)
        assertEquals(listOf("TIT2"), TagBytes.frames(out).map { it.id })
    }

    @Test
    fun oneValueAndOnePictureCanBeRemoved() {
        val first = TagPicture(mimeType = "image/jpeg", bytes = byteArrayOf(-1, -40, -1, 1))
        val second = TagPicture(mimeType = "image/jpeg", bytes = byteArrayOf(-1, -40, -1, 2))
        val tags = TagBundle(mapOf(TagField.ARTIST to listOf("A", "B", "C"), TagField.TITLE to listOf("T")), listOf(first, second))
        val edited = tags.edit {
            remove(TagField.ARTIST, "B")
            remove(TagField.TITLE, "T")
            remove(TagField.ALBUM, "none")
            removePicture(first)
        }
        assertEquals(mapOf(TagField.ARTIST to listOf("A", "C")), edited.fields)
        assertEquals(listOf(second), edited.pictures)
        val file = files.getValue("FLAC")
        val stored = AudioKodec.readTags(AudioKodec.writeTags(file, edited))
        assertEquals(listOf("A", "C") to 1, stored.all(TagField.ARTIST) to stored.pictures.size)
    }
}

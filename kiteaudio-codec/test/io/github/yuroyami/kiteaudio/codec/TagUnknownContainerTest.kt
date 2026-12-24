package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TagUnknownContainerTest {
    private val title = TagBundle(mapOf(TagField.TITLE to listOf("x")))

    @Test
    fun bytesThatShowNeitherATagNorAFrameAreRefused() {
        val inputs = mapOf(
            "jpeg" to byteArrayOf(-1, -40, -1, -32) + ByteArray(60),
            "text" to "hello world".encodeToByteArray(),
            "avi" to TagBytes.latin1("RIFF") + TagBytes.le32(16) + TagBytes.latin1("AVI LIST") + ByteArray(8),
            "empty" to ByteArray(0),
            "zip" to byteArrayOf(0x50, 0x4B, 3, 4) + ByteArray(80),
            "program stream" to byteArrayOf(0, 0, 1, 0xBA.toByte()) + ByteArray(30) + TagBytes.mp3Audio,
            "transport stream" to ByteArray(188 * 3) { if (it % 188 == 0) 0x47 else 0 },
            "flv" to TagBytes.latin1("FLV") + byteArrayOf(1, 4, 0, 0, 0, 9) + ByteArray(80),
        )
        for ((name, bytes) in inputs) {
            for (options in listOf(TagWriteOptions.DEFAULT, TagWriteOptions(formats = setOf(TagFormat.ID3V2_4)))) {
                val sink = ByteArrayAudioSink()
                assertFailsWith<UnsupportedFeatureException>(name) { AudioKodec.writeTags(bytes.asAudioSource(), title, sink, options) }
                assertEquals(0, sink.toByteArray().size, name)
            }
            assertEquals(TagBundle.EMPTY, AudioKodec.readTags(bytes))
        }
    }

    @Test
    fun anMp4ThatStartsWithASegmentTypeBoxIsEditedAsAnMp4() {
        val file = AudioKodec.encode(FloatArray(4096) { (it % 90) / 100f }, AudioFormat(44100, 1), EncodeTarget.alac(16))
        TagBytes.latin1("styp").copyInto(file, 4)
        assertEquals(AudioContainer.MP4, AudioKodec.sniff(file))
        val before = AudioKodec.decode(file).samples
        val written = AudioKodec.writeTags(file, title)
        assertEquals("styp", written.decodeToString(4, 8))
        assertEquals("x", AudioKodec.readTags(written)[TagField.TITLE])
        TestSignals.assertExact(before, AudioKodec.decode(written).samples)
    }

    @Test
    fun aStreamOfAnUnknownCodecThatAlreadyCarriesATagIsEdited() {
        val audio = ByteArray(500) { (it * 7 and 63).toByte() }
        val id3 = TagBytes.id3(3, TagBytes.frame("TIT2", TagBytes.text("Old"), plain = true)) + audio
        val written = AudioKodec.writeTags(id3, title, TagWriteOptions(padding = 0))
        assertEquals("x", AudioKodec.readTags(written)[TagField.TITLE])
        assertContentEquals(audio, written.copyOfRange(written.size - audio.size, written.size))

        val item = TagBytes.le32(3) + TagBytes.le32(0) + TagBytes.latin1("Title\u0000Old")
        val footer = TagBytes.latin1("APETAGEX") + TagBytes.le32(2000) + TagBytes.le32(item.size + 32) +
            TagBytes.le32(1) + ByteArray(12)
        val ape = audio + item + footer
        assertEquals("Old", AudioKodec.readTags(ape)[TagField.TITLE])
        val edited = AudioKodec.writeTags(ape, title, TagWriteOptions(formats = setOf(TagFormat.APEV2)))
        assertContentEquals(audio, edited.copyOf(audio.size))
        assertEquals("x", AudioKodec.readTags(edited)[TagField.TITLE])
    }
}

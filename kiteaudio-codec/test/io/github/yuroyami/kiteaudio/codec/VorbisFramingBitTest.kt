package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VorbisFramingBitTest {
    private val file = AudioKodec.encode(
        FloatArray(4096) { (it % 50) / 100f }, AudioFormat(44100, 1), EncodeTarget.vorbis(), TagBundle(mapOf(TagField.TITLE to listOf("Song"))),
    )

    @Test
    fun paddingBehindTheFramingBitIsAcceptedAndKept() {
        val expected = AudioKodec.decode(file).samples
        for (padding in listOf(1, 254, 255, 1024)) {
            val padded = OggHeaderEdits.withComment(file) { it + ByteArray(padding) }
            assertEquals("Song", AudioKodec.readTags(padded)[TagField.TITLE])
            assertEquals(AudioCodec.VORBIS, AudioKodec.probe(padded).codec)
            TestSignals.assertExact(expected, AudioKodec.decode(padded).samples)
            val written = AudioKodec.writeTags(padded, AudioKodec.readTags(padded).edit { set(TagField.TITLE, "Other") })
            assertEquals("Other", AudioKodec.readTags(written)[TagField.TITLE])
            TestSignals.assertExact(expected, AudioKodec.decode(written).samples)
            assertEquals(OggHeaderEdits.packets(padded)[1].size + 1, OggHeaderEdits.packets(written)[1].size)
        }
    }

    @Test
    fun aMissingFramingBitIsStillReported() {
        val cleared = OggHeaderEdits.withComment(file) { packet -> packet.copyOf().also { it[it.lastIndex] = 0 } }
        // An odd byte further on is not the framing bit.
        val later = OggHeaderEdits.withComment(file) { packet -> packet.copyOf().also { it[it.lastIndex] = 0 } + byteArrayOf(0, 1) }
        val cut = OggHeaderEdits.withComment(file) { it.copyOf(it.size - 1) }
        for (damaged in listOf(cleared, later, cut)) {
            assertFailsWith<CorruptStreamException> { AudioKodec.probe(damaged) }
            assertFailsWith<CorruptStreamException> { AudioKodec.writeTags(damaged, TagBundle.EMPTY) }
        }
    }
}

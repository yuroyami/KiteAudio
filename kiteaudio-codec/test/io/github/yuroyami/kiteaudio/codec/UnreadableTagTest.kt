package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.TagBytes.frame
import io.github.yuroyami.kiteaudio.codec.TagBytes.frame22
import io.github.yuroyami.kiteaudio.codec.TagBytes.id3
import io.github.yuroyami.kiteaudio.codec.TagBytes.text
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A tag that is there and cannot be read is neither shadowed by a second one nor lost without a word. */
class UnreadableTagTest {
    private val audio = TagBytes.mp3Audio

    private fun headers(file: ByteArray): Int = (0..file.size - 3).count { file[it] == 'I'.code.toByte() && file[it + 1] == 'D'.code.toByte() && file[it + 2] == '3'.code.toByte() }

    @Test
    fun aFooterThatDoesNotMatchDoesNotHideTheFrames() {
        val file = id3(4, frame("TIT2", text("Old title")), flags = 0x10) + ByteArray(10) + audio
        val tags = AudioKodec.readTags(file)
        assertEquals("Old title", tags[TagField.TITLE])
        val out = AudioKodec.writeTags(file, tags.edit { set(TagField.GENRE, "Rock") }, TagWriteOptions(padding = 0))
        assertEquals(1, headers(out))
        assertEquals("Old title", AudioKodec.readTags(out)[TagField.TITLE])
        assertContentEquals(audio, out.copyOfRange(out.size - audio.size, out.size))
    }

    @Test
    fun aTagWithAnUnreadableHeaderIsRefusedOrReplaced() {
        val title = text("Old title")
        val files = listOf(
            id3(3, TagBytes.be32(900) + ByteArray(6), frame("TIT2", title, plain = true), flags = 0x40) + audio,
            id3(2, frame22("TT2", title), flags = 0x40) + audio,
            id3(7, frame("TIT2", title)) + audio,
        )
        for ((index, file) in files.withIndex()) {
            val tags = AudioKodec.readTags(file)
            val sink = ByteArrayAudioSink()
            assertFailsWith<UnsupportedFeatureException>("file $index") {
                AudioKodec.writeTags(file.asAudioSource(), tags.edit { set(TagField.GENRE, "Rock") }, sink)
            }
            assertEquals(0, sink.position)
            if (index == 2) continue
            val out = AudioKodec.writeTags(file, tags.edit { removeRaw { true }; set(TagField.TITLE, "New") }, TagWriteOptions(padding = 0))
            assertEquals(1, headers(out))
            assertEquals("New", AudioKodec.readTags(out)[TagField.TITLE])
        }
    }
}

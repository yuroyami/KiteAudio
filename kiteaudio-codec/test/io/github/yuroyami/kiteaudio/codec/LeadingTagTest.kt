package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.tag.Id3v2Writer
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** An ID3v2 tag in front of a file moves its bytes and nothing else. */
class LeadingTagTest {

    @Test
    fun aTagInFrontChangesNothing() {
        for (length in listOf(1, 1_500)) {
            val tag = Id3v2Writer.build(TagBundle(mapOf(TagField.TITLE to listOf("x".repeat(length)))), 4, 0)
            for ((name, file) in HostileInputFixtures.files()) {
                val plain = AudioKodec.decode(file)
                val tagged = tag + file
                assertEquals(AudioKodec.probe(file).dataOffset + tag.size, AudioKodec.probe(tagged).dataOffset, name)
                assertContentEquals(plain.samples, AudioKodec.decode(tagged).samples, name)
                AudioKodec.open(tagged).use { behind ->
                    AudioKodec.open(file).use { alone ->
                        val target = plain.frames / 2L
                        assertEquals(alone.seek(target), behind.seek(target), name)
                        val expected = alone.nextFrame()
                        val actual = behind.nextFrame()
                        assertEquals(expected?.positionFrames, actual?.positionFrames, name)
                        assertContentEquals(expected?.samples, actual?.samples, name)
                    }
                }
            }
        }
    }
}

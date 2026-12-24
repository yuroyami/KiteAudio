package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.ReplayGain
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagChapter
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class TagEqualityTest {
    private fun image() = byteArrayOf(-1, -40, -1, -32)

    private fun tags() = TagBundle(
        mapOf(TagField.TITLE to listOf("T")),
        listOf(TagPicture(mimeType = "image/jpeg", bytes = image())),
        listOf(TagChapter("1", 0, 10, "Intro")),
        ReplayGain(-7.0),
    )

    @Test
    fun equalContentIsEqualInEveryTagClass() {
        val a = tags()
        val b = tags()
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(a, a.edit { })
        assertEquals(TagPicture(mimeType = "image/png", bytes = image()).hashCode(), TagPicture(mimeType = "image/png", bytes = image()).hashCode())
        assertEquals(RawTagEntry("PRIV", binary = image()), RawTagEntry("PRIV", binary = image()))
    }

    @Test
    fun everyDifferenceIsSeen() {
        val a = tags()
        assertNotEquals(a, a.edit { set(TagField.TITLE, "U") })
        assertNotEquals(a, a.edit { removePictures() })
        assertNotEquals(a, a.edit { setChapters(emptyList()) })
        assertNotEquals(a, a.edit { setReplayGain(ReplayGain(-7.0, isR128 = true)) })
        assertNotEquals(TagPicture(mimeType = "image/png", bytes = image()), TagPicture(mimeType = "image/png", bytes = byteArrayOf(-1, -40, -1, -31)))
        assertNotEquals(RawTagEntry("PRIV", binary = image()), RawTagEntry("PRIV"))
        assertNotEquals(RawTagEntry("PRIV", text = "a"), RawTagEntry("PRIV", text = "a", description = "b"))
    }

    @Test
    fun equalLoudnessHasEqualHashCodes() {
        val values = listOf(null, 0.0, -0.0, -7.0)
        for (a in values) for (b in values) {
            val left = ReplayGain(a)
            val right = ReplayGain(b)
            assertEquals(a?.toBits() == b?.toBits(), left == right, "$a and $b")
            if (left == right) assertEquals(left.hashCode(), right.hashCode())
        }
    }

    @Test
    fun readingOneFileTwiceGivesEqualBundles() {
        val format = AudioFormat(44100, 1)
        for (target in listOf(EncodeTarget.flac(16), EncodeTarget.wav(16), EncodeTarget.aiff(16), EncodeTarget.alac(16), EncodeTarget.vorbis())) {
            val file = AudioKodec.encode(FloatArray(4608), format, target, if (target == EncodeTarget.vorbis()) TagBundle(mapOf(TagField.TITLE to listOf("T"))) else tags().edit {
                if (target != EncodeTarget.wav(16)) setChapters(emptyList())
            })
            assertEquals(AudioKodec.readTags(file), AudioKodec.readTags(file))
            assertEquals(AudioKodec.readTags(file).hashCode(), AudioKodec.readTags(file).hashCode())
        }
    }
}

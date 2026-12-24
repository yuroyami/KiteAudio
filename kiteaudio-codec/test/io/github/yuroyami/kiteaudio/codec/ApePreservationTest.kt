package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.TagBytes.le32
import io.github.yuroyami.kiteaudio.codec.TagBytes.latin1
import io.github.yuroyami.kiteaudio.codec.tag.ReplayGain
import io.github.yuroyami.kiteaudio.codec.tag.TagEditor
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An edit of one field leaves every other APE item as it was. */
class ApePreservationTest {
    private val wavPack = AudioKodec.encode(FloatArray(4096), AudioFormat(44100, 1), EncodeTarget.wavPack())
    private val carriers = listOf(wavPack, TagBytes.mp3Audio)

    private fun item(key: String, value: ByteArray, flags: Int = 0): ByteArray = le32(value.size) + le32(flags) + latin1(key) + 0 + value

    private fun item(key: String, value: String): ByteArray = item(key, value.encodeToByteArray())

    /** A tag with a footer and no header, the way old programs write it. */
    private fun ape(vararg items: ByteArray, count: Int = items.size): ByteArray {
        val body = items.fold(ByteArray(0)) { all, item -> all + item }
        return body + latin1("APETAGEX") + le32(2000) + le32(body.size + 32) + le32(count) + le32(0) + ByteArray(8)
    }

    private fun u32(bytes: ByteArray, at: Int): Int = (3 downTo 0).fold(0) { value, index -> (value shl 8) or (bytes[at + index].toInt() and 255) }

    private class Item(val key: String, val flags: Int, val value: ByteArray)

    /** The items of the tag that ends the file, read without the production parser. */
    private fun items(file: ByteArray): List<Item> {
        val footer = file.size - 32
        assertEquals("APETAGEX", file.copyOfRange(footer, footer + 8).decodeToString())
        var at = footer + 32 - u32(file, footer + 12)
        return List(u32(file, footer + 16)) {
            val size = u32(file, at)
            val flags = u32(file, at + 4)
            var end = at + 8
            while (file[end].toInt() != 0) end++
            val key = file.copyOfRange(at + 8, end).decodeToString()
            at = end + 1 + size
            Item(key, flags, file.copyOfRange(end + 1, at))
        }
    }

    private fun edit(file: ByteArray, change: TagEditor.() -> Unit = { set(TagField.GENRE, "Rock") }): ByteArray =
        AudioKodec.writeTags(file, AudioKodec.readTags(file).edit(change))

    private fun magics(file: ByteArray): Int = (0..file.size - 8).count { at -> latin1("APETAGEX").indices.all { file[at + it] == latin1("APETAGEX")[it] } }

    private fun assertKept(before: ByteArray, after: ByteArray) {
        val out = items(after)
        for (old in items(before)) {
            assertTrue(out.any { it.key == old.key && it.flags == old.flags && it.value.contentEquals(old.value) }, "${old.key} changed")
        }
        assertEquals(2, magics(after))
    }

    @Test
    fun itemsKeepTheirKindTheirFlagsAndTheirNames() {
        for (audio in carriers) {
            val file = audio + ape(
                item("Title", "T"), item("Year", "2001"), item("Album Artist", "Band"),
                item("Buy", latin1("http://example.com"), flags = 4),
                item("Cover Art (Front)", latin1("http://example.com/c.jpg"), flags = 4),
                item("Rating", latin1("5"), flags = 1), item("Blob", byteArrayOf(0, 1, 2), flags = 2),
                item("Two", "a\u0000b"),
            )
            assertNull(AudioKodec.readTags(file).cover)
            assertKept(file, edit(file))
            val gone = items(edit(file) { removePictures() })
            assertTrue(gone.none { it.key.startsWith("Cover Art") })
            assertEquals("Year", items(edit(file) { set(TagField.DATE, "2002") }).single { it.value.decodeToString() == "2002" }.key)
        }
    }

    @Test
    fun anItemThatCannotBeReadIsKeptAndTheOthersAreRead() {
        val damaged = listOf(
            item("Artist", latin1("Caf\u00e9")), item("Extra", latin1("x"), flags = 6), item("Extra", latin1("x"), flags = 256),
            item("K\u00dcN", latin1("x")),
        )
        for (audio in carriers) for (bad in damaged) {
            val file = audio + ape(item("Title", "T"), bad)
            assertEquals("T", AudioKodec.readTags(file)[TagField.TITLE])
            val out = edit(file)
            assertKept(file, out)
            assertEquals("T", AudioKodec.readTags(out)[TagField.TITLE])
        }
        val file = wavPack + ape(item("Artist", latin1("Caf\u00e9")))
        assertEquals(listOf("Artist" to "New").map { it.second }, items(edit(file) { set(TagField.ARTIST, "New") }).map { it.value.decodeToString() })
    }

    @Test
    fun aTagWhoseItemsCannotBeToldApartIsNotShadowed() {
        for (audio in carriers) for (tag in listOf(
            ape(item("Title", "T").also { le32(5000).copyInto(it) }), ape(item("Title", "T"), count = 2),
        )) {
            val file = audio + tag
            val sink = ByteArrayAudioSink()
            assertFailsWith<UnsupportedFeatureException> {
                AudioKodec.writeTags(file.asAudioSource(), AudioKodec.readTags(file).edit { set(TagField.TITLE, "New") }, sink)
            }
            assertEquals(0, sink.position)
            val replaced = edit(file) { clear(); set(TagField.TITLE, "New") }
            assertTrue(magics(replaced) <= 2)
            assertEquals("New", AudioKodec.readTags(replaced)[TagField.TITLE])
        }
    }

    @Test
    fun aTagOfAnySizeIsFound() {
        for (audio in carriers) for (length in 1..100) {
            val text = "x".repeat(length)
            val body = item("Title", text)
            val preamble = { flags: Int -> latin1("APETAGEX") + le32(2000) + le32(body.size + 32) + le32(1) + le32(flags) + ByteArray(8) }
            val file = audio + preamble(-0x60000000) + body + preamble(Int.MIN_VALUE)
            assertEquals(text, AudioKodec.readTags(file)[TagField.TITLE], "$length characters")
            assertEquals(1, AudioKodec.readTags(file).raw.blocks.size)
            if (audio === wavPack) {
                assertEquals(2, magics(edit(file)))
                assertEquals(4096, AudioKodec.decode(file).frames)
            }
        }
    }

    @Test
    fun anOldTagWhoseTitleLooksLikeAnApeHeaderIsStillRead() {
        val old = latin1("TAG" + "EXTRA").copyOf(128)
        for (before in listOf(ByteArray(0), latin1("APE"))) {
            assertEquals("EXTRA", AudioKodec.readTags(TagBytes.mp3Audio + before + old)[TagField.TITLE])
        }
    }

    @Test
    fun theAlbumArtistOfFfmpegIsReadAndReplaced() {
        val file = wavPack + ape(item("album_artist", "Various"), item("disc", "1/2"))
        val tags = AudioKodec.readTags(file)
        assertEquals("Various", tags[TagField.ALBUM_ARTIST])
        assertEquals("1" to "2", tags[TagField.DISC_NUMBER] to tags[TagField.DISC_TOTAL])
        val out = edit(file) { set(TagField.ALBUM_ARTIST, "Someone") }
        assertEquals(listOf("album_artist=Someone", "disc=1/2"), items(out).map { "${it.key}=${it.value.decodeToString()}" })
    }

    @Test
    fun loudnessThatWasNotChangedStaysAsItIs() {
        val cases = listOf(
            listOf("REPLAYGAIN_TRACK_GAIN" to "-7,35 dB", "REPLAYGAIN_TRACK_PEAK" to "0,98"),
            listOf("REPLAYGAIN_TRACK_GAIN" to "-2.00 dB", "R128_TRACK_GAIN" to "-1792"),
            listOf("R128_TRACK_GAIN" to "-1792", "REPLAYGAIN_TRACK_GAIN" to "-2.00 dB"),
        )
        for (case in cases) {
            val file = wavPack + ape(*case.map { item(it.first, it.second) }.toTypedArray())
            fun stored(bytes: ByteArray) = items(bytes).map { it.key to it.value.decodeToString() }
            assertEquals(case, stored(edit(file) { set(TagField.TITLE, "T") }).filter { "TITLE" != it.first.uppercase() })
            assertEquals(emptyList(), stored(edit(file) { setReplayGain(null); set(TagField.TITLE, "T") }).filter { "TITLE" != it.first.uppercase() })
            assertEquals(
                listOf("REPLAYGAIN_TRACK_GAIN" to "-3.00 dB"), stored(edit(file) { setReplayGain(ReplayGain(trackGainDb = -3.0)) }),
            )
        }
    }

    @Test
    fun aCustomValueReplacesABinaryItemOfItsName() {
        val file = wavPack + ape(item("Title", "T"), item("foo", byteArrayOf(0, 1), flags = 2))
        assertKept(file, edit(file))
        val out = items(edit(file) { setCustom("Foo", "text") })
        assertEquals(listOf("text"), out.filter { it.key.equals("foo", ignoreCase = true) }.map { it.value.decodeToString() })
    }

    @Test
    fun aCoverNobodyChangedKeepsItsItem() {
        val image = byteArrayOf(-1, -40, -1, -32) + ByteArray(40)
        val file = wavPack + ape(item("Cover Art (Front)", latin1("Caf\u00e9.jpg") + 0 + image, flags = 2), item("Title", "T"))
        assertKept(file, edit(file))
        val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10) + ByteArray(20)
        val out = edit(file) { removePictures(); addPicture(TagPicture(mimeType = "image/png", bytes = png)) }
        assertContentEquals(byteArrayOf(0) + png, items(out).single { it.key == "Cover Art (Front)" }.value)
    }
}

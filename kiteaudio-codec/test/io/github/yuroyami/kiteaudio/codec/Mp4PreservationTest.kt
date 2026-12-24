package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.TagBytes.be32
import io.github.yuroyami.kiteaudio.codec.TagBytes.latin1
import io.github.yuroyami.kiteaudio.codec.tag.ReplayGain
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagEditor
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** An edit of one field leaves every other MP4 item as it was. */
class Mp4PreservationTest {
    private val clean = AudioKodec.encode(FloatArray(4096), AudioFormat(44100, 1), EncodeTarget.alac(16))

    private fun box(type: String, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { all, part -> all + part }
        return be32(body.size + 8) + latin1(type) + body
    }

    private fun data(type: Int, value: ByteArray, locale: Int = 0): ByteArray = box("data", be32(type), be32(locale), value)

    private fun item(name: String, value: String): ByteArray = box(name, data(1, value.encodeToByteArray()))

    private fun freeform(name: String, value: String): ByteArray =
        box("----", box("mean", be32(0), latin1("com.apple.iTunes")), box("name", be32(0), latin1(name)), data(1, value.encodeToByteArray()))

    private fun find(file: ByteArray, name: String, from: Int = 0): Int =
        (from..file.size - 4).first { at -> (0..3).all { file[at + it] == latin1(name)[it] } }

    private fun size(file: ByteArray, at: Int): Int = (0..3).fold(0) { value, index -> (value shl 8) or (file[at + index].toInt() and 255) }

    /** Puts [udta] at the end of the `moov` box, which is the last box, so no offset moves. */
    private fun withUdta(udta: ByteArray): ByteArray {
        val moov = find(clean, "moov") - 4
        val end = moov + size(clean, moov)
        val file = clean.copyOf(end) + udta + clean.copyOfRange(end, clean.size)
        be32(end - moov + udta.size).copyInto(file, moov)
        return if (end == clean.size) file else shifted(file, moov, udta.size)
    }

    /** Corrects the one chunk offset table when the audio follows the box that grew. */
    private fun shifted(file: ByteArray, moov: Int, by: Int): ByteArray {
        val table = find(file, "stco", moov) + 4
        for (index in 0 until size(file, table + 4)) {
            val at = table + 8 + 4 * index
            if (size(file, at) > moov) be32(size(file, at) + by).copyInto(file, at)
        }
        return file
    }

    private fun handler() = box("hdlr", ByteArray(8), latin1("mdirappl"), ByteArray(9))

    private fun withItems(vararg items: ByteArray): ByteArray =
        withUdta(box("udta", box("meta", ByteArray(4), handler(), box("ilst", *items))))

    /** The items of the list, each with its header. */
    private fun items(file: ByteArray): List<ByteArray> {
        val list = find(file, "ilst", find(file, "moov")) - 4
        val out = ArrayList<ByteArray>()
        var at = list + 8
        while (at < list + size(file, list)) {
            out += file.copyOfRange(at, at + size(file, at))
            at += size(file, at)
        }
        return out
    }

    private fun edit(file: ByteArray, change: TagEditor.() -> Unit = { set(TagField.GENRE, "Rock") }): ByteArray {
        val out = AudioKodec.writeTags(file, AudioKodec.readTags(file).edit(change))
        assertContentEquals(AudioKodec.decode(clean).samples, AudioKodec.decode(out).samples)
        return out
    }

    private fun assertItems(expected: List<ByteArray>, file: ByteArray) {
        val actual = items(file)
        assertEquals(expected.size, actual.size)
        for (index in expected.indices) assertContentEquals(expected[index], actual[index], "item $index")
    }

    @Test
    fun itemsWithOneMeaningKeepTheirAtoms() {
        val stored = listOf(
            item("desc", "short"), item("ldes", "the long text"), item("\u00a9grp", "My group"), item("catg", "Podcasts"),
            box("\u00a9ART", data(1, latin1("A"), locale = 0x0409), data(1, latin1("B"))), box("\u00a9wrt", data(2, byteArrayOf(0, 65))),
            box("gnre", data(0, byteArrayOf(0, 18))), box("trkn", data(0, byteArrayOf(0, 0, 0, 3, 0, 12, 0, 7))),
            box("tmpo", data(0, byteArrayOf(0, 120))), box("cpil", data(21, byteArrayOf(1))), box("pgap", data(21, byteArrayOf(1))),
            freeform("LABEL", "Lab"), freeform("mood", "Calm"),
        )
        val file = withItems(*stored.toTypedArray())
        val tags = AudioKodec.readTags(file)
        assertEquals(listOf("short", "the long text"), tags.all(TagField.DESCRIPTION))
        assertEquals(listOf("My group"), tags.all(TagField.GROUPING))
        assertItems(stored + item("\u00a9nam", "T"), edit(file) { set(TagField.TITLE, "T") })
        // One new description takes the place of both.
        assertItems(listOf(item("desc", "new")) + stored.drop(2), edit(file) { set(TagField.DESCRIPTION, "new") })
        assertItems(
            stored.dropLast(2) + freeform("LABEL", "New") + stored.last(), edit(file) { set(TagField.PUBLISHER, "New") },
        )
        val renumbered = items(edit(file) { set(TagField.TRACK_NUMBER, 4) })[7]
        assertContentEquals(box("trkn", data(0, byteArrayOf(0, 0, 0, 4, 0, 12, 0, 0))), renumbered)
    }

    @Test
    fun aCoverNobodyChangedKeepsItsTypeAndItsBytes() {
        val bmp = latin1("BM") + ByteArray(68)
        val webp = latin1("RIFF") + TagBytes.le32(64) + latin1("WEBPVP8 ") + ByteArray(56)
        for ((mime, image) in listOf("image/bmp" to bmp, "image/webp" to webp)) {
            val cover = box("covr", data(0, image))
            val file = withItems(cover)
            assertEquals(mime, AudioKodec.readTags(file).cover?.mimeType)
            assertItems(listOf(cover, item("\u00a9gen", "Rock")), edit(file))
            val jpeg = byteArrayOf(-1, -40, -1, -32) + ByteArray(20)
            val two = edit(file) { addPicture(TagPicture(mimeType = "image/jpeg", bytes = jpeg)) }
            assertItems(listOf(box("covr", data(0, image), data(13, jpeg))), two)
        }
        val added = TagPicture(mimeType = "image/webp", bytes = webp)
        assertFailsWith<UnsupportedFeatureException> { edit(clean) { addPicture(added) } }
    }

    @Test
    fun loudnessThatWasNotChangedStaysAsItIs() {
        val cases = listOf(
            listOf(freeform("replaygain_track_gain", "-7,35 dB"), freeform("replaygain_track_peak", "0,98")),
            listOf(freeform("REPLAYGAIN_TRACK_GAIN", "-2.00 dB"), freeform("R128_TRACK_GAIN", "-1792")),
            listOf(freeform("R128_TRACK_GAIN", "-1792"), freeform("REPLAYGAIN_TRACK_GAIN", "-2.00 dB")),
        )
        for (stored in cases) {
            val file = withItems(*stored.toTypedArray())
            assertItems(stored + item("\u00a9nam", "T"), edit(file) { set(TagField.TITLE, "T") })
            assertItems(listOf(item("\u00a9nam", "T")), edit(file) { setReplayGain(null); set(TagField.TITLE, "T") })
            assertItems(
                listOf(freeform("replaygain_track_gain", "-3.00 dB")), edit(file) { setReplayGain(ReplayGain(trackGainDb = -3.0)) },
            )
        }
    }

    @Test
    fun zerosAtTheEndOfABoxArePadding() {
        val zeros = ByteArray(16)
        val files = listOf(
            withUdta(zeros), withUdta(box("udta", zeros)), withUdta(box("udta", box("meta", ByteArray(4), handler(), zeros))),
            withUdta(box("udta", box("meta", ByteArray(4), handler(), box("ilst", item("\u00a9ART", "A"))), zeros)),
        )
        for ((index, file) in files.withIndex()) {
            val out = edit(file) { set(TagField.TITLE, "My title") }
            assertEquals("My title", AudioKodec.readTags(out)[TagField.TITLE], "file $index")
        }
    }

    @Test
    fun aBoxWithoutASizeInsideAnotherIsRefused() {
        for (file in listOf(withUdta(be32(0) + latin1("free") + ByteArray(8) { 1 }), withUdta(box("udta", be32(0) + latin1("name") + latin1("text"))))) {
            val sink = ByteArrayAudioSink()
            assertFailsWith<CorruptStreamException> {
                AudioKodec.writeTags(file.asAudioSource(), TagBundle(mapOf(TagField.TITLE to listOf("T"))), sink)
            }
            assertEquals(0, sink.position)
        }
    }
}

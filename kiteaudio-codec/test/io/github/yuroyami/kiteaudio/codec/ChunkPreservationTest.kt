package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.TagBytes.chunk
import io.github.yuroyami.kiteaudio.codec.TagBytes.frame
import io.github.yuroyami.kiteaudio.codec.TagBytes.id3
import io.github.yuroyami.kiteaudio.codec.TagBytes.latin1
import io.github.yuroyami.kiteaudio.codec.TagBytes.le32
import io.github.yuroyami.kiteaudio.codec.TagBytes.be32
import io.github.yuroyami.kiteaudio.codec.TagBytes.text
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagEditor
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Tag edits of WAV and AIFF files, whose tags are chunks among the others. */
class ChunkPreservationTest {
    private val wav = AudioKodec.encode(FloatArray(8), AudioFormat(8000, 1), EncodeTarget.wav(16))
    private val aiff = AudioKodec.encode(FloatArray(8), AudioFormat(8000, 1), EncodeTarget.aiff(16))

    private fun withInfo(info: ByteArray): ByteArray = TagBytes.withChunks(wav, chunk("LIST", latin1("INFO") + info))

    private fun entry(key: String, value: String): ByteArray = chunk(key, latin1(value + "\u0000"))

    private fun edit(file: ByteArray, change: TagEditor.() -> Unit = { set(TagField.GENRE, "Rock") }): ByteArray =
        AudioKodec.writeTags(file, AudioKodec.readTags(file).edit(change))

    private fun size(bytes: ByteArray, at: Int, big: Boolean): Int =
        (0..3).fold(0) { value, index -> (value shl 8) or (bytes[at + if (big) index else 3 - index].toInt() and 255) }

    /** Walks the chunks with pad bytes, and requires that they end where the form does. */
    private fun chunks(file: ByteArray): List<Pair<String, ByteArray>> {
        val big = file[0] == 'F'.code.toByte()
        val rf64 = file[0] == 'R'.code.toByte() && file[1] == 'F'.code.toByte()
        val end = if (rf64) size(file, 20, false) + 8 else size(file, 4, big) + 8
        val out = ArrayList<Pair<String, ByteArray>>()
        var at = 12
        while (at < end) {
            val id = file.copyOfRange(at, at + 4).decodeToString()
            var size = size(file, at + 4, big)
            if (size == -1) size = size(file, 28, false)
            out += id to file.copyOfRange(at + 8, at + 8 + size)
            at += 8 + size + size % 2
        }
        assertEquals(end, at, "the walk passed the form")
        assertEquals(file.size, end)
        return out
    }

    private fun info(file: ByteArray): List<Pair<String, String>> {
        val list = chunks(file).single { it.first == "LIST" }.second
        val out = ArrayList<Pair<String, String>>()
        var at = 4
        while (at < list.size) {
            val size = size(list, at + 4, false)
            out += list.copyOfRange(at, at + 4).decodeToString() to list.copyOfRange(at + 8, at + 8 + size).decodeToString()
            at += 8 + size + size % 2
        }
        return out
    }

    // Entries nobody changed.

    @Test
    fun entriesKeepTheirNamesAndTheirBytes() {
        val stored = listOf("INAM" to "T\u0000", "ITCH" to "Me\u0000\u0000", "IPRT" to "3\u0000", "IXYZ" to "  spaced \u0000", "ICMT" to "no end")
        val file = withInfo(stored.fold(ByteArray(0)) { all, (key, value) -> all + chunk(key, latin1(value)) })
        assertEquals(stored + ("IGNR" to "Rock\u0000"), info(edit(file)))
        assertTrue(chunks(edit(file)).none { it.first == "id3 " })
        assertEquals("ITCH" to "You\u0000", info(edit(file) { set(TagField.ENCODED_BY, "You") })[1])
    }

    @Test
    fun aTrackWithItsTotalIsSplitAndKept() {
        val image = byteArrayOf(-1, -40, -1, -32) + ByteArray(20)
        for (key in listOf("IPRT", "ITRK")) {
            val file = withInfo(entry("INAM", "T") + entry(key, "3/12"))
            val tags = AudioKodec.readTags(file)
            assertEquals("3" to "12", tags[TagField.TRACK_NUMBER] to tags[TagField.TRACK_TOTAL])
            val edits = listOf<TagEditor.() -> Unit>(
                { set(TagField.GENRE, "Rock") }, { set(TagField.ALBUM_ARTIST, "Band") }, { set(TagField.TRACK_TOTAL, "12") },
                { addPicture(TagPicture(mimeType = "image/jpeg", bytes = image)) },
            )
            for ((index, change) in edits.withIndex()) {
                val out = edit(file, change)
                val read = AudioKodec.readTags(out)
                assertEquals("3" to "12", read[TagField.TRACK_NUMBER] to read[TagField.TRACK_TOTAL])
                assertEquals(key to "3/12\u0000", info(out)[1])
                assertEquals(index == 1 || index == 3, chunks(out).any { it.first == "id3 " })
            }
            assertEquals(key to "4/12\u0000", info(edit(file) { set(TagField.TRACK_NUMBER, 4) })[1])
        }
    }

    @Test
    fun aiffTextNobodyChangedKeepsItsBytes() {
        val stored = listOf("NAME" to latin1("Caf\u00e9"), "ANNO" to latin1("one"), "ANNO" to latin1("two\u0000\u0000"))
        val file = TagBytes.withChunks(aiff, *stored.map { chunk(it.first, it.second, bigEndian = true) }.toTypedArray())
        val out = chunks(edit(file) { set(TagField.ARTIST, "A") })
        for ((id, body) in stored) assertTrue(out.any { it.first == id && it.second.contentEquals(body) }, id)
        assertContentEquals(latin1("A"), out.single { it.first == "AUTH" }.second)
    }

    // Damaged lists.

    @Test
    fun aDamagedInfoListLosesNoText() {
        val files = listOf(
            withInfo(latin1("INAM") + le32(5) + latin1("Title") + entry("IART", "Artist")),
            withInfo(entry("INAM", "Title") + latin1("IART") + le32(9) + latin1("Artist\u0000\u0000")),
            withInfo(latin1("INAM") + le32(500) + latin1("Title\u0000") + entry("IART", "Artist")),
        )
        for ((index, file) in files.withIndex()) {
            val tags = AudioKodec.readTags(file)
            assertEquals("Title" to "Artist", tags[TagField.TITLE] to tags[TagField.ARTIST], "file $index")
            val out = AudioKodec.readTags(edit(file))
            assertEquals(listOf("Title", "Artist", "Rock"), listOf(TagField.TITLE, TagField.ARTIST, TagField.GENRE).map { out[it] })
            chunks(edit(file))
        }
    }

    @Test
    fun entriesBehindExtraZerosAreRead() {
        for (zeros in 1..5) {
            val file = withInfo(entry("INAM", "Old1") + ByteArray(zeros) + entry("IART", "Artist") + ByteArray(zeros))
            assertEquals("Artist", AudioKodec.readTags(file)[TagField.ARTIST], "$zeros zeros")
            assertEquals(listOf("INAM" to "Old1\u0000", "IART" to "Artist\u0000", "IPRD" to "X\u0000"), info(edit(file) { set(TagField.ALBUM, "X") }))
        }
    }

    @Test
    fun bytesThatAreNoEntryStayBehindTheEntries() {
        val rests = listOf(
            byteArrayOf(1, 2, 3, 4) + le32(2) + latin1("ab") + entry("IART", "Artist"),
            byteArrayOf(0, 0, 0, 9, 9), latin1("IAR"),
        )
        for (rest in rests) {
            val file = withInfo(entry("INAM", "Title") + rest)
            val unread = AudioKodec.readTags(file).raw.blocks.single().entries.last()
            assertEquals(null, unread.text)
            assertContentEquals(rest, unread.binary)
            var out = file
            repeat(3) { out = edit(out) { set(TagField.ALBUM, "Album $it") } }
            val list = chunks(out).single { it.first == "LIST" }.second
            assertContentEquals(rest, list.copyOfRange(list.size - rest.size - rest.size % 2, list.size - rest.size % 2))
            assertEquals("Title" to "Album 2", AudioKodec.readTags(out).let { it[TagField.TITLE] to it[TagField.ALBUM] })
            val dropped = edit(file) { removeRaw { it.binary != null } }
            assertEquals(listOf("INAM" to "Title\u0000", "IGNR" to "Rock\u0000"), info(edit(dropped)))
        }
    }

    @Test
    fun anId3ChunkThatCannotBeReadIsNotDropped() {
        val tag = id3(4, frame("TIT2", text("My title")))
        val files = listOf(
            TagBytes.withChunks(wav, chunk("id3 ", tag.copyOf(tag.size - 2))),
            TagBytes.withChunks(aiff, chunk("ID3 ", tag.copyOf(tag.size - 2), bigEndian = true)),
        )
        for (file in files) {
            val sink = ByteArrayAudioSink()
            assertFailsWith<UnsupportedFeatureException> {
                AudioKodec.writeTags(file.asAudioSource(), AudioKodec.readTags(file).edit { set(TagField.GENRE, "Rock") }, sink)
            }
            assertEquals(0, sink.position)
            assertEquals("New", AudioKodec.readTags(edit(file) { removeRaw { true }; set(TagField.TITLE, "New") })[TagField.TITLE])
        }
    }

    // The pad byte.

    @Test
    fun anOddLastChunkNeedsNoPadByte() {
        val samples = FloatArray(1001) { (it % 50) / 64f }
        for (target in listOf(EncodeTarget.wav(24), EncodeTarget.aiff(24))) {
            val padded = AudioKodec.encode(samples, AudioFormat(8000, 1), target)
            val big = padded[0] == 'F'.code.toByte()
            fun sized(file: ByteArray, size: Int) = file.copyOf().also { (if (big) be32(size) else le32(size)).copyInto(it, 4) }
            val bare = padded.copyOf(padded.size - 1)
            val expected = AudioKodec.decode(padded).samples
            val dataId = if (big) "SSND" else "data"
            for (file in listOf(sized(bare, bare.size - 8), bare, sized(padded, padded.size - 9))) {
                assertContentEquals(expected, AudioKodec.decode(file).samples)
                val out = AudioKodec.writeTags(file, TagBundle(mapOf(TagField.TITLE to listOf("x"))))
                assertContentEquals(chunks(padded).single { it.first == dataId }.second, chunks(out).single { it.first == dataId }.second)
                assertContentEquals(expected, AudioKodec.decode(out).samples)
            }
            val short = padded.copyOf(padded.size - 2)
            assertFailsWith<AudioKodecException> {
                AudioKodec.writeTags(sized(short, short.size - 8), TagBundle(mapOf(TagField.TITLE to listOf("x"))))
            }
            assertFailsWith<CorruptStreamException> { AudioKodec.decode(sized(short, short.size - 8)) }
        }
    }

    /** The size of the form leaves out pad bytes that the file has. */
    @Test
    fun aRiffSizeCanLeaveOutPadBytes() {
        val format = chunk("fmt ", byteArrayOf(1, 0, 1, 0) + le32(8000) + le32(8000) + byteArrayOf(1, 0, 8, 0))
        val odd = chunk("data", ByteArray(201) { (it + 40).toByte() })
        val even = chunk("data", ByteArray(202) { (it + 40).toByte() })
        fun info(title: String) = chunk("LIST", latin1("INFO") + chunk("INAM", latin1(title)))
        // An entry without its pad byte leaves the list itself with an odd size.
        fun oddInfo(title: String) = chunk("LIST", latin1("INFOINAM") + le32(title.length) + latin1(title))
        fun id3Chunk(title: String) = chunk("id3 ", id3(4, frame("TIT2", text(title))))
        val junk = chunk("junk", byteArrayOf(7))
        // The chunks behind the format, and how many pad bytes the size leaves out.
        val cases = ArrayList<Triple<String, List<ByteArray>, Int>>()
        cases += Triple("no tag, data last", listOf(odd), 1)
        cases += Triple("no tag, odd chunk before the data", listOf(junk, even), 1)
        cases += Triple("no tag, odd chunk last", listOf(even, junk), 1)
        for ((name, tag, oddTag) in listOf(
            Triple("INFO", info("Title1"), oddInfo("Title")), Triple("id3", id3Chunk("Title"), id3Chunk("Title1")),
        )) {
            assertEquals(0 to 1, size(tag, 4, false) % 2 to size(oddTag, 4, false) % 2, name)
            cases += Triple("$name before the data", listOf(tag, odd), 1)
            cases += Triple("odd $name before the data", listOf(oddTag, even), 1)
            cases += Triple("odd $name before odd data", listOf(oddTag, odd), 2)
            cases += Triple("$name behind odd data", listOf(odd, tag), 1)
            cases += Triple("odd $name behind the data", listOf(even, oddTag), 1)
            cases += Triple("odd $name behind odd data, last pad", listOf(odd, oddTag), 1)
            cases += Triple("odd $name behind odd data, both pads", listOf(odd, oddTag), 2)
            cases += Triple("$name between odd chunks", listOf(odd, tag, junk), 2)
        }
        for ((name, parts, uncounted) in cases) {
            val body = latin1("WAVE") + format + parts.fold(ByteArray(0)) { all, part -> all + part }
            val file = latin1("RIFF") + le32(body.size - uncounted) + body
            val data = if (parts.any { it === odd }) odd else even
            val bytes = data.copyOfRange(8, 8 + size(data, 4, false))
            val title = listOf("Title1", "Title").firstOrNull { it in body.decodeToString() }
            val before = AudioKodec.decode(file)
            assertEquals(bytes.size, before.frames, name)
            assertEquals(title, AudioKodec.readTags(file)[TagField.TITLE], name)
            // The second change makes the writer add an id3 chunk to a file without one.
            var out = file
            val changes = listOf<TagEditor.() -> Unit>({ set(TagField.GENRE, "Rock") }, { set(TagField.ALBUM_ARTIST, "Band") })
            for (change in changes) {
                out = edit(out, change)
                // This walk checks the size of the form against the file.
                val written = chunks(out)
                assertContentEquals(bytes, written.single { it.first == "data" }.second, name)
                assertEquals(parts.count { it === junk }, written.count { it.first == "junk" }, name)
                val after = AudioKodec.decode(out)
                assertEquals(before.frames, after.frames, name)
                assertContentEquals(before.samples, after.samples, name)
            }
            val tags = AudioKodec.readTags(out)
            assertEquals(listOf(title, "Rock", "Band"), listOf(TagField.TITLE, TagField.GENRE, TagField.ALBUM_ARTIST).map { tags[it] }, name)
        }
    }

    /** A chunk that passes the form for another reason is still damage. */
    @Test
    fun aRiffSizeThatIsWrongInAnotherWayIsRefused() {
        val format = chunk("fmt ", byteArrayOf(1, 0, 1, 0) + le32(8000) + le32(8000) + byteArrayOf(1, 0, 8, 0))
        val body = latin1("WAVE") + format + chunk("data", ByteArray(201)) + chunk("LIST", latin1("INFO") + entry("INAM", "Title"))
        for (short in 2..4) {
            val file = latin1("RIFF") + le32(body.size - short) + body
            val sink = ByteArrayAudioSink()
            assertFailsWith<AudioKodecException>("$short") {
                AudioKodec.writeTags(file.asAudioSource(), TagBundle(mapOf(TagField.GENRE to listOf("Rock"))), sink)
            }
            assertEquals(0, sink.position)
        }
    }

    @Test
    fun anRf64FileNeedsNoPadByteEither() {
        val data = ByteArray(3003) { it.toByte() }
        val format = byteArrayOf(1, 0, 1, 0) + le32(8000) + le32(24000) + byteArrayOf(3, 0, 24, 0)
        fun file(pad: Int, counted: Int): ByteArray {
            val rest = chunk("fmt ", format) + latin1("data") + le32(-1) + data
            val total = 4 + 36 + rest.size + counted
            val sizes = le32(total) + le32(0) + le32(data.size) + le32(0) + le32(1001) + le32(0) + le32(0)
            return latin1("RF64") + le32(-1) + latin1("WAVE") + chunk("ds64", sizes) + rest + ByteArray(pad)
        }
        for (file in listOf(file(1, 1), file(0, 0), file(0, 1), file(1, 0))) {
            assertEquals(1001, AudioKodec.decode(file).frames)
            val out = AudioKodec.writeTags(file, TagBundle(mapOf(TagField.TITLE to listOf("x"))))
            assertContentEquals(data, chunks(out).single { it.first == "data" }.second)
            assertEquals(1001, AudioKodec.decode(out).frames)
        }
    }

    // Refusals.

    @Test
    fun aRefusalBehindALeadingTagWritesNothing() {
        val front = id3(4, frame("TIT2", text("T")))
        val flac = TagBytes.flac()
        val title = TagBundle(mapOf(TagField.TITLE to listOf("x")))
        val huge = TagPicture(mimeType = "image/jpeg", bytes = ByteArray(17 shl 20))
        val cases = listOf(
            flac to TagBundle(emptyMap(), listOf(huge)),
            flac to TagBundle(mapOf(TagField.TITLE to listOf("x".repeat(17 shl 20)))),
            TagBytes.flac(4 to TagBytes.comments("TITLE=T")).copyOf(60) to title,
            TagBytes.withChunks(wav, chunk("LIST", ByteArray(8)).also { le32(5000).copyInto(it, 4) }) to title,
            TagBytes.withChunks(aiff, chunk("junk", ByteArray(8), bigEndian = true).also { be32(5000).copyInto(it, 4) }) to title,
        )
        for ((index, case) in cases.withIndex()) {
            val sink = ByteArrayAudioSink()
            assertFailsWith<AudioKodecException>("case $index") { AudioKodec.writeTags((front + case.first).asAudioSource(), case.second, sink) }
            assertEquals(0, sink.position, "case $index")
        }
    }

    @Test
    fun manySmallChunksAreCopiedUnchanged() {
        val many = Array(2_000) { chunk(if (it % 7 == 0) "LIST" else "junk", ByteArray(it % 5) { at -> at.toByte() }) }
        val file = TagBytes.withChunks(wav, *many)
        val out = AudioKodec.writeTags(file, TagBundle(mapOf(TagField.TITLE to listOf("T"))))
        val expected = chunks(file)
        val actual = chunks(out)
        assertEquals(expected.size + 1, actual.size)
        for (index in expected.indices) {
            assertEquals(expected[index].first, actual[index].first)
            assertContentEquals(expected[index].second, actual[index].second)
        }
    }
}

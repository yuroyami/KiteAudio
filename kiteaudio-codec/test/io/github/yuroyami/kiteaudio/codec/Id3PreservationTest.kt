package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.TagBytes.frame
import io.github.yuroyami.kiteaudio.codec.TagBytes.frame22
import io.github.yuroyami.kiteaudio.codec.TagBytes.frameFor
import io.github.yuroyami.kiteaudio.codec.TagBytes.id3
import io.github.yuroyami.kiteaudio.codec.TagBytes.latin1
import io.github.yuroyami.kiteaudio.codec.TagBytes.mark
import io.github.yuroyami.kiteaudio.codec.TagBytes.text
import io.github.yuroyami.kiteaudio.codec.TagBytes.utf16
import io.github.yuroyami.kiteaudio.codec.internal.tag.TagMapping
import io.github.yuroyami.kiteaudio.codec.tag.ReplayGain
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagChapter
import io.github.yuroyami.kiteaudio.codec.tag.TagEditor
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An edit of one field leaves every other ID3 frame of the file as it was. */
class Id3PreservationTest {
    private val audio = TagBytes.mp3Audio

    private fun edit(file: ByteArray, version: Int = 4, change: TagEditor.() -> Unit = { set(TagField.GENRE, "Rock") }): ByteArray {
        val out = AudioKodec.writeTags(file, AudioKodec.readTags(file).edit(change), TagWriteOptions(id3Version = version, padding = 0))
        assertContentEquals(audio, out.copyOfRange(out.size - audio.size, out.size), "the audio changed")
        return out
    }

    private fun bodies(file: ByteArray, id: String): List<ByteArray> = TagBytes.frames(file).filter { it.id == id }.map { it.body }

    private fun assertBody(expected: ByteArray, file: ByteArray, id: String) = assertContentEquals(expected, bodies(file, id).single(), id)

    private fun picture(mime: String, data: ByteArray): ByteArray = byteArrayOf(0) + latin1(mime) + byteArrayOf(0, 3, 0) + data

    // Frame sizes.

    @Test
    fun aPlainFrameSizeInVersionFourIsRead() {
        val lyrics = byteArrayOf(0) + latin1("eng") + 0 + latin1("la ".repeat(70))
        val file = id3(
            4, frame("TIT2", text("First")), frame("USLT", lyrics, plain = true),
            frame("TALB", text("Album")), frame("TPE1", text("Artist")),
        ) + audio
        for (bytes in listOf(file, edit(file))) {
            val tags = AudioKodec.readTags(bytes)
            assertEquals(listOf("First", "Album", "Artist"), listOf(tags[TagField.TITLE], tags[TagField.ALBUM], tags[TagField.ARTIST]))
            assertEquals("la ".repeat(70), tags[TagField.LYRICS])
        }
    }

    @Test
    fun aPlainSizeThatIsAlsoASyncsafeNumberReadsTheWholeFrame() {
        for (size in listOf(266, 300, 512, 1000)) {
            val image = ByteArray(size - 14) { if (it < 3) byteArrayOf(-1, -40, -1)[it] else (it * 7).toByte() }
            val body = picture("image/jpeg", image)
            assertEquals(size, body.size)
            for (plain in listOf(true, false)) {
                val file = id3(4, frame("APIC", body, plain = plain), frame("TIT2", text("Behind"))) + audio
                for (bytes in listOf(file, edit(file))) {
                    val tags = AudioKodec.readTags(bytes)
                    assertContentEquals(image, tags.pictures.single().bytes, "$size plain=$plain")
                    assertEquals("Behind", tags[TagField.TITLE])
                }
            }
        }
    }

    @Test
    fun aPlainSizeInsideAChapterIsRead() {
        val title = "x".repeat(300)
        val chapter = latin1("c1") + 0 + ByteArray(4) + TagBytes.be32(500) + ByteArray(8) { -1 } +
            frame("TIT2", text(title), plain = true)
        val file = id3(4, frame("CHAP", chapter)) + audio
        assertEquals(title, AudioKodec.readTags(file).chapters.single().title)
        assertEquals(title, AudioKodec.readTags(edit(file)).chapters.single().title)
    }

    // Frames that cannot be read.

    @Test
    fun aFrameThatCannotBeReadIsKeptByteForByte() {
        val latinInUtf8 = byteArrayOf(3) + latin1("Caf\u00e9")
        val rows = listOf(
            Triple(4, "TIT2", byteArrayOf(1) + mark() + utf16("Title") + 0),
            Triple(3, "TIT2", byteArrayOf(1) + mark() + utf16("Title") + 0),
            Triple(3, "TIT2", byteArrayOf(3) + "Caf\u00e9".encodeToByteArray()),
            Triple(4, "TIT2", latinInUtf8),
            Triple(4, "COMM", byteArrayOf(3) + latin1("eng") + 0 + latin1("Caf\u00e9")),
            Triple(4, "TPE1", byteArrayOf(9) + latin1("odd encoding")),
            Triple(4, "CHAP", byteArrayOf(0, 1, 2)),
            Triple(4, "TXXX", byteArrayOf(0) + latin1("no terminator")),
        )
        for ((major, id, body) in rows) {
            val file = id3(major, frameFor(major, id, body), frameFor(major, "TALB", text("Album"))) + audio
            assertEquals(listOf(id, "TALB"), AudioKodec.readTags(file).raw.blocks.single().entries.map { it.key }.distinct(), "raw view of $id")
            val out = edit(file, major)
            assertBody(body, out, id)
            assertEquals("Album", AudioKodec.readTags(out)[TagField.ALBUM])
            assertContentEquals(out, edit(out, major), "a second edit of $id")
        }
        val flags = 0x0080
        val file = id3(4, frame("PRIV", latin1("own") + 0 + 1, flags = flags), frame("TALB", text("Album"))) + audio
        val kept = TagBytes.frames(edit(file)).single { it.id == "PRIV" }
        assertEquals(flags, kept.flags)
        assertContentEquals(latin1("own") + 0 + 1, kept.body)
    }

    @Test
    fun usualMistakesInTextFramesAreRead() {
        val rows = listOf(
            Triple(4, "Title", byteArrayOf(1) + mark() + utf16("Title") + 0),
            Triple(3, "Title", byteArrayOf(1) + mark() + utf16("Title") + 0),
            Triple(3, "Caf\u00e9", byteArrayOf(3) + "Caf\u00e9".encodeToByteArray()),
        )
        for ((major, expected, body) in rows) {
            assertEquals(expected, AudioKodec.readTags(id3(major, frameFor(major, "TIT2", body)) + audio)[TagField.TITLE])
        }
    }

    @Test
    fun aNewTitleReplacesAnUnreadableOne() {
        val file = id3(4, frame("TIT2", byteArrayOf(3) + latin1("Caf\u00e9"))) + audio
        val out = edit(file) { set(TagField.TITLE, "New") }
        assertBody(byteArrayOf(0) + latin1("New"), out, "TIT2")
        assertTrue(bodies(edit(file) { remove(TagField.TITLE) }, "TIT2").isEmpty())
    }

    @Test
    fun anUnreadableFrameIsNotCarriedToAnotherVersion() {
        for ((from, to) in listOf(4 to 3, 3 to 4)) {
            val file = id3(from, frameFor(from, "TIT2", byteArrayOf(if (from == 4) 3 else 7) + latin1("Caf\u00e9"))) + audio
            val sink = ByteArrayAudioSink()
            val failure = assertFailsWith<UnsupportedFeatureException> {
                AudioKodec.writeTags(file.asAudioSource(), AudioKodec.readTags(file).edit { set(TagField.GENRE, "Rock") }, sink, TagWriteOptions(id3Version = to))
            }
            assertTrue("TIT2" in failure.message.orEmpty(), failure.message)
            assertEquals(0, sink.position)
        }
    }

    // Linked pictures.

    @Test
    fun aLinkedPictureIsNotAnImageAndStaysLinked() {
        val url = latin1("http://example.com/a.jpg")
        for (major in listOf(3, 4)) {
            val file = id3(major, frameFor(major, "APIC", picture("-->", url)), frameFor(major, "TIT2", text("T"))) + audio
            assertNull(AudioKodec.readTags(file).cover)
            assertBody(picture("-->", url), edit(file, major), "APIC")
            assertTrue(bodies(edit(file, major) { removePictures() }, "APIC").isEmpty())
        }
        val old = id3(2, frame22("PIC", byteArrayOf(0) + latin1("-->") + 3 + 0 + url)) + audio
        assertNull(AudioKodec.readTags(old).cover)
        for (major in listOf(3, 4)) assertBody(picture("-->", url), edit(old, major), "APIC")
    }

    // Slashes.

    @Test
    fun aSlashInAnOldTextFrameIsPartOfTheText() {
        val pairs = listOf("TP1" to "TPE1", "TCM" to "TCOM", "TXT" to "TEXT", "TOA" to "TOPE", "TOL" to "TOLY")
        for ((short, id) in pairs) for (source in listOf(2, 3)) {
            val stored = if (source == 2) frame22(short, text("AC/DC")) else frameFor(3, id, text("AC/DC"))
            val file = id3(source, stored) + audio
            assertEquals("AC/DC", AudioKodec.readTags(file).raw.blocks.single().entries.single().text)
            for (target in listOf(3, 4)) assertBody(text("AC/DC"), edit(file, target), id)
        }
        val file = id3(3, frameFor(3, "TPE1", text("AC/DC"))) + audio
        assertEquals("AC/DC", AudioKodec.readTags(file)[TagField.ARTIST])
        val two: TagEditor.() -> Unit = { set(TagField.ARTIST, listOf("A", "B")) }
        assertBody(byteArrayOf(0) + latin1("A\u0000B"), edit(file, 4, two), "TPE1")
        assertBody(text("A/B"), edit(file, 3, two), "TPE1")
    }

    // Tables.

    @Test
    fun theSortFramesOfVersionTwoAreReadAndUpgraded() {
        val rows = listOf(
            Triple("TSP", "TSOP", TagField.SORT_ARTIST), Triple("TSA", "TSOA", TagField.SORT_ALBUM),
            Triple("TS2", "TSO2", TagField.SORT_ALBUM_ARTIST), Triple("TST", "TSOT", TagField.SORT_TITLE),
            Triple("TSC", "TSOC", TagField.SORT_COMPOSER),
        )
        val file = id3(2, *rows.map { frame22(it.first, text("Sort ${it.first}")) }.toTypedArray()) + audio
        for ((short, _, field) in rows) assertEquals("Sort $short", AudioKodec.readTags(file)[field])
        for (major in listOf(3, 4)) {
            val out = edit(file, major)
            for ((short, id, _) in rows) assertBody(text("Sort $short"), out, id)
        }
    }

    @Test
    fun anUnknownVersionTwoFrameIsRefusedByName() {
        val file = id3(2, frame22("TT2", text("T")), frame22("QQQ", byteArrayOf(1, 2))) + audio
        val failure = assertFailsWith<UnsupportedFeatureException> { edit(file) }
        assertTrue("QQQ" in failure.message.orEmpty(), failure.message)
        assertEquals("T", AudioKodec.readTags(edit(file) { removeRaw { it.key == "QQQ" } })[TagField.TITLE])
    }

    @Test
    fun theGroupFrameOfItunesIsReadAndKept() {
        for (major in listOf(3, 4)) {
            val file = id3(major, frameFor(major, "GRP1", text("My group")), frameFor(major, "TIT2", text("T"))) + audio
            assertEquals("My group", AudioKodec.readTags(file)[TagField.GROUPING])
            val out = edit(file, major)
            assertBody(text("My group"), out, "GRP1")
            assertTrue(bodies(out, "TIT1").isEmpty())
            assertBody(text("New"), edit(file, major) { set(TagField.GROUPING, "New") }, "GRP1")
        }
    }

    @Test
    fun everyFrameOfTheTableFillsItsField() {
        for ((major, table) in mapOf(2 to TagMapping.ID3V2_2, 4 to TagMapping.ID3V2_4)) for ((key, field) in table) {
            val value = if (field in listOf(TagField.DATE, TagField.ORIGINAL_DATE, TagField.RELEASE_DATE)) "2001" else "1"
            val body = when {
                key.startsWith("W") -> latin1(value)
                key in listOf("COMM", "COM", "USLT", "ULT") -> byteArrayOf(0) + latin1("eng") + 0 + latin1(value)
                else -> text(value)
            }
            val stored = if (major == 2) frame22(key, body) else frame(key, body)
            val read = AudioKodec.readTags(id3(major, stored) + audio)[field]
            assertEquals(if (field == TagField.GENRE) "Classic Rock" else value, read, "$key as $field")
        }
    }

    // Byte order.

    @Test
    fun theFirstByteOrderMarkCountsForTheWholeFrame() {
        for (big in listOf(false, true)) {
            fun words(first: String, second: String) = mark(big) + utf16(first, big) + 0 + 0 + utf16(second, big)
            val nice = byteArrayOf(1) + latin1("eng") + words("", "Nice")
            val image = byteArrayOf(-1, -40, -1, -32)
            val file = id3(
                4, frame("TPE1", byteArrayOf(1) + words("Ann", "Bob")), frame("COMM", nice), frame("USLT", nice),
                frame("TXXX", byteArrayOf(1) + words("MOOD", "Nice")),
                frame("WXXX", byteArrayOf(1) + mark(big) + utf16("Shop", big) + 0 + 0 + latin1("http://example.com")),
                frame("APIC", byteArrayOf(1) + latin1("image/jpeg") + 0 + 3 + mark(big) + utf16("Front", big) + 0 + 0 + image),
            ) + audio
            for (bytes in listOf(file, edit(file))) {
                val tags = AudioKodec.readTags(bytes)
                assertEquals(listOf("Ann", "Bob"), tags.all(TagField.ARTIST))
                for (field in listOf(TagField.COMMENT, TagField.LYRICS, TagField.MOOD)) assertEquals("Nice", tags[field], "$field")
                assertEquals("Shop", tags.raw.blocks.single().entries.single { it.key == "WXXX" }.description)
                assertEquals("Front", tags.cover?.description)
            }
        }
        val unmarked = id3(4, frame("TPE1", byteArrayOf(1) + utf16("Ann", bigEndian = true))) + audio
        assertEquals("Ann", AudioKodec.readTags(unmarked)[TagField.ARTIST])
    }

    // Version changes.

    @Test
    fun thePeopleListFollowsTheVersion() {
        val people = byteArrayOf(0) + latin1("producer\u0000Bob\u0000")
        val file = id3(3, frameFor(3, "IPLS", people), frameFor(3, "TSIZ", text("12345"))) + audio
        val four = edit(file, 4)
        assertBody(people, four, "TIPL")
        assertEquals(setOf("TCON", "TIPL"), TagBytes.frames(four).map { it.id }.toSet())
        val three = edit(four, 3)
        assertBody(people, three, "IPLS")
        for (id in listOf("RVAD", "EQUA")) {
            val adjusted = id3(3, frameFor(3, id, ByteArray(10))) + audio
            val failure = assertFailsWith<UnsupportedFeatureException> { edit(adjusted, 4) }
            assertTrue(id in failure.message.orEmpty(), failure.message)
            assertBody(ByteArray(10), edit(adjusted, 3), id)
        }
    }

    // Comments and lyrics.

    @Test
    fun twoCommentsWithOneIdentityBothSurvive() {
        for (major in listOf(3, 4)) for ((id, field) in listOf("COMM" to TagField.COMMENT, "USLT" to TagField.LYRICS)) {
            fun item(value: String) = frameFor(major, id, byteArrayOf(0) + latin1("eng") + 0 + latin1(value))
            val file = id3(major, item("first"), item("second")) + audio
            val tags = AudioKodec.readTags(file)
            val both = listOf("first", "second")
            assertEquals(both, tags.all(field))
            val options = TagWriteOptions(id3Version = major)
            val rewritten = AudioKodec.writeTags(file, tags.edit { set(field, tags.all(field)) }, options)
            val moved = AudioKodec.writeTags(audio, tags, options)
            val changed = AudioKodec.writeTags(file, tags.edit { set(field, listOf("first", "third")) }, options)
            for (out in listOf(edit(file, major), rewritten, moved)) assertEquals(both, AudioKodec.readTags(out).all(field))
            assertEquals(listOf("first", "third"), AudioKodec.readTags(changed).all(field))
            for (out in listOf(edit(file, major), rewritten, moved, changed)) {
                val identities = AudioKodec.readTags(out).raw.blocks.single().entries.filter { it.key == id }.map { it.language to it.description }
                assertEquals(identities.distinct(), identities)
            }
        }
    }

    @Test
    fun aCommentWithADescriptionAndNoTextStays() {
        for (major in listOf(3, 4)) for ((id, field) in listOf("COMM" to TagField.COMMENT, "USLT" to TagField.LYRICS)) {
            val body = byteArrayOf(0) + latin1("eng") + latin1("rated") + 0
            val file = id3(major, frameFor(major, id, body), frameFor(major, id, byteArrayOf(0) + latin1("eng") + 0 + latin1("text"))) + audio
            assertTrue(bodies(edit(file, major), id).any { it.contentEquals(body) }, id)
            assertTrue(bodies(edit(file, major) { remove(field) }, id).isEmpty(), id)
        }
    }

    // Loudness and aliases.

    @Test
    fun loudnessThatWasNotChangedStaysAsItIs() {
        fun user(name: String, value: String) = frame("TXXX", byteArrayOf(0) + latin1("$name\u0000$value"))
        val cases = listOf(
            listOf("replaygain_track_gain" to "-7,35 dB", "replaygain_track_peak" to "0,98"),
            listOf("REPLAYGAIN_TRACK_GAIN" to "-2.00 dB", "R128_TRACK_GAIN" to "-1792"),
            listOf("R128_TRACK_GAIN" to "-1792", "REPLAYGAIN_TRACK_GAIN" to "-2.00 dB"),
            listOf("REPLAYGAIN_TRACK_GAIN" to "loud"),
        )
        for (case in cases) {
            val frames = case.map { (name, value) -> user(name, value) }
            val file = id3(4, *frames.toTypedArray()) + audio
            val expected = case.map { (name, value) -> "$name\u0000$value" }
            fun stored(bytes: ByteArray) = bodies(bytes, "TXXX").map { it.copyOfRange(1, it.size).decodeToString() }
            assertEquals(expected, stored(edit(file) { set(TagField.TITLE, "T") }))
            assertTrue(stored(edit(file) { setReplayGain(null) }).isEmpty())
            assertEquals(
                listOf("replaygain_track_gain\u0000-3.00 dB"),
                stored(edit(file) { setReplayGain(ReplayGain(trackGainDb = -3.0)) }),
            )
        }
        assertEquals(-7.35, AudioKodec.readTags(id3(4, user("replaygain_track_gain", "-7,35 dB")) + audio).replayGain?.trackGainDb)
    }

    @Test
    fun aFieldKeepsTheFrameTheFileUsedForIt() {
        fun user(name: String, value: String) = frame("TXXX", byteArrayOf(0) + latin1("$name\u0000$value"))
        val file = id3(4, user("MOOD", "Calm"), user("originaldate", "1990"), user("LABEL", "One"), frame("TPUB", text("Two"))) + audio
        val out = edit(file)
        assertEquals(TagBytes.frames(file).size + 1, TagBytes.frames(out).size)
        for (old in TagBytes.frames(file)) {
            assertTrue(TagBytes.frames(out).any { it.id == old.id && it.body.contentEquals(old.body) }, old.id)
        }
        val changed = edit(file) { set(TagField.MOOD, "Wild") }
        assertTrue(bodies(changed, "TMOO").isEmpty())
        assertTrue(bodies(changed, "TXXX").any { it.contentEquals(byteArrayOf(0) + latin1("MOOD\u0000Wild")) })
    }

    // Two tags in one file.

    private fun containers(inside: ByteArray): List<ByteArray> = listOf(
        TagBytes.withChunks(AudioKodec.encode(FloatArray(44100), AudioFormat(44100, 1), EncodeTarget.wav(16)), TagBytes.chunk("id3 ", inside)),
        TagBytes.withChunks(AudioKodec.encode(FloatArray(44100), AudioFormat(44100, 1), EncodeTarget.aiff(16)), TagBytes.chunk("ID3 ", inside, bigEndian = true)),
    )

    @Test
    fun aFrameInOneOfTwoTagsDoesNotMultiply() {
        val frames = listOf(
            frame("GEOB", byteArrayOf(0) + latin1("application/octet-stream\u0000\u0000cues\u0000") + ByteArray(2_000) { it.toByte() }),
            frame("PRIV", latin1("own\u0000data")),
            frame("POPM", latin1("me@example.com\u0000") + 9),
            frame("CTOC", latin1("toc\u0000") + 3 + 0),
            frame("TXXX", byteArrayOf(0) + latin1("custom\u0000x")),
            frame("ZZZZ", byteArrayOf(1, 2, 3), flags = 0x0004),
        )
        for (one in frames) for (container in containers(id3(4, frame("TIT2", text("Title")), one, one))) {
            var file = id3(4, frame("TIT2", text("Title"))) + container
            val sizes = ArrayList<Int>()
            repeat(5) {
                file = AudioKodec.writeTags(file, AudioKodec.readTags(file).edit { set(TagField.GENRE, "Rock") })
                sizes += file.size
            }
            assertEquals(1, sizes.distinct().size, "$sizes")
            val key = one.copyOf(4).decodeToString()
            for (block in AudioKodec.readTags(file).raw.blocks.filter { it.format == TagFormat.ID3V2_4 }) {
                assertEquals(2, block.entries.count { it.key == key }, key)
            }
        }
    }

    @Test
    fun chaptersInTwoTagsAreOneList() {
        val chapters = TagBundle(emptyMap(), chapters = listOf(
            TagChapter(id = "a", startMillis = 0, endMillis = 500, title = "One"),
            TagChapter(id = "b", startMillis = 500, endMillis = 1000, title = "Two"),
        ))
        val front = id3(4, frame("TIT2", text("Title")))
        for (target in listOf(EncodeTarget.wav(16), EncodeTarget.aiff(16), EncodeTarget.alac(16))) {
            var file = front + AudioKodec.encode(FloatArray(44100), AudioFormat(44100, 1), target, chapters)
            repeat(12) {
                val tags = AudioKodec.readTags(file)
                assertEquals(listOf("One", "Two"), tags.chapters.map { it.title }, "edit $it of ${target.container}")
                file = AudioKodec.writeTags(file, tags.edit { set(TagField.GENRE, "Rock") })
            }
        }
    }
}

package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.RawTags
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagChapter
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import io.github.yuroyami.kiteaudio.codec.tag.PictureType
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException

/**
 * Builds an ID3v2 block.
 *
 * Version 2.4 is written by default and version 2.3 on request, because some
 * hardware players never learned the newer one. Version 2.2 is read and never
 * written: a file that had one is upgraded to the requested version, which
 * defaults to 2.4. [Id3FramePlan] chooses the frames, and this object encodes
 * them.
 *
 * Unsynchronisation is not applied. It exists so that a player scanning for an
 * MPEG frame sync cannot find one inside the tag, and every player written
 * since the 1990s reads the tag size instead of scanning. Writing it would
 * only make the block larger and harder to read.
 */
internal object Id3v2Writer {

    fun build(tags: TagBundle, major: Int, padding: Int): ByteArray {
        require(major == 3 || major == 4) { "AudioKodec writes ID3v2.3 or 2.4, not 2.$major" }
        val frames = Id3FramePlan(tags, major).build()

        var body = 0L
        for (frame in frames) body += frame.size
        val pad = if (padding < 0) 0 else padding
        val payload = body + pad
        if (payload > MAX_SYNCSAFE_SIZE) {
            throw AudioKodecException(
                "an ID3v2 tag body is $payload bytes; its header can represent at most " +
                    "$MAX_SYNCSAFE_SIZE",
            )
        }
        val total = HEADER + payload.toInt()

        val out = ByteArray(total)
        out[0] = 'I'.code.toByte()
        out[1] = 'D'.code.toByte()
        out[2] = '3'.code.toByte()
        out[3] = major.toByte()
        out[4] = 0
        out[5] = 0
        writeSyncsafe(out, 6, payload.toInt())

        var position = HEADER
        for (frame in frames) {
            frame.copyInto(out, position)
            position += frame.size
        }
        return out
    }

    /** Adds external padding without rebuilding or revalidating the frames. */
    fun withPadding(tag: ByteArray, padding: Int): ByteArray {
        if (padding == 0) return tag
        val payload = tag.size.toLong() - HEADER + padding
        if (payload > MAX_SYNCSAFE_SIZE) {
            throw AudioKodecException("an ID3v2 tag including padding exceeds its synchsafe size")
        }
        return tag.copyOf(HEADER + payload.toInt()).also { writeSyncsafe(it, 6, payload.toInt()) }
    }

    /** Bytes in the header, which the declared size excludes. */
    private const val HEADER = 10

    internal fun recordingFrame(values: List<String>, major: Int): ByteArray {
        val identifiers = values.distinct()
        if (identifiers.size != 1 || !TagMapping.isRecordingIdentifier(identifiers.single())) {
            throw UnsupportedFeatureException(
                "representing MusicBrainz recording identifiers in ID3",
                "ID3 requires one MusicBrainz recording identifier of 1 to 64 ASCII bytes " +
                    "without whitespace or control characters",
            )
        }
        val body = TagMapping.MUSICBRAINZ_OWNER.encodeToByteArray() + byteArrayOf(0) + identifiers.single().encodeToByteArray()
        return frame("UFID", body, major)
    }

    internal fun textValues(
        id: String,
        values: List<String>,
        major: Int,
        preserveDuplicates: Boolean = false,
    ): List<String> {
        if (major >= 4) return values
        val stored = if (preserveDuplicates) values else values.distinct()
        if (TagMapping.id3UsesSlashList(id, major)) {
            // One value may hold a slash, as AC/DC does. In a list it could
            // not be told from the separator.
            if (stored.size > 1 && stored.any { '/' in it }) {
                throw UnsupportedFeatureException(
                    "a literal slash in ID3v2.3 '$id'",
                    "ID3v2.3 '$id' uses slashes between values; write ID3v2.4 to preserve a literal slash in a list",
                )
            }
            return listOf(stored.joinToString("/"))
        }
        if (stored.size > 1) {
            throw UnsupportedFeatureException(
                "multiple values in ID3v2.3 '$id'",
                "ID3v2.3 '$id' has no unambiguous list representation; write ID3v2.4 to preserve these values",
            )
        }
        return stored
    }

    /**
     * Chooses the narrowest encoding that can hold every value.
     *
     * ISO-8859-1 is used whenever it fits, because it is the one encoding
     * every reader ever written handles. Beyond it, version 2.4 has UTF-8 and
     * version 2.3 has only UTF-16.
     */
    internal fun encodingFor(values: List<String>, major: Int): Int {
        val allLatin1 = values.all { TagText.isLatin1(it) }
        return when {
            allLatin1 -> TagText.LATIN1
            major >= 4 -> TagText.UTF8
            else -> TagText.UTF16_BOM
        }
    }

    internal fun encodeText(value: String, encoding: Int): ByteArray = when (encoding) {
        TagText.LATIN1 -> TagText.encodeLatin1(value)
        TagText.UTF16_BOM -> TagText.encodeUtf16WithBom(value)
        else -> value.encodeToByteArray()
    }

    internal fun textFrame(id: String, values: List<String>, major: Int): ByteArray {
        val encoding = encodingFor(values, major)
        val terminator = TagText.terminatorSize(encoding)
        val parts = values.map { encodeText(it, encoding) }
        // A separator after the previous value is also an optional final
        // terminator, so an empty last value needs its own terminator.
        var size = 1L + if (values.lastOrNull() == "") terminator else 0
        for (i in parts.indices) {
            size += parts[i].size
            if (i < parts.size - 1) size += terminator
        }
        val body = ByteArray(checkedArraySize(size, "an ID3 text frame"))
        body[0] = encoding.toByte()
        var position = 1
        for (i in parts.indices) {
            parts[i].copyInto(body, position)
            position += parts[i].size
            if (i < parts.size - 1) position += terminator
        }
        return frame(id, body, major)
    }

    /** A URL link frame, whose body is the Latin-1 URL with no encoding byte. */
    internal fun urlFrame(id: String, url: String, major: Int): ByteArray {
        if (!TagText.isLatin1(url) || '\u0000' in url) {
            throw UnsupportedFeatureException(
                "representing URL in ID3 '$id'",
                "ID3 URL frames require Latin-1 without null characters; use an escaped URL",
            )
        }
        return frame(id, TagText.encodeLatin1(url), major)
    }

    internal fun userTextFrame(
        description: String,
        values: List<String>,
        major: Int,
        preserveDuplicates: Boolean = false,
    ): ByteArray {
        val supported = textValues("TXXX:$description", values, major, preserveDuplicates)
        // Some v2.3 readers omit a wholly empty Latin-1 user-text value.
        // A UTF-16 byte order mark keeps that value readable as one empty string.
        val encoding = if (major == 3 && supported == listOf("")) {
            TagText.UTF16_BOM
        } else {
            encodingFor(listOf(description) + supported, major)
        }
        val descriptionBytes = encodeText(description, encoding)
        val parts = supported.map { encodeText(it, encoding) }
        val terminator = TagText.terminatorSize(encoding)
        var size = 1L + descriptionBytes.size + terminator
        if (supported.lastOrNull() == "") size += terminator
        for (part in parts) size += part.size
        size += maxOf(0, parts.size - 1).toLong() * terminator
        val body = ByteArray(
            checkedArraySize(size, "an ID3 user-text frame"),
        )
        body[0] = encoding.toByte()
        descriptionBytes.copyInto(body, 1)
        var position = 1 + descriptionBytes.size + terminator
        for (i in parts.indices) {
            parts[i].copyInto(body, position)
            position += parts[i].size
            if (i < parts.lastIndex) position += terminator
        }
        return frame("TXXX", body, major)
    }

    internal fun commentFrame(
        id: String,
        value: String,
        language: String,
        description: String,
        major: Int,
    ): ByteArray {
        val encoding = encodingFor(listOf(description, value), major)
        val descriptionBytes = encodeText(description, encoding)
        val valueBytes = encodeText(value, encoding)
        val terminator = TagText.terminatorSize(encoding)
        // Encoding, the three-letter language, the description, then the text.
        val body = ByteArray(
            checkedArraySize(
                4L + descriptionBytes.size + terminator + valueBytes.size,
                "an ID3 comment frame",
            ),
        )
        body[0] = encoding.toByte()
        for (i in 0 until 3) body[1 + i] = language[i].code.toByte()
        descriptionBytes.copyInto(body, 4)
        valueBytes.copyInto(body, 4 + descriptionBytes.size + terminator)
        return frame(id, body, major)
    }

    /** The language code ID3 writers use when nobody stated one. */
    private const val UNDETERMINED = "xxx"

    /** Every block in a mixed write must receive the same picture captions. */
    fun normaliseArtwork(tags: TagBundle, major: Int): TagBundle = TagBundle(
        fields = tags.fields,
        pictures = canonicalPictures(tags.pictures, major, tags.raw),
        chapters = tags.chapters.map { chapter ->
            if (chapter.id3Source?.samePictures(chapter.pictures) == true) chapter
            else chapter.copy(pictures = canonicalPictures(chapter.pictures, major, RawTags.EMPTY))
        },
        replayGain = tags.replayGain,
        raw = tags.raw,
    ).withCustomEdits(tags.customEdits)

    private fun pictureFrames(pictures: List<TagPicture>, major: Int): List<ByteArray> =
        canonicalPictures(pictures, major, RawTags.EMPTY).map { pictureFrame(it, it.description, major) }

    /**
     * Gives every new picture a description of its own, as ID3 asks. A
     * picture that [raw] shows in an ID3 tag already keeps the one it has,
     * because nobody asked to change it.
     */
    internal fun canonicalPictures(pictures: List<TagPicture>, major: Int, raw: RawTags): List<TagPicture> {
        val unique = TagPictureMerge()
        for (picture in pictures) unique.add(picture)
        val stored = StoredPictures<Unit>()
        for (block in raw.blocks) if (Id3Dates.isId3(block.format)) {
            for (picture in Id3v2Reader.picturesOf(block)) stored.add(picture, Unit)
        }
        val reserved = TagValueIndex<String>(naturalOrder())
        for (picture in unique.pictures) reserved.add(picture.description)
        val used = TagValueIndex<String>(naturalOrder())
        val icons = mutableSetOf<PictureType>()
        for (picture in unique.pictures) if (stored.find(picture) != null) {
            used.add(picture.description)
            icons.add(picture.type)
        }
        val result = ArrayList<TagPicture>()
        var suffix = 1
        for (picture in unique.pictures) {
            if (stored.find(picture) != null) {
                result.add(picture)
                continue
            }
            if ((picture.type == PictureType.FILE_ICON || picture.type == PictureType.OTHER_FILE_ICON) &&
                !icons.add(picture.type)
            ) {
                throw UnsupportedFeatureException(
                    "multiple ID3 ${picture.type} pictures",
                    "ID3 permits only one picture of each file-icon type.",
                )
            }
            var description = picture.description
            if (description in used) {
                do {
                    val ending = " [${suffix++}]"
                    var length = if (major == 3) minOf(picture.description.length, (64 - ending.length).coerceAtLeast(0)) else picture.description.length
                    // A v2.3 caption suffix must not split a UTF-16 pair.
                    if (length in 1 until picture.description.length && picture.description[length - 1] in '\uD800'..'\uDBFF') length--
                    val caption = picture.description.take(length)
                    description = caption + ending
                } while (description in reserved || description in used)
            }
            used.add(description)
            if ('\u0000' in description || '\u0000' in picture.mimeType) {
                throw UnsupportedFeatureException("null characters in ID3 picture metadata")
            }
            result.add(if (description == picture.description) picture else TagPicture(
                picture.type, picture.mimeType, description, picture.bytes,
                picture.width, picture.height, picture.colourDepth, picture.colourCount,
            ))
        }
        return result
    }

    internal fun pictureFrame(picture: TagPicture, caption: String, major: Int): ByteArray {
        val encoding = encodingFor(listOf(caption), major)
        val mime = TagText.encodeLatin1(picture.mimeType)
        val description = encodeText(caption, encoding)
        val terminator = TagText.terminatorSize(encoding)
        val body = ByteArray(
            checkedArraySize(
                3L + mime.size + description.size + terminator + picture.bytes.size,
                "an ID3 picture frame",
            ),
        )
        var position = 0
        body[position++] = encoding.toByte()
        mime.copyInto(body, position)
        position += mime.size
        body[position++] = 0
        body[position++] = picture.type.ordinal.toByte()
        description.copyInto(body, position)
        position += description.size + terminator
        picture.bytes.copyInto(body, position)
        return frame("APIC", body, major)
    }

    /** Writes a CHAP frame, including its title and chapter-local pictures. */
    internal fun chapterFrame(chapter: TagChapter, major: Int): ByteArray {
        if (!TagText.isLatin1(chapter.id) || '\u0000' in chapter.id ||
            chapter.title?.contains('\u0000') == true
        ) {
            throw UnsupportedFeatureException("representing an ID3 chapter identifier or title")
        }
        if (chapter.startMillis > 0xFFFF_FFFFL || chapter.endMillis >= 0xFFFF_FFFFL) {
            throw UnsupportedFeatureException("chapter times outside ID3's unsigned 32-bit range")
        }
        val id = TagText.encodeLatin1(chapter.id)
        val nested = ArrayList<ByteArray>()
        val source = chapter.id3Source
        val titleChanged = source == null || chapter.title != source.title
        val picturesChanged = source == null || !source.samePictures(chapter.pictures)
        if (titleChanged) chapter.title?.takeIf { it.isNotEmpty() }?.let {
            nested.add(textFrame("TIT2", listOf(it), major))
        }
        if (picturesChanged) nested.addAll(pictureFrames(chapter.pictures, major))
        if (source != null) {
            val retained = ArrayList<Id3ChapterSource.Frame>()
            for (stored in source.frames()) {
                if (stored.discardOnTagAlter(source.major)) continue
                if ((stored.id == "TIT2" && titleChanged) || (stored.id == "APIC" && picturesChanged)) {
                    try {
                        Id3ChapterConversion.validateEditable(source, stored)
                    } catch (error: UnsupportedFeatureException) {
                        throw UnsupportedFeatureException(
                            "chapter '${chapter.id}' has unreadable '${stored.id}' metadata beside edited values",
                            "Chapter '${chapter.id}', subframe '${stored.id}': ${error.message}. Replace the chapter explicitly to remove unreadable metadata.",
                        )
                    }
                    continue
                }
                retained.add(stored)
            }
            if (source.major == major) nested.addAll(retained.map { source.frameBytes(it) })
            else nested.addAll(Id3ChapterConversion.convert(chapter.id, source, retained, major))
        }

        var size = id.size.toLong() + 1 + 16
        for (child in nested) size += child.size
        val body = ByteArray(checkedArraySize(size, "an ID3 chapter frame"))
        id.copyInto(body, 0)
        var position = id.size + 1
        writeUInt32Be(body, position, chapter.startMillis)
        writeUInt32Be(
            body,
            position + 4,
            if (chapter.endMillis < 0) 0xFFFF_FFFFL else chapter.endMillis,
        )
        // Byte offsets are unknown and therefore use the value the ID3
        // specification reserves for "not stated".
        writeUInt32Be(body, position + 8, 0xFFFF_FFFFL)
        writeUInt32Be(body, position + 12, 0xFFFF_FFFFL)
        position += 16
        for (child in nested) {
            child.copyInto(body, position)
            position += child.size
        }
        return frame("CHAP", body, major)
    }

    /** The people list of version 2.3, which holds pairs of a role and a name. */
    internal fun peopleFrame(values: List<String>, major: Int): ByteArray {
        val encoding = encodingFor(values, major)
        val terminator = ByteArray(TagText.terminatorSize(encoding))
        val parts = values.map { encodeText(it, encoding) }
        val body = ByteArray(checkedArraySize(1L + parts.sumOf { it.size.toLong() + terminator.size }, "an ID3 people list"))
        body[0] = encoding.toByte()
        var position = 1
        for (part in parts) {
            part.copyInto(body, position)
            position += part.size + terminator.size
        }
        return frame("IPLS", body, major)
    }

    internal fun rawFrame(
        key: String,
        entry: io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry,
        major: Int,
    ): ByteArray? {
        if (key == "COMM" && entry.text != null) {
            val language = entry.language?.takeIf { it.length == 3 && TagText.isLatin1(it) } ?: "xxx"
            return commentFrame(key, entry.text, language, entry.description ?: "", major)
        }
        if (key == "UFID") {
            val owner = TagText.encodeLatin1(entry.description ?: "")
            val value = entry.binary ?: entry.text?.let(TagText::encodeLatin1) ?: return null
            val body = ByteArray(
                checkedArraySize(
                    owner.size.toLong() + 1 + value.size,
                    "an ID3 unique-file-id frame",
                ),
            )
            owner.copyInto(body, 0)
            value.copyInto(body, owner.size + 1)
            return frame(key, body, major)
        }
        if (key == "TXXX") {
            val text = entry.text ?: return entry.binary?.let { frame(key, it, major) }
            return userTextFrame(entry.description ?: "", listOf(text), major)
        }
        if (key == "WXXX") {
            val text = entry.text ?: return entry.binary?.let { frame(key, it, major) }
            val description = entry.description ?: ""
            val encoding = encodingFor(listOf(description), major)
            val descriptionBytes = encodeText(description, encoding)
            val url = TagText.encodeLatin1(text)
            val terminator = TagText.terminatorSize(encoding)
            val body = ByteArray(
                checkedArraySize(
                    1L + descriptionBytes.size + terminator + url.size,
                    "an ID3 user-URL frame",
                ),
            )
            body[0] = encoding.toByte()
            descriptionBytes.copyInto(body, 1)
            url.copyInto(body, 1 + descriptionBytes.size + terminator)
            return frame(key, body, major)
        }
        entry.binary?.let { return frame(key, it, major) }
        val text = entry.text ?: return null
        return when {
            key.startsWith("T") -> textFrame(key, listOf(text), major)
            key.startsWith("W") -> urlFrame(key, text, major)
            else -> frame(key, TagText.encodeLatin1(text), major)
        }
    }

    internal fun frame(id: String, body: ByteArray, major: Int, flags: Int = 0): ByteArray {
        require(id.length == 4 && id.all { it in 'A'..'Z' || it in '0'..'9' }) {
            "an ID3v2.3/2.4 frame id must be four uppercase ASCII letters or digits, was '$id'"
        }
        if (major >= 4 && body.size > MAX_SYNCSAFE_SIZE) {
            throw AudioKodecException(
                "ID3v2.4 frame '$id' is too large for its syncsafe size field",
            )
        }
        val out = ByteArray(checkedArraySize(10L + body.size, "ID3 frame '$id'"))
        for (i in 0 until 4) out[i] = id[i].code.toByte()
        if (major >= 4) {
            writeSyncsafe(out, 4, body.size)
        } else {
            out[4] = (body.size ushr 24).toByte()
            out[5] = (body.size ushr 16).toByte()
            out[6] = (body.size ushr 8).toByte()
            out[7] = body.size.toByte()
        }
        out[8] = (flags ushr 8).toByte()
        out[9] = flags.toByte()
        body.copyInto(out, 10)
        return out
    }

    /** A stored frame with a fresh header. Nothing of its payload or its identifier is interpreted. */
    internal fun storedFrame(id: ByteArray, body: ByteArray, from: Int, to: Int, major: Int, flags: Int): ByteArray {
        val size = to - from
        val out = ByteArray(checkedArraySize(10L + size, "a stored ID3 frame"))
        id.copyInto(out, 0)
        if (major >= 4) writeSyncsafe(out, 4, size) else writeUInt32Be(out, 4, size.toLong())
        out[8] = (flags ushr 8).toByte()
        out[9] = flags.toByte()
        body.copyInto(out, 10, from, to)
        return out
    }

    private fun writeSyncsafe(out: ByteArray, at: Int, value: Int) {
        require(value in 0..MAX_SYNCSAFE_SIZE) {
            "a syncsafe integer is 0..$MAX_SYNCSAFE_SIZE, was $value"
        }
        out[at] = ((value shr 21) and 0x7F).toByte()
        out[at + 1] = ((value shr 14) and 0x7F).toByte()
        out[at + 2] = ((value shr 7) and 0x7F).toByte()
        out[at + 3] = (value and 0x7F).toByte()
    }

    private fun writeUInt32Be(out: ByteArray, at: Int, value: Long) {
        val v = value.toInt()
        out[at] = (v ushr 24).toByte()
        out[at + 1] = (v ushr 16).toByte()
        out[at + 2] = (v ushr 8).toByte()
        out[at + 3] = v.toByte()
    }

    private fun checkedArraySize(size: Long, what: String): Int {
        if (size !in 0..Int.MAX_VALUE.toLong()) {
            throw AudioKodecException("$what is too large for a Kotlin array")
        }
        return size.toInt()
    }

    private const val MAX_SYNCSAFE_SIZE = 0x0FFF_FFFF
}

package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.AllocationGuardException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.tag.PictureType
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.TagChapter
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture

/**
 * Reads an ID3v2 block, in any of the three versions still found in files.
 *
 * The three differ more than their shared name suggests. Version 2.2 uses
 * three-character frame names and three-byte sizes. Version 2.3 moved to four
 * of each and added frame flags. Version 2.4 kept that shape but made frame
 * sizes syncsafe, added two text encodings, and allowed one text frame to hold
 * several values. All three are handled here, and the differences are marked
 * where they arise.
 *
 * A malformed frame stops the frame, not the block. Tag blocks written by
 * decades of different programs are the least reliable bytes in any audio
 * file, and a reader that gave up on the first bad frame would return nothing
 * for a great many real files. A frame that cannot be read is kept as it was
 * stored, so a rewrite of the tag does not lose it.
 */
internal object Id3v2Reader {

    /** Bytes in the header that precedes every ID3v2 block. */
    const val HEADER_SIZE: Int = 10
    private const val MAX_CHAPTER_DEPTH: Int = 16

    /**
     * Reads the declared size of the block starting at [offset], including its
     * header and footer, or -1 when there is no block there.
     *
     * This is what a container reader uses to skip the tag and find the audio,
     * so it does no parsing beyond the header.
     */
    fun blockSizeAt(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset > bytes.size - HEADER_SIZE) return -1
        if (bytes[offset].toInt() != 'I'.code ||
            bytes[offset + 1].toInt() != 'D'.code ||
            bytes[offset + 2].toInt() != '3'.code
        ) {
            return -1
        }
        val major = bytes[offset + 3].toInt() and 0xFF
        val revision = bytes[offset + 4].toInt() and 0xFF
        if (major !in 2..4 || revision == 0xFF) return -1
        val flags = bytes[offset + 5].toInt() and 0xFF
        val reservedMask = when (major) {
            2 -> 0x3F
            3 -> 0x1F
            else -> 0x0F
        }
        if (flags and reservedMask != 0) return -1
        val size = readSyncsafe(bytes, offset + 6) ?: return -1
        val footer = if (flags and 0x10 != 0) HEADER_SIZE else 0
        val total = HEADER_SIZE + size + footer
        if (total <= 0) return -1
        return total
    }

    /**
     * Parses the block at [offset].
     *
     * Returns null when there is no readable block there. [fileOffset] is
     * where the block sits in the file, which only affects what the returned
     * block reports about itself.
     */
    fun read(
        bytes: ByteArray,
        offset: Int,
        fileOffset: Long,
        options: DecodeOptions,
    ): RawTagBlock? {
        val total = blockSizeAt(bytes, offset)
        if (total < 0) return null
        if (total > bytes.size - offset) return null

        val major = bytes[offset + 3].toInt() and 0xFF
        val format = when (major) {
            2 -> TagFormat.ID3V2_2
            3 -> TagFormat.ID3V2_3
            4 -> TagFormat.ID3V2_4
            else -> return null
        }
        val flags = bytes[offset + 5].toInt() and 0xFF
        val declaredSize = readSyncsafe(bytes, offset + 6) ?: return null

        // A footer only serves to find the tag from its end. The header has
        // said everything already, so a footer that differs changes nothing.

        // A tag compressed as a whole is a version 2.2 feature that no writer
        // ever produced, and the specification does not say how to undo it.
        if (major == 2 && flags and 0x40 != 0) return null

        val bodyStart = offset + HEADER_SIZE
        val bodyEnd = bodyStart + minOf(declaredSize, bytes.size - bodyStart)
        if (bodyEnd <= bodyStart) {
            return RawTagBlock(format, fileOffset, total.toLong(), emptyList())
        }
        options.checkAllocation(
            (bodyEnd - bodyStart).toLong(),
            "reading an ID3v2 tag body",
        )

        // Version 2.3 and earlier unsynchronise the whole block, so it has to
        // be undone before anything is read. Version 2.4 moved the flag to
        // each frame, which is why this only runs for the older versions.
        var body = bytes.copyOfRange(bodyStart, bodyEnd)
        if (flags and 0x80 != 0 && major < 4) {
            body = undoUnsynchronisation(body)
        }

        var position = 0
        if (flags and 0x40 != 0) {
            position = skipExtendedHeader(body, major)
            if (position == 0) return null
        }

        val entries = EntryList(EntryBudget(options.maxAllocationBytes))
        readFrames(body, position, body.size, major, entries, 0, options,
            globalUnsynchronised = major == 4 && flags and 0x80 != 0)

        return RawTagBlock(format, fileOffset, total.toLong(), entries.snapshot())
    }

    /** Parses both top-level and embedded frames with the same flag rules. */
    private fun readFrames(
        body: ByteArray,
        from: Int,
        end: Int,
        major: Int,
        entries: MutableList<RawTagEntry>,
        chapterDepth: Int,
        options: DecodeOptions,
        globalUnsynchronised: Boolean = false,
    ) {
        var position = from
        val nameSize = if (major == 2) 3 else 4
        val headerSize = if (major == 2) 6 else 10
        val used = usedEnd(body, from, end)
        while (position <= end - headerSize) {
            // Padding is a run of zero bytes, and it means the frames are over.
            if (body[position].toInt() == 0) break

            val dataStart = position + headerSize
            val size = when (major) {
                2 -> readUInt24(body, position + 3)
                4 -> frameSize24(body, position, end, used)
                else -> readUInt32(body, position + 4)
            }
            val flags = if (major < 3) 0 else {
                ((body[position + 8].toInt() and 0xFF) shl 8) or (body[position + 9].toInt() and 0xFF)
            }
            val name = frameName(body, position, nameSize)
            // Text frames of a v2.2 tag were sometimes copied into a newer
            // one with their three-letter name and a zero after it.
            val oldName = if (major >= 3 && name.isEmpty() && body[position + 3].toInt() == 0) {
                frameName(body, position, 3)
            } else ""

            if (size < 0 || size > end - dataStart) {
                // A last frame that was cut short is kept as far as it goes.
                if (name.isNotEmpty() && dataStart < end) {
                    entries.add(unreadable(name, storedFrame(body, position, dataStart, end, major, flags, globalUnsynchronised)))
                }
                break
            }
            val dataEnd = dataStart + size
            position = dataEnd
            if (size == 0) continue

            val stored = storedFrame(body, dataStart - headerSize, dataStart, dataEnd, major, flags, globalUnsynchronised)
            if (name.isEmpty()) {
                val mapped = if (oldName.isEmpty()) null else Id3v22Frames.identifier(oldName, major)
                if (mapped != null && mapped.startsWith("T")) {
                    readFrame(mapped, body, dataStart, dataEnd, major, stored, entries, chapterDepth, options)
                } else {
                    val shown = oldName.ifEmpty { TagText.decodeLatin1(body, dataStart - headerSize, nameSize, options) }
                    entries.add(unreadable(shown, stored))
                }
                continue
            }
            readFrame(name, body, dataStart, dataEnd, major, stored, entries, chapterDepth, options)
        }
    }

    /**
     * A version 2.4 frame under the tag-wide unsynchronisation flag is still
     * unsynchronised, which its own flag then records, because the tag it is
     * written into may not be.
     */
    private fun storedFrame(
        body: ByteArray,
        header: Int,
        from: Int,
        to: Int,
        major: Int,
        flags: Int,
        globalUnsynchronised: Boolean,
    ): Id3StoredFrame {
        val nameSize = if (major == 2) 3 else 4
        return Id3StoredFrame(
            major, body.copyOfRange(header, header + nameSize),
            if (globalUnsynchronised) flags or 0x0002 else flags, body, from, to,
        )
    }

    /** A frame nobody can interpret here, kept with its flags and its stored payload. */
    private fun unreadable(name: String, stored: Id3StoredFrame): RawTagEntry {
        stored.entryCount = 1
        return RawTagEntry(name, binary = stored.payload(), id3FrameFlags = stored.flags)
            .withId3Frame(stored).markUnreadableId3Frame()
    }

    /** Undoes what the frame flags announce, parses the frame and links its entries to it. */
    private fun readFrame(
        name: String,
        body: ByteArray,
        dataStart: Int,
        dataEnd: Int,
        major: Int,
        stored: Id3StoredFrame,
        entries: MutableList<RawTagEntry>,
        chapterDepth: Int,
        options: DecodeOptions,
    ) {
        // The two versions put the same flags in different bits, and then
        // write the extra bytes those flags announce in a different order.
        // Both differences matter, so both are here.
        val flags = stored.flags
        val reserved = when (major) {
            4 -> flags and 0x8FB0
            3 -> flags and 0x1F1F
            else -> 0
        }
        if (reserved != 0) {
            entries.add(unreadable(name, stored))
            return
        }
        if (major >= 3 && flags and (if (major == 4) 0x000C else 0x00C0) != 0) {
            // Compressed and encrypted frames need inflate or a
            // format-specific decryptor, which this module does not carry, and
            // parsing their payload as clear text would be wrong. They are
            // kept exactly as stored, so rewriting the tag does not lose them.
            stored.entryCount = 1
            entries.add(RawTagEntry(name, binary = stored.payload(), id3FrameFlags = flags).withId3Frame(stored))
            return
        }
        var data = body
        var start = dataStart
        var end = dataEnd
        if (major == 4 && flags and 0x0002 != 0) {
            data = undoUnsynchronisation(stored.payload())
            start = 0
            end = data.size
        }
        if (major >= 3 && flags and (if (major == 4) 0x0040 else 0x0020) != 0) start++
        if (major == 4 && flags and 0x0001 != 0) start += 4
        if (start == end) return

        val before = entries.size
        val complete = start < end && parseFrame(name, data, start, end, major, entries, chapterDepth, options)
        if (entries.size == before) {
            if (!complete) entries.add(unreadable(name, stored))
            return
        }
        stored.entryCount = entries.size - before
        stored.damaged = !complete
        for (index in before until entries.size) entries[index].withId3Frame(stored)
    }

    /** One past the last byte that is not zero, so everything behind it is padding. */
    internal fun usedEnd(body: ByteArray, from: Int, end: Int): Int {
        var at = end
        while (at > from && body[at - 1].toInt() == 0) at--
        return at
    }

    /**
     * The size of the v2.4 frame whose header is at [at].
     *
     * It should be syncsafe, but several programs wrote an ordinary 32-bit
     * number. A byte above 127 can only be the second kind. Where both
     * readings are possible, the one that ends at another frame, at the
     * padding or at the end of the tag is the one that was meant.
     */
    internal fun frameSize24(body: ByteArray, at: Int, end: Int, used: Int): Int {
        val plain = readUInt32(body, at + 4)
        val syncsafe = readSyncsafe(body, at + 4) ?: return plain
        val dataStart = at + 10
        if (plain == syncsafe || plain !in 0..(end - dataStart)) return syncsafe
        if (syncsafe > end - dataStart) return plain
        fun endsWell(next: Int): Boolean {
            if (next >= used) return true
            if (next > end - 10 || frameName(body, next, 4).isEmpty()) return false
            val size = readSyncsafe(body, next + 4) ?: readUInt32(body, next + 4)
            return size in 0..(end - next - 10)
        }
        return if (!endsWell(dataStart + syncsafe) && endsWell(dataStart + plain)) plain else syncsafe
    }

    /** Text frames, by name. Three of the iTunes ones do not begin with a T. */
    internal fun isTextFrame(name: String): Boolean = name.startsWith("T") || when (name) {
        "GRP1", "GP1", "MVNM", "MVN", "MVIN", "MVI", "WFED", "WFD" -> true
        else -> false
    }

    /** The frame identifier, or an empty string when the bytes are not one. */
    private fun frameName(body: ByteArray, at: Int, length: Int): String {
        val chars = CharArray(length)
        for (i in 0 until length) {
            val code = body[at + i].toInt() and 0xFF
            val valid = (code in 'A'.code..'Z'.code) || (code in '0'.code..'9'.code)
            if (!valid) return ""
            chars[i] = code.toChar()
        }
        return chars.concatToString()
    }

    /** Reads one clear frame. False when some or all of it could not be interpreted. */
    private fun parseFrame(
        name: String,
        body: ByteArray,
        start: Int,
        end: Int,
        major: Int,
        into: MutableList<RawTagEntry>,
        chapterDepth: Int,
        options: DecodeOptions,
    ): Boolean {
        val isText = isTextFrame(name)
        val carriesEncoding = isText || when (name) {
            "WXX", "WXXX", "COM", "COMM", "ULT", "USLT", "PIC", "APIC" -> true
            else -> false
        }
        // Encodings 2 and 3 belong to version 2.4, but writers use them in
        // older tags too, and they mean the same there.
        val encoding = body[start].toInt() and 0xFF
        if (carriesEncoding && encoding !in TagText.LATIN1..TagText.UTF8) return false
        val text = Id3FrameText(body, encoding, options)
        return when {
            // Text frames, which is most of them. TXXX carries its own key.
            name == "TXX" || name == "TXXX" -> readUserText(name, body, start, end, major, into, text)

            isText -> forEachTextValue(body, start + 1, end, major, text) { value ->
                into.add(RawTagEntry(name, text = value))
            }

            name == "WXX" || name == "WXXX" ->
                readUserUrl(name, body, start, end, into, text, options)

            // The other URL frames hold one Latin-1 string and nothing else.
            name.startsWith("W") ->
                into.add(RawTagEntry(name, text = TagText.decodeLatin1(body, start, end - start, options)))

            name == "COM" || name == "COMM" || name == "ULT" || name == "USLT" ->
                readCommentLike(name, body, start, end, into, text, options)

            name == "PIC" || name == "APIC" ->
                readPicture(name, body, start, end, into, text, options)

            name == "UFI" || name == "UFID" ->
                readUniqueFileId(name, body, start, end, into, options)

            name == "CHAP" ->
                readChapter(name, body, start, end, major, into, chapterDepth, options)

            // The table of contents, CTOC, only orders chapters that are
            // already in their own frames, so like every frame without a
            // model it is kept raw.
            else -> into.add(RawTagEntry(name, binary = body.copyOfRange(start, end)))
        }
    }

    /**
     * Splits the values of a text frame.
     *
     * Version 2.4 allows several values in one frame, separated by the
     * encoding's terminator. Earlier versions hold one value, and a null in
     * the middle of one of those is a writer's mistake rather than a
     * separator, so only version 2.4 splits. False when a value is malformed.
     */
    private inline fun forEachTextValue(
        body: ByteArray,
        start: Int,
        end: Int,
        major: Int,
        text: Id3FrameText,
        consume: (String) -> Unit,
    ): Boolean {
        if (major < 4) {
            consume(text.decodeTerminated(start, end) ?: return false)
            return true
        }
        val terminatorSize = TagText.terminatorSize(text.encoding)
        var complete = true
        var position = start
        while (position < end) {
            // A single zero byte behind wide text is half a terminator.
            if (terminatorSize == 2 && position == end - 1 && body[position].toInt() == 0) break
            val terminator = TagText.findTerminator(body, position, end, text.encoding)
            val value = text.decode(position, terminator)
            if (value == null) complete = false else consume(value)
            position = terminator + terminatorSize
        }
        return complete
    }

    private fun readUserText(
        name: String,
        body: ByteArray,
        start: Int,
        end: Int,
        major: Int,
        into: MutableList<RawTagEntry>,
        text: Id3FrameText,
    ): Boolean {
        val descriptionEnd = TagText.findTerminator(body, start + 1, end, text.encoding)
        val description = text.decode(start + 1, descriptionEnd) ?: return false
        val valueStart = descriptionEnd + TagText.terminatorSize(text.encoding)
        if (valueStart > end) return false
        if (valueStart == end) return into.add(RawTagEntry(name, text = "", description = description))
        return forEachTextValue(body, valueStart, end, major, text) { value ->
            into.add(RawTagEntry(name, text = value, description = description))
        }
    }

    private fun readUserUrl(
        name: String,
        body: ByteArray,
        start: Int,
        end: Int,
        into: MutableList<RawTagEntry>,
        text: Id3FrameText,
        options: DecodeOptions,
    ): Boolean {
        val descriptionEnd = TagText.findTerminator(body, start + 1, end, text.encoding)
        val description = text.decode(start + 1, descriptionEnd) ?: return false
        val valueStart = descriptionEnd + TagText.terminatorSize(text.encoding)
        if (valueStart > end) return false
        // The URL itself is always Latin-1, whatever the description used.
        val value = TagText.decodeLatin1(body, valueStart, end - valueStart, options)
        return into.add(RawTagEntry(name, text = value, description = description))
    }

    /** Comments and unsynchronised lyrics share a layout. */
    private fun readCommentLike(
        name: String,
        body: ByteArray,
        start: Int,
        end: Int,
        into: MutableList<RawTagEntry>,
        text: Id3FrameText,
        options: DecodeOptions,
    ): Boolean {
        if (end - start < 4) return false
        val language = TagText.decodeLatin1(body, start + 1, 3, options)
        val descriptionEnd = TagText.findTerminator(body, start + 4, end, text.encoding)
        val description = text.decode(start + 4, descriptionEnd) ?: return false
        val valueStart = descriptionEnd + TagText.terminatorSize(text.encoding)
        if (valueStart > end) return false
        val value = text.decodeTerminated(valueStart, end) ?: return false
        return into.add(RawTagEntry(name, text = value, language = language, description = description))
    }

    private fun readUniqueFileId(
        name: String,
        body: ByteArray,
        start: Int,
        end: Int,
        into: MutableList<RawTagEntry>,
        options: DecodeOptions,
    ): Boolean {
        val ownerEnd = TagText.findTerminator(body, start, end, TagText.LATIN1)
        val owner = TagText.decodeLatin1(body, start, ownerEnd - start, options)
        val valueStart = ownerEnd + 1
        if (valueStart > end) return false
        // Identifiers are binary. The text view is useful for owners whose
        // convention uses text, and the complete bytes remain available.
        val raw = body.copyOfRange(valueStart, end)
        return into.add(
            RawTagEntry(
                name,
                text = TagText.decodeLatin1(raw, 0, raw.size, options),
                binary = raw,
                description = owner,
            ),
        )
    }

    private fun readPicture(
        name: String,
        body: ByteArray,
        start: Int,
        end: Int,
        into: MutableList<RawTagEntry>,
        text: Id3FrameText,
        options: DecodeOptions,
    ): Boolean {
        var position = start + 1
        val mimeType: String
        if (name == "PIC") {
            // Version 2.2 stores a three-character image format such as JPG.
            if (position + 3 > end) return false
            val kind = TagText.decodeLatin1(body, position, 3, options)
            mimeType = when (kind.uppercase()) {
                "JPG" -> "image/jpeg"
                "PNG" -> "image/png"
                "GIF" -> "image/gif"
                "BMP" -> "image/bmp"
                "WEB" -> "image/webp"
                LINK -> LINK
                else -> "image/$kind"
            }
            position += 3
        } else {
            val mimeEnd = TagText.findTerminator(body, position, end, TagText.LATIN1)
            val stated = TagText.decodeLatin1(body, position, mimeEnd - position, options)
            // Writers that put "JPEG" or "PNG" here instead of a media type
            // are common enough to be worth understanding.
            mimeType = when {
                stated == LINK || stated.contains('/') -> stated
                stated.equals("JPEG", true) || stated.equals("JPG", true) -> "image/jpeg"
                stated.equals("PNG", true) -> "image/png"
                stated.isEmpty() -> "image/jpeg"
                else -> "image/${stated.lowercase()}"
            }
            position = mimeEnd + 1
        }
        if (position >= end) return false
        val pictureType = body[position].toInt() and 0xFF
        position += 1
        val descriptionEnd = TagText.findTerminator(body, position, end, text.encoding)
        val description = text.decode(position, descriptionEnd) ?: return false
        val dataStart = descriptionEnd + TagText.terminatorSize(text.encoding)
        if (dataStart >= end) return false
        return into.add(
            RawTagEntry(
                name,
                text = mimeType,
                binary = body.copyOfRange(dataStart, end),
                description = description,
                language = pictureType.toString(),
            ),
        )
    }

    /** The media type of a picture frame that holds a URL instead of an image. */
    const val LINK: String = "-->"

    /**
     * Reads a chapter frame, which carries its own frames inside it.
     *
     * The layout is an identifier, four timing fields, and then a run of
     * ordinary frames that describe the chapter. The nested title is the one
     * worth having.
     */
    private fun readChapter(
        name: String,
        body: ByteArray,
        start: Int,
        end: Int,
        major: Int,
        into: MutableList<RawTagEntry>,
        chapterDepth: Int,
        options: DecodeOptions,
    ): Boolean {
        if (chapterDepth >= MAX_CHAPTER_DEPTH) return false
        val idEnd = TagText.findTerminator(body, start, end, TagText.LATIN1)
        val id = TagText.decodeLatin1(body, start, idEnd - start, options)
        var position = idEnd + 1
        if (position < 0 || position > end - 16) return false
        val startTime = readUInt32(body, position).toLong() and 0xFFFF_FFFFL
        val endTime = readUInt32(body, position + 4).toLong() and 0xFFFF_FFFFL
        if (id.isEmpty() || endTime < startTime) return false
        position += 16

        val nested = EntryList((into as? EntryList)?.budget ?: EntryBudget(options.maxAllocationBytes))
        readNestedFrames(body, position, end, major, nested, chapterDepth, options)

        val title = nested.firstOrNull { it.key == "TIT2" || it.key == "TT2" }?.text
        // Chapters are carried as one entry whose text is the title and whose
        // language holds the timing, so the raw view stays flat. The frame
        // body is kept as well, because the frames nested in it carry more
        // than a title, chapter artwork among them.
        return into.add(
            RawTagEntry(
                name,
                text = title,
                binary = body.copyOfRange(start, end),
                description = id,
                language = "$startTime..$endTime",
            ),
        )
    }

    /** Reads the frames nested inside a chapter, from [from] to [end]. */
    private fun readNestedFrames(
        body: ByteArray,
        from: Int,
        end: Int,
        major: Int,
        into: MutableList<RawTagEntry>,
        chapterDepth: Int,
        options: DecodeOptions,
    ) {
        readFrames(body, from, end, major, into, chapterDepth + 1, options)
    }

    /** The pictures nested in a chapter entry's stored frame body. */
    private fun chapterPicturesOf(entry: RawTagEntry, format: TagFormat, options: DecodeOptions): List<TagPicture> {
        val body = entry.binary ?: return emptyList()
        val major = when (format) {
            TagFormat.ID3V2_3 -> 3
            TagFormat.ID3V2_4 -> 4
            else -> return emptyList()
        }
        val idEnd = TagText.findTerminator(body, 0, body.size, TagText.LATIN1)
        val framesStart = idEnd + 1 + 16
        if (framesStart > body.size) return emptyList()
        val nested = EntryList(EntryBudget(options.maxAllocationBytes))
        readNestedFrames(body, framesStart, body.size, major, nested, 0, options)
        return picturesOf(RawTagBlock(format, 0, 0, nested.snapshot()))
    }

    /**
     * Metadata entries are objects in addition to the bytes already held by
     * the tag body. Charge a conservative amount for each one so a tag made
     * of millions of one-byte frames reaches the caller's allocation ceiling
     * through a typed failure instead of exhausting the heap.
     */
    private class EntryBudget(private val limit: Long) {
        private var count = 0L

        fun consume() {
            val requested = if (count >= Long.MAX_VALUE / 64L) {
                Long.MAX_VALUE
            } else {
                (count + 1L) * 64L
            }
            if (requested > limit) {
                throw AllocationGuardException(
                    "remembering ID3v2 tag entries",
                    requested,
                    limit,
                )
            }
            count++
        }
    }

    private class EntryList(
        internal val budget: EntryBudget,
        private val values: ArrayList<RawTagEntry> = ArrayList(),
    ) : MutableList<RawTagEntry> by values {

        override val size: Int get() = values.size

        override fun get(index: Int): RawTagEntry = values[index]

        override fun add(element: RawTagEntry): Boolean {
            budget.consume()
            return values.add(element)
        }

        override fun add(index: Int, element: RawTagEntry) {
            budget.consume()
            values.add(index, element)
        }

        override fun addAll(elements: Collection<RawTagEntry>): Boolean {
            repeat(elements.size) { budget.consume() }
            return values.addAll(elements)
        }

        override fun addAll(index: Int, elements: Collection<RawTagEntry>): Boolean {
            repeat(elements.size) { budget.consume() }
            return values.addAll(index, elements)
        }

        fun snapshot(): List<RawTagEntry> = values.toList()
    }

    /** Turns the chapter entries of a block into the modelled form. */
    fun chaptersOf(block: RawTagBlock, options: DecodeOptions = DecodeOptions.DEFAULT): List<TagChapter> {
        val chapters = ArrayList<TagChapter>()
        for (entry in block.entries) {
            if (entry.key != "CHAP" || entry.id3FrameFlags != null) continue
            val timing = entry.language ?: continue
            val separator = timing.indexOf("..")
            if (separator <= 0) continue
            val start = timing.substring(0, separator).toLongOrNull() ?: continue
            val finish = timing.substring(separator + 2).toLongOrNull() ?: -1L
            val id = entry.description ?: continue
            val end = if (finish == 0xFFFF_FFFFL) -1L else finish
            if (id.isEmpty() || start < 0 || (end != -1L && end < start)) continue
            val pictures = chapterPicturesOf(entry, block.format, options)
            val major = if (block.format == TagFormat.ID3V2_3) 3 else 4
            val source = entry.binary?.let { Id3ChapterSource(it, major, entry.text, pictures, options) }
            chapters.add(
                TagChapter(
                    id = id,
                    startMillis = start,
                    endMillis = end,
                    title = entry.text,
                    pictures = pictures,
                ).withId3Source(source),
            )
        }
        return chapters.sortedBy { it.startMillis }
    }

    /** True for a picture frame whose data is the address of an image. */
    fun isPictureLink(entry: RawTagEntry): Boolean = (entry.key == "APIC" || entry.key == "PIC") && entry.text == LINK

    /** Turns the picture entries of a block into the modelled form. */
    fun picturesOf(block: RawTagBlock): List<TagPicture> {
        val pictures = ArrayList<TagPicture>()
        for (entry in block.entries) {
            if (entry.key != "APIC" && entry.key != "PIC") continue
            // A frame that was not read is not an image, and neither is a link.
            if (entry.id3FrameFlags != null || isPictureLink(entry)) continue
            val data = entry.binary ?: continue
            pictures.add(
                TagPicture(
                    type = PictureType.fromCode(entry.language?.toIntOrNull() ?: 3),
                    mimeType = entry.text ?: "image/jpeg",
                    description = entry.description ?: "",
                    bytes = data,
                ),
            )
        }
        return pictures
    }

    /**
     * Skips the extended header and returns where the frames start.
     *
     * The two versions that have one disagree about whether its size field
     * counts itself, which is the kind of detail that makes a reader written
     * against one version fail on the other.
     */
    private fun skipExtendedHeader(body: ByteArray, major: Int): Int {
        if (body.size < 4) return 0
        return if (major == 4) {
            // Version 2.4: syncsafe, and the size includes itself.
            val size = readSyncsafe(body, 0) ?: return 0
            if (size in 6..body.size) size else 0
        } else {
            // Version 2.3: a plain integer, and the size excludes itself.
            val size = readUInt32(body, 0)
            if (size in 6..(body.size - 4)) size + 4 else 0
        }
    }

    /**
     * Undoes unsynchronisation, which replaces every `FF 00` with `FF`.
     *
     * The transformation exists so that a player looking for an MPEG frame
     * sync never finds one inside a tag. It has to be undone before the frames
     * can be read.
     */
    fun undoUnsynchronisation(bytes: ByteArray): ByteArray {
        var found = false
        var i = 0
        while (i + 1 < bytes.size) {
            if ((bytes[i].toInt() and 0xFF) == 0xFF && bytes[i + 1].toInt() == 0) {
                found = true
                break
            }
            i++
        }
        if (!found) return bytes

        val out = ByteArray(bytes.size)
        var written = 0
        var read = 0
        while (read < bytes.size) {
            val b = bytes[read]
            out[written++] = b
            read++
            if ((b.toInt() and 0xFF) == 0xFF && read < bytes.size && bytes[read].toInt() == 0) {
                read++
            }
        }
        return out.copyOf(written)
    }

    /**
     * Reads a syncsafe integer, which holds seven bits in each byte.
     *
     * Returns null when a byte has its top bit set, because that is not a
     * syncsafe integer and reading it as one would give a wrong size.
     */
    fun readSyncsafe(bytes: ByteArray, at: Int): Int? {
        if (at < 0 || at > bytes.size - 4) return null
        var value = 0
        for (i in 0 until 4) {
            val b = bytes[at + i].toInt() and 0xFF
            if (b and 0x80 != 0) return null
            value = (value shl 7) or b
        }
        return value
    }

    private fun readUInt32(bytes: ByteArray, at: Int): Int {
        if (at < 0 || at > bytes.size - 4) return -1
        return ((bytes[at].toInt() and 0xFF) shl 24) or
            ((bytes[at + 1].toInt() and 0xFF) shl 16) or
            ((bytes[at + 2].toInt() and 0xFF) shl 8) or
            (bytes[at + 3].toInt() and 0xFF)
    }

    private fun readUInt24(bytes: ByteArray, at: Int): Int {
        if (at < 0 || at > bytes.size - 3) return -1
        return ((bytes[at].toInt() and 0xFF) shl 16) or
            ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            (bytes[at + 2].toInt() and 0xFF)
    }
}

package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.AudioContainer
import io.github.yuroyami.kiteaudio.codec.AllocationGuardException
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.rethrowUnlessAboutTheFile
import io.github.yuroyami.kiteaudio.codec.internal.container.RiffSizeTable
import io.github.yuroyami.kiteaudio.codec.internal.container.WaveReader
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat

/**
 * Finds every tag block a file holds.
 *
 * Tags live in three places. Some sit in front of the audio, some sit behind
 * it, and some are chunks inside the container itself. A file can have all
 * three at once, so this looks in all three places rather than stopping at the
 * first block it finds.
 *
 * Only the head and the tail of the file are read. A tag block is small, and
 * loading a two-hour recording to find a title would be absurd.
 */
internal object TagLocator {

    fun findAll(reader: SourceReader, container: AudioContainer?): List<RawTagBlock> {
        val blocks = BlockList(reader.options)
        val size = reader.size
        if (size == 0L) return blocks

        val containerOffset = readLeading(reader, blocks)
        if (size > 0) readTrailing(reader, size, blocks)

        val containerReader = if (containerOffset > 0) {
            SourceReader(
                source = reader.source,
                options = reader.options,
                baseOffset = reader.absoluteOffset(containerOffset),
            )
        } else {
            reader
        }
        val embedded = BlockList(reader.options)
        when (container) {
            AudioContainer.WAV -> readRiffChunks(containerReader, embedded, rf64 = false)
            AudioContainer.RF64 -> readRiffChunks(containerReader, embedded, rf64 = true)
            AudioContainer.AIFF -> readAiffChunks(containerReader, embedded)
            AudioContainer.FLAC -> readFlacBlocks(containerReader, embedded)
            AudioContainer.OGG -> readOggBlocks(containerReader, embedded)
            AudioContainer.MP4 -> readMp4Ilst(containerReader, embedded)
            AudioContainer.DSF -> readDsfMetadata(containerReader, embedded)
            AudioContainer.DFF -> readDffId3(containerReader, embedded)
            AudioContainer.MATROSKA -> embedded.addAll(
                io.github.yuroyami.kiteaudio.codec.internal.container.MatroskaContainer.tags(containerReader, containerReader.options),
            )
            else -> Unit
        }
        // An ID3v2.4 block at the end of a DSF file is found from both ends.
        val found = blocks.mapTo(HashSet()) { it.offset to it.format }
        for (block in embedded) {
            val shifted = shift(block, containerReader.baseOffset)
            if (found.add(shifted.offset to shifted.format)) blocks.add(shifted)
        }

        return blocks.sortedBy { it.offset }
    }

    /** The blocks found so far. A file can hold any number of small ones, so their total is checked as it grows. */
    private class BlockList(
        private val options: DecodeOptions,
        private val blocks: ArrayList<RawTagBlock> = ArrayList(),
    ) : MutableList<RawTagBlock> by blocks {
        private var retained = 0L

        override fun add(element: RawTagBlock): Boolean {
            retained += BLOCK_BYTES + element.size
            // The one block of an ordinary file was checked when it was read.
            if (blocks.isNotEmpty()) options.checkAllocation(retained, "keeping ${blocks.size + 1} tag blocks")
            return blocks.add(element)
        }

        override fun addAll(elements: Collection<RawTagBlock>): Boolean {
            for (element in elements) add(element)
            return elements.isNotEmpty()
        }
    }

    /** About what one block takes besides its contents. */
    private const val BLOCK_BYTES = 100L

    /**
     * Reads blocks in front of the container and returns where it begins.
     *
     * More than one ID3 block is legal and occurs after repeated edits, so
     * each successfully parsed block advances to the next rather than making
     * the first one hide every block after it.
     */
    private fun readLeading(reader: SourceReader, into: MutableList<RawTagBlock>): Long {
        val header = ByteArray(Id3v2Reader.HEADER_SIZE)
        var offset = 0L
        while (true) {
            reader.seek(offset)
            if (reader.readSome(header, 0, header.size) < header.size) break
            val id3Size = Id3v2Reader.blockSizeAt(header, 0)
            if (id3Size <= 0 || reader.size >= 0 && id3Size.toLong() > reader.size - offset) {
                if (startsWith(header, "ID3")) into.add(unreadable(TagFormat.ID3V2_4, reader.absoluteOffset(offset), header))
                break
            }
            reader.options.checkAllocation(id3Size.toLong(), "reading a leading ID3v2 block")
            val block = ByteArray(id3Size)
            reader.seek(offset)
            if (reader.readSome(block, 0, id3Size) != id3Size) break
            val parsed = Id3v2Reader.read(
                block,
                0,
                reader.absoluteOffset(offset),
                reader.options,
            )
            into.add(parsed ?: unreadableId3(block, reader.absoluteOffset(offset)))
            if (offset > Long.MAX_VALUE - id3Size) {
                throw CorruptStreamException("the leading tag chain overflows 64-bit offsets", offset)
            }
            offset += id3Size
        }

        // A standalone APE file can carry its tag at the front instead. Check
        // at the current front too, so an ID3 block before it does not hide it.
        val apeHeader = readRange(reader, offset, ApeTag.FOOTER_SIZE)
        if (apeHeader != null) {
            val declared = declaredApeSize(apeHeader)
            if (declared > 0 &&
                (reader.size < 0 || declared.toLong() <= reader.size - offset)
            ) {
                reader.options.checkAllocation(declared.toLong(), "reading a leading APE tag")
                val block = readRange(reader, offset, declared)
                if (block != null) {
                    ApeTag.readStartingAt(block, 0, reader.options)?.let {
                        into.add(shift(it, reader.absoluteOffset(offset)))
                        offset += declared
                    }
                }
            }
        }
        return offset
    }

    private fun startsWith(bytes: ByteArray, magic: String): Boolean =
        bytes.size >= magic.length && magic.indices.all { (bytes[it].toInt() and 0xFF) == magic[it].code }

    /**
     * Records a tag that is there and cannot be read. Without it a writer
     * would put a second tag beside this one, and the old text would come
     * back to life in every reader that is less strict.
     */
    private fun unreadable(format: TagFormat, offset: Long, bytes: ByteArray): RawTagBlock = RawTagBlock(
        format, offset, bytes.size.toLong(),
        listOf(RawTagEntry("<unreadable tag>", binary = bytes).markUnreadableTag()),
    )

    private fun unreadableId3(bytes: ByteArray, offset: Long): RawTagBlock = unreadable(
        when (bytes[3].toInt()) {
            2 -> TagFormat.ID3V2_2
            3 -> TagFormat.ID3V2_3
            else -> TagFormat.ID3V2_4
        },
        offset,
        bytes,
    )

    /** Reads the ID3 tag a chunk holds. A chunk of zeros is an empty one. */
    private fun readId3Chunk(reader: SourceReader, body: ByteArray, offset: Long, into: MutableList<RawTagBlock>) {
        val block = Id3v2Reader.read(body, 0, offset, reader.options)
        if (block != null) {
            into.add(block)
        } else if (body.any { it.toInt() != 0 }) {
            into.add(if (body.size > 3) unreadableId3(body, offset) else unreadable(TagFormat.ID3V2_4, offset, body))
        }
    }

    /**
     * Reads the blocks that sit behind the audio, peeling them off the end.
     *
     * The order they appear in varies between writers, so rather than assume
     * one, this takes whatever is at the current end of the file and moves the
     * end backwards past it. That handles an APE tag before an ID3v1 block,
     * a Lyrics3 block between them, and any other order somebody produced.
     * Real files stack three or four, so it stops after [MAX_STACKED_TAGS].
     */
    private fun readTrailing(reader: SourceReader, size: Long, into: MutableList<RawTagBlock>) {
        val tail = TailWindow(reader)
        var end = size
        var stacked = 0
        while (end > 0 && stacked++ < MAX_STACKED_TAGS) {
            val before = end
            tail.end = end

            if (end >= Id3v1.SIZE && !isApeHeaderTail(tail, end)) {
                tail.read(end - Id3v1.SIZE, Id3v1.SIZE)?.let { bytes ->
                    Id3v1.read(bytes, 0)?.let { block ->
                        into.add(shift(block, reader.absoluteOffset(end - Id3v1.SIZE)))
                        end -= Id3v1.SIZE
                    }
                }
            }
            if (end != before) {
                continue
            }

            if (end >= ApeTag.FOOTER_SIZE) {
                val footer = tail.read(end - ApeTag.FOOTER_SIZE, ApeTag.FOOTER_SIZE)
                val total = footer?.let { trailingApeSize(it) } ?: -1L
                if (footer != null && startsWith(footer, "APETAGEX") && total !in 1..end) {
                    into.add(unreadable(TagFormat.APEV2, reader.absoluteOffset(end - footer.size), footer))
                    end -= footer.size
                } else if (total in 1..end && total <= Int.MAX_VALUE) {
                    reader.options.checkAllocation(total, "reading a trailing APE tag")
                    tail.read(end - total, total.toInt())?.let { bytes ->
                        val at = reader.absoluteOffset(end - total)
                        val block = ApeTag.findEndingAt(bytes, bytes.size, reader.options)
                        into.add(if (block != null) shift(block, at) else unreadable(TagFormat.APEV2, at, bytes))
                        end -= total
                    }
                }
            }
            if (end != before) {
                continue
            }

            if (end >= 15) {
                val trailer = tail.read(end - 15, 15)
                val total = trailer?.let { trailingLyricsSize(it) } ?: -1
                if (total > 0 && total.toLong() <= end) {
                    reader.options.checkAllocation(total.toLong(), "reading a Lyrics3 tag")
                    tail.read(end - total, total)?.let { bytes ->
                        Lyrics3.findEndingAt(bytes, bytes.size)?.let { block ->
                            into.add(shift(block, reader.absoluteOffset(end - total)))
                            end -= total
                        }
                    }
                }
            }
            if (end != before) {
                continue
            }

            // An ID3v2.4 block may be appended, in which case its footer is
            // the last thing before whatever came after it.
            if (end >= Id3v2Reader.HEADER_SIZE) {
                val footer = tail.read(end - Id3v2Reader.HEADER_SIZE, Id3v2Reader.HEADER_SIZE)
                footer?.let { actualFooter ->
                    val total = appendedId3Size(actualFooter)
                    if (total > 0 && total.toLong() <= end) {
                        val start = end - total
                        val header = tail.read(start, Id3v2Reader.HEADER_SIZE)
                        val mirrorsHeader = header?.let { candidate ->
                            Id3v2Reader.blockSizeAt(candidate, 0) == total &&
                                (3 until Id3v2Reader.HEADER_SIZE).all {
                                    candidate[it] == actualFooter[it]
                                }
                        } == true
                        if (mirrorsHeader) {
                            reader.options.checkAllocation(
                                total.toLong(),
                                "reading an appended ID3v2 tag",
                            )
                            tail.read(start, total)?.let { bytes ->
                                val at = reader.absoluteOffset(start)
                                into.add(Id3v2Reader.read(bytes, 0, at, reader.options) ?: unreadableId3(bytes, at))
                                end -= total
                            }
                        }
                    }
                }
            }
            if (end == before) break
        }
    }

    /**
     * True when the 128 bytes before [end] only look like an ID3v1 block
     * because an APE tag of 131 bytes starts three bytes earlier: the word
     * `APETAGEX` that opens it holds `TAG`.
     */
    private fun isApeHeaderTail(tail: TailWindow, end: Long): Boolean {
        val start = end - Id3v1.SIZE - 3
        return start >= 0 &&
            tail.read(start, 8)?.let { startsWith(it, "APETAGEX") } == true &&
            tail.read(end - ApeTag.FOOTER_SIZE, 8)?.let { startsWith(it, "APETAGEX") } == true
    }

    /**
     * Reads ranges near the current end of a file, which moves toward the front.
     *
     * [SourceReader] fills its buffer forward, so each step back would load a
     * buffer again. This one keeps the bytes in front of [end] instead.
     */
    private class TailWindow(private val reader: SourceReader) {
        var end = 0L
        private val capacity = minOf(64L * 1024, reader.options.maxAllocationBytes)
        private var bytes = ByteArray(0)
        private var start = 0L

        fun read(at: Long, count: Int): ByteArray? {
            if (at < 0 || count < 0 || at + count > end) return null
            if (!holds(at, count) && end - at <= capacity) {
                start = maxOf(0L, end - capacity)
                bytes = readRange(reader, start, (end - start).toInt()) ?: ByteArray(0)
            }
            if (!holds(at, count)) return readRange(reader, at, count)
            val from = (at - start).toInt()
            return bytes.copyOfRange(from, from + count)
        }

        private fun holds(at: Long, count: Int) = at >= start && at + count <= start + bytes.size
    }

    /** How many tags are peeled off the end of a file. Whatever is in front of them counts as audio. */
    private const val MAX_STACKED_TAGS = 64

    /** Declared total of an appended ID3v2.4 block from its ten-byte footer. */
    private fun appendedId3Size(footer: ByteArray): Int {
        if (footer.size != Id3v2Reader.HEADER_SIZE ||
            footer[0].toInt() != '3'.code ||
            footer[1].toInt() != 'D'.code ||
            footer[2].toInt() != 'I'.code ||
            (footer[3].toInt() and 0xFF) != 4 ||
            (footer[4].toInt() and 0xFF) == 0xFF
        ) {
            return -1
        }
        val flags = footer[5].toInt() and 0xFF
        if (flags and 0x10 == 0 || flags and 0x0F != 0) return -1
        val bodySize = Id3v2Reader.readSyncsafe(footer, 6) ?: return -1
        return bodySize + Id3v2Reader.HEADER_SIZE * 2
    }

    private fun trailingLyricsSize(trailer: ByteArray): Int {
        if (trailer.size != 15) return -1
        val marker = "LYRICS200"
        for (index in marker.indices) {
            if ((trailer[6 + index].toInt() and 0xFF) != marker[index].code) return -1
        }
        var size = 0
        for (index in 0 until 6) {
            val digit = trailer[index].toInt() - '0'.code
            if (digit !in 0..9) return -1
            size = size * 10 + digit
        }
        return size + 15
    }

    private fun trailingApeSize(footer: ByteArray): Long {
        if (footer.size != ApeTag.FOOTER_SIZE) return -1
        val magic = "APETAGEX"
        for (index in magic.indices) {
            if ((footer[index].toInt() and 0xFF) != magic[index].code) return -1
        }
        val body = readU32Le(footer, 12)
        if (body < ApeTag.FOOTER_SIZE) return -1
        val flags = readU32Le(footer, 20)
        return body + if (flags and 0x8000_0000L != 0L) ApeTag.FOOTER_SIZE else 0
    }

    private fun declaredApeSize(header: ByteArray): Int {
        if (header.size < ApeTag.FOOTER_SIZE) return -1
        val magic = "APETAGEX"
        for (i in magic.indices) {
            if ((header[i].toInt() and 0xFF) != magic[i].code) return -1
        }
        val bodySize = readU32Le(header, 12)
        if (bodySize < ApeTag.FOOTER_SIZE) return -1
        val total = bodySize + ApeTag.FOOTER_SIZE
        return if (total <= Int.MAX_VALUE) total.toInt() else -1
    }

    private fun readRange(reader: SourceReader, at: Long, count: Int): ByteArray? {
        if (at < 0 || count < 0) return null
        if (reader.size >= 0 && count.toLong() > reader.size - at) return null
        reader.options.checkAllocation(count.toLong(), "reading a $count-byte tag region")
        val bytes = ByteArray(count)
        reader.seek(at)
        return if (reader.readSome(bytes, 0, count) == count) bytes else null
    }

    private fun readU32Le(bytes: ByteArray, at: Int): Long =
        (bytes[at].toLong() and 0xFF) or
            ((bytes[at + 1].toLong() and 0xFF) shl 8) or
            ((bytes[at + 2].toLong() and 0xFF) shl 16) or
            ((bytes[at + 3].toLong() and 0xFF) shl 24)

    private fun shift(block: RawTagBlock, by: Long): RawTagBlock {
        if (block.offset < 0 || by < 0 || block.offset > Long.MAX_VALUE - by) {
            throw CorruptStreamException("a tag offset overflows 64 bits", block.offset)
        }
        return RawTagBlock(block.format, block.offset + by, block.size, block.entries)
    }

    /** Reads the file-wide declaration without allocating metadata payloads. */
    internal fun riffCodePage(reader: SourceReader, rf64: Boolean): Int? =
        readRiffChunks(reader, ArrayList(), rf64, readMetadata = false)

    private class RiffInfoSpan(val start: Long, val size: Long)

    /** Defers INFO decoding until the complete form supplies its CSET declaration. */
    private fun readRiffChunks(
        reader: SourceReader,
        into: MutableList<RawTagBlock>,
        rf64: Boolean,
        readMetadata: Boolean = true,
    ): Int? {
        val formEnd = readRiffFormEnd(reader, rf64) ?: return null
        var declaration: Long? = null
        var codePage: Int? = null
        val infoSpans = ArrayList<RiffInfoSpan>()
        var dataSize = -1L
        val extraSizes = RiffSizeTable<Long>(reader.options)
        reader.seek(12)
        chunkLoop@ while (true) {
            if (reader.position > formEnd || formEnd - reader.position < 8) break
            val id = try {
                reader.readFourCc()
            } catch (_: TruncatedStreamException) {
                break
            }
            val chunkStart = reader.position - 4
            val storedSize = try {
                reader.readU32Le()
            } catch (_: TruncatedStreamException) {
                break
            }
            val bodyStart = reader.position
            val chunkSize = if (rf64 && storedSize == 0xFFFF_FFFFL) {
                if (id == "data") {
                    dataSize
                } else {
                    extraSizes.take(id) ?: -1L
                }
            } else {
                storedSize
            }
            if (chunkSize < 0) break
            if (bodyStart > formEnd || chunkSize > formEnd - bodyStart) {
                if (id == "CSET") throw TruncatedStreamException("RIFF CSET extends past the form end", chunkStart)
                break
            }

            try {
                when (id) {
                    "CSET" -> {
                        if (chunkSize != 8L) throw CorruptStreamException("RIFF CSET must contain four 16-bit fields", chunkStart)
                        val value = reader.readI64Le()
                        if (declaration != null && declaration != value) {
                            throw CorruptStreamException("conflicting RIFF CSET declarations", chunkStart)
                        }
                        declaration = value
                        codePage = (value and 0xFFFFL).toInt()
                    }
                    "ds64" -> if (rf64 && chunkSize >= 28) {
                        reader.readI64Le()
                        dataSize = reader.readI64Le()
                        reader.readI64Le()
                        val count = reader.readU32Le()
                        val available = (chunkSize - 28L) / 12L
                        if (dataSize < 0 || count > available || count > Int.MAX_VALUE) {
                            break@chunkLoop
                        }
                        reader.options.checkAllocation(count * RiffSizeTable.BYTES_PER_ENTRY, "the RF64 ds64 size table")
                        for (index in 0 until count.toInt()) {
                            val chunkId = reader.readFourCc()
                            val declared = reader.readI64Le()
                            if (declared < 0) break@chunkLoop
                            extraSizes.add(chunkId, declared)
                        }
                    }
                    "LIST" -> if (chunkSize >= 4) {
                        val listType = reader.readFourCc()
                        if (listType == "INFO" && readMetadata) {
                            reader.options.checkAllocation((infoSpans.size.toLong() + 1L) * 24L, "the RIFF INFO span table")
                            infoSpans.add(RiffInfoSpan(chunkStart, chunkSize))
                        }
                    }
                    "bext" -> if (readMetadata) readBext(reader, bodyStart, chunkSize, chunkStart, into)
                    "id3 ", "ID3 " -> if (readMetadata) {
                        val body = readSizedBytes(reader, chunkSize, "reading a RIFF ID3 chunk")
                        readId3Chunk(reader, body, bodyStart, into)
                    }
                }
            } catch (error: TruncatedStreamException) {
                if (id == "CSET") throw error
                break
            }

            if (chunkSize > Long.MAX_VALUE - bodyStart) break
            var next = bodyStart + chunkSize
            if (chunkSize % 2 == 1L) {
                if (next == Long.MAX_VALUE) break
                next++
            }
            if (next <= chunkStart || next > formEnd) break
            reader.seek(next)
            if (next == formEnd) break
        }
        var retainedInfoEntries = 0L
        for (span in infoSpans) {
            retainedInfoEntries = readRiffInfo(
                reader, span.start + 12, span.size - 4, span.start, into, codePage, retainedInfoEntries,
            )
        }
        return codePage
    }

    /**
     * Returns the physical-or-declared end of a RIFF form, whichever is first.
     *
     * Bytes after that boundary are external data, even when they happen to
     * begin with a plausible RIFF chunk header. RF64 stores the authoritative
     * 64-bit form size in the mandatory first `ds64` chunk.
     */
    private fun readRiffFormEnd(reader: SourceReader, rf64: Boolean): Long? {
        return try {
            reader.seek(0)
            val riffId = reader.readFourCc()
            val storedSize = reader.readU32Le()
            if (reader.readFourCc() != "WAVE") return null
            if (rf64) {
                if (riffId != "RF64" && riffId != "BW64") return null
            } else if (riffId != "RIFF") {
                return null
            }

            val declaredEnd = if (rf64) {
                if (reader.readFourCc() != "ds64") return null
                val ds64Size = reader.readU32Le()
                if (ds64Size < 28L) return null
                val riffSize = reader.readI64Le()
                if (riffSize < 4L || riffSize > Long.MAX_VALUE - 8L) return null
                riffSize + 8L
            } else {
                if (storedSize < 4L) return null
                val stated = storedSize + 8L
                WaveReader.endWithoutPads(reader, stated).takeIf { it >= 0 } ?: stated
            }
            if (declaredEnd < 12L) return null
            if (reader.size >= 0) minOf(declaredEnd, reader.size) else declaredEnd
        } catch (_: TruncatedStreamException) {
            null
        }
    }

    private fun readRiffInfo(
        reader: SourceReader,
        from: Long,
        length: Long,
        blockStart: Long,
        into: MutableList<RawTagBlock>,
        codePage: Int?,
        alreadyRetained: Long,
    ): Long {
        if (from < 0 || length < 0 || length > Long.MAX_VALUE - from) return alreadyRetained
        val entries = ArrayList<RawTagEntry>()
        var retainedEntries = alreadyRetained
        reader.seek(from)
        val list = try {
            readSizedBytes(reader, length, "reading a RIFF INFO list")
        } catch (_: TruncatedStreamException) {
            return alreadyRetained
        }
        for (item in RiffInfoList.entriesOf(list)) {
            reader.options.checkAllocation((retainedEntries + 1L) * 64L, "remembering RIFF INFO entries")
            reader.options.checkAllocation((item.to - item.from).toLong(), "reading a RIFF INFO value")
            val body = list.copyOfRange(item.from, item.to)
            if (item.key == RiffInfoList.UNREAD_KEY) {
                entries.add(RawTagEntry(item.key, binary = body).markUnreadableItem())
                break
            }
            val text = NativeTextEncoding.decode(body, codePage, reader.options).trim()
            entries.add(
                RawTagEntry(item.key, text = text)
                    .withStoredItem(StoredItem(item.key.encodeToByteArray(), 0, body, codePage = codePage)),
            )
            retainedEntries++
        }
        if (entries.isNotEmpty() && length <= Long.MAX_VALUE - 12) {
            into.add(RawTagBlock(TagFormat.RIFF_INFO, blockStart, length + 12, entries))
        }
        return retainedEntries
    }

    /**
     * Reads the Broadcast Wave chunk, whose fields are fixed-length text.
     *
     * The chunk is 602 bytes plus however much coding history follows it. Only
     * the text and numeric fields are named here. The 264-byte extension
     * retains the time reference, version, UMID, loudness and reserved bytes.
     */
    private fun readBext(
        reader: SourceReader,
        from: Long,
        length: Long,
        blockStart: Long,
        into: MutableList<RawTagBlock>,
    ) {
        if (length < 602) return
        reader.seek(from)
        val body = readSizedBytes(reader, length, "reading a Broadcast Wave bext chunk")
        val entries = ArrayList<RawTagEntry>()

        fun text(key: String, offset: Int, size: Int) {
            if (offset + size > body.size) return
            val value = TagText.decodeLatin1(body, offset, size, reader.options)
            if (value.isNotEmpty()) entries.add(RawTagEntry(key, text = value))
        }

        text("Description", 0, 256)
        text("Originator", 256, 32)
        text("OriginatorReference", 288, 32)
        text("OriginationDate", 320, 10)
        text("OriginationTime", 330, 8)
        var timeReference = 0UL
        for (index in 0..7) timeReference = timeReference or
            ((body[338 + index].toULong() and 255UL) shl (8 * index))
        entries.add(RawTagEntry("TimeReference", text = timeReference.toString()))
        val version = (body[346].toInt() and 255) or ((body[347].toInt() and 255) shl 8)
        entries.add(RawTagEntry("Version", text = version.toString()))
        reader.options.checkAllocation(264, "retaining a Broadcast Wave extension")
        entries.add(RawTagEntry("Extension", binary = body.copyOfRange(338, 602)))
        if (body.size > 602) {
            text("CodingHistory", 602, body.size - 602)
        }
        if (entries.isNotEmpty() && length <= Long.MAX_VALUE - 8) {
            into.add(RawTagBlock(TagFormat.BWF_BEXT, blockStart, length + 8, entries))
        }
    }

    /**
     * Reads the comment and picture blocks of a FLAC file.
     *
     * FLAC keeps its tags in metadata blocks rather than at either end of the
     * file, so the walk is the same one the decoder does. A block chain that is
     * malformed yields no tags rather than failing the read, because a caller
     * asking for tags did not ask to be told the audio is broken.
     * Seek-table contents are skipped, so an unusable index cannot hide tags.
     */
    private fun readFlacBlocks(reader: SourceReader, into: MutableList<RawTagBlock>) {
        val parsed = try {
            io.github.yuroyami.kiteaudio.codec.internal.flac.FlacMetadata.parse(reader, reader.options, readSeekTable = false)
        } catch (failure: AudioKodecException) {
            failure.rethrowUnlessAboutTheFile()
            return
        }
        into.addAll(parsed.tagBlocks)
    }

    /**
     * Reads the comment header of an Ogg file's audio stream.
     *
     * Every audio mapping Ogg carries puts its tags in the second packet, in
     * the same Vorbis comment structure, so one path serves Vorbis, Opus, FLAC
     * and Speex alike. FLAC pictures also live in metadata packets; later
     * Vorbis setup, Speex extra headers and all audio pages are left unread.
     */
    private fun readOggBlocks(reader: SourceReader, into: MutableList<RawTagBlock>) {
        val blocks = try {
            io.github.yuroyami.kiteaudio.codec.internal.ogg.OggAnalyser.readTagBlocks(reader, reader.options)
        } catch (failure: AudioKodecException) {
            failure.rethrowUnlessAboutTheFile()
            return
        }
        into.addAll(blocks)
    }

    /**
     * Reads the iTunes item list of an MP4 file, which sits inside the
     * `moov` box wherever that is in the file. Only that box is read, and a
     * structure that cannot be followed yields no tags rather than an error.
     */
    private fun readMp4Ilst(reader: SourceReader, into: MutableList<RawTagBlock>) {
        val block = try {
            io.github.yuroyami.kiteaudio.codec.internal.mp4.Mp4Metadata.readIlst(reader)
        } catch (failure: AudioKodecException) {
            failure.rethrowUnlessAboutTheFile()
            return
        }
        if (block != null) into.add(block)
    }

    /** Walks an AIFF file for its text chunks and any ID3 chunk. */
    private fun readAiffChunks(reader: SourceReader, into: MutableList<RawTagBlock>) {
        val formEnd = readAiffFormEnd(reader) ?: return
        reader.seek(12)
        val entries = ArrayList<RawTagEntry>()
        var firstChunk = -1L
        var lastEnd = 0L

        while (true) {
            if (reader.position > formEnd || formEnd - reader.position < 8) break
            val id = try {
                reader.readFourCc()
            } catch (_: TruncatedStreamException) {
                break
            }
            val chunkStart = reader.position - 4
            val chunkSize = try {
                reader.readU32Be()
            } catch (_: TruncatedStreamException) {
                break
            }
            val bodyStart = reader.position
            if (chunkSize < 0) break
            if (bodyStart > formEnd || chunkSize > formEnd - bodyStart) break

            try {
                when (id) {
                    "NAME", "AUTH", "(c) ", "ANNO" -> {
                        val body = readSizedBytes(reader, chunkSize, "reading an AIFF text chunk")
                        val text = NativeTextEncoding.decode(body, null, reader.options).trim()
                        reader.options.checkAllocation((entries.size.toLong() + 1L) * 64L, "remembering AIFF text entries")
                        entries.add(
                            RawTagEntry(id, text = text)
                                .withStoredItem(StoredItem(id.encodeToByteArray(), 0, body)),
                        )
                        if (firstChunk < 0) firstChunk = chunkStart
                        lastEnd = bodyStart + chunkSize
                    }
                    "ID3 ", "id3 " -> {
                        val body = readSizedBytes(reader, chunkSize, "reading an AIFF ID3 chunk")
                        readId3Chunk(reader, body, bodyStart, into)
                    }
                }
            } catch (_: TruncatedStreamException) {
                break
            }

            if (chunkSize > Long.MAX_VALUE - bodyStart) break
            var next = bodyStart + chunkSize
            if (chunkSize % 2 == 1L) {
                if (next == Long.MAX_VALUE) break
                next++
            }
            if (next <= chunkStart || next > formEnd) break
            reader.seek(next)
            if (next == formEnd) break
        }

        if (entries.isNotEmpty()) {
            into.add(
                RawTagBlock(TagFormat.AIFF_TEXT, firstChunk, lastEnd - firstChunk, entries),
            )
        }
    }

    /**
     * Reads the ID3v2 block a DSF file's header points to, which is usually
     * the last thing in the file. A pointer of zero means there is none.
     */
    private fun readDsfMetadata(reader: SourceReader, into: MutableList<RawTagBlock>) {
        val at = try {
            reader.seek(0)
            if (reader.readFourCc() != "DSD ") return
            reader.seek(20)
            reader.readI64Le()
        } catch (_: TruncatedStreamException) {
            return
        }
        if (at < 28 || (reader.size >= 0 && at > reader.size - Id3v2Reader.HEADER_SIZE)) return
        val header = readRange(reader, at, Id3v2Reader.HEADER_SIZE) ?: return
        val size = Id3v2Reader.blockSizeAt(header, 0)
        if (size <= 0 || (reader.size >= 0 && size.toLong() > reader.size - at)) return
        reader.options.checkAllocation(size.toLong(), "reading a DSF ID3v2 block")
        val block = readRange(reader, at, size) ?: return
        readId3Chunk(reader, block, at, into)
    }

    /**
     * Reads the `ID3 ` chunk that DSDIFF writers add at the top level of the
     * form, outside the format's own specification but universal in
     * practice.
     */
    private fun readDffId3(reader: SourceReader, into: MutableList<RawTagBlock>) {
        try {
            reader.seek(0)
            if (reader.readFourCc() != "FRM8") return
            val formSize = reader.readI64Be()
            if (reader.readFourCc() != "DSD " || formSize < 4) return
            val formEnd = if (reader.size >= 0) minOf(formSize + 12, reader.size) else formSize + 12
            var at = 16L
            while (at <= formEnd - 12) {
                reader.seek(at)
                val id = reader.readFourCc()
                val size = reader.readI64Be()
                val body = at + 12
                if (size < 0 || size > formEnd - body) return
                if (id == "ID3 ") {
                    val bytes = readSizedBytes(reader, size, "reading a DSDIFF ID3 chunk")
                    readId3Chunk(reader, bytes, body, into)
                }
                at = body + size + (size and 1)
            }
        } catch (_: TruncatedStreamException) {
            return
        }
    }

    /** Returns the bounded end of an AIFF FORM, excluding any appended data. */
    private fun readAiffFormEnd(reader: SourceReader): Long? {
        return try {
            reader.seek(0)
            if (reader.readFourCc() != "FORM") return null
            val formSize = reader.readU32Be()
            val formType = reader.readFourCc()
            if (formType != "AIFF" && formType != "AIFC") return null
            if (formSize < 4L) return null
            val declaredEnd = formSize + 8L
            if (reader.size >= 0) minOf(declaredEnd, reader.size) else declaredEnd
        } catch (_: TruncatedStreamException) {
            null
        }
    }

    /** Reads one declared metadata body without silently truncating its value. */
    private fun readSizedBytes(reader: SourceReader, size: Long, what: String): ByteArray {
        reader.options.checkAllocation(size, what)
        if (size > Int.MAX_VALUE) {
            throw AllocationGuardException(
                "$what must fit in one Kotlin array",
                size,
                minOf(reader.options.maxAllocationBytes, Int.MAX_VALUE.toLong()),
            )
        }
        return reader.readBytes(size.toInt())
    }
}

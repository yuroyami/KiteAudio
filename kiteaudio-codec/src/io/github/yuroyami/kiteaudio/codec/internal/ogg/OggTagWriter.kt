package io.github.yuroyami.kiteaudio.codec.internal.ogg

import io.github.yuroyami.kiteaudio.codec.AudioCodec
import io.github.yuroyami.kiteaudio.codec.AudioSink
import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.internal.tag.FlacPicture
import io.github.yuroyami.kiteaudio.codec.internal.tag.VorbisComment
import io.github.yuroyami.kiteaudio.codec.internal.tag.WantedPictures
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle

/**
 * Rewrites the comment header of an Ogg file.
 *
 * This is more involved than editing a tag block in a flat file, because the
 * new comment is almost never the same length as the old one, and an Ogg page
 * cannot simply grow: its size is fixed by its segment table, its checksum
 * covers the whole page, and every page after it carries a sequence number that
 * has to stay consecutive.
 *
 * So the header pages are rebuilt from their packets, and the audio pages are
 * copied with new sequence numbers and fresh checksums. The audio packets
 * themselves are never touched, which is the property that matters: editing a
 * title must not re-encode anything.
 *
 * A file that interleaves several logical streams, such as two soundtracks,
 * has the comment header of its first audio stream rewritten. Every page of
 * the other streams is copied byte for byte, in its place relative to the
 * rest: the rebuilt identification page stands where the old one stood among
 * the beginning-of-stream pages, the other rebuilt header pages where that
 * stream's first one did, and the audio pages of the rewritten stream keep
 * their places and granule positions under new sequence numbers. So every
 * stream's packets reach a reader in the order they did before.
 */
internal object OggTagWriter {

    /** Bytes of payload a rebuilt page carries at most. */
    private const val TARGET_PAGE_PAYLOAD = 4096

    /** Validates the copy boundary before any container or external tag output. */
    fun prepare(reader: SourceReader, options: DecodeOptions): OggAnalyser.Parsed {
        val parsed = OggAnalyser.parse(reader, options)
        val stream = parsed.audio ?: throw UnsupportedFeatureException(
            "writing tags into an Ogg file with no recognised audio",
            "this Ogg file carries no audio stream AudioKodec recognises",
        )
        if (!parsed.headersEndAtPageBoundary) {
            throw UnsupportedFeatureException(
                "writing Ogg tags when audio shares the final header page",
                "the last ${stream.codecName} header shares its Ogg page with audio; " +
                    "rewriting the headers would discard those packets",
            )
        }
        return parsed
    }

    fun write(
        reader: SourceReader,
        tags: TagBundle,
        sink: AudioSink,
        options: DecodeOptions,
        sourceEnd: Long = reader.size,
        chaptersPreservedElsewhere: Boolean = false,
    ) = plan(reader, tags, options, sourceEnd, chaptersPreservedElsewhere).invoke(sink)

    /**
     * Builds the new headers and checks how the file ends, so that a refusal
     * comes before any output. The result writes the file.
     *
     * [keepsLoudness] says that the loudness comments in the bundle come from
     * this file. Others are restated under the names this codec uses.
     */
    fun plan(
        reader: SourceReader,
        tags: TagBundle,
        options: DecodeOptions,
        sourceEnd: Long = reader.size,
        chaptersPreservedElsewhere: Boolean = false,
        prepared: OggAnalyser.Parsed? = null,
        keepsLoudness: Boolean = true,
    ): (AudioSink) -> Unit {
        val parsed = prepared ?: prepare(reader, options)
        val stream = parsed.audio ?: throw CorruptStreamException("the prepared Ogg stream has no audio")

        val serial = stream.serialNumber

        // The analyser already read and validated every header packet. Reusing
        // those exact bytes avoids a second packet walk finding a different
        // boundary in tolerant mode.
        val headers = ArrayList<ByteArray>(parsed.headerPackets.size)
        for (packet in parsed.headerPackets) headers.add(packet.copyOf())
        if (headers.size != parsed.headerPacketCount || headers.size < 2) {
            throw CorruptStreamException(
                "the Ogg stream does not contain a complete identification and comment header",
                stream.firstPageOffset,
            )
        }

        val commentIndex = commentIndex(stream.codec, headers)
        val wanted = WantedPictures(tags)
        headers[commentIndex] =
            buildComment(stream.codec, tags, headers, commentIndex, chaptersPreservedElsewhere, keepsLoudness, wanted)
        if (stream.codec == AudioCodec.FLAC) {
            rebuildFlacPictures(headers, tags, wanted)
        }

        val ogg = OggReader(reader, options)
        if (sourceEnd >= 0) requireWholePages(ogg, reader, serial, parsed.audioStartOffset, sourceEnd)
        return { sink ->
            val writer = PageWriter(sink, serial)
            if (parsed.streams.size > 1) {
                copyMultiplexed(ogg, reader, parsed, headers, sourceEnd, writer)
            } else {
                writeIdentification(writer, headers)
                writeOtherHeaders(writer, headers)
                copyAudioPages(ogg, reader, serial, parsed.audioStartOffset, sourceEnd, writer)
            }
        }
    }

    /**
     * Refuses a file that was cut inside a page.
     *
     * A recording that was interrupted has no page marked as the last one.
     * That is no obstacle to a tag edit as long as the last page is whole, and
     * one read near the end tells. A file that ends in anything else, such as
     * data behind the stream, is walked to its marked last page.
     */
    private fun requireWholePages(ogg: OggReader, reader: SourceReader, serial: Int, from: Long, to: Long) {
        if (to <= from) return
        val window = minOf(to - from, MAX_PAGE_BYTES.toLong()).toInt()
        val tail = ByteArray(window)
        reader.seek(to - window)
        if (reader.readSome(tail, 0, window) == window) {
            for (at in window - PAGE_HEADER_BYTES downTo 0) {
                if (!matches(tail, at, "OggS")) continue
                val segments = tail[at + PAGE_HEADER_BYTES - 1].toInt() and 0xFF
                if (segments > window - at - PAGE_HEADER_BYTES) continue
                var size = PAGE_HEADER_BYTES + segments
                for (index in 0 until segments) size += tail[at + PAGE_HEADER_BYTES + index].toInt() and 0xFF
                if (size == window - at) return
            }
        }
        var at = from
        while (at < to) {
            val page = ogg.pageAt(at) ?: break
            at = page.offset + page.byteLength
            if (page.serialNumber == serial && page.isLast) return
        }
        throw TruncatedStreamException("the Ogg logical stream ends inside a page", at)
    }

    private const val PAGE_HEADER_BYTES = 27
    private const val MAX_PAGE_BYTES = PAGE_HEADER_BYTES + 255 + 255 * 255

    /** The identification packet has a page to itself, which is what every mapping requires and what a reader looking for it expects. */
    private fun writeIdentification(writer: PageWriter, headers: List<ByteArray>) {
        writer.writePacket(headers[0], granule = 0, flush = true)
    }

    private fun writeOtherHeaders(writer: PageWriter, headers: List<ByteArray>) {
        for (index in 1 until headers.size) {
            writer.writePacket(headers[index], granule = 0, flush = index == headers.size - 1)
        }
        writer.flush()
    }

    /**
     * Rewrites one stream of a file that interleaves several.
     *
     * Pages are taken in file order. The rewritten stream's header pages are
     * replaced where they stood, its audio pages are renumbered, and every
     * page of another stream is copied byte for byte, so the interleaving and
     * every granule position stay as they were. Once every stream has ended,
     * whatever follows, such as a further link of a chained file, is copied
     * unchanged.
     */
    private fun copyMultiplexed(
        ogg: OggReader,
        reader: SourceReader,
        parsed: OggAnalyser.Parsed,
        headers: List<ByteArray>,
        sourceEnd: Long,
        writer: PageWriter,
    ) {
        val serial = parsed.audio!!.serialNumber
        val serials = parsed.streams.map { it.serialNumber }.toSet()
        val open = serials.toMutableSet()
        var at = parsed.streams.minOf { it.firstPageOffset }
        var identificationWritten = false
        var headersWritten = false
        while (open.isNotEmpty()) {
            if (sourceEnd in 1..at) break
            val page = ogg.pageAt(at) ?: break
            if (page.offset > Long.MAX_VALUE - page.byteLength) {
                throw CorruptStreamException("an Ogg page offset overflows 64 bits", page.offset)
            }
            at = page.offset + page.byteLength
            if (page.serialNumber !in serials) {
                throw UnsupportedFeatureException(
                    "writing tags into a multiplexed Ogg file",
                    "an Ogg stream with serial ${page.serialNumber} begins while the file's other streams are still open",
                )
            }
            if (page.serialNumber == serial) {
                if (page.offset < parsed.audioStartOffset) {
                    if (page.isFirst) {
                        writeIdentification(writer, headers)
                        identificationWritten = true
                    } else if (!headersWritten) {
                        if (!identificationWritten) {
                            throw CorruptStreamException("an Ogg header page comes before its stream's first page", page.offset)
                        }
                        writeOtherHeaders(writer, headers)
                        headersWritten = true
                    }
                    continue
                }
                if (!headersWritten) {
                    throw CorruptStreamException("the Ogg stream's audio begins before its header pages end", page.offset)
                }
                writer.writeRawPage(page)
            } else {
                writer.copyOriginalRemainder(reader, page.offset, at)
            }
            if (page.isLast) open.remove(page.serialNumber)
        }
        if (serial in open && at != sourceEnd) {
            throw TruncatedStreamException("the Ogg logical stream ends before an end-of-stream page", at)
        }
        writer.copyOriginalRemainder(reader, at, sourceEnd)
    }

    /** Which header packet holds the comments, for each mapping. */
    private fun commentIndex(codec: AudioCodec, headers: List<ByteArray>): Int {
        val packet = headers.getOrNull(1) ?: throw CorruptStreamException(
            "the Ogg stream is missing its comment packet",
        )
        val valid = when (codec) {
            AudioCodec.VORBIS ->
                packet.size >= 7 &&
                    packet[0].toInt() and 0xFF == 0x03 &&
                    matches(packet, 1, "vorbis")
            AudioCodec.OPUS -> matches(packet, 0, "OpusTags")
            AudioCodec.FLAC -> packet.isNotEmpty() && packet[0].toInt() and 0x7F == 4
            AudioCodec.SPEEX -> packet.size >= 8
            else -> false
        }
        if (!valid) {
            throw CorruptStreamException(
                "the second ${codec.name} packet is not its required comment header",
            )
        }
        return 1
    }

    private fun buildComment(
        codec: AudioCodec,
        tags: TagBundle,
        headers: List<ByteArray>,
        commentIndex: Int,
        chaptersPreservedElsewhere: Boolean,
        keepsLoudness: Boolean,
        wanted: WantedPictures,
    ): ByteArray {
        val vendor = existingVendor(codec, headers, commentIndex)
        val body = VorbisComment.build(
            tags,
            // Ogg FLAC has native PICTURE metadata packets. The other Ogg
            // mappings carry pictures as base64 comments.
            includePictures = codec != AudioCodec.FLAC,
            chaptersPreservedElsewhere = chaptersPreservedElsewhere,
            preservedVendor = vendor,
            opus = codec == AudioCodec.OPUS,
            rewrites = true,
            keepsLoudness = keepsLoudness,
            wanted = wanted,
        )
        val suffix = existingCommentSuffix(codec, headers, commentIndex)
        return when (codec) {
            AudioCodec.VORBIS -> {
                // A Vorbis comment header is a type byte, the signature, the
                // comment structure, a framing bit that must be set, and
                // whatever padding the file already had behind it.
                val payloadSize = checkedCombinedSize(body.size, suffix.size, "Vorbis comment data")
                val out = ByteArray(checkedArraySize(payloadSize, 8, "Vorbis comment packet"))
                out[0] = 0x03
                "vorbis".forEachIndexed { i, c -> out[1 + i] = c.code.toByte() }
                body.copyInto(out, 7)
                out[7 + body.size] = 1
                suffix.copyInto(out, 8 + body.size)
                out
            }
            AudioCodec.OPUS -> {
                val payloadSize = checkedCombinedSize(body.size, suffix.size, "OpusTags data")
                val out = ByteArray(checkedArraySize(payloadSize, 8, "OpusTags packet"))
                "OpusTags".forEachIndexed { i, c -> out[i] = c.code.toByte() }
                body.copyInto(out, 8)
                suffix.copyInto(out, 8 + body.size)
                out
            }
            AudioCodec.FLAC -> {
                // Inside Ogg the comment is an ordinary FLAC metadata block.
                // Preserve whether the original block ended the metadata
                // chain; not every encoder writes a padding block after it.
                val payloadSize = checkedCombinedSize(body.size, suffix.size, "Ogg FLAC comment data")
                if (payloadSize > 0xFF_FFFF) {
                    throw UnsupportedFeatureException(
                        "an Ogg FLAC comment larger than 16,777,215 bytes",
                        "FLAC metadata lengths are 24-bit, but these tags need $payloadSize bytes",
                    )
                }
                val out = ByteArray(checkedArraySize(payloadSize, 4, "Ogg FLAC comment packet"))
                out[0] = ((headers[commentIndex][0].toInt() and 0x80) or 4).toByte()
                out[1] = (payloadSize ushr 16).toByte()
                out[2] = (payloadSize ushr 8).toByte()
                out[3] = payloadSize.toByte()
                body.copyInto(out, 4)
                suffix.copyInto(out, 4 + body.size)
                out
            }
            // Speex puts a bare comment structure in its second packet.
            else -> {
                val payloadSize = checkedCombinedSize(body.size, suffix.size, "Speex comment data")
                ByteArray(payloadSize).also {
                    body.copyInto(it, 0)
                    suffix.copyInto(it, body.size)
                }
            }
        }
    }

    /**
     * The vendor string the file already had.
     *
     * It names the program that encoded the audio, which is a fact about the
     * file rather than about its tags, so an edit keeps it.
     */
    private fun existingVendor(
        codec: AudioCodec,
        headers: List<ByteArray>,
        commentIndex: Int,
    ): ByteArray? {
        val packet = headers.getOrNull(commentIndex) ?: return null
        val from = when (codec) {
            AudioCodec.VORBIS -> 7
            AudioCodec.OPUS -> 8
            AudioCodec.FLAC -> 4
            else -> 0
        }
        if (from < 0 || from > packet.size - 4) return null
        val length = (packet[from].toInt() and 0xFF) or
            ((packet[from + 1].toInt() and 0xFF) shl 8) or
            ((packet[from + 2].toInt() and 0xFF) shl 16) or
            ((packet[from + 3].toInt() and 0xFF) shl 24)
        val bodyStart = from + 4
        if (length < 0 || length > packet.size - bodyStart) return null
        return packet.copyOfRange(bodyStart, bodyStart + length)
    }

    /** Opaque bytes after the declared comment list, preserved across edits. */
    private fun existingCommentSuffix(
        codec: AudioCodec,
        headers: List<ByteArray>,
        commentIndex: Int,
    ): ByteArray {
        val packet = headers.getOrNull(commentIndex) ?: return ByteArray(0)
        val from: Int
        val to: Int
        when (codec) {
            AudioCodec.VORBIS -> {
                val end = VorbisComment.contentEnd(packet, 7, packet.size) ?: return ByteArray(0)
                return if (end < packet.size) packet.copyOfRange(end + 1, packet.size) else ByteArray(0)
            }
            AudioCodec.OPUS -> {
                from = 8
                to = packet.size
            }
            AudioCodec.FLAC -> {
                from = 4
                to = packet.size
            }
            else -> {
                from = 0
                to = packet.size
            }
        }
        val end = VorbisComment.contentEnd(packet, from, to) ?: return ByteArray(0)
        return packet.copyOfRange(end, to)
    }

    /**
     * Copies the audio pages, renumbering them.
     *
     * The payload of each page is written out unchanged, so the packets inside
     * are exactly what they were. Only the sequence number and the checksum
     * differ, because the header pages before them are a different length now.
     */
    private fun copyAudioPages(
        ogg: OggReader,
        reader: SourceReader,
        serial: Int,
        from: Long,
        sourceEnd: Long,
        writer: PageWriter,
    ) {
        var at = from
        val size = sourceEnd
        while (true) {
            if (size in 1..at) break
            val page = ogg.pageAt(at) ?: break
            if (page.offset > Long.MAX_VALUE - page.byteLength) {
                throw CorruptStreamException("an Ogg page offset overflows 64 bits", page.offset)
            }
            at = page.offset + page.byteLength
            if (page.serialNumber != serial) {
                // The initial BOS scan found only one stream. Meeting another
                // serial before this one ends means the file is multiplexed in
                // a noncanonical order; silently dropping it would lose data.
                throw UnsupportedFeatureException(
                    "writing tags into a multiplexed Ogg file",
                    "an interleaved Ogg stream with serial ${page.serialNumber} begins after the headers",
                )
            }
            writer.writeRawPage(page)
            if (page.isLast) {
                // Everything after the first logical stream belongs to later
                // chains (or is trailing data). It has no sequence-number
                // relationship with the rebuilt stream, so preserve it byte
                // for byte without even reparsing it.
                writer.copyOriginalRemainder(reader, at, sourceEnd)
                return
            }
        }
        // Nothing marks the end of an interrupted recording. Its pages are as
        // good as before when the last one ends with the file.
        if (size >= 0 && at == size) return
        throw TruncatedStreamException(
            "the Ogg logical stream ends before an end-of-stream page",
            at,
        )
    }

    private fun checkedArraySize(bodySize: Int, overhead: Int, what: String): Int {
        if (bodySize < 0 || bodySize > Int.MAX_VALUE - overhead) {
            throw UnsupportedFeatureException(
                "a $what larger than a Kotlin array",
                "$what needs more than ${Int.MAX_VALUE} bytes",
            )
        }
        return bodySize + overhead
    }

    private fun checkedCombinedSize(first: Int, second: Int, what: String): Int {
        if (first < 0 || second < 0 || first > Int.MAX_VALUE - second) {
            throw UnsupportedFeatureException(
                "a $what larger than a Kotlin array",
                "$what needs more than ${Int.MAX_VALUE} bytes",
            )
        }
        return first + second
    }

    /**
     * Replaces Ogg FLAC's native PICTURE packets and repairs its metadata chain.
     *
     * Editing pictures must be able to remove an old cover as well as add one.
     * Leaving the original packet in place while adding a base64 comment would
     * duplicate it and make `removePictures()` ineffective.
     */
    private fun rebuildFlacPictures(headers: MutableList<ByteArray>, tags: TagBundle, wanted: WantedPictures) {
        val identification = headers.firstOrNull() ?: throw CorruptStreamException(
            "the Ogg FLAC identification packet is missing",
        )
        val metadata = ArrayList<ByteArray>()
        for (index in 1 until headers.size) {
            val packet = headers[index]
            if (packet.isEmpty()) {
                throw CorruptStreamException("an Ogg FLAC metadata packet is empty")
            }
            if (packet[0].toInt() and 0x7F != 6) metadata.add(packet)
        }

        // Keep conventional padding at the end by inserting new pictures just
        // before the trailing run of PADDING blocks.
        var insertAt = metadata.size
        while (insertAt > 1 && metadata[insertAt - 1][0].toInt() and 0x7F == 1) insertAt--
        val pictures = ArrayList<ByteArray>(tags.pictures.size)
        for (body in FlacPicture.blocksFor(tags, wanted)) {
            if (body.size > 0xFF_FFFF) {
                throw UnsupportedFeatureException(
                    "an Ogg FLAC picture larger than 16,777,215 bytes",
                    "FLAC metadata lengths are 24-bit, but this picture needs ${body.size} bytes",
                )
            }
            val packet = ByteArray(body.size + 4)
            packet[0] = 6
            packet[1] = (body.size ushr 16).toByte()
            packet[2] = (body.size ushr 8).toByte()
            packet[3] = body.size.toByte()
            body.copyInto(packet, 4)
            pictures.add(packet)
        }
        metadata.addAll(insertAt, pictures)

        if (metadata.isEmpty() || metadata[0][0].toInt() and 0x7F != 4) {
            throw CorruptStreamException("the Ogg FLAC metadata chain does not begin with comments")
        }
        if (metadata.size > 0xFFFF) {
            throw UnsupportedFeatureException(
                "more than 65,535 Ogg FLAC metadata packets",
                "the Ogg FLAC header count is 16-bit, but this edit needs ${metadata.size} packets",
            )
        }
        for (index in metadata.indices) {
            metadata[index][0] = (
                (metadata[index][0].toInt() and 0x7F) or
                    if (index == metadata.lastIndex) 0x80 else 0
                ).toByte()
        }

        identification[7] = (metadata.size ushr 8).toByte()
        identification[8] = metadata.size.toByte()
        headers.clear()
        headers.add(identification)
        headers.addAll(metadata)
    }

    private fun matches(bytes: ByteArray, at: Int, text: String): Boolean {
        if (at < 0 || at > bytes.size - text.length) return false
        for (i in text.indices) {
            if ((bytes[at + i].toInt() and 0xFF) != text[i].code) return false
        }
        return true
    }

    /**
     * Emits pages, keeping the sequence numbers consecutive.
     *
     * Ogg requires every page of a logical stream to be numbered in order, and
     * a reader that meets a gap is entitled to treat the stream as damaged. So
     * every page written, rebuilt or copied, goes through one [OggPageWriter],
     * which holds the counter.
     *
     * Header packets are gathered until they reach [TARGET_PAGE_PAYLOAD] bytes
     * or a header must end its page, and only then cut into pages, each as
     * full as a page can be. All supported Ogg mappings require every header
     * page, including one that only continues a packet, to carry granule zero.
     */
    private class PageWriter(private val sink: AudioSink, serial: Int) {

        private val pages = OggPageWriter(
            sink,
            serial,
            pageTarget = OggPageWriter.MAX_PAYLOAD,
            openPageGranule = 0L,
        )
        private var pendingBytes = 0L

        /** Queues a packet, flushing when it says so or when enough is waiting. */
        fun writePacket(packet: ByteArray, granule: Long, flush: Boolean = false) {
            pendingBytes += packet.size
            val now = flush || pendingBytes >= TARGET_PAGE_PAYLOAD.toLong()
            pages.writePacket(packet, granule, flush = now)
            if (now) pendingBytes = 0L
        }

        fun flush() {
            pages.flush()
            pendingBytes = 0L
        }

        /** Writes an existing page's contents under a new sequence number. */
        fun writeRawPage(page: OggPage) {
            pages.writePage(page.flags, page.granulePosition, page.segments, page.payload)
        }

        /** Copies later chained streams and trailing bytes without changing them. */
        fun copyOriginalRemainder(reader: SourceReader, from: Long, to: Long) {
            if (to >= 0 && to <= from) return
            reader.seek(from)
            val bytes = ByteArray(
                minOf(64L * 1024L, reader.options.maxAllocationBytes, Int.MAX_VALUE.toLong())
                    .toInt()
                    .coerceAtLeast(1),
            )
            var left = if (to < 0) Long.MAX_VALUE else to - from
            while (left > 0) {
                val wanted = minOf(left, bytes.size.toLong()).toInt()
                val count = reader.readSome(bytes, 0, wanted)
                if (count == 0) {
                    if (to >= 0) {
                        throw TruncatedStreamException(
                            "the Ogg source ended with $left bytes still to copy",
                            reader.position,
                        )
                    }
                    return
                }
                sink.write(bytes, 0, count)
                left -= count
            }
        }
    }
}

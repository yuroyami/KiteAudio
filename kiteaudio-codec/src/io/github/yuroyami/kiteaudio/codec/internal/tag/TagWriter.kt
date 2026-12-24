package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.AudioContainer
import io.github.yuroyami.kiteaudio.codec.AudioSink
import io.github.yuroyami.kiteaudio.codec.ByteArrayAudioSink
import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.internal.container.RiffSizeTable
import io.github.yuroyami.kiteaudio.codec.internal.container.WaveReader
import io.github.yuroyami.kiteaudio.codec.internal.flac.FlacTagWriter
import io.github.yuroyami.kiteaudio.codec.internal.io.SinkWriter
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.internal.mp4.Mp4Metadata
import io.github.yuroyami.kiteaudio.codec.internal.ogg.OggTagWriter
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions

/**
 * Writes tags back into a file.
 *
 * The one rule that matters: the audio is copied, never re-encoded, and never
 * touched. Every path here works by finding where the audio starts and ends,
 * writing new tag blocks around it, and copying the bytes in between exactly
 * as they were. A test checks the copied region against the original with a
 * checksum, because a tagger that quietly damages audio is worse than one that
 * refuses to write.
 */
internal object TagWriter {

    /** Bytes copied at a time when moving the audio across. */
    private const val COPY_CHUNK = 1 shl 16

    private const val UINT32_MAX = 0xFFFF_FFFFL

    fun write(
        reader: SourceReader,
        container: AudioContainer?,
        tags: TagBundle,
        sink: AudioSink,
        options: TagWriteOptions,
    ) {
        validateRequestedFormats(container, options.formats)
        requireReadable(tags)
        val preparedOgg = if (container == AudioContainer.OGG) OggTagWriter.prepare(reader, reader.options) else null

        // A leading ID3 block may sit in front of a real container. Container
        // writers operate on the logical view that starts at its own header,
        // so preserve and update that external block explicitly before writing
        // the container. Explicit format selection remains authoritative and
        // lets a caller remove it or request an ID3 chunk native to the
        // container instead.
        val containerHasSeparateMetadata = container == AudioContainer.WAV ||
            container == AudioContainer.RF64 ||
            container == AudioContainer.AIFF ||
            container == AudioContainer.FLAC ||
            container == AudioContainer.OGG ||
            container == AudioContainer.MP4
        val existing = TagLocator.findAll(reader, container)
        if (existing.isEmpty() && (container == null || container == AudioContainer.MPEG_AUDIO && isProgramStream(reader))) {
            // Without a tag around the audio or a frame sync there is no sign
            // that a block in front of these bytes would leave them readable.
            throw UnsupportedFeatureException(
                "writing tags into an unrecognized file",
                "these bytes are in no format AudioKodec recognizes and carry no tag, " +
                    "so there is no safe place to write one",
            )
        }
        val declaredEnd = if (container == AudioContainer.WAV ||
            container == AudioContainer.RF64 ||
            container == AudioContainer.AIFF
        ) {
            declaredContainerEnd(reader, container)
        } else {
            null
        }
        // The size may count a pad byte that the file does not have. The chunk
        // walk then checks that the last chunk ends with the file.
        val lacksPad = declaredEnd != null && reader.size >= 0 && declaredEnd == reader.size + 1
        if (declaredEnd != null && reader.size >= 0 && declaredEnd > reader.size && !lacksPad) {
            throw TruncatedStreamException(
                "${container?.displayName ?: "the container"} declares $declaredEnd bytes, " +
                    "but the source holds only ${reader.size}",
                reader.size,
            )
        }
        val externalTrailing = if (containerHasSeparateMetadata) {
            externalTrailingSpans(reader, existing, if (lacksPad) reader.size else declaredEnd)
        } else {
            emptyList()
        }
        val hadLeadingId3 = if (reader.baseOffset > 0 && (containerHasSeparateMetadata || container == AudioContainer.WAVPACK)) {
            val root = SourceReader(reader.source, reader.options)
            TagLocator.findAll(root, null).any {
                it.offset < reader.baseOffset &&
                    (it.format == TagFormat.ID3V2_2 ||
                        it.format == TagFormat.ID3V2_3 ||
                        it.format == TagFormat.ID3V2_4)
            }
        } else {
            false
        }
        val hadTrailingId3 = externalTrailing.any { isId3v2(it.block.format) }
        val nativeFormat = when (container) {
            AudioContainer.WAV, AudioContainer.RF64 -> TagFormat.RIFF_INFO
            AudioContainer.AIFF -> TagFormat.AIFF_TEXT
            else -> null
        }
        val riffCodePage = if (nativeFormat == TagFormat.RIFF_INFO) {
            TagLocator.riffCodePage(reader, container == AudioContainer.RF64)
        } else null
        val needsId3 = options.formats == null && nativeFormat != null &&
            NativeTextCapabilities.losses(tags, nativeFormat, riffCodePage).isNotEmpty()
        val addId3Chunk = needsId3 && !hadLeadingId3 && !hadTrailingId3 &&
            existing.none { isId3v2(it.format) }
        val willWriteId3 = if (containerHasSeparateMetadata) {
            options.formats?.any { isId3v2(it) }
                ?: (hadLeadingId3 || hadTrailingId3 || existing.any { isId3v2(it.format) } || needsId3)
        } else if (container == AudioContainer.WAVPACK) {
            // WavPack's tag is APEv2; an ID3v2 block is kept up to date only
            // where a file already has one, which is in front of the view
            // of the blocks that detection gives.
            options.formats?.any { isId3v2(it) } ?: (hadLeadingId3 || existing.any { isId3v2(it.format) })
        } else {
            options.formats == null || options.formats.any { isId3v2(it) }
        }
        if (nativeFormat != null && !willWriteId3 && options.formats?.isEmpty() != true) {
            if (TagFormat.BWF_BEXT in options.formats.orEmpty() && nativeFormat !in options.formats.orEmpty()) {
                BextTagWriter.requireNoModelledFields(tags)
            } else {
                NativeTextCapabilities.requireComplete(tags, nativeFormat, riffCodePage)
            }
        }
        val artworkTags = if (willWriteId3) {
            Id3v2Writer.normaliseArtwork(tags, requestedId3Version(options))
        } else {
            tags
        }
        // Prepare APE before the first sink write. APE has one item per
        // picture role, so extra images need a richer block in the same file.
        val wantApe = if (containerHasSeparateMetadata) {
            options.formats == null && externalTrailing.any {
                it.block.format == TagFormat.APEV1 || it.block.format == TagFormat.APEV2
            }
        } else if (container == AudioContainer.WAVPACK) {
            options.formats?.contains(TagFormat.APEV2) ?: true
        } else {
            options.formats?.contains(TagFormat.APEV2)
                ?: existing.any { it.format == TagFormat.APEV1 || it.format == TagFormat.APEV2 }
        }
        val picturesPreservedElsewhere = if (containerHasSeparateMetadata) {
            container == AudioContainer.FLAC || container == AudioContainer.OGG || container == AudioContainer.MP4 ||
                willWriteId3
        } else if (container == AudioContainer.WAVPACK) {
            willWriteId3
        } else {
            options.formats == null || options.formats.any { isId3v2(it) }
        }
        val ape = if (wantApe) {
            ApeTag.build(artworkTags, picturesPreservedElsewhere, chaptersPreservedElsewhere = willWriteId3)
        } else {
            null
        }
        if ((container == AudioContainer.FLAC || container == AudioContainer.OGG) &&
            options.formats?.isEmpty() != true
        ) {
            VorbisComment.requireRepresentable(artworkTags, chaptersPreservedElsewhere = willWriteId3)
        }
        val externalId3 = options.formats == null && containerHasSeparateMetadata &&
            (hadLeadingId3 || hadTrailingId3)
        // Validate and prepare complete ID3 before any output, including an
        // external prefix. Container chunks reuse the same prepared block.
        val id3 = if (willWriteId3) {
            val padding = if (!containerHasSeparateMetadata) options.padding else 0
            Id3v2Writer.build(artworkTags, requestedId3Version(options), padding)
        } else {
            null
        }
        // Unknown INFO entries have no ID3 projection. Encode them before
        // emitting an external prefix so a refusal leaves the sink untouched.
        val preparedInfo = if (nativeFormat == TagFormat.RIFF_INFO &&
            (options.formats == null || TagFormat.RIFF_INFO in options.formats)
        ) buildRiffInfo(artworkTags, id3 != null, riffCodePage) else null
        val preparedBext = if (nativeFormat == TagFormat.RIFF_INFO && TagFormat.BWF_BEXT in options.formats.orEmpty()) {
            BextTagWriter.build(artworkTags, reader.options)
        } else null
        val prefixId3 = if (externalId3) Id3v2Writer.withPadding(id3!!, options.padding) else null
        // FLAC and Ogg writers use -1 to mean "copy to EOF". Chunked
        // containers have their own finite declared end even when the source
        // cannot report a total size.
        val writerSourceEnd = reader.size
        val containerEnd = declaredEnd?.let { if (lacksPad) reader.size else it }
            ?: externalTrailing.firstOrNull()?.offset
            ?: writerSourceEnd
        // The MP4 rewrite is worked out in full first, so that a refusal
        // leaves the sink untouched.
        val preparedMp4 = if (container == AudioContainer.MP4) {
            Mp4Metadata.prepare(
                reader,
                artworkTags,
                includeTags = options.formats == null || TagFormat.MP4_ILST in options.formats,
                padding = options.padding,
                sourceEnd = containerEnd,
            )
        } else null
        // Loudness comments from another file are restated for this one, because
        // Opus and the other formats use different names and references.
        val keepsLoudness = loudnessComments(existing) == loudnessComments(tags.raw.blocks)
        // The same goes for the other containers with their own metadata.
        val preparedFlac = if (container == AudioContainer.FLAC) {
            FlacTagWriter.prepare(
                reader,
                artworkTags,
                reader.options,
                includeTags = options.formats == null ||
                    TagFormat.VORBIS_COMMENT in options.formats,
                audioEnd = containerEnd,
                chaptersPreservedElsewhere = willWriteId3,
                padding = options.padding,
                keepsLoudness = keepsLoudness,
            )
        } else null
        val plannedOgg = if (container == AudioContainer.OGG) {
            OggTagWriter.plan(
                reader, artworkTags, reader.options, sourceEnd = containerEnd,
                chaptersPreservedElsewhere = willWriteId3,
                prepared = preparedOgg,
                keepsLoudness = keepsLoudness,
            )
        } else null
        val preparedChunks = when (container) {
            AudioContainer.WAV, AudioContainer.RF64 -> prepareRiff(
                reader, options, rf64 = container == AudioContainer.RF64, sourceEnd = containerEnd,
                preparedId3 = id3, addId3Chunk = addId3Chunk, info = preparedInfo, bext = preparedBext,
            )
            AudioContainer.AIFF -> prepareAiff(
                reader, artworkTags, options, sourceEnd = containerEnd, preparedId3 = id3, addId3Chunk = addId3Chunk,
            )
            else -> null
        }
        if (lacksPad && preparedChunks?.lacksPad != true) {
            throw TruncatedStreamException(
                "${container?.displayName ?: "the container"} declares $declaredEnd bytes, " +
                    "but the source holds only ${reader.size}",
                reader.size,
            )
        }
        val copier = Copier(reader, sink)
        if (prefixId3 != null) sink.write(prefixId3)
        when (container) {
            AudioContainer.WAV, AudioContainer.RF64, AudioContainer.AIFF -> preparedChunks!!.writeTo(copier)
            AudioContainer.FLAC -> preparedFlac!!.writeTo(sink)
            AudioContainer.OGG -> plannedOgg!!.invoke(sink)
            AudioContainer.MP4 -> preparedMp4!!.writeTo(sink)
            null,
            AudioContainer.MPEG_AUDIO,
            AudioContainer.ADTS,
            AudioContainer.AC3,
            AudioContainer.DTS,
            AudioContainer.WAVPACK,
            -> writeAroundAudio(reader, existing, artworkTags, copier, options, ape, id3)
            else -> throw UnsupportedFeatureException(
                "writing tags into ${container.displayName}",
                "AudioKodec cannot write tags into a ${container.displayName} file yet. " +
                "It can read them.",
            )
        }
        if (containerHasSeparateMetadata && containerEnd >= 0) {
            writeExternalTrailing(
                reader,
                externalTrailing,
                artworkTags,
                copier,
                options,
                suffixStart = if (preparedChunks?.lacksPad == true && byteAt(reader, containerEnd) == 0) {
                    // The pad byte is there, and only the size left it out.
                    containerEnd + 1
                } else {
                    containerEnd
                },
                sourceEnd = if (writerSourceEnd >= 0) writerSourceEnd else Long.MAX_VALUE,
                ape = ape,
            )
        }
    }

    /** Refuses to replace a tag that AudioKodec found and could not read. */
    private fun requireReadable(tags: TagBundle) {
        for (block in tags.raw.blocks) {
            val entry = block.entries.firstOrNull { it.isUnreadableTag } ?: continue
            throw UnsupportedFeatureException(
                "rewriting an unreadable ${block.format.displayName} tag",
                "the file has a ${block.format.displayName} tag at byte ${block.offset} that cannot be read, and an edit " +
                    "would lose what it holds. To replace it, remove its raw entry, whose key is ${entry.key}.",
            )
        }
    }

    private fun loudnessComments(blocks: List<RawTagBlock>): List<Pair<String, String?>> = blocks
        .filter { it.format == TagFormat.VORBIS_COMMENT }
        .flatMap { block -> block.entries.filter { Loudness.named(it.key) != null }.map { it.key to it.text } }

    private fun byteAt(reader: SourceReader, at: Long): Int {
        if (reader.size in 0..at) return -1
        reader.seek(at)
        val byte = ByteArray(1)
        return if (reader.readSome(byte, 0, 1) == 1) byte[0].toInt() and 0xFF else -1
    }

    /** An MPEG program stream holds MPEG audio frames too, inside packets that must come first. */
    private fun isProgramStream(reader: SourceReader): Boolean {
        val head = ByteArray(4)
        reader.seek(0)
        return reader.readSome(head, 0, 4) == 4 && head.contentEquals(byteArrayOf(0, 0, 1, 0xBA.toByte()))
    }

    /**
     * Writes a file whose tags sit in front of and behind the audio.
     *
     * That is MP3 and every other bare codec stream. The audio is whatever
     * lies between the leading blocks and the trailing ones.
     */
    private fun writeAroundAudio(
        reader: SourceReader,
        existing: List<RawTagBlock>,
        tags: TagBundle,
        copier: Copier,
        options: TagWriteOptions,
        ape: ByteArray?,
        id3: ByteArray?,
    ) {
        val sink = copier.sink
        val size = reader.size
        val spans = tagSpans(reader, existing)

        var audioStart = 0L
        var audioEnd = if (size >= 0) size else Long.MAX_VALUE

        // Walk from each edge. A file commonly ends in APE, Lyrics3 and ID3v1
        // blocks back to back; looking at them from the front would only peel
        // off the last one because the earlier blocks do not themselves reach
        // the end of the file.
        for (span in spans) {
            if (span.offset <= audioStart && span.end > audioStart) {
                audioStart = span.end
            }
        }
        for (span in spans.asReversed()) {
            if (span.offset <= audioEnd && span.end >= audioEnd) {
                audioEnd = span.offset
            }
        }
        if (audioEnd < audioStart) audioEnd = audioStart

        if (id3 != null) sink.write(id3)
        copier.copy(audioStart, audioEnd)

        if (ape != null) sink.write(ape)

        // Formats without a writer are retained byte-for-byte. In particular,
        // an unrelated title edit must not erase a Lyrics3 block.
        for (span in spans) {
            if (span.block.format == TagFormat.LYRICS3) {
                copier.copy(span.offset, span.end)
            }
        }

        // An ID3v1 block is updated when the file already had one, and never
        // created. Writing a truncated copy of a tag the file already holds in
        // full helps nobody.
        val hadId3v1 = existing.any { it.format == TagFormat.ID3V1 }
        if (hadId3v1 && options.keepId3v1) {
            sink.write(id3v1For(tags))
        }
    }

    private class TagSpan(
        val block: RawTagBlock,
        val offset: Long,
        val end: Long,
    )

    private fun tagSpans(
        reader: SourceReader,
        blocks: List<RawTagBlock>,
    ): List<TagSpan> = blocks.map { block ->
        if (block.offset < reader.baseOffset) {
            throw CorruptStreamException(
                "tag offset ${block.offset} precedes this source view at ${reader.baseOffset}",
                block.offset,
            )
        }
        val offset = block.offset - reader.baseOffset
        val end = if (block.size > Long.MAX_VALUE - offset) {
            Long.MAX_VALUE
        } else {
            offset + block.size
        }
        TagSpan(block, offset, end)
    }.sortedBy { it.offset }

    /**
     * Recognised tag blocks appended after a self-contained container.
     *
     * RIFF and AIFF state their own end, while FLAC and Ogg have explicit end
     * markers. These legacy blocks can legally follow that end. They must not
     * be copied as audio or parsed as chunks during a metadata rewrite.
     */
    private fun externalTrailingSpans(
        reader: SourceReader,
        blocks: List<RawTagBlock>,
        declaredEnd: Long?,
    ): List<TagSpan> {
        if (reader.size < 0) return emptyList()
        val candidates = tagSpans(reader, blocks).filter {
            (declaredEnd == null || it.offset >= declaredEnd) &&
                (it.block.format == TagFormat.APEV1 ||
                    it.block.format == TagFormat.APEV2 ||
                    it.block.format == TagFormat.LYRICS3 ||
                    it.block.format == TagFormat.ID3V1 ||
                    isId3v2(it.block.format))
        }
        var end = reader.size
        val reversed = ArrayList<TagSpan>()
        for (span in candidates.asReversed()) {
            if (span.offset <= end && span.end >= end) {
                reversed.add(span)
                end = span.offset
            }
        }
        reversed.reverse()
        return reversed
    }

    private fun isId3v2(format: TagFormat): Boolean =
        format == TagFormat.ID3V2_2 ||
            format == TagFormat.ID3V2_3 ||
            format == TagFormat.ID3V2_4

    /**
     * End stated by a chunked container, relative to [reader].
     *
     * This separates an appended ID3v2 footer from an ID3 chunk that happens
     * to be the final chunk inside RIFF or AIFF.
     */
    private fun declaredContainerEnd(
        reader: SourceReader,
        container: AudioContainer?,
    ): Long? {
        return when (container) {
            AudioContainer.WAV -> {
                if (WaveReader.statedSizes(reader).unfinished) {
                    throw UnsupportedFeatureException(
                        "tags in a WAV whose sizes were never written",
                        "the recording was not finished or went to a pipe; decode it and encode it again to complete the file",
                    )
                }
                reader.seek(4)
                val size = reader.readU32Le()
                if (size < 4L) {
                    throw CorruptStreamException("a RIFF size must include its four-byte form type", 4)
                }
                val stated = size + 8L
                WaveReader.endWithoutPads(reader, stated).takeIf { it >= 0 } ?: stated
            }
            AudioContainer.RF64 -> {
                reader.seek(12)
                if (reader.readFourCc() != "ds64") {
                    throw CorruptStreamException("an RF64 or BW64 file must put ds64 first", 12)
                }
                val ds64Size = reader.readU32Le()
                if (ds64Size < 28L) {
                    throw CorruptStreamException("an RF64 ds64 chunk is at least 28 bytes", 12)
                }
                val size = reader.readI64Le()
                if (size < 4L || size > Long.MAX_VALUE - 8L) {
                    throw CorruptStreamException("the RF64 ds64 RIFF size is invalid", 20)
                }
                size + 8L
            }
            AudioContainer.AIFF -> {
                reader.seek(4)
                val size = reader.readU32Be()
                if (size < 4L) {
                    throw CorruptStreamException("an AIFF FORM size must include its form type", 4)
                }
                size + 8L
            }
            else -> null
        }
    }

    /** Re-emits appended legacy tags and preserves every unknown suffix byte. */
    private fun writeExternalTrailing(
        reader: SourceReader,
        spans: List<TagSpan>,
        tags: TagBundle,
        copier: Copier,
        options: TagWriteOptions,
        suffixStart: Long,
        sourceEnd: Long,
        ape: ByteArray?,
    ) {
        val sink = copier.sink
        var cursor = suffixStart
        var wroteApe = false
        for (span in spans) {
            if (span.end <= cursor) continue
            if (span.offset < cursor) {
                throw CorruptStreamException(
                    "an appended ${span.block.format.displayName} block overlaps the container",
                    reader.absoluteOffset(span.offset),
                )
            }
            copier.copy(cursor, span.offset)
            when (span.block.format) {
                TagFormat.APEV1, TagFormat.APEV2 -> {
                    if (ape != null && !wroteApe) {
                        sink.write(ape)
                        wroteApe = true
                    }
                }
                TagFormat.LYRICS3 -> copier.copy(span.offset, span.end)
                TagFormat.ID3V1 -> {
                    if (options.keepId3v1) sink.write(id3v1For(tags))
                }
                // Existing external ID3v2 is either replaced by the leading
                // block written above or by an explicitly requested native
                // RIFF/AIFF chunk.
                TagFormat.ID3V2_2, TagFormat.ID3V2_3, TagFormat.ID3V2_4 -> Unit
                else -> copier.copy(span.offset, span.end)
            }
            cursor = span.end
        }
        copier.copy(cursor, sourceEnd)
    }

    /** The parts of a chunked file that an edit leaves alone. Neighboring chunks become one range. */
    private class KeptRanges(private val what: String) {
        private val ranges = ArrayList<LongRange>()
        private var start = 0L
        private var end = 0L
        var size = 0L
            private set

        fun add(from: Long, to: Long) {
            size = checkedAdd(size, to - from, what)
            if (from != end) {
                if (end > start) ranges.add(start until end)
                start = from
            }
            end = to
        }

        /** The ranges in file order, where neighbors are one range. */
        fun all(): List<LongRange> = if (end > start) ranges + listOf(start until end) else ranges
    }

    /** A chunked file that is planned in full, so that writing it can only fail on input or output. */
    private class PreparedChunks(
        private val head: List<ByteArray>,
        private val kept: KeptRanges,
        /** True when the last chunk is odd and the form ends without its pad byte. */
        val lacksPad: Boolean,
        /** True when that chunk stays, and the byte has to be added. */
        private val addsPad: Boolean,
        private val tail: List<ByteArray>,
    ) {
        fun writeTo(copier: Copier) {
            for (part in head) copier.sink.write(part)
            for (range in kept.all()) copier.copy(range.first, range.last + 1)
            if (addsPad) copier.sink.write(ByteArray(1))
            for (part in tail) copier.sink.write(part)
        }
    }

    /** One chunk with its header and its pad byte. */
    private fun chunk(id: String, body: ByteArray, bigEndian: Boolean): ByteArray {
        val size = 8L + body.size + body.size % 2
        if (size > Int.MAX_VALUE) throw AudioKodecException("a '$id' chunk is too large for a Kotlin array")
        val out = ByteArray(size.toInt())
        for (index in 0 until 4) {
            out[index] = id[index].code.toByte()
            out[4 + index] = (body.size ushr 8 * if (bigEndian) 3 - index else index).toByte()
        }
        body.copyInto(out, 8)
        return out
    }

    /** Plans a RIFF file with its metadata chunks replaced. */
    private fun prepareRiff(
        reader: SourceReader,
        options: TagWriteOptions,
        rf64: Boolean,
        sourceEnd: Long,
        preparedId3: ByteArray?,
        addId3Chunk: Boolean,
        info: ByteArray?,
        bext: ByteArray?,
    ): PreparedChunks {
        val size = sourceEnd
        reader.seek(0)
        val riffId = reader.readFourCc()
        reader.readU32Le()
        val formType = reader.readFourCc()
        if (rf64 && riffId != "RF64" && riffId != "BW64") {
            throw CorruptStreamException("expected an RF64 or BW64 header, found '$riffId'", 0)
        }

        val explicitlyWantsId3 = options.formats?.let {
            TagFormat.ID3V2_4 in it || TagFormat.ID3V2_3 in it
        } == true

        // The header is written once the body is measured, so the sizes are
        // right even on a sink that cannot be patched.
        val kept = KeptRanges("RIFF rewrite")
        var lacksPad = false
        var addsPad = false
        var ds64: Ds64Rewrite? = null
        var hadId3Chunk = false
        reader.seek(12)
        while (true) {
            if (size >= 0) {
                val left = size - reader.position
                if (left == 0L) break
                if (left < 0L) {
                    throw CorruptStreamException(
                        "the RIFF chunk walk passed the declared form end",
                        reader.position,
                    )
                }
                if (left < 8L) {
                    throw TruncatedStreamException(
                        "the RIFF form ends with only $left bytes of a chunk header",
                        reader.position,
                    )
                }
            } else if (reader.exhausted()) {
                break
            }
            val id = reader.readFourCc()
            val chunkStart = reader.position - 4
            val storedSize = reader.readU32Le()
            val bodyStart = reader.position
            var tableEntry: Ds64Entry? = null
            val chunkSize = if (rf64 && storedSize == UINT32_MAX) {
                val sizes = ds64 ?: throw CorruptStreamException(
                    "RF64 chunk '$id' uses a placeholder before a ds64 chunk", chunkStart,
                )
                if (id == "data") {
                    sizes.dataSize
                } else {
                    sizes.take(id)?.also { tableEntry = it }?.size
                        ?: throw CorruptStreamException(
                            "RF64 chunk '$id' uses a placeholder with no ds64 table entry",
                            chunkStart,
                        )
                }
            } else {
                storedSize
            }
            if (chunkSize > Long.MAX_VALUE - bodyStart) {
                throw CorruptStreamException("RIFF chunk '$id' size overflows its offset", chunkStart)
            }
            var next = bodyStart + chunkSize
            lacksPad = chunkSize % 2 == 1L && next == size
            if (chunkSize % 2 == 1L && !lacksPad) {
                if (next == Long.MAX_VALUE) {
                    throw CorruptStreamException("RIFF chunk '$id' padding overflows", chunkStart)
                }
                next++
            }
            if (next <= chunkStart || size >= 0 && next > size) {
                throw TruncatedStreamException(
                    "RIFF chunk '$id' declares $chunkSize bytes past the end of the file",
                    chunkStart,
                )
            }

            if (id == "ds64") {
                if (!rf64) {
                    throw CorruptStreamException("a RIFF file contains an RF64 ds64 chunk", chunkStart)
                }
                if (ds64 != null) {
                    throw CorruptStreamException("an RF64 file contains more than one ds64 chunk", chunkStart)
                }
                ds64 = readDs64ForRewrite(reader, chunkSize, chunkStart)
                reader.seek(next)
                if (size in 1..next) break
                continue
            }

            val drop = when (id) {
                "bext" -> TagFormat.BWF_BEXT in options.formats.orEmpty()
                "id3 ", "ID3 " -> {
                    hadId3Chunk = true
                    true
                }
                "LIST" -> {
                    val listType = if (chunkSize >= 4) reader.readFourCc() else ""
                    listType == "INFO"
                }
                else -> false
            }
            if (!drop) {
                kept.add(chunkStart, next)
                addsPad = lacksPad
            } else {
                tableEntry?.keep = false
            }

            reader.seek(next)
            if (size in 1..next) break
        }
        if (rf64 && ds64 == null) {
            throw CorruptStreamException("an RF64 file has no ds64 chunk", 12)
        }
        val id3 = if (explicitlyWantsId3 || options.formats == null && hadId3Chunk || addId3Chunk) {
            // An empty model is a request to remove the tag. Unknown raw ID3
            // frames still make this larger than the ten-byte header and are
            // therefore retained.
            preparedId3?.takeIf { it.size > 10 }
        } else {
            null
        }

        var body = 4L
        val ds64Entries = ds64?.entries?.filter { it.keep }.orEmpty()
        if (rf64) {
            body = checkedAdd(
                body,
                36L + ds64Entries.size.toLong() * 12L,
                "RF64 rewrite",
            )
        }
        body = checkedAdd(body, kept.size, "RIFF rewrite")
        if (addsPad) body = checkedAdd(body, 1, "RIFF rewrite")
        val tail = listOfNotNull(info, id3?.let { chunk("id3 ", it, bigEndian = false) })
        for (part in tail) body = checkedAdd(body, part.size.toLong(), "RIFF rewrite")
        if (bext != null) body = checkedAdd(body, bext.size.toLong(), "RIFF rewrite")
        if (!rf64 && body > UINT32_MAX) {
            throw UnsupportedFeatureException(
                "a RIFF tag edit that grows past 4 GiB",
                "the rewritten RIFF file needs RF64 sizes; write it as RF64 before adding these tags",
            )
        }

        val header = ByteArrayAudioSink(64)
        val writer = SinkWriter(header)
        writer.writeFourCc(riffId)
        writer.writeU32Le(if (rf64) UINT32_MAX else body)
        writer.writeFourCc(formType)
        ds64?.let { sizes ->
            writer.writeFourCc("ds64")
            writer.writeU32Le(28L + ds64Entries.size.toLong() * 12L)
            writer.writeI64Le(body)
            writer.writeI64Le(sizes.dataSize)
            writer.writeI64Le(sizes.sampleCount)
            writer.writeU32Le(ds64Entries.size.toLong())
            for (entry in ds64Entries) {
                writer.writeFourCc(entry.id)
                writer.writeI64Le(entry.size)
            }
        }
        return PreparedChunks(listOfNotNull(header.toByteArray(), bext), kept, lacksPad, addsPad, tail)
    }

    private class Ds64Entry(
        val id: String,
        val size: Long,
        var keep: Boolean = true,
    )

    private class Ds64Rewrite(
        val dataSize: Long,
        val sampleCount: Long,
        val entries: List<Ds64Entry>,
        private val index: RiffSizeTable<Ds64Entry>,
    ) {
        fun take(id: String): Ds64Entry? = index.take(id)
    }

    /** Reads every field needed to rebuild an RF64 ds64 chunk after an edit. */
    private fun readDs64ForRewrite(
        reader: SourceReader,
        chunkSize: Long,
        at: Long,
    ): Ds64Rewrite {
        if (chunkSize < 28L) {
            throw CorruptStreamException("an RF64 ds64 chunk is at least 28 bytes", at)
        }
        reader.readI64Le() // The old RIFF size is replaced after measuring the output.
        val dataSize = reader.readI64Le()
        val sampleCount = reader.readI64Le()
        if (dataSize < 0 || sampleCount < 0) {
            throw CorruptStreamException(
                "an RF64 ds64 data size or sample count exceeds the signed 64-bit range",
                at,
            )
        }
        val count = reader.readU32Le()
        val available = (chunkSize - 28L) / 12L
        if (count > available || count > Int.MAX_VALUE) {
            throw CorruptStreamException(
                "an RF64 ds64 chunk declares $count table entries but holds $available",
                at,
            )
        }
        reader.options.checkAllocation(count * RiffSizeTable.BYTES_PER_ENTRY, "the RF64 ds64 size table")
        val entries = ArrayList<Ds64Entry>(count.toInt())
        val index = RiffSizeTable<Ds64Entry>(reader.options)
        repeat(count.toInt()) {
            val id = reader.readFourCc()
            val entrySize = reader.readI64Le()
            if (entrySize < 0) {
                throw CorruptStreamException("RF64 ds64 size for '$id' is negative", at)
            }
            val entry = Ds64Entry(id, entrySize)
            index.add(id, entry)
            entries.add(entry)
        }
        return Ds64Rewrite(
            dataSize = dataSize,
            sampleCount = sampleCount,
            entries = entries,
            index = index,
        )
    }

    /**
     * Builds a `LIST INFO` chunk, or returns null when there is nothing to say.
     *
     * An entry nobody changed keeps its stored bytes, whether AudioKodec has a
     * field for it or not. A new value ends with a null, as the format asks.
     */
    internal fun buildRiffInfo(
        tags: TagBundle,
        valuesPreservedInId3: Boolean = false,
        codePage: Int? = null,
    ): ByteArray? {
        if (!valuesPreservedInId3) NativeTextCapabilities.requireComplete(tags, TagFormat.RIFF_INFO, codePage)
        val entries = ArrayList<Pair<String, ByteArray>>()
        // Bytes that are no entry go behind the entries, where they were.
        var unread = ByteArray(0)
        val plan = FlatTagPlan(tags, tags.raw.blocksOf(TagFormat.RIFF_INFO), TagMapping::riffInfoKeyFor, joinsTotals = false)
        for (piece in plan.pieces(isPicture = { false }, keepsPicture = { true })) when (piece) {
            is FlatTagPlan.Piece.Stored -> {
                val key = piece.entry.key
                val item = piece.entry.storedItem
                if (piece.entry.isUnreadableItem) {
                    unread += piece.entry.binary ?: ByteArray(0)
                    continue
                }
                if (key.length != 4 || key.any { it.code !in 0x20..0x7E }) continue
                if (item != null && item.codePage == codePage) {
                    entries.add(key to item.bytes)
                    continue
                }
                val value = piece.entry.text?.takeIf { it.isNotEmpty() } ?: continue
                val field = TagMapping.fieldFor(TagFormat.RIFF_INFO, piece.entry)
                if ('\u0000' in value || value != value.trim() || !NativeTextEncoding.fits(value, codePage)) {
                    if (field != null && valuesPreservedInId3) continue
                    throw UnsupportedFeatureException("RIFF INFO entry $key cannot retain its text in code page ${codePage ?: 65001}")
                }
                entries.add(key to terminated(NativeTextEncoding.encode(value, codePage)))
            }
            is FlatTagPlan.Piece.Value -> for (value in piece.values) {
                if (NativeTextCapabilities.fits(piece.field, value, TagFormat.RIFF_INFO, codePage)) {
                    entries.add(piece.name to terminated(NativeTextEncoding.encode(value, codePage)))
                }
            }
        }
        if (entries.isEmpty() && unread.isEmpty()) return null
        if (unread.size % 2 == 1) unread += 0

        var body = 4L + unread.size
        for ((_, value) in entries) {
            body = checkedAdd(
                body,
                8L + value.size + value.size % 2,
                "RIFF INFO chunk",
            )
        }
        if (body > UINT32_MAX || body > Int.MAX_VALUE - 8L) {
            throw AudioKodecException("a RIFF INFO chunk is too large to represent")
        }
        val out = ByteArray(8 + body.toInt())
        var position = 0
        fun ascii(text: String) {
            for (c in text) out[position++] = c.code.toByte()
        }
        fun u32(value: Int) {
            out[position++] = value.toByte()
            out[position++] = (value ushr 8).toByte()
            out[position++] = (value ushr 16).toByte()
            out[position++] = (value ushr 24).toByte()
        }
        ascii("LIST")
        u32(body.toInt())
        ascii("INFO")
        for ((key, value) in entries) {
            ascii(key)
            u32(value.size)
            value.copyInto(out, position)
            // An odd value is followed by a pad byte, which is zero already.
            position += value.size + value.size % 2
        }
        unread.copyInto(out, position)
        position += unread.size
        return out.copyOf(position)
    }

    private fun terminated(value: ByteArray): ByteArray = value.copyOf(value.size + 1)

    /**
     * Builds repeated annotations and singular native title, author and copyright chunks.
     * Values beyond native text's limits need a complete ID3 carrier in the same file.
     */
    internal fun buildAiffTextChunks(tags: TagBundle, valuesPreservedInId3: Boolean = false): List<ByteArray> {
        if (!valuesPreservedInId3) NativeTextCapabilities.requireComplete(tags, TagFormat.AIFF_TEXT)
        val text = ArrayList<ByteArray>()
        val plan = FlatTagPlan(tags, tags.raw.blocksOf(TagFormat.AIFF_TEXT), TagMapping::aiffChunkFor, joinsTotals = false)
        for (piece in plan.pieces(isPicture = { false }, keepsPicture = { true })) when (piece) {
            is FlatTagPlan.Piece.Stored -> {
                val value = piece.entry.text.orEmpty()
                val body = piece.entry.storedItem?.bytes
                    ?: TagText.encodeLatin1(value).takeIf { value.isNotEmpty() && NativeTextEncoding.isAscii(value) }
                    ?: continue
                text.add(chunk(piece.entry.key, body, bigEndian = true))
            }
            is FlatTagPlan.Piece.Value -> for (value in piece.values) {
                if (!NativeTextCapabilities.fits(piece.field, value, TagFormat.AIFF_TEXT)) continue
                text.add(chunk(piece.name, TagText.encodeLatin1(value), bigEndian = true))
                if (piece.name != "ANNO") break
            }
        }
        return text
    }

    /** Plans an AIFF file with its text chunks replaced. */
    private fun prepareAiff(
        reader: SourceReader,
        tags: TagBundle,
        options: TagWriteOptions,
        sourceEnd: Long,
        preparedId3: ByteArray?,
        addId3Chunk: Boolean,
    ): PreparedChunks {
        val size = sourceEnd
        reader.seek(0)
        reader.readFourCc()
        reader.readU32Be()
        val formType = reader.readFourCc()

        val text = if (options.formats == null || TagFormat.AIFF_TEXT in options.formats) {
            buildAiffTextChunks(tags, valuesPreservedInId3 = preparedId3 != null)
        } else {
            emptyList()
        }
        val explicitlyWantsId3 = options.formats?.let {
            TagFormat.ID3V2_4 in it || TagFormat.ID3V2_3 in it
        } == true

        val kept = KeptRanges("AIFF rewrite")
        var lacksPad = false
        var addsPad = false
        var hadId3Chunk = false
        reader.seek(12)
        while (true) {
            if (size >= 0) {
                val left = size - reader.position
                if (left == 0L) break
                if (left < 0L) {
                    throw CorruptStreamException(
                        "the AIFF chunk walk passed the declared form end",
                        reader.position,
                    )
                }
                if (left < 8L) {
                    throw TruncatedStreamException(
                        "the AIFF form ends with only $left bytes of a chunk header",
                        reader.position,
                    )
                }
            } else if (reader.exhausted()) {
                break
            }
            val id = reader.readFourCc()
            val chunkStart = reader.position - 4
            val chunkSize = reader.readU32Be()
            val bodyStart = reader.position
            if (chunkSize > Long.MAX_VALUE - bodyStart) {
                throw CorruptStreamException(
                    "AIFF chunk '$id' size overflows its offset",
                    chunkStart,
                )
            }
            var next = bodyStart + chunkSize
            lacksPad = chunkSize % 2 == 1L && next == size
            if (chunkSize % 2 == 1L && !lacksPad) {
                if (next == Long.MAX_VALUE) {
                    throw CorruptStreamException(
                        "AIFF chunk '$id' padding overflows",
                        chunkStart,
                    )
                }
                next++
            }
            if (next <= chunkStart) {
                throw CorruptStreamException("AIFF chunk '$id' does not advance", chunkStart)
            }
            if (size >= 0 && next > size) {
                throw TruncatedStreamException(
                    "AIFF chunk '$id' declares $chunkSize bytes past end of file",
                    chunkStart,
                )
            }

            val isId3 = id == "ID3 " || id == "id3 "
            if (isId3) hadId3Chunk = true
            val drop = id == "NAME" || id == "AUTH" || id == "(c) " || id == "ANNO" || isId3
            if (!drop) {
                kept.add(chunkStart, next)
                addsPad = lacksPad
            }

            reader.seek(next)
            if (size in 1..next) break
        }
        val id3 = if (explicitlyWantsId3 || options.formats == null && hadId3Chunk || addId3Chunk) {
            preparedId3?.takeIf { it.size > 10 }
        } else {
            null
        }

        var body = 4L
        body = checkedAdd(body, kept.size, "AIFF rewrite")
        if (addsPad) body = checkedAdd(body, 1, "AIFF rewrite")
        val tail = text + listOfNotNull(id3?.let { chunk("ID3 ", it, bigEndian = true) })
        for (part in tail) body = checkedAdd(body, part.size.toLong(), "AIFF rewrite")
        if (body > UINT32_MAX) {
            throw UnsupportedFeatureException(
                "an AIFF tag edit that grows past 4 GiB",
                "AIFF has no 64-bit size extension for this rewritten file",
            )
        }

        val header = ByteArrayAudioSink(64)
        val writer = SinkWriter(header)
        writer.writeFourCc("FORM")
        writer.writeU32Be(body)
        writer.writeFourCc(formType)
        return PreparedChunks(listOf(header.toByteArray()), kept, lacksPad, addsPad, tail)
    }

    private fun id3v1For(tags: TagBundle): ByteArray = Id3v1.write(
        title = tags[TagField.TITLE],
        artist = tags[TagField.ARTIST],
        album = tags[TagField.ALBUM],
        year = tags[TagField.DATE]?.take(4),
        comment = tags[TagField.COMMENT],
        track = tags.number(TagField.TRACK_NUMBER),
        genre = tags[TagField.GENRE],
    )

    private fun requestedId3Version(options: TagWriteOptions): Int {
        val requested = options.formats ?: return options.id3Version
        return when {
            TagFormat.ID3V2_3 in requested -> 3
            TagFormat.ID3V2_4 in requested -> 4
            else -> options.id3Version
        }
    }

    private fun validateRequestedFormats(
        container: AudioContainer?,
        requested: Set<TagFormat>?,
    ) {
        if (requested == null) return
        val allowed = when (container) {
            AudioContainer.WAV, AudioContainer.RF64 ->
                setOf(TagFormat.RIFF_INFO, TagFormat.BWF_BEXT, TagFormat.ID3V2_3, TagFormat.ID3V2_4)
            AudioContainer.AIFF ->
                setOf(TagFormat.AIFF_TEXT, TagFormat.ID3V2_3, TagFormat.ID3V2_4)
            AudioContainer.FLAC, AudioContainer.OGG ->
                setOf(TagFormat.VORBIS_COMMENT)
            AudioContainer.MP4 -> setOf(TagFormat.MP4_ILST)
            null,
            AudioContainer.MPEG_AUDIO,
            AudioContainer.ADTS,
            AudioContainer.AC3,
            AudioContainer.DTS,
            AudioContainer.WAVPACK,
            -> setOf(TagFormat.ID3V2_3, TagFormat.ID3V2_4, TagFormat.APEV2)
            else -> return
        }
        val unsupported = requested - allowed
        if (unsupported.isNotEmpty()) {
            val where = container?.displayName ?: "a bare codec stream"
            throw UnsupportedFeatureException(
                "writing ${unsupported.joinToString { it.displayName }} into $where",
                "$where supports ${allowed.joinToString { it.displayName }} tag output here",
            )
        }
        if (container == AudioContainer.OGG && TagFormat.VORBIS_COMMENT !in requested) {
            throw UnsupportedFeatureException(
                "removing the mandatory Ogg comment packet",
                "Vorbis, Opus, Speex and Ogg FLAC mappings require their comment header; " +
                    "request VORBIS_COMMENT when rewriting an Ogg file",
            )
        }
    }

    /** Copies ranges of the source to the sink, unchanged, with one buffer for all of them. */
    private class Copier(private val reader: SourceReader, val sink: AudioSink) {
        private var buffer = ByteArray(0)

        fun copy(from: Long, to: Long) {
            if (to <= from) return
            reader.seek(from)
            var left = to - from
            val chunk = minOf(left, COPY_CHUNK.toLong()).toInt()
            if (buffer.size < chunk) buffer = ByteArray(chunk)
            while (left > 0) {
                val got = reader.readSome(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
                if (got <= 0) {
                    if (to != Long.MAX_VALUE) {
                        throw TruncatedStreamException(
                            "the source ended with $left bytes still to copy",
                            reader.position,
                        )
                    }
                    break
                }
                sink.write(buffer, 0, got)
                left -= got
            }
        }
    }

    private fun checkedAdd(left: Long, right: Long, what: String): Long {
        if (right < 0 || left > Long.MAX_VALUE - right) {
            throw AudioKodecException("$what size overflows 64 bits")
        }
        return left + right
    }
}

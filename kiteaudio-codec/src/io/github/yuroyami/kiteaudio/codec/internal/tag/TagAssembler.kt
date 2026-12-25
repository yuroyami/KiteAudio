package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.AudioSink
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.internal.flac.FlacMetadata
import io.github.yuroyami.kiteaudio.codec.tag.PictureType
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.RawTags
import io.github.yuroyami.kiteaudio.codec.tag.ReplayGain
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagChapter
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture

/**
 * Turns the tag blocks found in a file into one merged view.
 *
 * A file with more than one block is the normal case rather than the odd one:
 * an MP3 written by two programs a decade apart usually has an ID3v2 block at
 * the front and an ID3v1 block at the end that disagrees with it. The rule is
 * the one every player uses, which is that the richer format wins, and it is
 * expressed as [TagFormat.precedence].
 */
internal object TagAssembler {

    fun assemble(
        blocks: List<RawTagBlock>,
        options: DecodeOptions = DecodeOptions.DEFAULT,
        /** Chapters the container keeps outside its tag blocks, as MP4 does. */
        containerChapters: List<TagChapter> = emptyList(),
    ): TagBundle {
        if (blocks.isEmpty() && containerChapters.isEmpty()) return TagBundle.EMPTY

        // Highest precedence first, so the first block to state a field is the
        // one that keeps it. A stable sort keeps file order among equals,
        // which matters when a file somehow has two blocks of one format.
        val ordered = blocks.sortedByDescending { it.format.precedence }
        // Two tags of one file usually hold the same chapters, so one list
        // counts: the first that is not empty, by precedence.
        var chapters = emptyList<TagChapter>()
        for (block in ordered) {
            if (chapters.isEmpty() && block.format.precedence <= CONTAINER_CHAPTER_PRECEDENCE) chapters = containerChapters
            if (chapters.isEmpty() && Id3Dates.isId3(block.format)) chapters = Id3v2Reader.chaptersOf(block, options)
        }
        if (chapters.isEmpty()) chapters = containerChapters

        val merged = mergeFields(blocks, options)
        return TagBundle(
            fields = merged.fields,
            pictures = mergedPictures(ordered, options),
            chapters = chapters.distinct().sortedBy { it.startMillis },
            replayGain = if (merged.gain.isEmpty) null else merged.gain,
            raw = RawTags(blocks),
        )
    }

    /** The distinct artwork of [blocks], each image with the richest description one of them has. */
    fun mergedPictures(
        blocks: List<RawTagBlock>,
        options: DecodeOptions = DecodeOptions(maxAllocationBytes = Long.MAX_VALUE),
    ): List<TagPicture> {
        val pictures = ArrayList<Pair<TagPicture, PictureMetadata>>()
        fun addPictures(values: List<TagPicture>, metadata: PictureMetadata) {
            for (picture in values) {
                options.checkAllocation((pictures.size.toLong() + 1) * 64L, "collecting tag artwork")
                pictures.add(picture to metadata)
            }
        }
        for (block in blocks.sortedByDescending { it.format.precedence }) when (block.format) {
            TagFormat.ID3V2_2, TagFormat.ID3V2_3, TagFormat.ID3V2_4 ->
                addPictures(Id3v2Reader.picturesOf(block), PictureMetadata.RICH)
            TagFormat.VORBIS_COMMENT -> {
                addPictures(vorbisPicturesOf(block, options, legacy = false), PictureMetadata.RICH)
                addPictures(vorbisPicturesOf(block, options, legacy = true), PictureMetadata.LEGACY_COVER)
            }
            TagFormat.APEV1, TagFormat.APEV2 -> addPictures(apePicturesOf(block, options), PictureMetadata.APE)
            TagFormat.MP4_ILST -> addPictures(mp4PicturesOf(block), PictureMetadata.MP4_COVER)
            else -> Unit
        }
        val artwork = TagPictureMerge(options)
        for ((picture, metadata) in pictures.sortedByDescending { it.second.richness }) artwork.add(picture, metadata)
        return artwork.pictures
    }

    /** Where the chapters an MP4 or Matroska file keeps in its structure rank among its tags. */
    private const val CONTAINER_CHAPTER_PRECEDENCE = 90

    /** The merged text of several blocks, without their pictures and chapters. */
    class Merged(val fields: Map<TagField, List<String>>, val gain: ReplayGain)

    fun mergeFields(blocks: List<RawTagBlock>, options: DecodeOptions): Merged {
        val fields = LinkedHashMap<TagField, FieldValues>()
        val claimedBy = HashMap<TagField, Int>()
        val gain = ReplayGainReader()
        for (block in blocks.sortedByDescending { it.format.precedence }) {
            val precedence = block.format.precedence
            val combinedDate = Id3Dates.combined(block)
            for (entry in block.entries) {
                if (entry.isUnmodelled) continue
                gain.consider(block.format, entry)

                val pair = TagMapping.numberAndTotalFor(block.format, entry.key)
                if (pair != null) {
                    val text = entry.text ?: continue
                    val (numberField, totalField) = pair
                    val slash = text.indexOf('/')
                    val number = if (slash >= 0) text.substring(0, slash) else text
                    val total = if (slash >= 0) text.substring(slash + 1) else null
                    addValue(fields, claimedBy, numberField, number.trim(), precedence, options)
                    if (!total.isNullOrBlank()) {
                        addValue(fields, claimedBy, totalField, total.trim(), precedence, options)
                    }
                    continue
                }

                val field = TagMapping.fieldFor(block.format, entry) ?: continue
                var value = entry.text ?: continue
                if (field == TagField.DATE && Id3Dates.isYear(entry.key) && combinedDate != null) {
                    value = combinedDate
                }
                if (
                    field == TagField.GENRE &&
                    (block.format == TagFormat.ID3V2_2 || block.format == TagFormat.ID3V2_3 || block.format == TagFormat.ID3V2_4)
                ) {
                    for (genre in Id3Genres.resolveAll(value)) {
                        addValue(fields, claimedBy, field, genre, precedence, options)
                    }
                    continue
                }
                if (field == TagField.COMPILATION) value = normaliseFlag(value)
                // Free-form text carries meaningful spaces and line endings.
                // Keeping it exact also lets ID3 recognise unchanged frames.
                if (field != TagField.COMMENT && field != TagField.LYRICS) value = value.trim()
                addValue(fields, claimedBy, field, value, precedence, options)
            }
        }
        return Merged(fields.mapValues { it.value.values }, gain.build())
    }

    /**
     * Adds a value unless a higher-precedence block already claimed the field.
     *
     * A second value from the same block is an extra value, because formats
     * that allow two artists mean both. A value from a lower block is a stale
     * copy and is dropped.
     */
    private fun addValue(
        fields: MutableMap<TagField, FieldValues>,
        claimedBy: MutableMap<TagField, Int>,
        field: TagField,
        value: String,
        precedence: Int,
        options: DecodeOptions,
    ) {
        if (value.isEmpty()) return
        val owner = claimedBy[field]
        if (owner != null && owner > precedence) return
        if (owner == null) {
            claimedBy[field] = precedence
        }
        val existing = fields.getOrPut(field) { FieldValues(options) }
        if (existing.index.add(value)) existing.values.add(value)
    }

    private class FieldValues(options: DecodeOptions) {
        val values = ArrayList<String>()
        val index = TagValueIndex<String>(naturalOrder()) { count ->
            // The index nodes and the ordered value references grow together.
            options.checkAllocation(count.toLong() * 64L, "remembering merged tag field values")
        }
    }

    /** Turns the several spellings of a yes or no field into `1` or `0`. */
    private fun normaliseFlag(value: String): String {
        val trimmed = value.trim()
        return when (trimmed.lowercase()) {
            "1", "true", "yes", "on" -> "1"
            "0", "false", "no", "off", "" -> "0"
            else -> trimmed
        }
    }

    /**
     * Reads the pictures a Vorbis comment carries.
     *
     * Vorbis has no picture field, so one was bolted on: a `METADATA_BLOCK_PICTURE`
     * comment holds a base64 copy of a FLAC picture block. FLAC files carry
     * the same structure directly, without the base64 step.
     */
    fun vorbisPicturesOf(
        block: RawTagBlock,
        options: DecodeOptions,
        legacy: Boolean,
    ): List<TagPicture> {
        val pictures = ArrayList<TagPicture>()
        val coverArtMime = block.entries.firstOrNull { !it.isOpaqueVorbisComment && it.key.equals("COVERARTMIME", true) }?.text
        for (entry in block.entries) {
            if (entry.isOpaqueVorbisComment) continue
            val key = entry.key.uppercase()
            if (!legacy && key == "METADATA_BLOCK_PICTURE") {
                // A FLAC file carries the structure in a metadata block, so
                // the reader hands it over as bytes. Ogg has no such block and
                // wraps the same structure in base64 inside a comment. Both
                // arrive here, and which one this is depends on which field is
                // filled in.
                val binary = entry.binary
                val decoded = if (binary != null) {
                    binary
                } else {
                    Base64.decodeOrNull(entry.text ?: continue, options) ?: continue
                }
                FlacPicture.parse(decoded, options)?.let { pictures.add(it) }
            } else if (legacy && key == "COVERART") {
                // An older convention: base64 of the image itself, with the
                // media type in a separate comment.
                val text = entry.text ?: continue
                val decoded = Base64.decodeOrNull(text, options) ?: continue
                pictures.add(
                    TagPicture(
                        type = PictureType.FRONT_COVER,
                        mimeType = coverArtMime ?: sniffImageType(decoded),
                        bytes = decoded,
                    ),
                )
            }
        }
        return pictures
    }

    /** APE stores a picture as a description, a null, and then the image. */
    fun apePicturesOf(
        block: RawTagBlock,
        options: DecodeOptions,
    ): List<TagPicture> {
        val pictures = ArrayList<TagPicture>()
        for (entry in block.entries) {
            if (!entry.key.startsWith("Cover Art", ignoreCase = true)) continue
            val data = entry.binary ?: continue
            var split = -1
            for (i in data.indices) {
                if (data[i].toInt() == 0) {
                    split = i
                    break
                }
            }
            val description = if (split > 0) {
                TagText.decodeUtf8OrNull(data, 0, split, options)
                    ?: TagText.decodeLatin1(data, 0, split, options)
            } else {
                ""
            }
            val image = if (split >= 0) {
                val imageSize = data.size - split - 1
                options.checkAllocation(imageSize.toLong(), "an APE cover-art image")
                data.copyOfRange(split + 1, data.size)
            } else {
                data
            }
            if (image.isEmpty()) continue
            pictures.add(
                TagPicture(
                    type = ApePictureKeys.type(entry.key),
                    mimeType = sniffImageType(image),
                    description = description,
                    bytes = image,
                ),
            )
        }
        return pictures
    }

    /** MP4 keeps cover art in a `covr` atom, whose type byte names the format. */
    fun mp4PicturesOf(block: RawTagBlock): List<TagPicture> {
        val pictures = ArrayList<TagPicture>()
        for (entry in block.entries) {
            if (entry.key != "covr" || entry.isOpaqueMp4Item) continue
            val data = entry.binary ?: continue
            if (data.isEmpty()) continue
            pictures.add(
                TagPicture(
                    type = PictureType.FRONT_COVER,
                    mimeType = entry.text ?: sniffImageType(data),
                    bytes = data,
                ),
            )
        }
        return pictures
    }

    /**
     * Names an image from its first bytes.
     *
     * Some tag formats store a picture without saying what it is. Rather than
     * claim JPEG and be wrong, this looks.
     */
    fun sniffImageType(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xFF &&
            (bytes[1].toInt() and 0xFF) == 0xD8
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 8 &&
            (bytes[0].toInt() and 0xFF) == 0x89 &&
            bytes[1].toInt() == 'P'.code
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 && bytes[0].toInt() == 'G'.code && bytes[1].toInt() == 'I'.code) {
            return "image/gif"
        }
        if (bytes.size >= 12 && bytes[0].toInt() == 'R'.code && bytes[8].toInt() == 'W'.code) {
            return "image/webp"
        }
        if (bytes.size >= 14 && bytes[0].toInt() == 'B'.code && bytes[1].toInt() == 'M'.code) {
            return "image/bmp"
        }
        return "application/octet-stream"
    }
}

/**
 * Collects loudness information across the tag blocks of a file.
 *
 * The two conventions do not mix. ReplayGain 2 writes decibels against
 * -18 LUFS in text fields, and Opus writes a whole number of Q7.8 decibels
 * against -23 LUFS in `R128_TRACK_GAIN`. Reading one as the other is a 5 dB
 * error, so each gain remembers which reference it was found in.
 *
 * Blocks arrive highest precedence first, and the first block to state a
 * value keeps it, exactly as for ordinary fields. Two blocks of equal
 * precedence are taken in file order, so the earlier one wins.
 */
internal class ReplayGainReader {
    private var trackGain: Double? = null
    private var trackGainIsR128 = false
    private var trackPeak: Double? = null
    private var albumGain: Double? = null
    private var albumGainIsR128 = false
    private var albumPeak: Double? = null

    fun consider(format: TagFormat, entry: RawTagEntry) {
        val key = when (format) {
            TagFormat.ID3V2_2, TagFormat.ID3V2_3, TagFormat.ID3V2_4 ->
                entry.description?.uppercase() ?: return
            // MP4 keeps loudness in freeform items named after the comments.
            TagFormat.MP4_ILST -> TagMapping.mp4FreeformName(entry.key)?.uppercase() ?: return
            else -> entry.key.uppercase()
        }
        val text = entry.text ?: return
        when (key) {
            "REPLAYGAIN_TRACK_GAIN" -> if (trackGain == null) {
                trackGain = parseDecibels(text)
            }
            "REPLAYGAIN_TRACK_PEAK" -> if (trackPeak == null) trackPeak = parsePeak(text)
            "REPLAYGAIN_ALBUM_GAIN" -> if (albumGain == null) {
                albumGain = parseDecibels(text)
            }
            "REPLAYGAIN_ALBUM_PEAK" -> if (albumPeak == null) albumPeak = parsePeak(text)
            // The Opus fields hold a whole number of 256ths of a decibel.
            "R128_TRACK_GAIN" -> if (trackGain == null) {
                trackGain = parseQ78(text)
                trackGainIsR128 = trackGain != null
            }
            "R128_ALBUM_GAIN" -> if (albumGain == null) {
                albumGain = parseQ78(text)
                albumGainIsR128 = albumGain != null
            }
        }
    }

    /**
     * The values found, against one reference.
     *
     * When the track and album gains were found in different conventions the
     * Opus one is converted to the ReplayGain reference, rather than one flag
     * being made to describe two values it is only true of one of.
     */
    fun build(): ReplayGain {
        val track = trackGain
        val album = albumGain
        val mixed = track != null && album != null && trackGainIsR128 != albumGainIsR128
        if (mixed) {
            return ReplayGain(
                trackGainDb = if (trackGainIsR128) track + R128_TO_REPLAYGAIN_DB else track,
                trackPeak = trackPeak,
                albumGainDb = if (albumGainIsR128) album + R128_TO_REPLAYGAIN_DB else album,
                albumPeak = albumPeak,
                isR128 = false,
            )
        }
        return ReplayGain(
            trackGainDb = track,
            trackPeak = trackPeak,
            albumGainDb = album,
            albumPeak = albumPeak,
            isR128 = (track != null && trackGainIsR128) || (album != null && albumGainIsR128),
        )
    }

    /** Reads `-7.35 dB`, `+2.1`, or anything of that shape. */
    private fun parseDecibels(text: String): Double? {
        val trimmed = text.trim()
        return decimal(if (trimmed.endsWith("dB", ignoreCase = true)) trimmed.dropLast(2) else trimmed)
    }

    private fun parsePeak(text: String): Double? = decimal(text)?.takeIf { it >= 0.0 }

    /** A scanner that ran under a European locale wrote a comma for the decimal point. */
    private fun decimal(text: String): Double? {
        val cleaned = text.trim()
        val comma = cleaned.indexOf(',')
        val plain = if (comma >= 0 && '.' !in cleaned && comma == cleaned.lastIndexOf(',')) cleaned.replace(',', '.') else cleaned
        return plain.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun parseQ78(text: String): Double? {
        // RFC 7845 permits signs and leading zeros, but no whitespace,
        // non-ASCII digits or more than six characters in the stored value.
        if (text.length !in 1..6) return null
        val firstDigit = if (text[0] == '+' || text[0] == '-') 1 else 0
        if (firstDigit == text.length) return null
        for (index in firstDigit until text.length) {
            if (text[index] !in '0'..'9') return null
        }
        val value = text.toIntOrNull() ?: return null
        return if (value in R128_MIN_Q78..R128_MAX_Q78) value / 256.0 else null
    }
}

internal const val R128_MIN_Q78: Int = -32768
internal const val R128_MAX_Q78: Int = 32767

/** Names rebuilt from [ReplayGain]; all other loudness names remain raw metadata. */
internal fun isModelledLoudnessName(name: String): Boolean = when (name.uppercase()) {
    "REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_TRACK_PEAK",
    "REPLAYGAIN_ALBUM_GAIN", "REPLAYGAIN_ALBUM_PEAK",
    "R128_TRACK_GAIN", "R128_ALBUM_GAIN",
    -> true
    else -> false
}

/**
 * Decibels to add to a gain measured against the Opus reference of -23 LUFS
 * to state it against ReplayGain's -18 LUFS. A quieter target needs less
 * gain, so the ReplayGain value is the larger by the 5 dB between them.
 */
internal const val R128_TO_REPLAYGAIN_DB: Double = 5.0

/**
 * [this] restated against the ReplayGain reference, for a tag format that has
 * no way to say a gain is relative to -23 LUFS. Peaks are sample values and do
 * not depend on the reference.
 */
internal fun ReplayGain.inReplayGainReference(): ReplayGain = if (!isR128) {
    this
} else {
    ReplayGain(
        trackGainDb = trackGainDb?.plus(R128_TO_REPLAYGAIN_DB),
        trackPeak = trackPeak,
        albumGainDb = albumGainDb?.plus(R128_TO_REPLAYGAIN_DB),
        albumPeak = albumPeak,
        isR128 = false,
    )
}

/** Base64, which the picture comment of a Vorbis tag is wrapped in. */
internal object Base64 {

    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private val REVERSE: IntArray = IntArray(128) { -1 }.also { table ->
        for (i in ALPHABET.indices) table[ALPHABET[i].code] = i
    }

    fun encode(bytes: ByteArray): String {
        val encodedSize = ((bytes.size.toLong() + 2) / 3) * 4
        if (encodedSize > Int.MAX_VALUE) {
            throw AudioKodecException("base64 output is too large for a Kotlin string")
        }
        val out = StringBuilder(encodedSize.toInt())
        var i = 0
        while (i + 2 < bytes.size) {
            val value = ((bytes[i].toInt() and 0xFF) shl 16) or
                ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                (bytes[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[(value shr 18) and 0x3F])
            out.append(ALPHABET[(value shr 12) and 0x3F])
            out.append(ALPHABET[(value shr 6) and 0x3F])
            out.append(ALPHABET[value and 0x3F])
            i += 3
        }
        when (bytes.size - i) {
            1 -> {
                val value = (bytes[i].toInt() and 0xFF) shl 16
                out.append(ALPHABET[(value shr 18) and 0x3F])
                out.append(ALPHABET[(value shr 12) and 0x3F])
                out.append("==")
            }
            2 -> {
                val value = ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8)
                out.append(ALPHABET[(value shr 18) and 0x3F])
                out.append(ALPHABET[(value shr 12) and 0x3F])
                out.append(ALPHABET[(value shr 6) and 0x3F])
                out.append('=')
            }
        }
        return out.toString()
    }

    /** Decodes [text], or returns null when it is not valid base64. */
    fun decodeOrNull(
        text: String,
        options: DecodeOptions = DecodeOptions.DEFAULT,
    ): ByteArray? {
        var symbolCount = 0
        var padding = 0
        var paddingStarted = false
        for (c in text) {
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') continue
            symbolCount++
            if (c == '=') {
                paddingStarted = true
                padding++
                if (padding > 2) return null
            } else {
                if (paddingStarted || c.code >= 128 || REVERSE[c.code] < 0) return null
            }
        }
        if (symbolCount == 0) return ByteArray(0)
        if (padding > 0 && symbolCount % 4 != 0) return null
        val dataSymbols = symbolCount - padding
        if (dataSymbols % 4 == 1) return null
        val requiredPadding = when (dataSymbols % 4) {
            2 -> 2
            3 -> 1
            else -> 0
        }
        if (padding > 0 && padding != requiredPadding) return null

        val decodedCapacity = dataSymbols.toLong() * 6L / 8L
        if (decodedCapacity > Int.MAX_VALUE) return null
        options.checkAllocation(decodedCapacity, "a base64-decoded tag value")
        val out = ByteArray(decodedCapacity.toInt())
        var written = 0
        var accumulator = 0
        var bits = 0
        for (c in text) {
            if (c == '=' || c == ' ' || c == '\t' || c == '\n' || c == '\r') continue
            val value = REVERSE[c.code]
            accumulator = (accumulator shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                if (written >= out.size) return null
                out[written++] = (accumulator shr bits).toByte()
            }
        }
        if (written != out.size) return null
        if (bits > 0 && accumulator and ((1 shl bits) - 1) != 0) return null
        return out
    }
}

/**
 * The picture structure FLAC defines, which a Vorbis comment also carries in
 * base64.
 */
internal object FlacPicture {

    fun parse(
        bytes: ByteArray,
        options: DecodeOptions = DecodeOptions.DEFAULT,
    ): TagPicture? {
        if (bytes.size < 32) return null
        var position = 0
        fun readInt(): Int {
            val value = ((bytes[position].toInt() and 0xFF) shl 24) or
                ((bytes[position + 1].toInt() and 0xFF) shl 16) or
                ((bytes[position + 2].toInt() and 0xFF) shl 8) or
                (bytes[position + 3].toInt() and 0xFF)
            position += 4
            return value
        }

        val type = readInt()
        val mimeLength = readInt()
        if (mimeLength < 0 || mimeLength > bytes.size - position) return null
        val mime = TagText.decodeUtf8OrNull(bytes, position, mimeLength, options) ?: return null
        // The data of a linked picture is a URL, not an image.
        if (mime == Id3v2Reader.LINK || mime.any { it.code !in 0x20..0x7E }) return null
        position += mimeLength
        if (position > bytes.size - 4) return null
        val descriptionLength = readInt()
        if (descriptionLength < 0 || descriptionLength > bytes.size - position) return null
        // It should be UTF-8, and writers that used Latin-1 are common enough
        // that other readers accept both.
        val description = TagText.decodeUtf8OrNull(bytes, position, descriptionLength, options)
            ?: TagText.decodeLatin1(bytes, position, descriptionLength, options)
        position += descriptionLength
        if (position > bytes.size - 20) return null
        val width = readInt()
        val height = readInt()
        val depth = readInt()
        val colours = readInt()
        val dataLength = readInt()
        if (width < 0 || height < 0 || depth < 0 || colours < 0) return null
        // Spare bytes behind the image are not part of it.
        if (dataLength < 0 || dataLength > bytes.size - position) return null
        options.checkAllocation(dataLength.toLong(), "a FLAC picture image")
        val image = bytes.copyOfRange(position, position + dataLength)
        val mimeType = mime.ifEmpty { TagAssembler.sniffImageType(image) }
        if (mime.isEmpty() && mimeType == "application/octet-stream") return null

        return TagPicture(
            type = PictureType.fromCode(type),
            mimeType = mimeType,
            description = description,
            bytes = image,
            width = width,
            height = height,
            colourDepth = depth,
            colourCount = colours,
        )
    }

    /**
     * The picture blocks of a FLAC stream for [tags]. A picture nobody changed
     * keeps its stored block, which can hold spare bytes or a description in
     * another encoding, and a block that could not be read is carried along.
     */
    fun blocksFor(tags: TagBundle, wanted: WantedPictures): List<ByteArray> {
        val blocks = ArrayList<ByteArray>()
        for (block in tags.raw.blocksOf(TagFormat.VORBIS_COMMENT)) for (entry in block.entries) {
            val body = entry.binary ?: continue
            if (entry.isOpaqueVorbisComment || entry.key != "METADATA_BLOCK_PICTURE") continue
            val picture = parse(body, DecodeOptions(maxAllocationBytes = Long.MAX_VALUE))
            if (picture == null || wanted.keeps(picture)) blocks.add(body)
        }
        for (picture in wanted.left()) blocks.add(build(picture, FlacMetadata.MAX_BODY_BYTES))
        return blocks
    }

    /** Checks the container's limit and retains the supplied image bytes without copying them. */
    fun prepare(picture: TagPicture, maximumBytes: Int = Int.MAX_VALUE): Prepared {
        val mime = storableType(picture).encodeToByteArray()
        val description = picture.description.encodeToByteArray()
        val size = 32L + mime.size + description.size + picture.bytes.size
        if (size > Int.MAX_VALUE) {
            throw AudioKodecException("a FLAC picture is too large for a Kotlin array")
        }
        if (size > maximumBytes) {
            throw AudioKodecException(
                "a FLAC picture needs $size bytes; its block is limited to $maximumBytes",
            )
        }
        return Prepared(picture, mime, description, size.toInt())
    }

    /**
     * The media type to store for [picture]. A FLAC picture takes only
     * printable ASCII, and other tags hold types with a stray line break or
     * accent, so the type then comes from the image itself.
     */
    private fun storableType(picture: TagPicture): String {
        val stated = picture.mimeType
        if (stated.isNotEmpty() && stated.all { it in ' '..'~' }) return stated
        val seen = TagAssembler.sniffImageType(picture.bytes)
        if (seen == "application/octet-stream") {
            throw UnsupportedFeatureException(
                "a picture without a usable media type in a FLAC picture block",
                "a FLAC picture's media type is printable ASCII, and neither the stated type nor the image gives one",
            )
        }
        return seen
    }

    /** Builds a picture body, checking the container's limit before allocating it. */
    fun build(picture: TagPicture, maximumBytes: Int = Int.MAX_VALUE): ByteArray =
        prepare(picture, maximumBytes).buildBytes()

    class Prepared(
        private val picture: TagPicture,
        private val mime: ByteArray,
        private val description: ByteArray,
        val size: Int,
    ) {
        fun writeTo(sink: AudioSink) = emit { sink.write(it) }

        fun buildBytes(): ByteArray {
            val out = ByteArray(size)
            var position = 0
            emit { bytes ->
                bytes.copyInto(out, position)
                position += bytes.size
            }
            return out
        }

        private fun emit(write: (ByteArray) -> Unit) {
            val number = ByteArray(4)
            fun writeInt(value: Int) {
                number[0] = (value ushr 24).toByte()
                number[1] = (value ushr 16).toByte()
                number[2] = (value ushr 8).toByte()
                number[3] = value.toByte()
                write(number)
            }
            writeInt(picture.type.ordinal)
            writeInt(mime.size)
            write(mime)
            writeInt(description.size)
            write(description)
            writeInt(picture.width)
            writeInt(picture.height)
            writeInt(picture.colourDepth)
            writeInt(picture.colourCount)
            writeInt(picture.bytes.size)
            write(picture.bytes)
        }
    }
}

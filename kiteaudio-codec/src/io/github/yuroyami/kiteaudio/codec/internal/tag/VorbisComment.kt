package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import kotlin.math.roundToInt

/**
 * Vorbis comments, the tag format Ogg and FLAC share.
 *
 * The layout is refreshingly plain: a vendor string, a count, and then that
 * many `KEY=value` strings, all UTF-8 and all length-prefixed. The lengths are
 * little-endian, which is the one surprise in a format whose neighbours are
 * big-endian.
 *
 * Keys are case insensitive by specification. Modelled keys are written in
 * capitals by convention; raw entries keep their stored spelling. A key may
 * appear more than once, which is how two artists are stored.
 */
internal object VorbisComment {

    /**
     * Parses a comment block.
     *
     * [offset] and [size] describe where the block sits in the file, and only
     * affect what the returned block reports about itself.
     *
     * Null means that the structure is broken. With [recover] a list that is
     * damaged part way keeps the comments in front of the damage, and the
     * bytes from there on become one unreadable entry, so nothing is lost.
     */
    fun parse(
        bytes: ByteArray,
        from: Int,
        to: Int,
        offset: Long,
        size: Long,
        options: DecodeOptions,
        recover: Boolean = false,
    ): RawTagBlock? {
        if (from < 0 || to < from || to > bytes.size) return null
        if (to - from < 8) return null
        var position = from

        fun readLength(): Int {
            val value = (bytes[position].toInt() and 0xFF) or
                ((bytes[position + 1].toInt() and 0xFF) shl 8) or
                ((bytes[position + 2].toInt() and 0xFF) shl 16) or
                ((bytes[position + 3].toInt() and 0xFF) shl 24)
            position += 4
            return value
        }

        val vendorLength = readLength()
        if (vendorLength < 0 || vendorLength > to - position) return null
        val vendor = TagText.decodeUtf8OrNull(bytes, position, vendorLength, options)
        val vendorBytes = if (vendor == null) {
            options.checkAllocation(vendorLength.toLong(), "retaining an unreadable Vorbis vendor")
            bytes.copyOfRange(position, position + vendorLength)
        } else null
        position += vendorLength

        if (position > to - 4) return null
        val count = readLength()
        if (!recover && (count < 0 || count > (to - position) / 4)) return null

        val entries = ArrayList<RawTagEntry>()
        var retainedEntries = 0L
        fun rememberEntry() {
            retainedEntries++
            options.checkAllocation(
                retainedEntries * 64L,
                "remembering Vorbis comment entries",
            )
        }
        // The header is separate from user comments, including comments
        // whose key is also VENDOR. Retain even an empty header string.
        rememberEntry()
        entries.add(RawTagEntry("VENDOR", text = vendor, binary = vendorBytes).markVorbisVendorHeader())
        fun rememberOpaque(start: Int, end: Int, text: String?) {
            rememberEntry()
            options.checkAllocation((end - start).toLong(), "retaining an unreadable Vorbis comment")
            val named = text != null && text.indexOf('=') > 0
            entries.add(RawTagEntry(
                if (named) text.substringBefore('=') else opaqueKey(bytes, start, end - start, options),
                text = if (named) text.substringAfter('=') else text,
                binary = bytes.copyOfRange(start, end),
            ).markOpaqueVorbisComment())
        }
        var read = 0
        while (read != count) {
            if (recover && position == to) break
            val lengthAt = position
            val length = if (position > to - 4) -1 else readLength()
            if (length < 0 || length > to - position) {
                if (!recover) return null
                // A last comment that lost its end still has its beginning.
                rememberOpaque(if (length < 0) lengthAt else position, to, null)
                break
            }
            val start = position
            val text = TagText.decodeUtf8OrNull(bytes, start, length, options)
            position += length
            read++
            val separator = text?.indexOf('=') ?: -1
            if (text == null || separator <= 0 || !validFieldName(text, separator)) {
                rememberOpaque(start, position, text)
                continue
            }
            val key = text.substring(0, separator)
            val value = text.substring(separator + 1)
            rememberEntry()
            entries.add(RawTagEntry(key, text = value))
        }
        return RawTagBlock(TagFormat.VORBIS_COMMENT, offset, size, entries)
    }

    /** Recover only a valid ASCII field name, without guessing the charset. */
    private fun opaqueKey(bytes: ByteArray, from: Int, length: Int, options: DecodeOptions): String {
        for (index in 0 until length) {
            val code = bytes[from + index].toInt() and 0xFF
            if (code == '='.code) {
                return if (index > 0) TagText.decodeUtf8OrNull(bytes, from, index, options) ?: "<invalid comment>" else "<invalid comment>"
            }
            if (code !in 0x20..0x7D) break
        }
        return "<invalid comment>"
    }

    private fun validFieldName(text: String, end: Int): Boolean {
        for (index in 0 until end) {
            val code = text[index].code
            if (code !in 0x20..0x7D || code == '='.code) return false
        }
        return true
    }

    /**
     * Returns the first byte after the declared vendor and comment list.
     *
     * Some Ogg mappings permit opaque padding after the list. Tag rewriting
     * preserves that suffix, so it needs the structural boundary without
     * interpreting the fields a second time.
     */
    fun contentEnd(bytes: ByteArray, from: Int, to: Int): Int? {
        if (from < 0 || to < from || to > bytes.size || to - from < 8) return null
        var position = from

        fun readLength(): Int {
            val value = (bytes[position].toInt() and 0xFF) or
                ((bytes[position + 1].toInt() and 0xFF) shl 8) or
                ((bytes[position + 2].toInt() and 0xFF) shl 16) or
                ((bytes[position + 3].toInt() and 0xFF) shl 24)
            position += 4
            return value
        }

        val vendorLength = readLength()
        if (vendorLength < 0 || vendorLength > to - position) return null
        position += vendorLength
        if (position > to - 4) return null
        val count = readLength()
        if (count < 0 || count > (to - position) / 4) return null
        repeat(count) {
            if (position > to - 4) return null
            val length = readLength()
            if (length < 0 || length > to - position) return null
            position += length
        }
        return position
    }

    /** The Opus form of a gain that is stated against the ReplayGain reference. */
    private fun r128Gain(name: String, gainDb: Double): String {
        if (!gainDb.isFinite() || gainDb < R128_MIN_Q78 / 256.0 || gainDb > R128_MAX_Q78 / 256.0) {
            throw UnsupportedFeatureException(
                "representing $name in signed 16-bit Q7.8",
                "$name requires -128.0 to 127.99609375 dB, inclusive; requested $gainDb dB",
            )
        }
        return (gainDb * 256.0).roundToInt().toString()
    }

    /**
     * Builds a comment block body, without any container framing.
     *
     * Pictures are written as `METADATA_BLOCK_PICTURE`, which is the FLAC
     * picture structure in base64. That is how Ogg carries cover art, and a
     * FLAC file that writes its pictures as proper blocks passes false for
     * [includePictures] instead.
     *
     * [opus] chooses the loudness names. RFC 7845 gives Opus its own, against
     * another reference, and asks writers not to use the ReplayGain ones. It
     * has none for a peak, so a new peak is left out of an Opus file.
     *
     * [rewrites] is false for a new file. The comments a bundle brings along
     * then come from another file, so its loudness and pictures are written
     * the way this file states them.
     */
    fun build(
        tags: TagBundle,
        vendor: String = DEFAULT_VENDOR,
        includePictures: Boolean = true,
        chaptersPreservedElsewhere: Boolean = false,
        preservedVendor: ByteArray? = null,
        opus: Boolean = false,
        rewrites: Boolean = false,
        keepsLoudness: Boolean = rewrites,
        wanted: WantedPictures = WantedPictures(tags),
    ): ByteArray {
        requireRepresentable(tags, chaptersPreservedElsewhere)
        val items = ArrayList<ByteArray>()
        fun addItem(value: String) { items.add(value.encodeToByteArray()) }

        val blocks = tags.raw.blocksOf(TagFormat.VORBIS_COMMENT)
        val plan = FlatTagPlan(tags, blocks, nameFor = {
            TagMapping.vorbisKeyFor(it) ?: throw UnsupportedFeatureException("${it.name} in Vorbis comments")
        }, joinsTotals = false, keepsLoudness = keepsLoudness)
        fun keeps(entry: RawTagEntry): Boolean {
            val pictures = picturesOf(entry)
            return pictures.isEmpty() || rewrites && pictures.all { wanted.keeps(it) }
        }
        val pieces = plan.pieces(isPicture = ::isPicture, keepsPicture = { entry ->
            // A FLAC file has blocks for its pictures, and its writer sees to
            // those. The media type of an old cover belongs to that cover.
            (includePictures || entry.binary == null) &&
                if (entry.key.equals("COVERARTMIME", ignoreCase = true)) {
                    blocks.any { block -> block.entries.any { it.key.equals("COVERART", ignoreCase = true) && keeps(it) } }
                } else {
                    keeps(entry)
                }
        })
        for (piece in pieces) when (piece) {
            is FlatTagPlan.Piece.Stored -> {
                val entry = piece.entry
                val binary = entry.binary
                when {
                    entry.isOpaqueVorbisComment -> binary?.let { items.add(it) }
                    binary != null -> addItem("${entry.key}=${Base64.encode(binary)}")
                    entry.text != null && validFieldName(entry.key, entry.key.length) -> addItem("${entry.key}=${entry.text}")
                }
            }
            is FlatTagPlan.Piece.Value -> for (value in piece.values) addItem("${piece.name}=$value")
        }

        for ((name, values) in tags.customEdits.toList()) for (value in values) addItem("$name=$value")
        for ((what, value) in plan.loudnessToWrite()) {
            if (!opus) addItem("${what.replayGainName}=${LoudnessText.of(what, value)}")
            else if (what.r128Name != null) addItem("${what.r128Name}=${r128Gain(what.r128Name, plan.wantedR128(what)!!)}")
        }

        if (includePictures) {
            for (picture in wanted.left()) {
                addItem("METADATA_BLOCK_PICTURE=" + Base64.encode(FlacPicture.build(picture)))
            }
        }

        val vendorBytes = preservedVendor ?: blocks
            .asSequence().flatMap { it.entries.asSequence() }
            .firstOrNull { it.isVorbisVendorHeader }?.binary ?: vendor.encodeToByteArray()
        val itemBytes = items
        var size = 8L + vendorBytes.size
        for (item in itemBytes) {
            size += 4L + item.size
            if (size > Int.MAX_VALUE) {
                throw AudioKodecException("a Vorbis comment is too large for a Kotlin array")
            }
        }

        val out = ByteArray(size.toInt())
        var position = 0
        fun writeLength(value: Int) {
            out[position] = value.toByte()
            out[position + 1] = (value ushr 8).toByte()
            out[position + 2] = (value ushr 16).toByte()
            out[position + 3] = (value ushr 24).toByte()
            position += 4
        }
        writeLength(vendorBytes.size)
        vendorBytes.copyInto(out, position)
        position += vendorBytes.size
        writeLength(itemBytes.size)
        for (item in itemBytes) {
            writeLength(item.size)
            item.copyInto(out, position)
            position += item.size
        }
        return out
    }

    /** Checks native limits before a surrounding ID3 block can reach the sink. */
    fun requireRepresentable(tags: TagBundle, chaptersPreservedElsewhere: Boolean) {
        if (!chaptersPreservedElsewhere && tags.chapters.isNotEmpty()) {
            throw UnsupportedFeatureException("chapters in Vorbis comments without ID3")
        }
        val missing = tags.fields.filter { (field, values) ->
            values.any { it.isNotEmpty() } && !canCarry(field)
        }.keys
        if (missing.isNotEmpty()) {
            throw UnsupportedFeatureException("${missing.joinToString()} in Vorbis comments")
        }
    }

    /**
     * Which fields go into a comment block and which need somewhere else.
     *
     * Modelled text fields have conventional keys, including WEBSITE for URL.
     * Chapters require another carrier.
     */
    fun canCarry(field: TagField): Boolean = TagMapping.vorbisKeyFor(field) != null

    private fun isPicture(entry: RawTagEntry): Boolean = when (entry.key.uppercase()) {
        "METADATA_BLOCK_PICTURE", "COVERART", "COVERARTMIME" -> true
        else -> false
    }

    /** The pictures of one entry, which is none when it cannot be read as one. */
    private fun picturesOf(entry: RawTagEntry): List<TagPicture> {
        val block = RawTagBlock(TagFormat.VORBIS_COMMENT, 0, 0, listOf(entry))
        val options = DecodeOptions(maxAllocationBytes = Long.MAX_VALUE)
        return TagAssembler.vorbisPicturesOf(block, options, legacy = false) +
            TagAssembler.vorbisPicturesOf(block, options, legacy = true)
    }

    const val DEFAULT_VENDOR: String = "AudioKodec"
}

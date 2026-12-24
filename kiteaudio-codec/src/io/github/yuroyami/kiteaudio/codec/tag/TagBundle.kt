package io.github.yuroyami.kiteaudio.codec.tag

import io.github.yuroyami.kiteaudio.codec.internal.tag.Id3ChapterSource
import io.github.yuroyami.kiteaudio.codec.internal.tag.ApePictureKeys
import io.github.yuroyami.kiteaudio.codec.internal.tag.CustomValues
import io.github.yuroyami.kiteaudio.codec.internal.tag.Id3Dates
import io.github.yuroyami.kiteaudio.codec.internal.tag.Id3StoredFrame
import io.github.yuroyami.kiteaudio.codec.internal.tag.Loudness
import io.github.yuroyami.kiteaudio.codec.internal.tag.StoredItem
import io.github.yuroyami.kiteaudio.codec.internal.tag.TagMapping
import kotlin.jvm.JvmOverloads
import kotlin.jvm.JvmStatic

/**
 * A tag format, meaning the way a block of metadata is laid out.
 *
 * One file can carry several. An MP3 with an ID3v2 block at the front, an APE
 * tag before its ID3v1 block, and an ID3v1 block at the end is unusual but
 * entirely legal, and a reader has to decide which one wins. [TagBundle]
 * applies [precedence] for that.
 */
public enum class TagFormat(
    /** A short name for an error message or a UI label. */
    public val displayName: String,
    /**
     * Which block wins when two formats disagree, higher first.
     *
     * The order is the one every established player uses: ID3v2 beats APE,
     * APE beats ID3v1. ID3v1 is last because its fields are fixed-length and
     * truncated, so it is almost always the stale copy.
     */
    public val precedence: Int,
) {
    /** ID3v2.2, the oldest version still found in the wild. */
    ID3V2_2("ID3v2.2", 100),

    /** ID3v2.3, the most widely written version. */
    ID3V2_3("ID3v2.3", 100),

    /** ID3v2.4, the current version. */
    ID3V2_4("ID3v2.4", 100),

    /** APEv2, which WavPack, Musepack and Monkey's Audio use, and MP3 sometimes. */
    APEV2("APEv2", 80),

    /** APEv1, which has no header and no binary values. */
    APEV1("APEv1", 70),

    /** Vorbis comments, used by Ogg and by FLAC. */
    VORBIS_COMMENT("Vorbis comment", 90),

    /** The metadata atoms of an MP4 file. */
    MP4_ILST("MP4 ilst", 90),

    /** The SimpleTags of a Matroska or WebM file, with its segment title. */
    MATROSKA("Matroska tags", 90),

    /** The `LIST INFO` chunk of a RIFF file. */
    RIFF_INFO("RIFF INFO", 60),

    /** The Broadcast Wave `bext` chunk. */
    BWF_BEXT("Broadcast Wave bext", 50),

    /** The text chunks of an AIFF file. */
    AIFF_TEXT("AIFF text chunks", 60),

    /** ID3v1 or ID3v1.1, 128 fixed bytes at the end of a file. */
    ID3V1("ID3v1", 10),

    /** Lyrics3v2, which sits between the audio and an ID3v1 block. */
    LYRICS3("Lyrics3v2", 20),
}

/** What a picture in a tag depicts. The numbering is ID3v2's. */
public enum class PictureType {
    OTHER,
    FILE_ICON,
    OTHER_FILE_ICON,
    FRONT_COVER,
    BACK_COVER,
    LEAFLET_PAGE,
    MEDIA,
    LEAD_ARTIST,
    ARTIST,
    CONDUCTOR,
    BAND,
    COMPOSER,
    LYRICIST,
    RECORDING_LOCATION,
    DURING_RECORDING,
    DURING_PERFORMANCE,
    SCREEN_CAPTURE,
    BRIGHT_COLOURED_FISH,
    ILLUSTRATION,
    BAND_LOGO,
    PUBLISHER_LOGO,
    ;

    public companion object {
        /** The type a stored code names, or [OTHER] when the code is unknown. */
        @JvmStatic
        public fun fromCode(code: Int): PictureType =
            entries.getOrNull(code) ?: OTHER
    }
}

/**
 * An image carried inside a tag.
 *
 * The bytes are the image file exactly as it was stored. AudioKodec does not
 * decode it, and does not need to: pass them to ImageKodec, or to whatever the
 * platform uses.
 *
 * Two pictures are equal when every property and every image byte is.
 */
public class TagPicture @Throws(IllegalArgumentException::class) @JvmOverloads public constructor(
    /** What the picture depicts. */
    public val type: PictureType = PictureType.FRONT_COVER,
    /** Media type, such as `image/jpeg`. */
    public val mimeType: String,
    /** Caption, which is usually empty. */
    public val description: String = "",
    /**
     * The image file, unchanged. The array is shared, not copied: every bundle
     * that holds this picture sees the same one, so treat it as read-only.
     */
    public val bytes: ByteArray,
    /** Width in pixels when the format states it, otherwise 0. */
    public val width: Int = 0,
    /** Height in pixels when the format states it, otherwise 0. */
    public val height: Int = 0,
    /** Bits per pixel when the format states it, otherwise 0. */
    public val colourDepth: Int = 0,
    /** Palette size for indexed images when the format states it, otherwise 0. */
    public val colourCount: Int = 0,
) {
    init {
        require(width >= 0) { "picture width must not be negative, was $width" }
        require(height >= 0) { "picture height must not be negative, was $height" }
        require(colourDepth >= 0) {
            "picture colour depth must not be negative, was $colourDepth"
        }
        require(colourCount >= 0) {
            "picture colour count must not be negative, was $colourCount"
        }
    }

    override fun equals(other: Any?): Boolean = this === other || other is TagPicture &&
        type == other.type && mimeType == other.mimeType && description == other.description &&
        width == other.width && height == other.height && colourDepth == other.colourDepth &&
        colourCount == other.colourCount && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int {
        var hash = type.ordinal
        hash = 31 * hash + mimeType.hashCode()
        hash = 31 * hash + description.hashCode()
        hash = 31 * hash + width
        hash = 31 * hash + height
        return 31 * hash + bytes.contentHashCode()
    }

    override fun toString(): String =
        "TagPicture($type, $mimeType, ${bytes.size} bytes)"
}

/**
 * One chapter of a long recording.
 *
 * Audiobooks and podcasts carry these. ID3v2 stores them in `CHAP` frames and
 * MP4 in a chapter track or a `chpl` atom, and both end up here.
 */
public class TagChapter @Throws(IllegalArgumentException::class) @JvmOverloads public constructor(
    /** Identifier the file used, which is unique within the file. */
    public val id: String,
    /** Start time in milliseconds from the beginning. */
    public val startMillis: Long,
    /** End time in milliseconds, or -1 when the file does not state one. */
    public val endMillis: Long = -1,
    /** Chapter title. */
    public val title: String? = null,
    /** Artwork attached to this chapter. */
    pictures: List<TagPicture> = emptyList(),
) {
    /** Artwork attached to this chapter. */
    public val pictures: List<TagPicture> = pictures.toList()

    init {
        require(id.isNotEmpty()) { "a chapter id must not be empty" }
        require(startMillis >= 0) {
            "chapter start must not be negative, was $startMillis"
        }
        require(endMillis == -1L || endMillis >= startMillis) {
            "chapter end must be -1 or at least its start, was $endMillis after $startMillis"
        }
    }

    /** Stored subframes remain attached when the chapter is reused or copied. */
    internal var id3Source: Id3ChapterSource? = null
        private set

    internal fun withId3Source(source: Id3ChapterSource?): TagChapter {
        id3Source = source
        return this
    }

    /**
     * Copies this chapter, retaining stored ID3 subframes that are not modelled here.
     *
     * A changed title or picture list replaces its readable subframes.
     * Unreadable identities raise [io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException].
     * Construct a new [TagChapter] to replace all chapter metadata deliberately.
     */
    @Throws(IllegalArgumentException::class)
    @JvmOverloads
    public fun copy(
        id: String = this.id,
        startMillis: Long = this.startMillis,
        endMillis: Long = this.endMillis,
        title: String? = this.title,
        pictures: List<TagPicture> = this.pictures,
    ): TagChapter = TagChapter(id, startMillis, endMillis, title, pictures).withId3Source(id3Source)

    /** Compares the values stated here. Retained ID3 subframes take no part. */
    override fun equals(other: Any?): Boolean = this === other || other is TagChapter &&
        id == other.id && startMillis == other.startMillis && endMillis == other.endMillis &&
        title == other.title && pictures == other.pictures

    override fun hashCode(): Int {
        var hash = id.hashCode()
        hash = 31 * hash + startMillis.hashCode()
        hash = 31 * hash + endMillis.hashCode()
        hash = 31 * hash + title.hashCode()
        return 31 * hash + pictures.hashCode()
    }

    override fun toString(): String = "TagChapter($id, $startMillis..$endMillis, $title)"
}

/**
 * Loudness information, in whichever of the two conventions the file used.
 *
 * ReplayGain 2 writes decibel values relative to -18 LUFS. Opus writes a
 * different quantity in `R128_TRACK_GAIN`: a whole number of Q7.8 decibels
 * relative to -23 LUFS. This class holds both as decibels and remembers which
 * reference they used, because applying one as though it were the other is a
 * 5 dB mistake.
 */
public class ReplayGain @Throws(IllegalArgumentException::class) @JvmOverloads public constructor(
    /** Track gain in decibels, or null when the file does not state one. */
    public val trackGainDb: Double? = null,
    /** Track peak as a sample value, where 1.0 is full scale. */
    public val trackPeak: Double? = null,
    /** Album gain in decibels, or null when the file does not state one. */
    public val albumGainDb: Double? = null,
    /** Album peak as a sample value. */
    public val albumPeak: Double? = null,
    /** True when the values came from Opus, which references -23 LUFS. */
    public val isR128: Boolean = false,
) {
    init {
        require(trackGainDb == null || trackGainDb.isFinite()) {
            "track gain must be finite"
        }
        require(albumGainDb == null || albumGainDb.isFinite()) {
            "album gain must be finite"
        }
        require(trackPeak == null || (trackPeak.isFinite() && trackPeak >= 0.0)) {
            "track peak must be finite and nonnegative"
        }
        require(albumPeak == null || (albumPeak.isFinite() && albumPeak >= 0.0)) {
            "album peak must be finite and nonnegative"
        }
    }

    /** True when nothing was found. */
    public val isEmpty: Boolean
        get() = trackGainDb == null && albumGainDb == null &&
            trackPeak == null && albumPeak == null

    override fun equals(other: Any?): Boolean = this === other || other is ReplayGain &&
        isR128 == other.isR128 && bits() == other.bits()

    override fun hashCode(): Int = 31 * bits().hashCode() + isR128.hashCode()

    /** The bits of each value, because `==` takes -0.0 for 0.0 and their hash codes differ. */
    private fun bits(): List<Long?> = listOf(trackGainDb, trackPeak, albumGainDb, albumPeak).map { it?.toBits() }

    override fun toString(): String =
        "ReplayGain(track=${trackGainDb}dB, album=${albumGainDb}dB, r128=$isR128)"
}

/**
 * One entry exactly as a tag block stored it.
 *
 * Two entries are equal when they hold the same content and were read the same
 * way, so an unreadable comment does not equal a readable one.
 */
public class RawTagEntry @Throws(IllegalArgumentException::class) @JvmOverloads public constructor(
    /** The key the file used, such as `TPE2`, `ALBUMARTIST` or `aART`. */
    public val key: String,
    /** The value as text, or null when it is binary. */
    public val text: String? = null,
    /**
     * The value as bytes, for entries that are not text. A Vorbis comment
     * that is not UTF-8, has no equals sign or has an invalid name retains its
     * complete stored bytes here; an unreadable vendor header retains just its
     * vendor bytes.
     *
     * The array is shared, not copied, so treat it as read-only.
     */
    public val binary: ByteArray? = null,
    /**
     * Language code for the formats that carry one, such as ID3v2's comment
     * and lyric frames.
     */
    public val language: String? = null,
    /**
     * The description that distinguishes two entries with the same key, which
     * ID3v2 comments and `TXXX` frames need.
     */
    public val description: String? = null,
    /**
     * The two flag bytes of an ID3v2 frame kept exactly as stored because it
     * is compressed, encrypted or cannot be read, or null for every other
     * entry. A frame can be unreadable because its text is malformed, because
     * it is too short, or because its flags are not defined.
     *
     * [binary] then holds the frame's stored payload, including the extra
     * bytes its flags announce, and nothing of it is interpreted. Writing the
     * tag back in the same ID3 version keeps the frame unchanged.
     */
    public val id3FrameFlags: Int? = null,
) {
    init {
        require(key.isNotEmpty()) { "a raw tag entry key must not be empty" }
        require(id3FrameFlags == null || id3FrameFlags in 0..0xFFFF) {
            "ID3 frame flags are two bytes, was $id3FrameFlags"
        }
    }

    /** Parser provenance keeps the vendor header distinct from a user comment. */
    internal var isVorbisVendorHeader: Boolean = false
        private set

    internal fun markVorbisVendorHeader(): RawTagEntry {
        isVorbisVendorHeader = true
        return this
    }

    /**
     * A comment that is not UTF-8, or that is not a name and a value. [binary]
     * holds all of it, and [text] what could be read.
     */
    internal var isOpaqueVorbisComment: Boolean = false
        private set

    internal fun markOpaqueVorbisComment(): RawTagEntry {
        isOpaqueVorbisComment = true
        return this
    }

    /** True for an entry whose key names a field it does not hold, so the merged view skips it. */
    internal val isUnmodelled: Boolean
        get() = isOpaqueVorbisComment || isUnreadableId3Frame || isUnreadableItem || isUnreadableTag ||
            isOpaqueMp4Item

    /** The item this entry was read from, so an untouched one is written back as stored. */
    internal var storedItem: StoredItem? = null
        private set

    internal fun withStoredItem(item: StoredItem): RawTagEntry {
        storedItem = item
        return this
    }

    /** An APE item whose key, kind or text could not be read. [binary] holds its value. */
    internal var isUnreadableItem: Boolean = false
        private set

    internal fun markUnreadableItem(): RawTagEntry {
        isUnreadableItem = true
        return this
    }

    /** The ID3 frame this entry was read from, so an untouched one is written back as stored. */
    internal var id3Frame: Id3StoredFrame? = null
        private set

    internal fun withId3Frame(frame: Id3StoredFrame): RawTagEntry {
        id3Frame = frame
        return this
    }

    /** An ID3 frame that is neither compressed nor encrypted and still could not be read. */
    internal var isUnreadableId3Frame: Boolean = false
        private set

    internal fun markUnreadableId3Frame(): RawTagEntry {
        isUnreadableId3Frame = true
        return this
    }

    /**
     * Stands for a whole tag that is there and cannot be read. [binary] holds
     * the tag. A writer refuses to replace it while this entry is present.
     */
    internal var isUnreadableTag: Boolean = false
        private set

    internal fun markUnreadableTag(): RawTagEntry {
        isUnreadableTag = true
        return this
    }

    /** The well-known MP4 data type a stored `ilst` value declared, so a rewrite keeps it. */
    internal var mp4DataType: Int? = null
        private set

    internal fun withMp4DataType(type: Int): RawTagEntry {
        mp4DataType = type
        return this
    }

    /**
     * An MP4 metadata item whose structure was not understood. [binary] then
     * holds the item's complete body, which a rewrite copies unchanged.
     */
    internal var isOpaqueMp4Item: Boolean = false
        private set

    internal fun markOpaqueMp4Item(): RawTagEntry {
        isOpaqueMp4Item = true
        return this
    }

    override fun equals(other: Any?): Boolean = this === other || other is RawTagEntry &&
        key == other.key && text == other.text && language == other.language &&
        description == other.description && id3FrameFlags == other.id3FrameFlags &&
        isUnreadableId3Frame == other.isUnreadableId3Frame && isUnreadableItem == other.isUnreadableItem &&
        isVorbisVendorHeader == other.isVorbisVendorHeader &&
        isOpaqueVorbisComment == other.isOpaqueVorbisComment &&
        mp4DataType == other.mp4DataType && isOpaqueMp4Item == other.isOpaqueMp4Item &&
        (binary === other.binary || binary != null && other.binary != null && binary.contentEquals(other.binary))

    override fun hashCode(): Int {
        var hash = key.hashCode()
        hash = 31 * hash + text.hashCode()
        hash = 31 * hash + description.hashCode()
        hash = 31 * hash + language.hashCode()
        return 31 * hash + (binary?.contentHashCode() ?: 0)
    }

    override fun toString(): String = "RawTagEntry($key=${text ?: "${binary?.size ?: 0} bytes"})"
}

/** One tag block found in a file, with its entries as they were stored. */
public class RawTagBlock @Throws(IllegalArgumentException::class) public constructor(
    /** Which format the block is in. */
    public val format: TagFormat,
    /** Byte offset of the block within the file. */
    public val offset: Long,
    /** Length of the block in bytes, including its own header and footer. */
    public val size: Long,
    /** Entries in the order they appeared. */
    entries: List<RawTagEntry>,
) {
    /** Entries in the order they appeared. */
    public val entries: List<RawTagEntry> = entries.toList()

    init {
        require(offset >= 0) { "a raw tag offset must not be negative, was $offset" }
        require(size >= 0) { "a raw tag size must not be negative, was $size" }
    }

    override fun equals(other: Any?): Boolean = this === other || other is RawTagBlock &&
        format == other.format && offset == other.offset && size == other.size && entries == other.entries

    override fun hashCode(): Int {
        var hash = format.ordinal
        hash = 31 * hash + offset.hashCode()
        hash = 31 * hash + size.hashCode()
        return 31 * hash + entries.hashCode()
    }

    override fun toString(): String =
        "RawTagBlock(${format.displayName} at $offset, $size bytes, ${entries.size} entries)"
}

/**
 * Every tag block a file holds, in the order they appear.
 *
 * A writer takes from here the entries of the format it writes and no others.
 * When the tags of one file go into a file of another format, an entry that
 * has no [TagField] stays behind. [TagBundle.custom] and [TagEditor.setCustom]
 * carry such a value across.
 */
public class RawTags(
    blocks: List<RawTagBlock>,
) {
    /** Every tag block, in file order. */
    public val blocks: List<RawTagBlock> = blocks.toList()

    /** The blocks in [format], if any. */
    public fun blocksOf(format: TagFormat): List<RawTagBlock> =
        blocks.filter { it.format == format }

    /** The formats present, highest precedence first. */
    public val formats: List<TagFormat>
        get() = blocks.map { it.format }.distinct().sortedByDescending { it.precedence }

    override fun equals(other: Any?): Boolean = this === other || other is RawTags && blocks == other.blocks

    override fun hashCode(): Int = blocks.hashCode()

    public companion object {
        @JvmStatic
        public val EMPTY: RawTags = RawTags(emptyList())
    }
}

/**
 * Everything a file says about itself.
 *
 * The named fields are the merged view: when a file carries several tag
 * blocks, the one with the highest [TagFormat.precedence] wins for any field
 * they both hold. [raw] keeps every block as it was stored, so nothing is lost
 * by the merge.
 *
 * Two bundles are equal when their fields, pictures, chapters, loudness and
 * raw blocks are, so an editor can ask whether anything changed.
 */
public class TagBundle @JvmOverloads public constructor(
    /** Merged fields, each of which can hold several values. */
    fields: Map<TagField, List<String>>,
    /** Distinct artwork across all blocks, with equivalent stored copies merged. */
    pictures: List<TagPicture> = emptyList(),
    /** Chapters, in the order they start. */
    chapters: List<TagChapter> = emptyList(),
    /** Loudness information, or null when none was found. */
    public val replayGain: ReplayGain? = null,
    /** Every block as it was stored. */
    public val raw: RawTags = RawTags.EMPTY,
) {
    /** Merged fields, each of which can hold several values. */
    public val fields: Map<TagField, List<String>> =
        fields
            .filterValues { it.isNotEmpty() }
            .mapValuesTo(LinkedHashMap()) { it.value.toList() }

    /** Distinct artwork across all blocks, with equivalent stored copies merged. */
    public val pictures: List<TagPicture> = pictures.toList()

    /** Chapters, in the order they start. */
    public val chapters: List<TagChapter> = chapters.toList()

    /** Custom values set by an editor, which no raw block holds yet. */
    internal var customEdits: CustomValues = CustomValues.EMPTY
        private set

    internal fun withCustomEdits(values: CustomValues): TagBundle {
        customEdits = values
        return this
    }

    /**
     * Text the file stores under a name of its own, for which there is no
     * [TagField].
     *
     * These are ID3 `TXXX` frames by their description, Vorbis comments,
     * APE text items, Matroska tags and freeform MP4 items. When two blocks
     * hold the same name, the one with the highest [TagFormat.precedence]
     * wins. Names keep their stored spelling; [custom] with a name ignores case.
     */
    public val custom: Map<String, List<String>>
        get() = CustomValues.of(raw).plus(customEdits).toMap()

    /** Every custom value stored under [name], in any case, or an empty list. See [custom]. */
    public fun custom(name: String): List<String> = CustomValues.of(raw).plus(customEdits)[name]

    /**
     * True when no modelled field, picture, chapter or loudness value was
     * found and no custom value was set. Custom values that were read do not
     * count, because they only go back into the format they came from.
     */
    public val isEmpty: Boolean
        get() = fields.isEmpty() && pictures.isEmpty() && chapters.isEmpty() && customEdits.isEmpty() &&
            (replayGain == null || replayGain.isEmpty)

    /** The first value of [field], or null when the file does not state it. */
    public operator fun get(field: TagField): String? = fields[field]?.firstOrNull()

    /** Every value of [field], which is empty when the file does not state it. */
    public fun all(field: TagField): List<String> = fields[field] ?: emptyList()

    /** The first value of [field] as a number, or null when it is absent or not one. */
    public fun number(field: TagField): Int? = get(field)?.trim()?.toIntOrNull()

    /** The front cover if there is one, otherwise the first picture, otherwise null. */
    public val cover: TagPicture?
        get() = pictures.firstOrNull { it.type == PictureType.FRONT_COVER } ?: pictures.firstOrNull()

    /**
     * A copy with the changes [block] describes.
     *
     * ```kotlin
     * val edited = tags.edit {
     *     set(TagField.TITLE, "New title")
     *     remove(TagField.COMMENT)
     * }
     * ```
     *
     * The result keeps [raw], so writing it back can preserve the entries
     * AudioKodec does not model. Editing a field replaces every value it had.
     * Editing [TagField.DATE] also removes its stored ID3 date components,
     * including incomplete and opaque values, so old components cannot return.
     * [TagEditor.clear] also removes the raw blocks.
     */
    public fun edit(block: TagEditor.() -> Unit): TagBundle {
        val editor = TagEditor(this)
        editor.block()
        return editor.build()
    }

    override fun equals(other: Any?): Boolean = this === other || other is TagBundle &&
        fields == other.fields && pictures == other.pictures && chapters == other.chapters &&
        replayGain == other.replayGain && raw == other.raw && customEdits == other.customEdits

    override fun hashCode(): Int {
        var hash = fields.hashCode()
        hash = 31 * hash + pictures.hashCode()
        hash = 31 * hash + chapters.hashCode()
        hash = 31 * hash + replayGain.hashCode()
        return 31 * hash + raw.hashCode()
    }

    override fun toString(): String = buildString {
        append("TagBundle(")
        append(fields.size).append(" fields")
        if (pictures.isNotEmpty()) append(", ").append(pictures.size).append(" pictures")
        if (chapters.isNotEmpty()) append(", ").append(chapters.size).append(" chapters")
        if (raw.blocks.isNotEmpty()) {
            append(", from ").append(raw.formats.joinToString(" + ") { it.displayName })
        }
        append(")")
    }

    public companion object {
        /** No tags at all. */
        @JvmStatic
        public val EMPTY: TagBundle = TagBundle(emptyMap())
    }
}

/** Builds a changed copy of a [TagBundle]. See [TagBundle.edit]. */
public class TagEditor internal constructor(private val original: TagBundle) {

    private val fields: MutableMap<TagField, MutableList<String>> =
        original.fields.mapValuesTo(LinkedHashMap()) { it.value.toMutableList() }
    private val pictures: MutableList<TagPicture> = original.pictures.toMutableList()
    private val chapters: MutableList<TagChapter> = original.chapters.toMutableList()
    private var replayGain: ReplayGain? = original.replayGain
    private var raw: RawTags = original.raw
    private var customEdits: CustomValues = original.customEdits

    /** Replaces every value of [field] with [value]. */
    public fun set(field: TagField, value: String) {
        discardUnreadableOf(field)
        if (field == TagField.DATE) raw = Id3Dates.withoutPrimaryEntries(raw)
        fields[field] = mutableListOf(value)
    }

    /** Replaces every value of [field] with [values]. */
    public fun set(field: TagField, values: List<String>) {
        discardUnreadableOf(field)
        if (field == TagField.DATE) raw = Id3Dates.withoutPrimaryEntries(raw)
        if (values.isEmpty()) fields.remove(field) else fields[field] = values.toMutableList()
    }

    /** Replaces every value of [field] with [value] written as text. */
    public fun set(field: TagField, value: Int) {
        set(field, value.toString())
    }

    /** Adds another value to [field], keeping the ones already there. */
    public fun add(field: TagField, value: String) {
        discardUnreadableOf(field)
        if (field == TagField.DATE) raw = Id3Dates.withoutPrimaryEntries(raw)
        fields.getOrPut(field) { mutableListOf() }.add(value)
    }

    /** Removes [field] entirely. */
    public fun remove(field: TagField) {
        discardUnreadableOf(field)
        if (field == TagField.DATE) raw = Id3Dates.withoutPrimaryEntries(raw)
        fields.remove(field)
    }

    /** Removes [value] from [field] and keeps its other values. */
    public fun remove(field: TagField, value: String) {
        val values = fields[field] ?: return
        if (value !in values) return
        if (field == TagField.DATE) raw = Id3Dates.withoutPrimaryEntries(raw)
        values.removeAll { it == value }
    }

    /**
     * Replaces the custom values stored under [name].
     *
     * The value goes where the written format keeps such text: an ID3 `TXXX`
     * frame, a Vorbis comment, an APE item or a freeform MP4 item. WAV and
     * AIFF files get an ID3 chunk for it. An empty list removes the name.
     *
     * [name] must be usable in every one of these formats: 2 to 255 printable
     * ASCII characters without an equals sign. It must not be a name that
     * stands for a [TagField], a loudness value or a picture, because it would
     * be read back as that.
     */
    @Throws(IllegalArgumentException::class)
    public fun setCustom(name: String, values: List<String>) {
        CustomValues.requireName(name)
        for (value in values) require(value.isNotEmpty() && '\u0000' !in value) {
            "a custom value must not be empty or hold a null character"
        }
        if (values.isNotEmpty() && customEdits[name].isEmpty() && CustomValues.of(raw)[name] == values) return
        discardCustom(name)
        if (values.isNotEmpty()) customEdits = customEdits.plus(name, values)
    }

    /** Replaces the custom values stored under [name] with [value]. */
    @Throws(IllegalArgumentException::class)
    public fun setCustom(name: String, value: String) {
        setCustom(name, listOf(value))
    }

    /** Removes every custom value stored under [name], in any case. See [TagBundle.custom]. */
    public fun removeCustom(name: String) {
        discardCustom(name)
    }

    private fun discardCustom(name: String) {
        customEdits = customEdits.without(name)
        discardRaw { format, entry -> CustomValues.nameOf(format, entry)?.equals(name, ignoreCase = true) == true }
    }

    /**
     * Drops the stored entries that [matches] accepts.
     *
     * This is how to let go of something AudioKodec does not model, or that
     * it could not read and refuses to lose. The fields, pictures, chapters
     * and loudness of the bundle stay as they are and are written again, so
     * use the other functions to remove those.
     */
    public fun removeRaw(matches: (RawTagEntry) -> Boolean) {
        discardRaw { _, entry -> matches(entry) }
    }

    /** Removes every field, picture, chapter, custom value, loudness value and raw tag block. */
    public fun clear() {
        fields.clear()
        pictures.clear()
        chapters.clear()
        replayGain = null
        raw = RawTags.EMPTY
        customEdits = CustomValues.EMPTY
    }

    /** Adds a picture. */
    public fun addPicture(picture: TagPicture) {
        pictures.add(picture)
    }

    /** Removes every picture, or every picture of [type] when one is given. */
    @JvmOverloads
    public fun removePictures(type: PictureType? = null) {
        discardRaw { format, entry -> holdsPicture(format, entry, type) }
        if (type == null) pictures.clear() else pictures.removeAll { it.type == type }
    }

    /** Removes the picture that equals [picture] and keeps the others, including those of its type. */
    public fun removePicture(picture: TagPicture) {
        pictures.remove(picture)
    }

    /** Replaces the chapters. */
    public fun setChapters(value: List<TagChapter>) {
        chapters.clear()
        chapters.addAll(value)
    }

    /** Sets the loudness information, or clears it with null. */
    public fun setReplayGain(value: ReplayGain?) {
        // The same values again are no reason to rewrite what the file holds.
        if (value == null || value != original.replayGain) discardRaw { format, entry ->
            Loudness.named(loudnessNameOf(format, entry)) != null
        }
        replayGain = value
    }

    private fun loudnessNameOf(format: TagFormat, entry: RawTagEntry): String? = when {
        Id3Dates.isId3(format) -> if (entry.key == "TXXX" || entry.key == "TXX") entry.description else null
        format == TagFormat.MP4_ILST -> TagMapping.mp4FreeformName(entry.key)
        else -> entry.key
    }

    /**
     * True for a stored picture. The readable ones follow the pictures of the
     * bundle, so this matters for the ones that are not in it: a picture that
     * could not be read and a link to one.
     */
    private fun holdsPicture(format: TagFormat, entry: RawTagEntry, type: PictureType?): Boolean = when (format) {
        TagFormat.ID3V2_2, TagFormat.ID3V2_3, TagFormat.ID3V2_4 ->
            (entry.key == "APIC" || entry.key == "PIC") && if (entry.id3FrameFlags != null) {
                type == null && entry.isUnreadableId3Frame
            } else {
                type == null || entry.language == type.ordinal.toString()
            }
        TagFormat.VORBIS_COMMENT ->
            type == null && entry.key.uppercase() in listOf("METADATA_BLOCK_PICTURE", "COVERART", "COVERARTMIME")
        TagFormat.APEV1, TagFormat.APEV2 ->
            entry.key.startsWith("Cover Art", ignoreCase = true) && (type == null || ApePictureKeys.type(entry.key) == type)
        TagFormat.MP4_ILST -> entry.key == "covr" && (type == null || type == PictureType.FRONT_COVER)
        else -> false
    }

    /** An unreadable entry named after a field gives way when the caller states that field. */
    private fun discardUnreadableOf(field: TagField) = discardRaw { format, entry ->
        (entry.isOpaqueVorbisComment || entry.isUnreadableId3Frame || entry.isUnreadableItem ||
            entry.isOpaqueMp4Item) &&
            (TagMapping.namedField(format, entry) == field ||
                TagMapping.numberAndTotalFor(format, entry.key)?.let { field == it.first || field == it.second } == true)
    }

    private fun discardRaw(matches: (TagFormat, RawTagEntry) -> Boolean) {
        if (raw.blocks.none { block -> block.entries.any { matches(block.format, it) } }) return
        raw = RawTags(raw.blocks.map { block ->
            if (block.entries.none { matches(block.format, it) }) block
            else RawTagBlock(block.format, block.offset, block.size, block.entries.filterNot { matches(block.format, it) })
        })
    }

    internal fun build(): TagBundle = TagBundle(
        fields = fields.filterValues { it.isNotEmpty() }.mapValues { it.value.toList() },
        pictures = pictures.toList(),
        chapters = chapters.toList(),
        replayGain = replayGain,
        raw = raw,
    ).withCustomEdits(customEdits)
}

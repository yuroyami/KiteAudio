package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.tag.PictureType
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.ReplayGain
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * What a set of stored blocks says about the modelled fields.
 *
 * Every writer asks the same question before it rebuilds an entry: did the
 * caller change this value? The answer is a comparison of the edited bundle
 * with a fresh reading of the blocks it came from. An unchanged value is then
 * written back exactly as it was stored, under the key the file used.
 */
internal class StoredTags(val blocks: List<RawTagBlock>) {
    private val merged = TagAssembler.mergeFields(blocks, NO_LIMIT)

    val fields: Map<TagField, List<String>> get() = merged.fields

    fun holds(field: TagField, tags: TagBundle): Boolean = fields[field].orEmpty() == tags.all(field)

    /** True when none of the fields that share an entry with [field] was changed. */
    fun holdsGroup(field: TagField, tags: TagBundle): Boolean = groupOf(field).all { holds(it, tags) }

    val loudness: ReplayGain get() = merged.gain

    companion object {
        /** The blocks are in memory already, so reading them again needs no guard. */
        private val NO_LIMIT = DecodeOptions(maxAllocationBytes = Long.MAX_VALUE)

        private val TRACK = listOf(TagField.TRACK_NUMBER, TagField.TRACK_TOTAL)
        private val DISC = listOf(TagField.DISC_NUMBER, TagField.DISC_TOTAL)

        /** A number and its total share one entry in most formats, so they change together. */
        fun groupOf(field: TagField): List<TagField> = when (field) {
            in TRACK -> TRACK
            in DISC -> DISC
            else -> listOf(field)
        }
    }
}

/**
 * The stored form of an APE item or of a RIFF or AIFF text entry.
 *
 * One item can hold several values and is then shared by as many entries.
 */
internal class StoredItem(
    val key: ByteArray,
    val flags: Int,
    val bytes: ByteArray,
    val entryCount: Int = 1,
    /** The code page the text was read with, where the container can declare one. */
    val codePage: Int? = null,
)

/** The four loudness values. Each has a ReplayGain name and the two gains also have an R128 one. */
internal enum class Loudness(val replayGainName: String, val r128Name: String?) {
    TRACK_GAIN("REPLAYGAIN_TRACK_GAIN", "R128_TRACK_GAIN"),
    TRACK_PEAK("REPLAYGAIN_TRACK_PEAK", null),
    ALBUM_GAIN("REPLAYGAIN_ALBUM_GAIN", "R128_ALBUM_GAIN"),
    ALBUM_PEAK("REPLAYGAIN_ALBUM_PEAK", null),
    ;

    fun of(gain: ReplayGain?): Double? = when (this) {
        TRACK_GAIN -> gain?.trackGainDb
        TRACK_PEAK -> gain?.trackPeak
        ALBUM_GAIN -> gain?.albumGainDb
        ALBUM_PEAK -> gain?.albumPeak
    }

    companion object {
        fun named(name: String?): Loudness? {
            val upper = name?.uppercase() ?: return null
            return entries.firstOrNull { it.replayGainName == upper || it.r128Name == upper }
        }
    }
}

/**
 * Decides per loudness value whether the stored entries still say what the
 * caller wants. Kept entries are written as stored, including a second form of
 * the same gain and a text that did not parse.
 */
internal class LoudnessPlan(stored: StoredTags, private val tags: TagBundle) {
    private val before = stored.loudness.inReplayGainReference()
    private val target = tags.replayGain?.inReplayGainReference()

    /** The value the bundle states, against the ReplayGain reference. */
    fun wanted(value: Loudness): Double? = value.of(target)

    /** The same value against the R128 reference, without a detour through the other one. */
    fun wantedR128(value: Loudness): Double? {
        val gain = tags.replayGain ?: return null
        return if (gain.isR128) value.of(gain) else wanted(value)?.minus(R128_TO_REPLAYGAIN_DB)
    }

    fun keeps(value: Loudness): Boolean {
        val old = value.of(before)
        val new = wanted(value)
        return if (old == null || new == null) old == new else abs(old - new) < 1e-9
    }

    /** The values no stored entry holds, against the ReplayGain reference. */
    fun toWrite(): List<Pair<Loudness, Double>> = Loudness.entries.mapNotNull { value ->
        val new = wanted(value)
        if (new == null || keeps(value)) null else value to new
    }
}

/** Loudness values as text, the way ReplayGain defines them: plain decimals without an exponent. */
internal object LoudnessText {
    fun decibels(value: Double): String = "${if (value < 0 && fixed(value, 2) != "0.00") "-" else "+"}${fixed(value, 2)} dB"

    fun peak(value: Double): String = fixed(value, 6)

    fun of(what: Loudness, value: Double): String = when (what) {
        Loudness.TRACK_GAIN, Loudness.ALBUM_GAIN -> decibels(value)
        Loudness.TRACK_PEAK, Loudness.ALBUM_PEAK -> peak(value)
    }

    /** The magnitude of [value] rounded to [digits] places. */
    private fun fixed(value: Double, digits: Int): String {
        var scale = 1L
        repeat(digits) { scale *= 10 }
        val magnitude = abs(value)
        if (!magnitude.isFinite() || magnitude * scale >= Long.MAX_VALUE / 2) {
            throw UnsupportedFeatureException("writing the loudness value $value")
        }
        val scaled = (magnitude * scale).roundToLong()
        return "${scaled / scale}.${(scaled % scale).toString().padStart(digits, '0')}"
    }
}

/** Finds the stored picture a bundle still holds, by content and not by its dimensions. */
internal class StoredPictures<T> {
    private data class Key(val type: PictureType, val description: String, val size: Int)

    private val byKey = HashMap<Key, MutableList<Pair<TagPicture, T>>>()

    fun add(picture: TagPicture, owner: T) {
        byKey.getOrPut(keyOf(picture)) { ArrayList() }.add(picture to owner)
    }

    fun find(picture: TagPicture): T? = byKey[keyOf(picture)]?.firstOrNull { (stored, _) ->
        stored.mimeType.equals(picture.mimeType, ignoreCase = true) && stored.bytes.contentEquals(picture.bytes)
    }?.second

    private fun keyOf(picture: TagPicture) = Key(picture.type, picture.description, picture.bytes.size)
}

/**
 * Matches the pictures of a bundle with the ones a tag stores.
 *
 * A stored picture that the bundle still holds keeps its stored form. The
 * merged view can show it with more detail than this tag has, because another
 * tag of the file describes the same image. It counts as unchanged then too.
 */
internal class WantedPictures(private val tags: TagBundle) {
    private val byContent = HashMap<Long, MutableList<Int>>()
    private val used = BooleanArray(tags.pictures.size)
    private val original by lazy { TagAssembler.mergedPictures(tags.raw.blocks) }

    init {
        for ((index, picture) in tags.pictures.withIndex()) byContent.getOrPut(keyOf(picture)) { ArrayList() }.add(index)
    }

    /** True when the bundle still holds [stored], which then needs no other copy in this tag. */
    fun keeps(stored: TagPicture, sameRole: (PictureType) -> Boolean = { it == stored.type }): Boolean {
        val candidates = byContent[keyOf(stored)] ?: return false
        val index = candidates.firstOrNull { tags.pictures[it] == stored }
            ?: candidates.firstOrNull { index ->
                val picture = tags.pictures[index]
                sameRole(picture.type) && picture.bytes.contentEquals(stored.bytes) && original.any { it == picture }
            } ?: return false
        used[index] = true
        return true
    }

    /** The pictures no stored entry holds. */
    fun left(): List<TagPicture> = tags.pictures.filterIndexed { index, _ -> !used[index] }

    private fun keyOf(picture: TagPicture): Long =
        (picture.bytes.size.toLong() shl 32) xor (picture.bytes.contentHashCode().toLong() and 0xFFFF_FFFFL)
}

/** Orders raw entries by everything they hold, to find copies of one entry in several blocks. */
internal val RAW_ENTRY_ORDER: Comparator<RawTagEntry> = Comparator { left, right -> compareEntries(left, right) }

private fun compareEntries(left: RawTagEntry, right: RawTagEntry): Int {
    var order = left.key.compareTo(right.key)
    if (order == 0) order = compareValues(left.description, right.description)
    if (order == 0) order = compareValues(left.language, right.language)
    if (order == 0) order = compareValues(left.text, right.text)
    if (order == 0) order = compareValues(left.id3FrameFlags, right.id3FrameFlags)
    if (order != 0) return order
    val a = left.binary
    val b = right.binary
    if (a == null || b == null) return compareValues(a?.size, b?.size)
    if (a === b) return 0
    if (a.size != b.size) return a.size.compareTo(b.size)
    for (index in a.indices) if (a[index] != b[index]) return a[index].compareTo(b[index])
    return 0
}

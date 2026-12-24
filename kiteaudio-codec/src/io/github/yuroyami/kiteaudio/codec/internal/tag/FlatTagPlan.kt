package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat

/**
 * Plans the rewrite of a tag that is a list of names and values: Vorbis
 * comments, APE items, MP4 items, and the text entries of RIFF and AIFF.
 *
 * The plan walks the stored entries in their order. An entry nobody changed
 * comes out as [Piece.Stored], whether AudioKodec has a field for it or not. A
 * field the caller changed comes out as [Piece.Value] in the place of its
 * first entry and under the name the file used for it. Fields the file did not
 * have follow at the end under their usual names.
 */
internal class FlatTagPlan(
    private val tags: TagBundle,
    private val blocks: List<RawTagBlock>,
    /** The name a new field gets, or null when the format has no place for it. */
    private val nameFor: (TagField) -> String?,
    /** True for a format that writes a number and its total as `3/12`. */
    private val joinsTotals: Boolean,
    /** False when the stored loudness belongs to another file and is stated anew. */
    private val keepsLoudness: Boolean = true,
) {
    sealed class Piece {
        class Stored(val block: RawTagBlock, val entry: RawTagEntry) : Piece()
        class Value(val name: String, val field: TagField, val values: List<String>) : Piece()
    }

    private val stored = StoredTags(blocks)
    private val loudness = LoudnessPlan(stored, tags)
    private val byGroup = HashMap<TagField, MutableList<RawTagEntry>>()
    private val format: TagFormat = blocks.firstOrNull()?.format ?: TagFormat.VORBIS_COMMENT

    /** Runs the plan. [keepsPicture] decides about an entry that holds artwork. */
    fun pieces(isPicture: (RawTagEntry) -> Boolean, keepsPicture: (RawTagEntry) -> Boolean): List<Piece> {
        for (block in blocks) for (entry in block.entries) {
            groupOf(block, entry)?.let { byGroup.getOrPut(it) { ArrayList() }.add(entry) }
        }
        val out = ArrayList<Piece>()
        val done = HashSet<TagField>()
        val seen = if (blocks.size > 1) TagValueIndex(RAW_ENTRY_ORDER) else null
        for (block in blocks) {
            // An entry two blocks share is one entry. A repetition inside one
            // block was stored that way and stays.
            val fresh = if (seen == null) block.entries else block.entries.filter { it !in seen }
            for (entry in fresh) {
                seen?.add(entry)
                if (entry.isUnreadableTag || entry.isVorbisVendorHeader) continue
                if (entry.isUnmodelled) {
                    out.add(Piece.Stored(block, entry))
                    continue
                }
                if (isPicture(entry)) {
                    if (keepsPicture(entry)) out.add(Piece.Stored(block, entry))
                    continue
                }
                val name = if (format == TagFormat.MP4_ILST) TagMapping.mp4FreeformName(entry.key) else entry.key
                val value = Loudness.named(name)
                if (value != null) {
                    if (loudness.keeps(value) && (keepsLoudness || loudness.wanted(value) == null)) out.add(Piece.Stored(block, entry))
                    continue
                }
                val group = groupOf(block, entry)
                if (group == null || stored.holdsGroup(group, tags)) {
                    group?.let { done.add(it) }
                    out.add(Piece.Stored(block, entry))
                } else if (done.add(group)) {
                    out.addAll(changed(group))
                }
            }
        }
        for (field in tags.fields.keys) {
            val group = StoredTags.groupOf(field).first()
            if (done.add(group)) out.addAll(changed(group))
        }
        return out
    }

    fun wantedR128(value: Loudness): Double? = loudness.wantedR128(value)

    /** The loudness values to state anew, against the ReplayGain reference. */
    fun loudnessToWrite(): List<Pair<Loudness, Double>> =
        if (keepsLoudness) loudness.toWrite()
        else Loudness.entries.mapNotNull { what -> loudness.wanted(what)?.let { what to it } }

    private fun groupOf(block: RawTagBlock, entry: RawTagEntry): TagField? {
        if (entry.isUnmodelled || entry.isUnreadableTag || entry.isVorbisVendorHeader) return null
        val field = TagMapping.numberAndTotalFor(block.format, entry.key)?.first
            ?: TagMapping.fieldFor(block.format, entry) ?: return null
        return StoredTags.groupOf(field).first()
    }

    private fun changed(group: TagField): List<Piece> {
        val own = byGroup[group].orEmpty()
        if (StoredTags.groupOf(group).size > 1) return changedNumber(group, own)
        val carriers = ArrayList<Pair<String, List<RawTagEntry>>>()
        for ((_, same) in own.groupBy { it.key.uppercase() }) carriers.add(same.first().key to same)
        if (carriers.isEmpty()) carriers.add((nameFor(group) ?: return emptyList()) to emptyList())
        val wanted = tags.all(group).filter { it.isNotEmpty() }
        return distributeValues(wanted, carriers.map { (_, same) -> valuesOf(group, same) })
            .mapIndexedNotNull { index, values ->
                if (values.isEmpty()) null else Piece.Value(carriers[index].first, group, values)
            }
    }

    private fun valuesOf(field: TagField, entries: List<RawTagEntry>): TagValueIndex<String> {
        val index = TagValueIndex<String>(naturalOrder())
        for (value in StoredTags(listOf(RawTagBlock(format, 0, 0, entries))).fields[field].orEmpty()) index.add(value)
        return index
    }

    private fun changedNumber(numberField: TagField, own: List<RawTagEntry>): List<Piece> {
        val totalField = if (numberField == TagField.TRACK_NUMBER) TagField.TRACK_TOTAL else TagField.DISC_TOTAL
        val numbers = tags.all(numberField).filter { it.isNotEmpty() }
        val totals = tags.all(totalField).filter { it.isNotEmpty() }
        val numberEntry = own.firstOrNull {
            TagMapping.numberAndTotalFor(format, it.key) != null || TagMapping.fieldFor(format, it) == numberField
        }
        val totalName = own.firstOrNull {
            TagMapping.numberAndTotalFor(format, it.key) == null && TagMapping.fieldFor(format, it) == totalField
        }?.key
        val numberName = numberEntry?.key ?: nameFor(numberField)
        val total = totals.distinct().singleOrNull()
        val joins = totalName == null && (joinsTotals || numberEntry?.text?.contains('/') == true)
        return if (joins && numberName != null && numbers.isNotEmpty() && total != null && numbers.none { '/' in it }) {
            listOf(Piece.Value(numberName, numberField, numbers.map { "$it/$total" }))
        } else {
            listOfNotNull(
                numberName?.let { Piece.Value(it, numberField, numbers) },
                (totalName ?: nameFor(totalField))?.let { Piece.Value(it, totalField, totals) },
            ).filter { it.values.isNotEmpty() }
        }
    }
}

/**
 * Shares the wanted values of a field among the places that hold it now.
 *
 * With one place, it takes them all in the wanted order. With several, a value
 * stays where it is, and a new one joins the first place.
 */
internal fun distributeValues(wanted: List<String>, places: List<TagValueIndex<String>>): List<List<String>> {
    if (places.size == 1) return listOf(wanted)
    return places.mapIndexed { index, own ->
        wanted.filter { it in own } + if (index == 0) wanted.filter { value -> places.none { value in it } } else emptyList()
    }
}

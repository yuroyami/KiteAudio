package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat
import io.github.yuroyami.kiteaudio.codec.tag.TagPicture

/**
 * Chooses the frames of a rewritten ID3v2 tag.
 *
 * The rule for every frame is the same. When the caller did not change what a
 * stored frame says and the version stays the same, the stored bytes are
 * written again. When the version changes, the value is converted to its exact
 * equivalent or the write is refused by name. Only a value the caller changed
 * is built from the bundle, and it goes where the file kept it before.
 */
internal class Id3FramePlan(private val tags: TagBundle, private val major: Int) {

    /** The entries of one stored frame, or one entry a caller put into the raw view. */
    private inner class Item(val block: Int, val format: TagFormat, val entries: List<RawTagEntry>) {
        val first: RawTagEntry = entries.first()
        val sourceMajor: Int = when (format) {
            TagFormat.ID3V2_2 -> 2
            TagFormat.ID3V2_3 -> 3
            else -> 4
        }

        /** The four-letter identifier, or null for an old frame without one. */
        val key: String? = when {
            first.key.length == 4 -> first.key
            sourceMajor == 2 -> Id3v22Frames.identifier(first.key, 3)
            else -> first.key
        }
        private val stored: Id3StoredFrame? = first.id3Frame?.takeIf { frame ->
            frame.entryCount == entries.size && entries.all { it.id3Frame === frame }
        }
        val isDamaged: Boolean get() = first.id3Frame?.damaged == true

        /** The frame as it is in the file, when it fits a tag of the version being written. */
        fun bytes(): ByteArray? = stored?.takeIf { it.major == major && major == sourceMajor }?.bytes()

        val field: TagField? by lazy {
            TagMapping.numberAndTotalFor(format, first.key)?.first
                ?: TagMapping.fieldFor(format, first)
                ?: TagField.DATE.takeIf { Id3Dates.isAuxiliary(first.key) }
        }
        val group: TagField? by lazy { field?.let { StoredTags.groupOf(it).first() } }

        /** These entries alone, for reading them as a tag would be read. */
        fun alone(): RawTagBlock = RawTagBlock(format, 0, 0, entries)

        val loudness: Loudness? =
            if (key == "TXXX") Loudness.named(first.description) else null
    }

    private val id3Blocks = tags.raw.blocks.filter { Id3Dates.isId3(it.format) }
    private val stored = StoredTags(id3Blocks)

    /** The whole file's view, which also counts tags of other formats. */
    private val everything by lazy {
        if (id3Blocks.size == tags.raw.blocks.size) stored else StoredTags(tags.raw.blocks)
    }
    private val singleBlocks = arrayOfNulls<StoredTags>(id3Blocks.size)

    /** Every frame, with the copies in a second tag. */
    private val allFields: Map<TagField, List<Item>>
    private val items: List<Item>
    private val fieldItems: Map<TagField, List<Item>>
    private val frames = ArrayList<ByteArray>()

    /** Set when the date and its legacy components went out as they were stored. */
    private var storedDatesWritten = false

    init {
        val all = readItems()
        items = withoutCopies(all)
        allFields = byField(all)
        fieldItems = if (items === all) allFields else byField(items)
    }

    private fun byField(from: List<Item>): Map<TagField, List<Item>> =
        from.filter { it.first.id3FrameFlags == null && it.group != null }.groupBy { it.group!! }

    private fun readItems(): List<Item> {
        val result = ArrayList<Item>()
        for ((number, block) in id3Blocks.withIndex()) {
            var at = 0
            while (at < block.entries.size) {
                val frame = block.entries[at].id3Frame
                var end = at + 1
                if (frame != null) while (end < block.entries.size && block.entries[end].id3Frame === frame) end++
                if (!block.entries[at].isUnreadableTag) result.add(Item(number, block.format, block.entries.subList(at, end)))
                at = end
            }
        }
        return result
    }

    /**
     * Drops a frame that an earlier tag of the file holds too.
     *
     * A WAV or AIFF file can have one tag in front and one inside, and both
     * are written with the same frames. Reading them back must not double
     * what they hold. A frame repeated inside one tag is kept, because that
     * can be intended.
     */
    private fun withoutCopies(all: List<Item>): List<Item> {
        if (id3Blocks.size < 2) return all
        val seen = TagValueIndex<Item>(Comparator { left, right -> compareItems(left, right) })
        val result = ArrayList<Item>()
        var at = 0
        while (at < all.size) {
            var end = at
            while (end < all.size && all[end].block == all[at].block) end++
            val fresh = all.subList(at, end).filter { it !in seen }
            result.addAll(fresh)
            for (item in fresh) seen.add(item)
            at = end
        }
        return result
    }

    private fun compareItems(left: Item, right: Item): Int {
        // Text and most frames mean the same in every version. A frame that
        // was not interpreted does not, so there the version counts too.
        var order = compareValues(left.key ?: left.first.key, right.key ?: right.first.key)
        if (order == 0) order = left.entries.size.compareTo(right.entries.size)
        if (order == 0 && left.first.id3FrameFlags != null) order = left.sourceMajor.compareTo(right.sourceMajor)
        for (index in left.entries.indices) {
            if (order != 0) return order
            val a = left.entries[index]
            val b = right.entries[index]
            order = RAW_ENTRY_ORDER.compare(a, if (a.key == b.key) b else b.renamed(a.key))
        }
        return order
    }

    private fun RawTagEntry.renamed(key: String) = RawTagEntry(key, text, binary, language, description, id3FrameFlags)

    fun build(): List<ByteArray> {
        val done = HashSet<TagField>()
        for ((field, values) in tags.fields) {
            if (values.any { '\u0000' in it }) {
                throw UnsupportedFeatureException("null characters in ID3 ${field.name}")
            }
            val group = StoredTags.groupOf(field).first()
            if (done.add(group)) writeField(group)
        }
        // What is left holds no value, such as an empty text frame.
        for (group in fieldItems.keys) if (done.add(group)) writeField(group)
        for ((name, values) in tags.customEdits.toList()) frames.add(Id3v2Writer.userTextFrame(name, values, major))
        writeLoudness()
        frames.addAll(pictureFrames(tags.pictures))
        for (chapter in tags.chapters) frames.add(Id3v2Writer.chapterFrame(chapter, major))
        val datesUnchanged = datesUnchanged()
        writeUnmodelled(datesUnchanged)
        frames.addAll(uninterpretedFrames(datesUnchanged))
        return frames
    }

    /** True when an unreadable frame may hold this field and the caller left the field alone. */
    private fun hiddenByUnreadable(group: TagField): Boolean =
        items.any { it.first.isUnreadableId3Frame && it.group == group } &&
            everything.holdsGroup(group, tags)

    private fun writeField(group: TagField) {
        if (group == TagField.COMMENT) return commentLikeFrames("COMM", group)
        if (group == TagField.LYRICS) return commentLikeFrames("USLT", group)
        if (stored.holdsGroup(group, tags) && writeStored(group)) return
        // An unreadable frame outranks a copy in another tag of this file.
        if (hiddenByUnreadable(group) && fieldItems[group] == null) return
        rebuild(group)
    }

    /** Writes the stored frames of an untouched field, when one tag holds all of it. */
    private fun writeStored(group: TagField): Boolean {
        val all = fieldItems[group] ?: return tags.all(group).isEmpty()
        for (block in id3Blocks.indices) {
            val own = allFields[group].orEmpty().filter { it.block == block }
            if (own.isEmpty()) continue
            val view = singleBlocks[block] ?: StoredTags(listOf(id3Blocks[block])).also { singleBlocks[block] = it }
            if (!view.holdsGroup(group, tags)) continue
            // A day without its year may sit in the other tag.
            if (group == TagField.DATE && all.any { item -> own.none { compareItems(it, item) == 0 } }) continue
            val bytes = own.map { it.bytes() ?: return false }
            frames.addAll(bytes)
            if (group == TagField.DATE) storedDatesWritten = true
            return true
        }
        return false
    }

    private fun rebuild(group: TagField) {
        val own = fieldItems[group].orEmpty()
        own.firstOrNull { it.isDamaged && stored.holdsGroup(group, tags) }?.let { refuseVersion(it) }
        if (tags.all(group).isEmpty() && StoredTags.groupOf(group).all { tags.all(it).isEmpty() }) return
        when (group) {
            TagField.TRACK_NUMBER, TagField.DISC_NUMBER -> numberFrames(group)
            TagField.MUSICBRAINZ_RECORDING_ID -> frames.add(Id3v2Writer.recordingFrame(tags.all(group), major))
            TagField.DATE, TagField.ORIGINAL_DATE -> {
                val (user, native) = own.partition { it.key == "TXXX" }
                if (native.isEmpty() && user.isNotEmpty()) return carrierFrames(group, user, tags.all(group))
                val inUserText = valuesOf(group, user)
                val inFrames = valuesOf(group, native)
                val (elsewhere, here) = tags.all(group).partition { it in inUserText && it !in inFrames }
                if (here.isNotEmpty()) dateFrames(group, here)
                carrierFrames(group, user, elsewhere + here.filter { it in inUserText })
            }
            else -> carrierFrames(group, own, tags.all(group))
        }
    }

    private fun valuesOf(field: TagField, from: List<Item>): TagValueIndex<String> {
        val index = TagValueIndex<String>(naturalOrder())
        for (item in from) for (value in StoredTags(listOf(item.alone())).fields[field].orEmpty()) index.add(value)
        return index
    }

    private fun dateFrames(field: TagField, values: List<String>) {
        if (major == 3) {
            for ((key, value) in Id3Dates.legacyFields(field, values)) frames.add(Id3v2Writer.textFrame(key, listOf(value), major))
        } else {
            frames.add(Id3v2Writer.textFrame(TagMapping.id3FrameFor(field, major)!!, values, major))
        }
    }

    private fun numberFrames(numberField: TagField) {
        val totalField = if (numberField == TagField.TRACK_NUMBER) TagField.TRACK_TOTAL else TagField.DISC_TOTAL
        val numbers = tags.all(numberField)
        val totals = tags.all(totalField)
        if (numbers.isNotEmpty()) {
            if (numbers.any { '/' in it }) throw UnsupportedFeatureException("a slash inside ID3 ${numberField.name}")
            val total = totals.distinct().singleOrNull()
            val id = TagMapping.id3FrameFor(numberField, major)!!
            val joined = numbers.map { if (total.isNullOrBlank()) it else "$it/$total" }
            frames.add(Id3v2Writer.textFrame(id, Id3v2Writer.textValues(id, joined, major), major))
        }
        // A missing number or several totals needs its own field; pairing
        // lists would invent relationships the caller never stated.
        if (totals.isNotEmpty() && (numbers.isEmpty() || totals.distinct().size > 1)) {
            frames.add(Id3v2Writer.userTextFrame(TagMapping.vorbisKeyFor(totalField)!!, totals, major))
        }
    }

    /** One place a field is kept: a frame, or a user text frame with its description. */
    private class Carrier(val id: String, val description: String?) {
        val values = TagValueIndex<String>(naturalOrder())
    }

    private fun nativeCarrier(field: TagField): Carrier {
        val id = TagMapping.id3FrameFor(field, major)
        return if (id != null) Carrier(id, null)
        else Carrier("TXXX", TagMapping.userTextDescriptionFor(field) ?: field.name)
    }

    /**
     * Writes a changed or converted field where the file kept it.
     *
     * A file can keep one field in two places, such as `TPUB` and
     * `TXXX:LABEL`. Values that are still wanted stay in their place and new
     * ones join the first.
     */
    private fun carrierFrames(field: TagField, own: List<Item>, values: List<String>) {
        if (values.isEmpty()) return
        val carriers = ArrayList<Carrier>()
        for (item in own) {
            val carrier = carrierOf(field, item)
            val known = carriers.firstOrNull { it.id == carrier.id && it.description.equals(carrier.description, ignoreCase = true) }
                ?: carrier.also { carriers.add(it) }
            for (value in StoredTags(listOf(item.alone())).fields[field].orEmpty()) known.values.add(value)
        }
        if (carriers.isEmpty()) carriers.add(nativeCarrier(field))
        val shares = distributeValues(values, carriers.map { it.values })
        for ((index, carrier) in carriers.withIndex()) {
            val wanted = shares[index]
            if (wanted.isEmpty()) continue
            when {
                carrier.id == "TXXX" -> frames.add(Id3v2Writer.userTextFrame(carrier.description!!, wanted, major))
                // URL frames hold the URL and nothing else: no encoding byte,
                // which a reader would take for an empty URL, and one frame
                // per value.
                carrier.id.startsWith("W") -> for (value in wanted) frames.add(Id3v2Writer.urlFrame(carrier.id, value, major))
                carrier.id == "TCON" -> frames.add(Id3v2Writer.textFrame("TCON", Id3Genres.storedValues(wanted, major), major))
                else -> frames.add(Id3v2Writer.textFrame(carrier.id, Id3v2Writer.textValues(carrier.id, wanted, major), major))
            }
        }
    }

    private fun carrierOf(field: TagField, item: Item): Carrier {
        val key = item.key ?: return nativeCarrier(field)
        if (item.sourceMajor < 4 && major == 4 || item.sourceMajor == 4 && major == 3) {
            // These fields have a frame of their own in version 2.4 only, so
            // the user text of an older tag stands for that frame.
            when (field) {
                TagField.MOOD, TagField.RELEASE_DATE -> return nativeCarrier(field)
                TagField.ORIGINAL_DATE -> if (key != "TXXX" || major == 4) return nativeCarrier(field)
                else -> Unit
            }
        }
        return if (key == "TXXX") Carrier(key, item.first.description ?: "") else Carrier(key, null)
    }

    private fun writeLoudness() {
        val plan = LoudnessPlan(stored, tags)
        val claimed = HashMap<String, Int>()
        for (item in items) {
            val value = item.loudness ?: continue
            if (item.first.id3FrameFlags != null || !plan.keeps(value)) continue
            // The first tag that states a value is the one a reader listens to.
            val name = item.first.description!!.uppercase()
            val isRead = value.of(StoredTags(listOf(item.alone())).loudness) != null
            if (isRead && claimed.getOrPut(name) { item.block } != item.block) continue
            val bytes = item.bytes()
            if (bytes == null && item.isDamaged) refuseVersion(item)
            frames.add(bytes ?: Id3v2Writer.userTextFrame(
                item.first.description!!, item.entries.mapNotNull { it.text }, major, preserveDuplicates = true,
            ))
        }
        for ((value, number) in plan.toWrite()) {
            frames.add(Id3v2Writer.userTextFrame(value.replayGainName.lowercase(), listOf(LoudnessText.of(value, number)), major))
        }
    }

    /**
     * Comment or lyric frames, keeping the identity each one had.
     *
     * ID3 tells these frames apart by language and description, and the
     * merged view keeps only their text. So every original frame whose text is
     * still one of the values is written back with its own language and
     * description, including several frames that share one text. Two frames may
     * not share an identity, but files have such pairs. The second one then
     * gets a numbered description, and so does a new value when the empty
     * description is taken.
     */
    private fun commentLikeFrames(id: String, field: TagField) {
        val own = fieldItems[field].orEmpty()
        if (own.isEmpty() && hiddenByUnreadable(field)) return
        val requested = TagValueIndex<String>(naturalOrder())
        for (value in tags.all(field)) requested.add(value)
        // An empty text is no value, and its description may still say something.
        if (stored.holds(field, tags) || everything.holds(field, tags)) requested.add("")
        val identities = compareBy<Pair<String, String>> { it.first }.thenBy { it.second }
        val reserved = TagValueIndex(identities)
        val kept = own.filter { item -> item.entries.any { it.text != null && it.text in requested } }
        for (item in kept) if (item.key == id) reserved.add(identity(item.first))
        val written = TagValueIndex<String>(naturalOrder())
        val used = TagValueIndex(identities)
        val copies = TagValueIndex(compareBy<Triple<String, String, String>> { it.first }.thenBy { it.second }.thenBy { it.third })
        // Every smaller number has already been used or found occupied, so
        // each prefix counts on without looking at them again.
        val next = HashMap<Pair<String, String>, Int>()
        fun numbered(language: String, description: String): String {
            var candidate = description
            while ((language to candidate) in used || (language to candidate) in reserved) {
                val number = next[language to description] ?: 2
                next[language to description] = number + 1
                candidate = if (description.isEmpty()) "$number" else "$description $number"
            }
            return candidate
        }
        val userText = LinkedHashMap<String, MutableList<String>>()
        for (item in kept) {
            if (item.key != id) {
                val values = item.entries.mapNotNull { it.text }
                val wanted = values.filter { it in requested }
                for (value in wanted) written.add(value)
                val bytes = if (wanted.size == values.size) item.bytes() else null
                if (bytes == null && item.isDamaged && stored.holds(field, tags)) refuseVersion(item)
                if (bytes != null) frames.add(bytes)
                else userText.getOrPut(item.first.description ?: "") { ArrayList() }.addAll(wanted)
                continue
            }
            val (language, description) = identity(item.first)
            val text = item.first.text!!
            if (!copies.add(Triple(language, description, text))) continue
            written.add(text)
            if (used.add(language to description)) {
                frames.add(item.bytes() ?: Id3v2Writer.commentFrame(id, text, language, description, major))
            } else {
                val free = numbered(language, description)
                used.add(language to free)
                frames.add(Id3v2Writer.commentFrame(id, text, language, free, major))
            }
        }
        for ((description, values) in userText) frames.add(Id3v2Writer.userTextFrame(description, values, major))
        for (value in tags.all(field)) {
            if (value in written) continue
            val free = numbered(UNDETERMINED, "")
            used.add(UNDETERMINED to free)
            frames.add(Id3v2Writer.commentFrame(id, value, UNDETERMINED, free, major))
        }
    }

    private fun identity(entry: RawTagEntry): Pair<String, String> =
        (entry.language?.takeIf { it.length == 3 && TagText.isLatin1(it) } ?: UNDETERMINED) to (entry.description ?: "")

    private fun pictureFrames(pictures: List<TagPicture>): List<ByteArray> {
        val kept = StoredPictures<Item>()
        for (item in items) {
            if (item.key == "APIC") for (picture in Id3v2Reader.picturesOf(item.alone())) kept.add(picture, item)
        }
        return Id3v2Writer.canonicalPictures(pictures, major, tags.raw).map { picture ->
            kept.find(picture)?.bytes() ?: Id3v2Writer.pictureFrame(picture, picture.description, major)
        }
    }

    /**
     * Re-emits frames AudioKodec does not model.
     *
     * Modelled fields and pictures have been written above from the edited
     * view. Binary and private frames have no such view, so dropping them
     * would make an unrelated title edit destructive.
     */
    private fun writeUnmodelled(datesUnchanged: Boolean) {
        val userText = LinkedHashMap<String, MutableList<String>>()
        val ordinaryText = LinkedHashMap<String, MutableList<String>>()
        val people = ArrayList<String>()
        val combined = arrayOfNulls<Boolean>(id3Blocks.size)
        for (item in items) {
            val entry = item.first
            if (entry.id3FrameFlags != null || item.loudness != null) continue
            val auxiliaryDate = Id3Dates.isAuxiliary(entry.key)
            if (item.field != null && !auxiliaryDate) continue
            if (item.key == "UFID" && entry.description == TagMapping.MUSICBRAINZ_OWNER &&
                tags.all(TagField.MUSICBRAINZ_RECORDING_ID).isNotEmpty()
            ) continue
            if (entry.key == "CHAP" || (item.key == "APIC" && !Id3v2Reader.isPictureLink(entry))) continue

            if (auxiliaryDate) {
                if (!datesUnchanged || storedDatesWritten) continue
                val key = Id3Dates.auxiliaryKey(entry.key)
                if (key != "TRDA" && (combined[item.block] ?: (Id3Dates.combined(id3Blocks[item.block]) != null).also { combined[item.block] = it })) continue
                if (major != 3 || item.sourceMajor == 4) Id3Dates.cannotConvert(key)
            }
            val bytes = item.bytes()
            if (bytes != null) {
                frames.add(bytes)
                continue
            }
            if (item.isDamaged) refuseVersion(item)
            val key = item.key ?: throw UnsupportedFeatureException(
                "upgrading the ID3v2.2 frame '${entry.key}'",
                "this tag holds an ID3v2.2 '${entry.key}' frame, which has no counterpart in ID3v2.$major; " +
                    "remove its raw entry to write the tag without it",
            )
            if (entry.key == "LNK") {
                frames.add(upgradedLink(entry))
                continue
            }
            if (item.key == "APIC") {
                frames.add(linkFrame(entry))
                continue
            }
            if (major == 4 && item.sourceMajor < 4 && writeRemovedFrame(key, entry)) continue
            if (major == 3 && item.sourceMajor == 4 && (key == "TIPL" || key == "TMCL")) {
                for (value in item.entries) value.text?.let { people.add(it) }
                continue
            }
            for (each in item.entries) {
                val text = each.text
                if (each.binary == null && text != null && key == "TXXX") {
                    userText.getOrPut(each.description ?: "") { mutableListOf() }.add(text)
                } else if (each.binary == null && text != null && Id3v2Reader.isTextFrame(key)) {
                    ordinaryText.getOrPut(key) { mutableListOf() }.add(text)
                } else {
                    Id3v2Writer.rawFrame(key, each, major)?.let { frames.add(it) }
                }
            }
        }
        if (people.isNotEmpty()) frames.add(Id3v2Writer.peopleFrame(people, major))
        // Raw lists carry their original order and multiplicity. Only the
        // merged convenience fields deduplicate values.
        for ((description, values) in userText) {
            frames.add(Id3v2Writer.userTextFrame(description, values, major, preserveDuplicates = true))
        }
        for ((key, values) in ordinaryText) {
            frames.add(Id3v2Writer.textFrame(key, Id3v2Writer.textValues(key, values, major, preserveDuplicates = true), major))
        }
    }

    /** Handles the frames version 2.4 took out. False when [key] is not one of them. */
    private fun writeRemovedFrame(key: String, entry: RawTagEntry): Boolean {
        when (key) {
            // The people list only changed its name.
            "IPLS" -> frames.add(Id3v2Writer.frame("TIPL", entry.binary ?: return false, major))
            // The size of the file without its tag, which readers never needed.
            "TSIZ" -> Unit
            "RVAD", "EQUA" -> throw UnsupportedFeatureException(
                "converting the ID3 frame '$key' to version 2.4",
                "ID3v2.4 replaced '$key' by a frame with other units, so its values have no exact equivalent; " +
                    "write ID3v2.3 to keep it, or remove its raw entry",
            )
            else -> return false
        }
        return true
    }

    private fun upgradedLink(entry: RawTagEntry): ByteArray {
        val old = entry.binary
        val linked = if (old == null || old.size < 4) null else Id3v22Frames.identifier(old.decodeToString(0, 3), major)
        if (old == null || linked == null) throw UnsupportedFeatureException(
            "upgrading an ID3v2.2 link",
            "this tag holds an ID3v2.2 'LNK' frame for a frame that has no counterpart in ID3v2.$major; " +
                "remove its raw entry to write the tag without it",
        )
        return Id3v2Writer.frame("LINK", linked.encodeToByteArray() + old.copyOfRange(3, old.size), major)
    }

    /** A linked picture, whose data is an address and whose media type says so. */
    private fun linkFrame(entry: RawTagEntry): ByteArray {
        val description = entry.description ?: ""
        val encoding = Id3v2Writer.encodingFor(listOf(description), major)
        return Id3v2Writer.frame(
            "APIC",
            byteArrayOf(encoding.toByte()) + TagText.encodeLatin1(Id3v2Reader.LINK) +
                byteArrayOf(0, (entry.language?.toIntOrNull() ?: 0).toByte()) +
                Id3v2Writer.encodeText(description, encoding) + ByteArray(TagText.terminatorSize(encoding)) +
                (entry.binary ?: ByteArray(0)),
            major,
        )
    }

    /**
     * Writes back the frames the reader kept as stored because they are
     * compressed, encrypted or unreadable.
     *
     * Their payload is never interpreted, so it can only be copied. That is
     * safe within one ID3 version and not across two: versions 2.3 and 2.4 put
     * these flags in different bits and the bytes they announce in a different
     * order. A rewrite that would change the version is refused rather than
     * written without the frames. A frame flagged to be discarded when the
     * tag is altered is discarded, as the specification asks.
     *
     * A compressed or encrypted frame that meets a clear one of its kind is
     * refused, because its unreadable identity cannot safely be matched to the
     * caller's values. An unreadable frame stands beside the clear ones, as it
     * did in the file, unless the caller changed the field it is named after.
     */
    private fun uninterpretedFrames(datesUnchanged: Boolean): List<ByteArray> {
        val writtenIds = frames.mapTo(HashSet()) { it.decodeToString(0, 4) }
        val result = ArrayList<ByteArray>()
        for (item in items) {
            val entry = item.first
            val flags = entry.id3FrameFlags ?: continue
            if (!datesUnchanged && (Id3Dates.isAuxiliary(entry.key) || Id3Dates.isYear(entry.key))) continue
            val payload = entry.binary ?: continue
            if (item.sourceMajor > 2 && flags and (if (item.sourceMajor == 4) 0x4000 else 0x8000) != 0) continue
            if (entry.isUnreadableId3Frame) {
                if (item.field?.let { !everything.holdsGroup(it, tags) } == true) continue
                if (item.sourceMajor != major) refuseVersion(item)
            } else if (entry.key in writtenIds) {
                refuseCollision(entry.key)
            }
            if (item.sourceMajor != major) {
                throw UnsupportedFeatureException(
                    "converting a compressed or encrypted ID3 frame between versions",
                    "this tag holds a compressed or encrypted ID3v2.${item.sourceMajor} '${entry.key}' " +
                        "frame, which cannot be rewritten as ID3v2.$major without decoding it; " +
                        "write ID3v2.${item.sourceMajor} to keep it, or remove its raw entry",
                )
            }
            result.add(item.bytes() ?: Id3v2Writer.frame(entry.key, payload, major, flags))
        }
        return result
    }

    private fun refuseCollision(key: String): Nothing {
        if (key == "UFID" || key == "TXXX") {
            throw UnsupportedFeatureException(
                "combining opaque ID3 '$key' identities",
                "this tag holds an unreadable '$key' owner or description; " +
                    "it cannot be combined safely with another frame of that kind",
            )
        }
        throw UnsupportedFeatureException(
            "rewriting metadata beside an opaque ID3 '$key' frame",
            "this tag holds an unreadable '$key' frame that cannot safely be " +
                "combined with or replaced by another frame of that kind; " +
                "remove the opaque entry explicitly to discard it",
        )
    }

    private fun refuseVersion(item: Item): Nothing = throw UnsupportedFeatureException(
        "converting the unreadable ID3 frame '${item.first.key}' between versions",
        "this ID3v2.${item.sourceMajor} tag holds a '${item.first.key}' frame that cannot be read, " +
            "so it cannot be rewritten as ID3v2.$major; " +
            (if (item.sourceMajor > 2) "write ID3v2.${item.sourceMajor} to keep it, set the field, " else "set the field, ") +
            "or remove its raw entry",
    )

    private fun datesUnchanged(): Boolean =
        items.none { Id3Dates.isAuxiliary(it.first.key) } || everything.holds(TagField.DATE, tags)

    private companion object {
        /** The language code ID3 writers use when nobody stated one. */
        const val UNDETERMINED = "xxx"
    }
}

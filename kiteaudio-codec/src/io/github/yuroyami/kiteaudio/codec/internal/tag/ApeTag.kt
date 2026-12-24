package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat

/**
 * APEv1 and APEv2, the tag format Monkey's Audio brought and WavPack,
 * Musepack and some MP3 files adopted.
 *
 * The design is the opposite of ID3v1: keys are free text, values are UTF-8,
 * and nothing is a fixed length. A block has a footer, and version 2 blocks
 * usually have a matching header as well, which is what lets one sit at the
 * front of a file as well as the back.
 */
internal object ApeTag {

    /** Bytes in the header, and in the footer, which have the same layout. */
    const val FOOTER_SIZE: Int = 32

    private const val FLAG_HAS_HEADER = 1 shl 31
    private const val FLAG_IS_HEADER = 1 shl 29
    private const val RESERVED_GLOBAL_FLAGS = 0x1FFF_FFFE
    private const val ALLOWED_ITEM_FLAGS = 0x7

    private val prohibitedKeys = setOf("ID3", "TAG", "OGGS", "MP+")

    /** Value kinds, from the two bits the item flags spend on them. */
    private const val KIND_TEXT = 0
    private const val KIND_BINARY = 1
    private const val KIND_LOCATOR = 2

    /**
     * Finds a block whose footer ends at [end], or returns null.
     *
     * APE blocks at the end of a file are found this way, working backwards
     * from the footer, because nothing points at them from the front.
     */
    fun findEndingAt(
        bytes: ByteArray,
        end: Int,
        options: DecodeOptions,
    ): RawTagBlock? {
        val footerStart = end - FOOTER_SIZE
        if (footerStart < 0) return null
        if (!isPreamble(bytes, footerStart)) return null

        val version = readUInt32Le(bytes, footerStart + 8)
        val bodySize = readUInt32Le(bytes, footerStart + 12)
        val itemCount = readUInt32Le(bytes, footerStart + 16)
        val flags = readUInt32Le(bytes, footerStart + 20)
        if (version != 1000 && version != 2000) return null
        if (bodySize < FOOTER_SIZE) return null
        if (itemCount < 0) return null
        if (version == 2000 &&
            !validGlobalPreamble(bytes, footerStart, flags, header = false)
        ) {
            return null
        }

        // The stated size counts the footer and excludes the header, which is
        // the one asymmetry in an otherwise tidy format.
        val hasHeader = version == 2000 && flags and FLAG_HAS_HEADER != 0
        if (hasHeader && bodySize > Int.MAX_VALUE - FOOTER_SIZE) return null
        val total = bodySize + if (hasHeader) FOOTER_SIZE else 0
        val start = end - total
        if (start < 0) return null

        val itemsStart = start + if (hasHeader) FOOTER_SIZE else 0
        if (hasHeader && !matchingHeader(
                bytes,
                start,
                version,
                bodySize,
                itemCount,
            )
        ) {
            return null
        }
        val itemsEnd = footerStart
        return parse(
            bytes,
            itemsStart,
            itemsEnd,
            version,
            start,
            total,
            itemCount,
            options,
        )
    }

    /**
     * Reads a block that starts at [at] with a header, or returns null.
     *
     * A version 2 block may sit at the front of a file, in which case it has
     * a header whose flags say so.
     */
    fun readStartingAt(
        bytes: ByteArray,
        at: Int,
        options: DecodeOptions,
    ): RawTagBlock? {
        if (!isPreamble(bytes, at)) return null
        val version = readUInt32Le(bytes, at + 8)
        val bodySize = readUInt32Le(bytes, at + 12)
        val itemCount = readUInt32Le(bytes, at + 16)
        val flags = readUInt32Le(bytes, at + 20)
        if (version != 2000 || itemCount < 0) return null
        if (!validGlobalPreamble(bytes, at, flags, header = true)) return null
        if (flags and FLAG_HAS_HEADER == 0) return null
        if (bodySize < FOOTER_SIZE) return null
        if (bodySize > Int.MAX_VALUE - FOOTER_SIZE) return null
        val total = bodySize + FOOTER_SIZE
        if (at < 0 || total > bytes.size - at) return null
        val footerStart = at + total - FOOTER_SIZE
        if (!matchingFooter(bytes, footerStart, version, bodySize, itemCount)) return null
        return parse(
            bytes,
            at + FOOTER_SIZE,
            footerStart,
            version,
            at,
            total,
            itemCount,
            options,
        )
    }

    /**
     * Reads the items of a tag.
     *
     * An item that cannot be read is kept as an unreadable entry, because its
     * size still says where the next one starts. The result is null when the
     * sizes themselves do not add up.
     */
    private fun parse(
        bytes: ByteArray,
        from: Int,
        to: Int,
        version: Int,
        blockStart: Int,
        blockSize: Int,
        itemCount: Int,
        options: DecodeOptions,
    ): RawTagBlock? {
        // An item needs two size fields, a two-byte key and its terminator,
        // even when its value is empty. Reject an impossible count before a
        // hostile footer can turn a tiny block into a very long repeat loop.
        if (from < 0 || to < from || itemCount > (to - from) / 11) return null
        val entries = ArrayList<RawTagEntry>()
        var position = from
        var retainedEntries = 0L
        fun rememberEntry() {
            retainedEntries++
            options.checkAllocation(
                retainedEntries * 64L,
                "remembering APE tag entries",
            )
        }
        repeat(itemCount) {
            if (position > to - 8) return null
            val valueSize = readUInt32Le(bytes, position)
            val itemFlags = readUInt32Le(bytes, position + 4)
            val keyStart = position + 8
            var keyEnd = keyStart
            while (keyEnd < to && bytes[keyEnd].toInt() != 0) keyEnd++
            if (keyEnd >= to) return null
            val valueStart = keyEnd + 1
            if (valueSize < 0 || valueSize > to - valueStart) return null
            options.checkAllocation(valueSize.toLong(), "an APE tag value")
            val key = TagText.decodeLatin1(bytes, keyStart, keyEnd - keyStart, options)
            val value = bytes.copyOfRange(valueStart, valueStart + valueSize)

            val kind = if (version >= 2000) (itemFlags ushr 1) and 0x3 else KIND_TEXT
            val understood = validKey(key) && kind <= KIND_LOCATOR &&
                (version < 2000 || itemFlags and ALLOWED_ITEM_FLAGS.inv() == 0)
            // A text item may hold several values separated by nulls, which
            // is how APE stores two artists.
            val texts = if (understood && kind != KIND_BINARY) textsOf(value, version, options) else null
            val read = when {
                !understood || kind != KIND_BINARY && texts == null ->
                    listOf(RawTagEntry(key.ifEmpty { "<invalid item>" }, binary = value).markUnreadableItem())
                texts == null -> listOf(RawTagEntry(key, binary = value))
                else -> texts.map { RawTagEntry(key, text = it) }
            }
            // Version 1 declares no encoding and no kinds, so its items are
            // written anew as version 2 ones.
            val item = if (version >= 2000) {
                StoredItem(bytes.copyOfRange(keyStart, keyEnd), itemFlags, value, read.size)
            } else {
                null
            }
            for (entry in read) {
                rememberEntry()
                entries.add(if (item != null) entry.withStoredItem(item) else entry)
            }
            position = valueStart + valueSize
        }
        if (position != to) return null
        val format = if (version >= 2000) TagFormat.APEV2 else TagFormat.APEV1
        return RawTagBlock(format, blockStart.toLong(), blockSize.toLong(), entries)
    }

    /** The values of a text item, or null when one is not in the encoding the version uses. */
    private fun textsOf(value: ByteArray, version: Int, options: DecodeOptions): List<String>? {
        val texts = ArrayList<String>()
        var start = 0
        while (true) {
            var stop = start
            while (stop < value.size && value[stop].toInt() != 0) stop++
            options.checkAllocation((texts.size + 1L) * 64L, "remembering APE tag entries")
            texts.add(
                if (version >= 2000) {
                    TagText.decodeUtf8OrNull(value, start, stop - start, options) ?: return null
                } else {
                    TagText.decodeLatin1(value, start, stop - start, options)
                },
            )
            if (stop == value.size) return texts
            start = stop + 1
        }
    }

    private fun matchingHeader(
        bytes: ByteArray,
        at: Int,
        version: Int,
        size: Int,
        count: Int,
    ): Boolean {
        if (!isPreamble(bytes, at)) return false
        val flags = readUInt32Le(bytes, at + 20)
        return readUInt32Le(bytes, at + 8) == version &&
            readUInt32Le(bytes, at + 12) == size &&
            readUInt32Le(bytes, at + 16) == count &&
            validGlobalPreamble(bytes, at, flags, header = true) &&
            flags and FLAG_HAS_HEADER != 0
    }

    private fun matchingFooter(
        bytes: ByteArray,
        at: Int,
        version: Int,
        size: Int,
        count: Int,
    ): Boolean {
        if (!isPreamble(bytes, at)) return false
        val flags = readUInt32Le(bytes, at + 20)
        return readUInt32Le(bytes, at + 8) == version &&
            readUInt32Le(bytes, at + 12) == size &&
            readUInt32Le(bytes, at + 16) == count &&
            validGlobalPreamble(bytes, at, flags, header = false) &&
            flags and FLAG_HAS_HEADER != 0
    }

    /** One item to write. A stored item keeps its key and flag bytes. */
    private class Item(val key: ByteArray, val flags: Int, val value: ByteArray)

    /**
     * Builds a block, with a header as well as a footer.
     *
     * Version 2 is always written. Version 1 has no header, no binary values
     * and no declared encoding, and there is no reason to produce one now.
     */
    fun write(items: List<Pair<String, ByteArray>>, binaryKeys: Set<String> = emptySet()): ByteArray =
        assemble(items.map { (key, value) -> newItem(key, value, if (key in binaryKeys) KIND_BINARY else KIND_TEXT) })

    private fun newItem(key: String, value: ByteArray, kind: Int): Item {
        require(validKey(key)) {
            "an APE item key must be 2..255 printable ASCII characters, was '$key'"
        }
        return Item(TagText.encodeLatin1(key), kind shl 1, value)
    }

    private fun assemble(items: List<Item>): ByteArray {
        var bodySize = 0L
        for (item in items) {
            bodySize += 9L + item.key.size + item.value.size
            if (bodySize > Int.MAX_VALUE - FOOTER_SIZE * 2L) {
                throw AudioKodecException("an APE tag is too large for a Kotlin array")
            }
        }
        val out = ByteArray(FOOTER_SIZE * 2 + bodySize.toInt())

        // The header, whose flags mark it as one.
        writePreamble(
            out,
            0,
            bodySize.toInt() + FOOTER_SIZE,
            items.size,
            FLAG_HAS_HEADER or FLAG_IS_HEADER,
        )

        var position = FOOTER_SIZE
        for (item in items) {
            writeUInt32Le(out, position, item.value.size)
            writeUInt32Le(out, position + 4, item.flags)
            position += 8
            item.key.copyInto(out, position)
            position += item.key.size
            out[position++] = 0
            item.value.copyInto(out, position)
            position += item.value.size
        }

        // The footer, whose stated size counts itself and the body.
        writePreamble(
            out,
            position,
            bodySize.toInt() + FOOTER_SIZE,
            items.size,
            FLAG_HAS_HEADER,
        )
        return out
    }

    /**
     * Builds an APEv2 block.
     *
     * An item nobody changed is written as it was stored, with its kind, its
     * flags and its bytes. That includes the ones AudioKodec has no field for
     * and the ones it could not read.
     */
    fun build(
        tags: TagBundle,
        picturesPreservedElsewhere: Boolean = false,
        chaptersPreservedElsewhere: Boolean = false,
    ): ByteArray {
        if (!chaptersPreservedElsewhere && tags.chapters.isNotEmpty()) {
            throw UnsupportedFeatureException("chapters and chapter-local artwork in APE without ID3")
        }
        for ((field, values) in tags.fields) {
            if (values.any { '\u0000' in it }) {
                throw UnsupportedFeatureException("null characters in APE ${field.name}")
            }
            if ((field == TagField.TRACK_NUMBER || field == TagField.DISC_NUMBER) && values.any { '/' in it }) {
                throw UnsupportedFeatureException("a slash inside APE ${field.name}")
            }
        }
        val blocks = tags.raw.blocks.filter { it.format == TagFormat.APEV1 || it.format == TagFormat.APEV2 }
        val plan = FlatTagPlan(tags, blocks, nameFor = ::nameFor, joinsTotals = true)
        val wanted = WantedPictures(tags)
        val pieces = plan.pieces(
            isPicture = { it.key.startsWith("Cover Art", ignoreCase = true) },
            keepsPicture = { entry ->
                val stored = TagAssembler.apePicturesOf(
                    RawTagBlock(TagFormat.APEV2, 0, 0, listOf(entry)),
                    DecodeOptions(maxAllocationBytes = Long.MAX_VALUE),
                )
                // The link to a picture and an item that holds none stay.
                stored.all { picture -> wanted.keeps(picture) { ApePictureKeys.key(it) == ApePictureKeys.key(picture.type) } }
            },
        )
        val out = ItemList(pieces)
        for ((what, value) in plan.loudnessToWrite()) out.addText(what.replayGainName, listOf(LoudnessText.of(what, value)))

        for ((name, values) in tags.customEdits.toList()) out.addText(name, values, replaces = true)

        val unique = TagPictureMerge()
        for (picture in wanted.left()) unique.add(picture)
        for (picture in unique.pictures) {
            val key = ApePictureKeys.key(picture.type)
            if (key in out) {
                if (picturesPreservedElsewhere) continue
                throw UnsupportedFeatureException(
                    "multiple APE pictures under $key",
                    "APE permits each cover-art key only once. Include ID3v2 to retain every picture.",
                )
            }
            if ('\u0000' in picture.description) {
                throw UnsupportedFeatureException("null characters in an APE picture filename")
            }
            val description = picture.description.encodeToByteArray()
            val size = description.size.toLong() + 1 + picture.bytes.size
            if (size > Int.MAX_VALUE) {
                throw AudioKodecException("an APE picture is too large for a Kotlin array")
            }
            val value = ByteArray(size.toInt())
            description.copyInto(value, 0)
            picture.bytes.copyInto(value, description.size + 1)
            out.addBinary(key, value)
        }
        return assemble(out.items())
    }

    private fun nameFor(field: TagField): String = when (field) {
        TagField.TRACK_NUMBER -> "Track"
        TagField.DISC_NUMBER -> "Disc"
        TagField.TRACK_TOTAL, TagField.DISC_TOTAL -> TagMapping.vorbisKeyFor(field)!!
        else -> TagMapping.apeKeyFor(field) ?: TagMapping.vorbisKeyFor(field) ?: field.name
    }

    /** True for an item that holds a link and not the value itself. */
    fun isLocator(entry: RawTagEntry): Boolean =
        entry.storedItem?.let { (it.flags ushr 1) and 0x3 == KIND_LOCATOR } == true

    /** Collects the items of a new tag. Values under one key share an item, because a key may occur once. */
    private class ItemList(pieces: List<FlatTagPlan.Piece>) {
        private class Slot(val key: String, val block: RawTagBlock?, var item: Item?, val values: MutableList<String>)

        private val slots = ArrayList<Slot>()
        private val byKey = HashMap<String, Slot>()

        init {
            val present = HashMap<StoredItem, Int>()
            for (piece in pieces) if (piece is FlatTagPlan.Piece.Stored) {
                piece.entry.storedItem?.let { present[it] = (present[it] ?: 0) + 1 }
            }
            val texts = HashMap<StoredItem, MutableList<String>>()
            for (piece in pieces) if (piece is FlatTagPlan.Piece.Stored) {
                val text = piece.entry.text ?: continue
                piece.entry.storedItem?.let { texts.getOrPut(it) { ArrayList() }.add(text) }
            }
            val done = HashSet<StoredItem>()
            for (piece in pieces) when (piece) {
                is FlatTagPlan.Piece.Value -> addText(piece.name, piece.values)
                is FlatTagPlan.Piece.Stored -> {
                    val stored = piece.entry.storedItem
                    if (stored != null && present[stored] == stored.entryCount) {
                        if (!done.add(stored)) continue
                        addStored(
                            piece.block, piece.entry.key, Item(stored.key, stored.flags, stored.bytes), texts[stored].orEmpty(),
                        )
                    } else {
                        val binary = piece.entry.binary
                        if (binary != null) {
                            if (piece.entry.key !in this) addBinary(piece.entry.key, binary)
                        } else {
                            addText(piece.entry.key, listOf(piece.entry.text.orEmpty()))
                        }
                    }
                }
            }
        }

        operator fun contains(key: String): Boolean = key.uppercase() in byKey

        private fun addStored(block: RawTagBlock, key: String, item: Item, texts: List<String>) {
            val known = byKey[key.uppercase()]
            if (known != null && known.block !== block && known.values.isNotEmpty() && texts.isNotEmpty()) {
                // Two tags of the file spread one key.
                addText(key, texts.filter { it !in known.values })
                return
            }
            val slot = Slot(key, block, item, texts.toMutableList())
            slots.add(slot)
            if (known == null) byKey[key.uppercase()] = slot
        }

        /** With [replaces], the text takes the place of an item that holds none, because a key can occur once. */
        fun addText(key: String, values: List<String>, replaces: Boolean = false) {
            if (values.isEmpty()) return
            val known = byKey[key.uppercase()]
            if (known != null && (replaces || known.values.isNotEmpty())) {
                known.values.addAll(values)
                known.item = null
                return
            }
            val slot = Slot(key, null, null, values.toMutableList())
            slots.add(slot)
            if (known == null) byKey[key.uppercase()] = slot
        }

        fun addBinary(key: String, value: ByteArray) {
            val slot = Slot(key, null, newItem(key, value, KIND_BINARY), ArrayList())
            slots.add(slot)
            byKey[key.uppercase()] = slot
        }

        fun items(): List<Item> = slots.map { it.item ?: newItem(it.key, joinUtf8(it.values), KIND_TEXT) }
    }

    private fun joinUtf8(values: List<String>): ByteArray {
        val encoded = values.map { it.encodeToByteArray() }
        var size = (encoded.size - 1).coerceAtLeast(0).toLong()
        for (value in encoded) {
            size += value.size
            if (size > Int.MAX_VALUE) {
                throw AudioKodecException("an APE text item is too large for a Kotlin array")
            }
        }
        val out = ByteArray(size.toInt())
        var position = 0
        for (index in encoded.indices) {
            if (index > 0) position++
            encoded[index].copyInto(out, position)
            position += encoded[index].size
        }
        return out
    }

    private fun writePreamble(out: ByteArray, at: Int, size: Int, count: Int, flags: Int) {
        val magic = "APETAGEX"
        for (i in magic.indices) out[at + i] = magic[i].code.toByte()
        writeUInt32Le(out, at + 8, 2000)
        writeUInt32Le(out, at + 12, size)
        writeUInt32Le(out, at + 16, count)
        writeUInt32Le(out, at + 20, flags)
        // The last eight bytes are reserved and must be zero.
    }

    private fun isPreamble(bytes: ByteArray, at: Int): Boolean {
        if (at < 0 || at > bytes.size - FOOTER_SIZE) return false
        val magic = "APETAGEX"
        for (i in magic.indices) {
            if ((bytes[at + i].toInt() and 0xFF) != magic[i].code) return false
        }
        return true
    }

    private fun validGlobalPreamble(
        bytes: ByteArray,
        at: Int,
        flags: Int,
        header: Boolean,
    ): Boolean {
        if (flags and RESERVED_GLOBAL_FLAGS != 0) return false
        // Bit 30 is not checked. The APEv2 description reads it as "has no
        // footer", but Monkey's Audio, which defined the format, sets it on
        // every tag it writes, meaning "has a footer". Either way the header
        // and the footer each state the tag's size, so reading needs neither.
        if ((flags and FLAG_IS_HEADER != 0) != header) return false
        for (index in at + 24 until at + FOOTER_SIZE) {
            if (bytes[index].toInt() != 0) return false
        }
        return true
    }

    private fun validKey(key: String): Boolean {
        if (key.length !in 2..255 || key.any { it.code !in 0x20..0x7E }) return false
        return key.uppercase() !in prohibitedKeys
    }

    private fun readUInt32Le(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xFF) or
            ((bytes[at + 1].toInt() and 0xFF) shl 8) or
            ((bytes[at + 2].toInt() and 0xFF) shl 16) or
            ((bytes[at + 3].toInt() and 0xFF) shl 24)

    private fun writeUInt32Le(out: ByteArray, at: Int, value: Int) {
        out[at] = value.toByte()
        out[at + 1] = (value ushr 8).toByte()
        out[at + 2] = (value ushr 16).toByte()
        out[at + 3] = (value ushr 24).toByte()
    }
}

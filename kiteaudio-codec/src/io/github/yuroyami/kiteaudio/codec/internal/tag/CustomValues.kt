package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.RawTags
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat

/** Named text without a field, whose names are the same in any case. */
internal class CustomValues private constructor(private val values: List<Pair<String, List<String>>>) {

    operator fun get(name: String): List<String> =
        values.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second.orEmpty()

    fun isEmpty(): Boolean = values.isEmpty()

    fun without(name: String): CustomValues = CustomValues(values.filterNot { it.first.equals(name, ignoreCase = true) })

    fun plus(name: String, value: List<String>): CustomValues =
        CustomValues(without(name).values + (name to value.toList()))

    /** Both sets, where a name of [other] takes the place of the same one here. */
    fun plus(other: CustomValues): CustomValues = other.values.fold(this) { all, (name, value) -> all.plus(name, value) }

    fun toList(): List<Pair<String, List<String>>> = values

    fun toMap(): Map<String, List<String>> = values.toMap()

    override fun equals(other: Any?): Boolean = other is CustomValues && values == other.values

    override fun hashCode(): Int = values.hashCode()

    companion object {
        val EMPTY = CustomValues(emptyList())

        private val reserved = setOf("ID3", "TAG", "OGGS", "MP+")
        private val pictures = setOf("METADATA_BLOCK_PICTURE", "COVERART", "COVERARTMIME")

        fun of(raw: RawTags): CustomValues {
            val merged = LinkedHashMap<String, MutableList<String>>()
            val names = HashMap<String, String>()
            val owner = HashMap<String, Int>()
            for (block in raw.blocks.sortedByDescending { it.format.precedence }) for (entry in block.entries) {
                val name = nameOf(block.format, entry) ?: continue
                val key = name.uppercase()
                if (owner.getOrPut(key) { block.format.precedence } != block.format.precedence) continue
                names.getOrPut(key) { name }
                merged.getOrPut(key) { ArrayList() }.add(entry.text!!)
            }
            return CustomValues(merged.map { (key, values) -> names.getValue(key) to values })
        }

        /** The name [entry] stores custom text under, or null when it holds anything else. */
        fun nameOf(format: TagFormat, entry: RawTagEntry): String? {
            if (entry.text.isNullOrEmpty() || entry.binary != null || entry.isUnmodelled || entry.isVorbisVendorHeader) return null
            if (TagMapping.fieldFor(format, entry) != null || TagMapping.numberAndTotalFor(format, entry.key) != null) return null
            val name = when (format) {
                TagFormat.ID3V2_2, TagFormat.ID3V2_3, TagFormat.ID3V2_4 ->
                    if (entry.key == "TXXX" || entry.key == "TXX") entry.description else null
                TagFormat.MP4_ILST -> TagMapping.mp4FreeformName(entry.key)
                TagFormat.VORBIS_COMMENT, TagFormat.MATROSKA -> entry.key.takeIf { it.uppercase() !in pictures }
                TagFormat.APEV1, TagFormat.APEV2 ->
                    entry.key.takeUnless { it.startsWith("Cover Art", ignoreCase = true) || ApeTag.isLocator(entry) }
                else -> null
            }
            return name?.takeIf { it.isNotEmpty() && Loudness.named(it) == null }
        }

        fun requireName(name: String) {
            require(name.length in 2..255 && name.all { it.code in 0x20..0x7D && it != '=' } && name.uppercase() !in reserved) {
                "a custom name is 2 to 255 printable ASCII characters without an equals sign, was '$name'"
            }
            val used = CUSTOM_CARRIERS.any { (format, entry) -> nameOf(format, entry(name)) == null }
            require(!used) { "'$name' is the name of a TagField, a loudness value or a picture" }
        }

        /** The places a custom value can be written to. Each has its own names for the known fields. */
        private val CUSTOM_CARRIERS: List<Pair<TagFormat, (String) -> RawTagEntry>> = listOf(
            TagFormat.ID3V2_4 to { name -> RawTagEntry("TXXX", text = "x", description = name) },
            TagFormat.VORBIS_COMMENT to { name -> RawTagEntry(name, text = "x") },
            TagFormat.APEV2 to { name -> RawTagEntry(name, text = "x") },
            TagFormat.MP4_ILST to { name -> RawTagEntry("----:${TagMapping.MP4_FREEFORM_MEAN}:$name", text = "x") },
        )
    }
}

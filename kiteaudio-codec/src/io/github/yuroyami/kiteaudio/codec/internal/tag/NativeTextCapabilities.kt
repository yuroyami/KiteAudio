package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat

/** Limits of the native text projections that accompany complete ID3 metadata. */
internal object NativeTextCapabilities {
    fun fits(field: TagField, value: String, format: TagFormat, riffCodePage: Int? = null): Boolean =
        (if (format == TagFormat.RIFF_INFO) NativeTextEncoding.fits(value, riffCodePage)
        else NativeTextEncoding.fits(value, null) && value.all { it.code <= 0x7F }) && '\u0000' !in value &&
            (field != TagField.COMMENT || value == value.trim())

    fun losses(tags: TagBundle, format: TagFormat, riffCodePage: Int? = null): List<String> {
        val missing = ArrayList<String>()
        // A value the file has already stays as it is stored there.
        val stored = StoredTags(tags.raw.blocksOf(format))
        for ((field, values) in tags.fields) {
            if (stored.holdsGroup(field, tags) && keepsStoredText(tags, format, riffCodePage)) continue
            val nonEmpty = values.filter { it.isNotEmpty() }
            if (nonEmpty.isEmpty()) continue
            val key = if (format == TagFormat.RIFF_INFO) {
                TagMapping.riffInfoKeyFor(field)
            } else {
                TagMapping.aiffChunkFor(field)
            }
            when {
                field == TagField.TRACK_TOTAL && joinsTotal(tags, format) -> Unit
                key == null -> missing.add(field.name)
                nonEmpty.any { !fits(field, it, format, riffCodePage) } -> missing.add("${field.name} ($key text)")
                format == TagFormat.AIFF_TEXT && key != "ANNO" && nonEmpty.distinct().size > 1 ->
                    missing.add("${field.name} ($key, multiple values)")
            }
        }
        for ((name, _) in tags.customEdits.toList()) missing.add("the custom value $name")
        if (tags.pictures.isNotEmpty()) missing.add("pictures")
        if (tags.chapters.isNotEmpty()) missing.add("chapters")
        if (tags.replayGain != null) missing.add("ReplayGain")
        return missing
    }

    /** Text read with another code page has to be encoded again. */
    private fun keepsStoredText(tags: TagBundle, format: TagFormat, riffCodePage: Int?): Boolean =
        format != TagFormat.RIFF_INFO ||
            tags.raw.blocksOf(format).all { block ->
                block.entries.all { it.isUnreadableItem || it.storedItem?.codePage == riffCodePage }
            }

    /** RIFF INFO has no key for a total, but a file can state it as `3/12`. */
    private fun joinsTotal(tags: TagBundle, format: TagFormat): Boolean =
        format == TagFormat.RIFF_INFO &&
            tags.all(TagField.TRACK_NUMBER).let { numbers -> numbers.isNotEmpty() && numbers.none { '/' in it } } &&
            tags.all(TagField.TRACK_TOTAL).distinct().size == 1 &&
            tags.raw.blocksOf(format).any { block ->
                block.entries.any { TagMapping.numberAndTotalFor(format, it.key) != null && it.text?.contains('/') == true }
            }

    fun requireComplete(tags: TagBundle, format: TagFormat, riffCodePage: Int? = null) {
        val missing = losses(tags, format, riffCodePage)
        if (missing.isNotEmpty()) {
            throw UnsupportedFeatureException(
                "${format.displayName} cannot retain ${missing.joinToString()}",
                "${format.displayName} cannot retain ${missing.joinToString()}. " +
                    "Include ID3v2, or use the default format selection.",
            )
        }
    }
}

package io.github.yuroyami.kiteaudio.codec.internal.flac

import io.github.yuroyami.kiteaudio.codec.AudioSink
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.internal.tag.FlacPicture
import io.github.yuroyami.kiteaudio.codec.internal.tag.VorbisComment
import io.github.yuroyami.kiteaudio.codec.internal.tag.WantedPictures
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions

/**
 * Rewrites the metadata blocks of a FLAC file.
 *
 * The audio frames are copied without being looked at, which is the whole
 * point: a FLAC file that has its title corrected must come out with the same
 * audio, and re-encoding it would be both slow and pointless.
 *
 * The blocks are rebuilt rather than edited in place. Stream information is
 * kept exactly as it was, the comment and picture blocks are replaced with what
 * the caller asked for, seek tables and cue sheets are carried across
 * untouched, and padding is regenerated so the next edit has room again. A
 * picture the caller did not change keeps its stored block, and so does one
 * that could not be read.
 */
internal object FlacTagWriter {

    /** Bytes copied at a time when moving the audio across. */
    private const val COPY_CHUNK = 1 shl 16

    fun write(
        reader: SourceReader,
        tags: TagBundle,
        sink: AudioSink,
        options: DecodeOptions,
        includeTags: Boolean = true,
        audioEnd: Long = reader.size,
        chaptersPreservedElsewhere: Boolean = false,
        padding: Int = TagWriteOptions.DEFAULT.padding,
    ) {
        prepare(reader, tags, options, includeTags, audioEnd, chaptersPreservedElsewhere, padding, true).writeTo(sink)
    }

    /** The new metadata, worked out in full so that a refusal comes before any output. */
    class Prepared internal constructor(
        private val reader: SourceReader,
        private val blocks: List<Pair<Int, ByteArray>>,
        private val audioOffset: Long,
        private val audioEnd: Long,
    ) {
        fun writeTo(sink: AudioSink) {
            sink.write(byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte()))
            for ((index, entry) in blocks.withIndex()) {
                val (type, body) = entry
                val isLast = index == blocks.size - 1
                val header = ByteArray(4)
                header[0] = ((if (isLast) 0x80 else 0) or type).toByte()
                header[1] = (body.size ushr 16).toByte()
                header[2] = (body.size ushr 8).toByte()
                header[3] = body.size.toByte()
                sink.write(header)
                sink.write(body)
            }
            copyAudio(reader, sink, audioOffset, audioEnd)
        }
    }

    fun prepare(
        reader: SourceReader,
        tags: TagBundle,
        options: DecodeOptions,
        includeTags: Boolean,
        audioEnd: Long,
        chaptersPreservedElsewhere: Boolean,
        padding: Int,
        keepsLoudness: Boolean,
    ): Prepared {
        val parsed = FlacMetadata.parse(reader, options)

        // Build the new chain first, so the last-block flag can be set on
        // whichever block ends up last.
        val bodies = ArrayList<Pair<Int, ByteArray>>()

        for (block in parsed.blocks) {
            when (block.type) {
                FlacMetadata.TYPE_STREAMINFO -> {
                    bodies.add(FlacMetadata.TYPE_STREAMINFO to readBody(reader, block))
                }
                // The comment and picture blocks are what this rewrites, and
                // padding is regenerated rather than carried.
                FlacMetadata.TYPE_VORBIS_COMMENT,
                FlacMetadata.TYPE_PICTURE,
                FlacMetadata.TYPE_PADDING,
                -> Unit
                // A seek table, a cue sheet or an application block belongs to
                // somebody else and is carried across as it is.
                else -> bodies.add(block.type to readBody(reader, block))
            }
        }

        if (includeTags) {
            val vendor = parsed.tagBlocks.asSequence()
                .flatMap { it.entries.asSequence() }
                .firstOrNull { it.isVorbisVendorHeader }
            val wanted = WantedPictures(tags)
            val comment = VorbisComment.build(
                tags, vendor?.text ?: VorbisComment.DEFAULT_VENDOR, includePictures = false,
                chaptersPreservedElsewhere = chaptersPreservedElsewhere,
                preservedVendor = vendor?.binary,
                rewrites = true,
                keepsLoudness = keepsLoudness,
                wanted = wanted,
            )
            bodies.add(FlacMetadata.TYPE_VORBIS_COMMENT to checkedBody("Vorbis comment", comment))
            for (body in FlacPicture.blocksFor(tags, wanted)) {
                bodies.add(FlacMetadata.TYPE_PICTURE to checkedBody("picture", body))
            }
        }
        if (padding > 0) {
            bodies.add(FlacMetadata.TYPE_PADDING to ByteArray(minOf(padding, FlacMetadata.MAX_BODY_BYTES)))
        }
        if (audioEnd >= 0 && audioEnd < parsed.audioOffset) {
            throw TruncatedStreamException(
                "the FLAC audio begins after the end of its container",
                parsed.audioOffset,
            )
        }
        return Prepared(reader, bodies, parsed.audioOffset, audioEnd)
    }

    private fun readBody(reader: SourceReader, block: FlacMetadata.BlockLocation): ByteArray {
        reader.seek(block.offset + 4)
        return reader.readBytes(block.bodySize)
    }

    private fun checkedBody(what: String, body: ByteArray): ByteArray {
        if (body.size > FlacMetadata.MAX_BODY_BYTES) {
            throw AudioKodecException(
                "a FLAC $what is ${body.size} bytes; metadata blocks are limited to " +
                    "${FlacMetadata.MAX_BODY_BYTES}",
            )
        }
        return body
    }

    private fun copyAudio(
        reader: SourceReader,
        sink: AudioSink,
        from: Long,
        to: Long,
    ) {
        val buffer = ByteArray(COPY_CHUNK)
        reader.seek(from)
        var left = if (to < 0) Long.MAX_VALUE else to - from
        while (left > 0) {
            val wanted = minOf(left, buffer.size.toLong()).toInt()
            val got = reader.readSome(buffer, 0, wanted)
            if (got <= 0) {
                if (to >= 0) {
                    throw TruncatedStreamException(
                        "the FLAC source ended with $left audio bytes still to copy",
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

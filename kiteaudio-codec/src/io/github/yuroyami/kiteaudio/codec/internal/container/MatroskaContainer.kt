package io.github.yuroyami.kiteaudio.codec.internal.container

import io.github.yuroyami.kiteaudio.codec.AudioContainer
import io.github.yuroyami.kiteaudio.codec.AudioDecoder
import io.github.yuroyami.kiteaudio.codec.AudioInfo
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.UnsupportedFormatException
import io.github.yuroyami.kiteaudio.codec.rethrowUnlessAboutTheFile
import io.github.yuroyami.kiteaudio.codec.internal.PacketCodec
import io.github.yuroyami.kiteaudio.codec.internal.PacketIndex
import io.github.yuroyami.kiteaudio.codec.internal.PacketStreamDecoder
import io.github.yuroyami.kiteaudio.codec.internal.asPacketDamage
import io.github.yuroyami.kiteaudio.codec.internal.io.Inflate
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.tag.RawTagBlock
import io.github.yuroyami.kiteaudio.codec.tag.RawTagEntry
import io.github.yuroyami.kiteaudio.codec.tag.TagChapter
import io.github.yuroyami.kiteaudio.codec.tag.TagFormat

/**
 * What [io.github.yuroyami.kiteaudio.codec.AudioKodec] does with a Matroska or
 * WebM file: reads its structure, names the coding of its first audio track,
 * and decodes it when AudioKodec has the decoder.
 *
 * Matroska times its Blocks in TimestampScale units, a millisecond by
 * default, which cannot place a sample. So the timeline is built from the
 * frames themselves: each is counted from its own header, and the track's
 * CodecDelay trims the start and each Block's DiscardPadding the end of that
 * Block, which is how the format carries Opus's pre-skip and end trim.
 */
internal object MatroskaContainer {

    private class Opened(
        val choice: MatroskaCodecs.Choice,
        val track: MatroskaReader.Track,
        val index: PacketIndex,
        /** The largest frame once its content encoding is undone. */
        val largestRestored: Int,
        val trimStart: Long,
        val playFrames: Long,
        val info: AudioInfo,
        /** Where the file ends early, or null when it does not. */
        val truncatedAt: Long?,
    )

    fun info(reader: SourceReader, options: DecodeOptions): AudioInfo = open(reader, options).info

    fun decoder(reader: SourceReader, options: DecodeOptions): AudioDecoder {
        val opened = open(reader, options)
        val build = opened.choice.decoder ?: throw UnsupportedFormatException(
            AudioContainer.MATROSKA,
            "this Matroska file holds ${opened.choice.name}, which AudioKodec cannot decode yet. Its headers, tags and chapters are readable.",
        )
        if (opened.truncatedAt != null && opened.index.count == 0) {
            throw TruncatedStreamException("a Matroska file ends before its first whole frame", reader.absoluteOffset(opened.truncatedAt))
        }
        val largest = opened.index.largestPacket
        options.checkAllocation(largest.toLong(), "reading a $largest-byte frame")
        val inner = build(opened.largestRestored)
        val codec = if (opened.track.zlib || opened.track.strippedHeader != null) Restoring(inner, opened.track, options) else inner
        return PacketStreamDecoder.of(reader, opened.index, codec, opened.info, opened.trimStart, opened.playFrames, options)
    }

    /** The tag block of the segment and its first audio track, with the segment's title, or none for a file that cannot be read. */
    fun tags(reader: SourceReader, options: DecodeOptions): List<RawTagBlock> {
        val file = try {
            MatroskaReader.read(reader, options, withFrames = false)
        } catch (failure: AudioKodecException) {
            failure.rethrowUnlessAboutTheFile()
            return emptyList()
        }
        val entries = ArrayList<RawTagEntry>()
        if (file.title != null && file.tags.none { it.key.equals("TITLE", ignoreCase = true) }) {
            entries.add(RawTagEntry("TITLE", text = file.title))
        }
        entries.addAll(file.tags)
        if (entries.isEmpty()) return emptyList()
        return listOf(RawTagBlock(TagFormat.MATROSKA, 0, 0, entries))
    }

    /** The chapters of the default edition, or none for a file that cannot be read. */
    fun chapters(reader: SourceReader, options: DecodeOptions): List<TagChapter> = try {
        val file = MatroskaReader.read(reader, options, withFrames = false)
        val chapters = file.chapters.sortedBy { it.startNs }
        val endOfFile = file.durationNs?.toLong()
        chapters.mapIndexed { i, c ->
            val end = c.endNs ?: chapters.getOrNull(i + 1)?.startNs ?: endOfFile ?: c.startNs
            TagChapter(
                id = "chp$i",
                startMillis = c.startNs / 1_000_000,
                endMillis = maxOf(end, c.startNs) / 1_000_000,
                title = c.title,
            )
        }
    } catch (failure: AudioKodecException) {
        failure.rethrowUnlessAboutTheFile()
        emptyList()
    }

    private fun open(reader: SourceReader, options: DecodeOptions): Opened {
        val file = MatroskaReader.read(reader, options, withFrames = true)
        val track = file.audio ?: throw UnsupportedFormatException(AudioContainer.MATROSKA, "this Matroska file has no audio track")
        val walk = reader.sparse()
        val frames = file.frames ?: throw CorruptStreamException("a Matroska file's frames could not be placed")
        // A source of unknown size shows its end only in a frame's bytes.
        var truncatedAt = file.truncatedAt
        var count = frames.count
        val first = if (count == 0) null else try {
            restored(reader, track, frames.offsets[0], frames.sizes[0], options, frames.sizes[0])
        } catch (_: TruncatedStreamException) {
            truncatedAt = frames.offsets[0]
            count = 0
            null
        }
        val choice = MatroskaCodecs.choose(track, reader, options, first)
        val rate = choice.format.sampleRate

        // Count every frame's samples from its own header.
        // The index is 20 bytes a frame, and 12 more when Blocks discard padding.
        options.checkAllocation((count + 1L) * if (frames.paddings == null) 20 else 32, "the index of a Matroska file")
        var starts = LongArray(count + 1)
        var paddings: IntArray? = null
        val counter = choice.counter?.invoke()
        var total = 0L
        var largestRestored = 0
        for (i in 0 until count) {
            starts[i] = total
            val samples = if (counter == null) {
                0
            } else {
                var head = EMPTY
                val size = try {
                    when {
                        track.zlib && choice.countsBySize -> inflatedSize(walk, frames.offsets[i], frames.sizes[i], options)
                        track.zlib -> {
                            // The whole size stays unknown, which only an empty frame needs to say.
                            head = inflatedHead(walk, frames.offsets[i], frames.sizes[i], options, maxOf(choice.headerBytes, 1))
                            if (head.isEmpty()) 0 else -1
                        }
                        else -> {
                            if (choice.headerBytes > 0) head = restored(walk, track, frames.offsets[i], frames.sizes[i], options, choice.headerBytes)
                            frames.sizes[i] + (track.strippedHeader?.size ?: 0)
                        }
                    }
                } catch (_: TruncatedStreamException) {
                    truncatedAt = frames.offsets[i]
                    count = i
                    break
                }
                if (size > largestRestored) largestRestored = size
                try {
                    counter.samples(head, head.size, size)
                } catch (failure: AudioKodecException) {
                    val damage = failure.asPacketDamage() ?: throw failure
                    if (!options.tolerant || i == 0) throw damage.movedTo(reader.absoluteOffset(frames.offsets[i]))
                    count = i
                    break
                }
            }
            // What the last Block discards is trimmed off the whole below.
            val padding = if (i < frames.count - 1) framesOf(frames.paddings?.get(i) ?: 0L, rate).coerceAtMost(samples.toLong()).toInt() else 0
            if (padding > 0) (paddings ?: IntArray(frames.count).also { paddings = it })[i] = padding
            total += samples - padding
        }
        starts[count] = total
        if (count < frames.count) starts = starts.copyOf(count + 1)
        val index = PacketIndex(
            if (count < frames.count) frames.offsets.copyOf(count) else frames.offsets,
            if (count < frames.count) frames.sizes.copyOf(count) else frames.sizes,
            starts, paddings,
            truncatedAt?.let(reader::absoluteOffset),
        )

        val trimStart = framesOf(track.codecDelay, rate).coerceIn(0L, total)
        val endTrim = framesOf(if (count == frames.count && count > 0) frames.paddings?.get(count - 1) ?: 0L else 0L, rate).coerceIn(0L, total - trimStart)
        val playFrames: Long? = if (counter == null) {
            // Without a decoder the frames cannot be counted; the segment's stated duration, if any, is the length.
            file.durationNs?.let { it * rate / 1e9 }?.takeIf { it < Long.MAX_VALUE.toDouble() }?.toLong()
        } else {
            total - trimStart - endTrim
        }
        val audioBytes = frames.sizes.fold(0L) { sum, s -> sum + s }
        val bitrate = if (playFrames != null && playFrames > 0) (audioBytes * 8.0 * rate / playFrames).coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt() else null
        val info = AudioInfo(
            container = AudioContainer.MATROSKA,
            codec = choice.codec,
            format = choice.format,
            durationFrames = playFrames,
            bitDepth = choice.bitDepth,
            bitrate = bitrate,
            isVariableBitrate = frames.count > 1 && frames.sizes.any { it != frames.sizes[0] },
            dataOffset = reader.absoluteOffset(frames.offsets.firstOrNull() ?: 0L),
            dataSize = audioBytes,
        )
        if (counter == null) largestRestored = frames.sizes.maxOrNull() ?: 0
        return Opened(choice, track, index, largestRestored, trimStart, playFrames ?: 0L, info, truncatedAt)
    }

    private val EMPTY = ByteArray(0)

    private fun framesOf(nanoseconds: Long, rate: Int): Long = kotlin.math.round(nanoseconds.toDouble() * rate / 1e9).toLong()

    /** The first [limit] bytes of a frame as the codec sees it, with its content encoding undone. */
    private fun restored(reader: SourceReader, track: MatroskaReader.Track, offset: Long, size: Int, options: DecodeOptions, limit: Int): ByteArray {
        val read = if (track.zlib) size else minOf(size, limit)
        options.checkAllocation(read.toLong(), "reading a Matroska frame")
        reader.seek(offset)
        val bytes = reader.readBytes(read)
        return restore(bytes, bytes.size, track, options)
    }

    /** A frame holds a fraction of a second, so it stays far below this many bytes whatever the options allow. */
    private const val MAX_INFLATED_BYTES = 8L shl 20

    private fun inflatedLimit(options: DecodeOptions): Int = minOf(options.maxAllocationBytes, MAX_INFLATED_BYTES).toInt()

    /** The size of a compressed frame once inflated, which is counted without keeping its bytes. */
    private fun inflatedSize(reader: SourceReader, offset: Long, size: Int, options: DecodeOptions): Int {
        options.checkAllocation(size.toLong(), "reading a Matroska frame")
        reader.seek(offset)
        return Inflate.zlibSize(reader.readBytes(size), 0, size, inflatedLimit(options))
    }

    /** The first [wanted] bytes of a compressed frame, read from as little of it as that takes. */
    private fun inflatedHead(reader: SourceReader, offset: Long, size: Int, options: DecodeOptions, wanted: Int): ByteArray {
        options.checkAllocation(size.toLong(), "reading a Matroska frame")
        if (size > COMPRESSED_HEAD) {
            reader.seek(offset)
            val part = reader.readBytes(COMPRESSED_HEAD)
            try {
                return Inflate.zlibHead(part, 0, part.size, wanted)
            } catch (_: CorruptStreamException) {
                // The first bytes can take more input than this, so the whole frame decides.
            }
        }
        reader.seek(offset)
        return Inflate.zlibHead(reader.readBytes(size), 0, size, wanted)
    }

    /** Enough of a compressed frame for a block's code tables and its first bytes. */
    private const val COMPRESSED_HEAD = 512

    private fun restore(bytes: ByteArray, length: Int, track: MatroskaReader.Track, options: DecodeOptions): ByteArray {
        if (track.zlib) {
            return Inflate.zlib(bytes, 0, length, inflatedLimit(options))
        }
        val prefix = track.strippedHeader ?: return if (length == bytes.size) bytes else bytes.copyOf(length)
        return prefix + bytes.copyOf(length)
    }

    /** Undoes a track's content encoding before the codec sees each frame. */
    private class Restoring(
        private val inner: PacketCodec,
        private val track: MatroskaReader.Track,
        private val options: DecodeOptions,
    ) : PacketCodec by inner {
        override fun decode(packet: ByteArray, length: Int, out: FloatArray): Int {
            val restored = restore(packet, length, track, options)
            return inner.decode(restored, restored.size, out)
        }

        override fun decodeInt(packet: ByteArray, length: Int, out: IntArray): Int {
            val restored = restore(packet, length, track, options)
            return inner.decodeInt(restored, restored.size, out)
        }
    }
}

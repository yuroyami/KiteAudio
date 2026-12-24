package io.github.yuroyami.kiteaudio.codec.internal.mpeg

import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.internal.bits.BitReaderMsb
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.internal.tag.Id3v2Reader

/**
 * Finds the frames in an MPEG audio file and works out its shape.
 *
 * There is no header to read. The audio begins wherever the first frame is,
 * which is after any tag block in front of it, and it ends wherever the last
 * one does. How long the file is depends on what an encoder chose to write:
 * a constant bitrate file can be measured with a division, a variable bitrate
 * one usually carries a frame count in its first frame, and one that carries
 * neither has to be counted frame by frame.
 *
 * A false sync word turns up in ordinary audio data every couple of kilobytes,
 * so a candidate is only accepted when the frame it describes is followed by
 * another frame that agrees with it. That test is what stops a decoder starting
 * halfway through a frame and playing noise.
 */
internal class MpegStream(
    /** Byte offset of the first audio frame. */
    val audioOffset: Long,
    /** Byte offset just past the last audio frame, or the file size. */
    val audioEnd: Long,
    val first: MpegFrameHeader,
    val vbr: MpegVbrHeader?,
    /** Byte offset of the frame that held the VBR header, or -1. */
    val vbrFrameOffset: Long,
    /** Frames of audio the file holds, not counting the VBR header frame. */
    val frameCount: Long,
    /** Samples the file decodes to, after gapless trimming. */
    val durationFrames: Long?,
    /** Samples to drop from the front, which is the encoder's own padding. */
    val startTrim: Int,
    /** True when every frame has the same bitrate. */
    val isConstantBitrate: Boolean,
    val averageBitrateKbps: Int,
) {

    /** Bytes of audio, excluding the VBR header frame. */
    val audioBytes: Long get() = audioEnd - audioOffset

    companion object {

        /** How far into a file to look for the first frame. */
        private const val SEARCH_BYTES = 512 * 1024

        /** How many following frames have to agree before a sync is believed. */
        private const val CONFIRMATIONS = 3

        /** How many more frames have to follow a free-format one that does not start the stream, unless the stream ends. */
        private const val BURIED_CONFIRMATIONS = 32

        /** The bitrates a free-format frame that does not start the stream may imply. LAME writes up to 640. */
        private const val MIN_FREE_KBPS = 8
        private const val MAX_FREE_KBPS = 640

        /** The header bits that stay as they are through a recording: all but padding, private and mode extension, and in ordinary formats the bitrate. */
        private const val FIXED_BITS = 0xFFFFFCCF.toInt()
        private const val BITRATE_BITS = 0xF000
        private const val RESERVED_EMPHASIS = 2

        private const val LOWEST_BANDS = 4

        /** What one search may read to measure free-format frames that do not start the stream. */
        private const val FREE_SEARCH_BYTES = 4L * 1024 * 1024

        /** What following one frame header counts for in that. */
        private const val HEADER_COST = 64

        /** What is [left] of a bounded search. */
        private class Budget(var left: Long)

        /** Pairs of coded lines in a granule of 576. */
        private const val MAX_BIG_VALUES = 288

        /** Maximum damaged gap crossed while counting an unindexed stream. */
        private const val RESYNC_BYTES = 64 * 1024

        fun parse(reader: SourceReader, options: DecodeOptions): MpegStream {
            val size = reader.size
            val start = skipLeadingTags(reader)
            val declaredEnd = if (size < 0) Long.MAX_VALUE else trailingTagStart(reader, size)

            val found = findFirstFrame(reader, start, declaredEnd)
                ?: throw CorruptStreamException(
                    if (startsWithFreeFormat(reader, start)) {
                        "free-format MPEG frame spacing cannot be confirmed from following headers"
                    } else {
                        "no MPEG audio frame was found in the first " +
                            "${SEARCH_BYTES / 1024} kilobytes of this file"
                    },
                    start,
                )

            options.checkStreamShape(found.header.sampleRate, found.header.channels, found.offset)

            // The first frame may be a silent one holding the file's own
            // bookkeeping. If it is, it is not audio and the audio starts after
            // it, but its numbers describe everything that follows.
            options.checkAllocation(found.header.frameBytes.toLong(), "reading the first MPEG frame")
            val frameBytes = ByteArray(found.header.frameBytes)
            reader.seek(found.offset)
            reader.readFully(frameBytes)
            val vbr = MpegVbrHeader.parse(frameBytes, found.header)

            val audioOffset = if (vbr != null) {
                if (found.offset > Long.MAX_VALUE - found.header.frameBytes) {
                    throw CorruptStreamException("the first MPEG frame end overflows 64 bits", found.offset)
                }
                found.offset + found.header.frameBytes
            } else {
                found.offset
            }
            val header = if (vbr != null) {
                findFirstFrame(reader, audioOffset, declaredEnd, found.header)?.header ?: found.header
            } else {
                found.header
            }

            val samplesPerFrame = header.samplesPerFrame.toLong()
            // A Xing or VBRI header may leave its frame count out, and then
            // only walking the frames can say how long the stream is.
            val countedByHeader = vbr != null && vbr.frameCount > 0
            val scan = if (!countedByHeader || size < 0 || header.isFreeFormat) {
                scanFrames(reader, audioOffset, declaredEnd, header)
            } else {
                null
            }

            val frames: Long
            val constant: Boolean
            when {
                countedByHeader && !header.isFreeFormat -> {
                    frames = vbr.frameCount.toLong()
                    constant = vbr.isConstantBitrate
                }
                else -> {
                    // Padding changes a frame's byte length even in a CBR file,
                    // and a VBR stream is not required to carry Xing or VBRI.
                    // Dividing by the first frame therefore gives neither a
                    // reliable duration nor a reliable CBR test. Walk the frame
                    // headers instead; this reads four bytes per frame and does
                    // not decode the payload.
                    val measured = scan
                        ?: throw CorruptStreamException("the MPEG stream length could not be measured", audioOffset)
                    frames = measured.count
                    constant = measured.constantBitrate
                }
            }

            val end = scan?.endOffset ?: declaredEnd
            val audioBytes = (end - audioOffset).coerceAtLeast(0L)
            val rawSamples = if (frames > Long.MAX_VALUE / samplesPerFrame) {
                throw CorruptStreamException("the MPEG frame count overflows its sample duration")
            } else {
                frames * samplesPerFrame
            }
            var trim = 0
            var duration: Long? = if (rawSamples > 0) rawSamples else null
            if (vbr != null && vbr.hasGaplessInfo) {
                // The encoder's own delay and padding are what make one track
                // follow another with no click. The decoder adds a delay of its
                // own on top, so the first real sample arrives later by that
                // much as well.
                trim = vbr.encoderDelay + MpegVbrHeader.DECODER_DELAY
                // The decoder's delay does not shorten the audio, it moves it:
                // what it pushes off the front reappears inside the encoder's
                // padding at the back. Subtracting it twice is a mistake that
                // costs exactly 529 samples off the end of every file.
                val trimmed = (rawSamples - vbr.encoderDelay - vbr.encoderPadding)
                    .coerceAtMost(rawSamples - trim)
                duration = if (trimmed > 0) trimmed else null
            }

            val bitrate = if (header.isFreeFormat) header.bitrateKbps else if (duration != null && duration > 0) {
                val seconds = duration.toDouble() / header.sampleRate
                if (seconds > 0) {
                    (audioBytes.toDouble() * 8.0 / seconds / 1000.0)
                        .coerceAtMost(Int.MAX_VALUE.toDouble())
                        .toInt()
                } else {
                    header.bitrateKbps
                }
            } else {
                header.bitrateKbps
            }

            return MpegStream(
                audioOffset = audioOffset,
                audioEnd = end,
                first = header,
                vbr = vbr,
                vbrFrameOffset = if (vbr != null) found.offset else -1L,
                frameCount = frames,
                durationFrames = duration,
                startTrim = trim,
                isConstantBitrate = constant,
                averageBitrateKbps = bitrate,
            )
        }

        class Found(val offset: Long, val header: MpegFrameHeader)

        private class FrameScan(
            val count: Long,
            val constantBitrate: Boolean,
            val endOffset: Long,
        )

        /**
         * Counts complete frames and observes their bitrates.
         *
         * A few bytes of junk between otherwise valid frames are tolerated in
         * the same way the decoder resynchronises. A candidate found while
         * resynchronising still has to be confirmed, so a sync-shaped word in a
         * frame payload is not counted as audio.
         */
        private fun scanFrames(
            reader: SourceReader,
            from: Long,
            to: Long,
            shape: MpegFrameHeader,
        ): FrameScan {
            val bytes = ByteArray(4)
            var at = from
            var count = 0L
            var bitrate = -1
            var constant = true
            var resynchronising = false
            var skipped = 0
            var lastFrameEnd = from

            while (at <= to && to - at >= 4) {
                reader.seek(at)
                val got = reader.readSome(bytes, 0, bytes.size)
                // A partial header cannot identify another audio frame.
                if (got < bytes.size || isTrailingTag(reader, at, bytes)) break
                val tagEnd = try {
                    embeddedTagEnd(reader, at, bytes, to)
                } catch (failure: TruncatedStreamException) {
                    if (!reader.options.tolerant || count == 0L) throw failure
                    break
                }
                if (tagEnd != null) {
                    at = tagEnd
                    resynchronising = true
                    continue
                }
                if (bytes.all { it == 0.toByte() }) {
                    if (shape.isFreeFormat && count > 0 && !zeroPaddingToEnd(reader, at, to)) {
                        if (!reader.options.tolerant) throw CorruptStreamException("a free-format MPEG frame changes its measured spacing", at)
                        break
                    }
                    // Padding can be longer than the damaged-gap search limit.
                    // Keep confirming any frame found on its far side.
                    at += bytes.size
                    resynchronising = true
                    continue
                }
                val header = MpegFrameHeader.parse(bytes, 0, shape.freeFormatFrameBytes)
                val accepted = header != null &&
                    header.matches(shape) &&
                    (!resynchronising || confirms(reader, at, header, to))
                if (!accepted) {
                    if (shape.isFreeFormat && !resynchronising && count > 0L) {
                        if (!reader.options.tolerant) {
                            throw CorruptStreamException("a free-format MPEG frame changes its measured spacing", at)
                        }
                        break
                    }
                    at++
                    resynchronising = true
                    skipped++
                    if (skipped > RESYNC_BYTES) {
                        if (!reader.options.tolerant) {
                            throw CorruptStreamException(
                                "no MPEG audio frame was found in $RESYNC_BYTES bytes",
                                at,
                            )
                        }
                        break
                    }
                    continue
                }

                if (header.frameBytes.toLong() > to - at ||
                    !framePayloadExists(reader, at, header.frameBytes)
                ) {
                    if (!reader.options.tolerant) {
                        throw TruncatedStreamException(
                            "the final MPEG frame declares ${header.frameBytes} bytes but ends early",
                            at,
                        )
                    }
                    break
                }
                if (bitrate < 0) {
                    bitrate = header.bitrateKbps
                } else if (header.bitrateKbps != bitrate) {
                    constant = false
                }
                count++
                if (at > Long.MAX_VALUE - header.frameBytes) break
                at += header.frameBytes
                lastFrameEnd = at
                resynchronising = false
                skipped = 0
            }
            return FrameScan(count, constant, lastFrameEnd)
        }

        /** True when [reader], whose first bytes name no format, holds MPEG frames behind something else. */
        fun holdsFrames(reader: SourceReader): Boolean =
            findFirstFrame(reader, 0, if (reader.size < 0) Long.MAX_VALUE else reader.size) != null

        private fun startsWithFreeFormat(reader: SourceReader, at: Long): Boolean {
            val bytes = ByteArray(4)
            reader.seek(at)
            return reader.readSome(bytes, 0, bytes.size) == bytes.size && MpegFrameHeader.isFreeFormat(bytes, 0)
        }

        /**
         * Finds the first frame at or after [from] whose successors agree.
         *
         * A frame is believed when the bytes at its stated length are another
         * frame of the same shape, three times over or until the file ends.
         * Away from [from] nothing else says that this is audio, so without a
         * [shape] to match, the frames there also need what [confirmsBuried]
         * asks.
         */
        fun findFirstFrame(reader: SourceReader, from: Long, to: Long, shape: MpegFrameHeader? = null): Found? {
            val window = ByteArray(64 * 1024)
            var at = from
            var scanned = 0L
            val budget = Budget(FREE_SEARCH_BYTES)

            while (at < to && scanned < SEARCH_BYTES) {
                reader.seek(at)
                val got = reader.readSome(window, 0, window.size)
                if (got < 4) break
                var index = 0
                while (index <= got - 4) {
                    if (at > Long.MAX_VALUE - index) return null
                    val offset = at + index
                    var header = MpegFrameHeader.parse(window, index, shape?.freeFormatFrameBytes ?: 0)
                    if (header == null) {
                        if (shape == null && MpegFrameHeader.isFreeFormat(window, index)) {
                            if (offset != from) {
                                measureBuriedFreeFrame(reader, offset, window, index, to, budget)?.let { return Found(offset, it) }
                            } else {
                                header = measureFreeFrame(reader, offset, window, index, to)
                            }
                        }
                        if (header == null) { index++; continue }
                    }
                    val believed = when {
                        shape != null -> header.matches(shape) && confirms(reader, offset, header, to)
                        offset != from -> confirmsBuried(reader, offset, header, word(window, index), to, null)
                        else -> confirms(reader, offset, header, to)
                    }
                    if (believed) return Found(offset, header)
                    index++
                }
                scanned += got
                // Overlap by three bytes so a header split across two reads is
                // still found.
                val advance = (got - 3).coerceAtLeast(1)
                if (at > Long.MAX_VALUE - advance) break
                at += advance
            }

            return null
        }

        /** Measure the unpadded slot count, then reject sync-shaped words in the payload. */
        private fun measureFreeFrame(reader: SourceReader, offset: Long, bytes: ByteArray, index: Int, to: Long): MpegFrameHeader? {
            val template = MpegFrameHeader.parse(bytes, index, 4) ?: return null
            val minimum = 4 + (if (template.hasCrc) 2 else 0) + template.sideInfoBytes
            val limit = minOf(SEARCH_BYTES.toLong(), to - offset - 4)
            if (limit < minimum) return null
            val window = ByteArray(64 * 1024)
            val prefix = ByteArray(4)
            var distance = minimum.toLong()
            while (distance <= limit) {
                reader.seek(offset + distance)
                val wanted = minOf(window.size.toLong(), limit - distance + 4).toInt()
                val got = reader.readSome(window, 0, wanted)
                if (got < 4) return null
                for (at in 0..got - 4) {
                    // Embedded ID3 is outside the codec frame. Trying its
                    // start as a boundary keeps its bytes out of the measured
                    // size and out of the Layer III reservoir.
                    if (matches(window, at, "ID3")) {
                        window.copyInto(prefix, 0, at, at + 4)
                        val tagEnd = try {
                            embeddedTagEnd(reader, offset + distance + at, prefix, to)
                        } catch (_: TruncatedStreamException) { null }
                        if (tagEnd != null) {
                            val base = (distance + at - template.paddingBytes).toInt()
                            if (base >= minimum && (template.layer != 1 || base % 4 == 0)) {
                                val measured = MpegFrameHeader.parse(bytes, index, base) ?: continue
                                if (confirms(reader, offset, measured, to)) return measured
                            }
                        }
                    }
                    if (!MpegFrameHeader.isFreeFormat(window, at)) continue
                    val following = MpegFrameHeader.parse(window, at, 4) ?: continue
                    if (!following.matches(template)) continue
                    val base = (distance + at - template.paddingBytes).toInt()
                    if (base < minimum || template.layer == 1 && base % 4 != 0) continue
                    val measured = MpegFrameHeader.parse(bytes, index, base) ?: continue
                    if (confirms(reader, offset, measured, to)) return measured
                }
                distance += got - 3
            }
            return null
        }

        /**
         * Measures a free-format frame that does not start the stream.
         *
         * Two sync-shaped words at an equal distance are what any table of
         * fixed-size records in a binary file holds. So the distance has to be
         * one that a bitrate can explain, and the frames need what
         * [confirmsBuried] asks.
         *
         * Data that repeats a sync-shaped word every few bytes makes every
         * position a candidate and every distance a match, so the whole
         * search shares one [budget].
         */
        private fun measureBuriedFreeFrame(reader: SourceReader, offset: Long, bytes: ByteArray, index: Int, to: Long, budget: Budget): MpegFrameHeader? {
            if (budget.left <= 0) return null
            val first = MpegFrameHeader.parse(bytes, index, 4) ?: return null
            if (first.emphasis == RESERVED_EMPHASIS) return null
            val slot = first.paddingSlot
            // One kilobit a second is this many bytes a frame.
            val perKilobit = first.samplesPerFrame * 125.0 / first.sampleRate
            val longest = (MAX_FREE_KBPS * perKilobit).toInt() + slot
            val window = ByteArray(longest + slot + 4)
            reader.seek(offset)
            val got = reader.readSome(window, 0, minOf(window.size.toLong(), to - offset).toInt())
            budget.left -= got
            // What the frame itself describes does not depend on the distance.
            val fields = leastFrameBytes(window, got, first) ?: return null
            val shortest = maxOf(fields, (MIN_FREE_KBPS * perKilobit).toInt() + first.paddingBytes)
            val word = word(window, 0)
            for (distance in shortest..got - 4) {
                if (word(window, distance) and FIXED_BITS != word and FIXED_BITS) continue
                val base = distance - first.paddingBytes
                if (first.layer == 1 && base % 4 != 0) continue
                val measured = MpegFrameHeader.parse(bytes, index, base) ?: continue
                if (budget.left <= 0) return null
                if (confirmsBuried(reader, offset, measured, word, to, budget)) return measured
            }
            return null
        }

        /**
         * True when the frames from [offset], whose header is [word], hold up
         * without a known start to vouch for them: the headers that follow
         * differ only where the frames of one recording do, and every frame
         * is as large as [leastFrameBytes] asks. Free format, whose length was measured and not
         * read, takes a longer run and wants more in it than silence or the
         * same frame again and again.
         */
        private fun confirmsBuried(reader: SourceReader, offset: Long, header: MpegFrameHeader, word: Int, to: Long, budget: Budget?): Boolean {
            // MPEG-2.5 was only ever an extension of Layer III.
            if (header.version == 25 && header.layer != 3) return false
            val free = header.isFreeFormat
            val fixed = if (free) FIXED_BITS else FIXED_BITS and BITRATE_BITS.inv()
            val wanted = if (free) BURIED_CONFIRMATIONS else CONFIRMATIONS
            // The stream may end sooner, but only right behind a complete frame.
            val enough = if (free) CONFIRMATIONS - 1 else 1
            val offsets = ArrayList<Long>(wanted + 1)
            val headers = ArrayList<MpegFrameHeader>(wanted + 1)
            val probe = ByteArray(4)
            var at = offset
            var current = header
            walk@ while (true) {
                if (current.frameBytes.toLong() > to - at || !framePayloadExists(reader, at, current.frameBytes)) return false
                offsets.add(at)
                headers.add(current)
                budget?.let { it.left -= HEADER_COST }
                if (offsets.size > wanted) break
                at += current.frameBytes
                while (true) {
                    reader.seek(at)
                    val got = reader.readSome(probe, 0, minOf(4L, to - at).toInt())
                    val ended = got == 0 || got == 4 &&
                        (isTrailingTag(reader, at, probe) || word(probe, 0) == 0 && zeroPaddingToEnd(reader, at, to))
                    if (ended) {
                        if (offsets.size <= enough) return false
                        break@walk
                    }
                    if (got < 4) return false
                    at = try {
                        embeddedTagEnd(reader, at, probe, to)
                    } catch (_: TruncatedStreamException) {
                        return false
                    } ?: break
                }
                if (word(probe, 0) and fixed != word and fixed) return false
                current = MpegFrameHeader.parse(probe, 0, header.freeFormatFrameBytes) ?: return false
            }

            var audible = false
            var changes = false
            var previous: ByteArray? = null
            for ((i, frameHeader) in headers.withIndex()) {
                val frame = ByteArray(frameHeader.frameBytes)
                reader.seek(offsets[i])
                budget?.let { it.left -= frame.size }
                if (reader.readSome(frame, 0, frame.size) < frame.size) return false
                if ((leastFrameBytes(frame, frame.size, frameHeader) ?: return false) > frame.size) return false
                val coded = (4 until frame.size).any { frame[it] != 0.toByte() }
                // Without bits for the lowest bands, where sound has its
                // energy, what follows is no sound.
                if (free && coded && frameHeader.layer != 3 && !allocates(frame, frameHeader)) return false
                audible = audible || coded
                changes = changes || previous != null && !previous.contentEquals(frame)
                previous = frame
            }
            return !free || audible && changes
        }

        private fun word(bytes: ByteArray, at: Int): Int =
            ((bytes[at].toInt() and 0xFF) shl 24) or ((bytes[at + 1].toInt() and 0xFF) shl 16) or
                ((bytes[at + 2].toInt() and 0xFF) shl 8) or (bytes[at + 3].toInt() and 0xFF)

        /** True when any of the lowest bands of a Layer I or II [frame] gets bits. */
        private fun allocates(frame: ByteArray, header: MpegFrameHeader): Boolean {
            val from = 4 + if (header.hasCrc) 2 else 0
            val table = if (header.layer == 2) Layer12Tables.tableFor(header) else null
            val bands = table?.sblimit ?: 32
            val bound = Layer12Tables.boundOf(header, bands)
            val bits = BitReaderMsb(frame, from, header.frameBytes - from)
            for (band in 0 until minOf(bands, LOWEST_BANDS)) {
                val width = table?.let { it.nbal[band] } ?: 4
                if (width == 0) continue
                repeat(if (band < bound) header.channels else 1) { if (bits.readBits(width) != 0) return true }
            }
            return false
        }

        /**
         * The fewest bytes a frame can have that starts with the first [size]
         * bytes of [frame], by its own side information or bit allocation, or
         * null when those hold what no encoder writes.
         */
        private fun leastFrameBytes(frame: ByteArray, size: Int, header: MpegFrameHeader): Int? {
            val at = 4 + if (header.hasCrc) 2 else 0
            if (size < at + header.sideInfoBytes) return null
            if (header.layer != 3) {
                val bits = BitReaderMsb(frame, at, size - at)
                val needed = try {
                    if (header.layer == 1) layerOneBits(bits, header) else layerTwoBits(bits, header)
                } catch (_: AudioKodecException) {
                    null
                } ?: return null
                return at + (needed + 7) / 8
            }
            val side = Mp3SideInfo.parse(frame, at, header)
            var bits = 0
            for (granule in side.granules) for (channel in granule) {
                if (channel.bigValues > MAX_BIG_VALUES || channel.windowSwitching && channel.blockType == 0) return null
                bits += channel.part2And3Length
            }
            return at + header.sideInfoBytes + ((bits + 7) / 8 - side.mainDataBegin).coerceAtLeast(0)
        }

        /** Bits of a Layer I frame's allocation, scalefactors and samples, or null for the allocation fifteen, which is none. */
        private fun layerOneBits(bits: BitReaderMsb, header: MpegFrameHeader): Int? {
            val bound = Layer12Tables.boundOf(header, 32)
            var total = 0
            for (band in 0 until 32) {
                val shared = band >= bound
                repeat(if (shared) 1 else header.channels) {
                    val width = Layer12Tables.layer1Width(bits.readBits(4))
                    if (width < 0) return null
                    total += 4
                    if (width > 0) total += 12 * width + 6 * if (shared) header.channels else 1
                }
            }
            return total
        }

        /** Bits of a Layer II frame's allocation, scalefactors and samples. */
        private fun layerTwoBits(bits: BitReaderMsb, header: MpegFrameHeader): Int {
            val table = Layer12Tables.tableFor(header)
            val bound = Layer12Tables.boundOf(header, table.sblimit)
            var total = 0
            var selections = 0
            for (band in 0 until table.sblimit) {
                val width = table.nbal[band]
                if (width == 0) continue
                val shared = band >= bound
                repeat(if (shared) 1 else header.channels) {
                    val count = table.levels[band][bits.readBits(width)]
                    total += width
                    if (count != 0) {
                        selections += if (shared) header.channels else 1
                        total += 12 * if (Layer12Tables.isGrouped(count)) Layer12Tables.codeBits(count) else 3 * Layer12Tables.widthOf(count)
                    }
                }
            }
            repeat(selections) {
                // Three scalefactors, two, one, two.
                total += 2 + when (bits.readBits(2)) { 0 -> 18; 2 -> 6; else -> 12 }
            }
            return total
        }

        /** True when the frames after [offset] line up with [header]. */
        private fun confirms(
            reader: SourceReader,
            offset: Long,
            header: MpegFrameHeader,
            to: Long,
        ): Boolean {
            val probe = ByteArray(4)
            var at = offset
            var current = header
            // Two equal intervals identify free-format size. Later damaged
            // boundaries belong to the full walk, rather than making a larger
            // multiple of the real size look like another possible answer.
            val confirmations = if (header.isFreeFormat) CONFIRMATIONS - 1 else CONFIRMATIONS
            for (i in 0 until confirmations) {
                if (at > to || current.frameBytes.toLong() > to - at) return false
                if (!framePayloadExists(reader, at, current.frameBytes)) return false
                var next = at + current.frameBytes
                // Running off the end is not a failure. A file whose last frame
                // is its first is short, not wrong.
                if (next > to || to - next < 4) return true
                while (true) {
                    reader.seek(next)
                    if (reader.readSome(probe, 0, 4) < 4) return true
                    if (isTrailingTag(reader, next, probe)) return true
                    val tagEnd = try {
                        embeddedTagEnd(reader, next, probe, to)
                    } catch (failure: TruncatedStreamException) {
                        if (!reader.options.tolerant) throw failure
                        return true
                    } ?: break
                    next = tagEnd
                    if (next > to || to - next < 4) return true
                }
                if (probe.all { it == 0.toByte() } && zeroPaddingToEnd(reader, next, to)) return true
                val following = MpegFrameHeader.parse(probe, 0, header.freeFormatFrameBytes) ?: return false
                if (!following.matches(current)) return false
                at = next
                current = following
            }
            return true
        }

        /** Skip recognised metadata by size, without allocating or searching its body. */
        fun embeddedTagEnd(reader: SourceReader, at: Long, prefix: ByteArray, to: Long): Long? {
            if (!matches(prefix, 0, "ID3")) return null
            val header = ByteArray(Id3v2Reader.HEADER_SIZE)
            reader.seek(at)
            if (reader.readSome(header, 0, header.size) < header.size) return null
            val size = Id3v2Reader.blockSizeAt(header, 0)
            if (size < 0) return null
            if (at > to || size.toLong() > to - at || !framePayloadExists(reader, at, size)) {
                throw TruncatedStreamException("an embedded ID3v2 block declares $size bytes past end of input", at)
            }
            return at + size
        }

        /** Trailer signatures recognised at an expected frame boundary, even without a source size. */
        fun isTrailingTag(reader: SourceReader, at: Long, header: ByteArray): Boolean {
            if (matches(header, 0, "TAG")) return true // ID3v1 and enhanced ID3v1.
            if (!matches(header, 0, "LYRI")) return false
            val marker = ByteArray(11)
            reader.seek(at)
            return reader.readSome(marker, 0, marker.size) == marker.size && matches(marker, 0, "LYRICSBEGIN")
        }

        /** Confirm a lone frame followed by padding without accepting a false sync before later audio. */
        private fun zeroPaddingToEnd(reader: SourceReader, from: Long, to: Long): Boolean {
            val bytes = ByteArray(4_096)
            var at = from
            while (at < to) {
                reader.seek(at)
                val want = minOf(bytes.size.toLong(), to - at).toInt()
                val got = reader.readSome(bytes, 0, want)
                for (index in 0 until got) if (bytes[index] != 0.toByte()) return false
                if (got < want) return true
                at += got
            }
            return true
        }

        /**
         * Checks the byte at the declared end of a frame when the source cannot
         * state its size. Seeing a four-byte header is not enough to accept a
         * final frame whose payload was cut off.
         */
        internal fun framePayloadExists(reader: SourceReader, at: Long, frameBytes: Int): Boolean {
            if (reader.size >= 0) return true
            if (frameBytes <= 0 || at > Long.MAX_VALUE - frameBytes) return false
            reader.seek(at + frameBytes - 1L)
            return reader.readByteOrEof() >= 0
        }

        /**
         * Where the audio can start, which is after any tag block in front.
         *
         * ID3v2 states its own length, and several may be stacked. Anything
         * else in front is left to the frame search to skip over.
         */
        internal fun skipLeadingTags(reader: SourceReader): Long {
            val header = ByteArray(10)
            var at = 0L
            while (true) {
                reader.seek(at)
                if (reader.readSome(header, 0, 10) < 10) return at
                if (header[0] != 'I'.code.toByte() ||
                    header[1] != 'D'.code.toByte() ||
                    header[2] != '3'.code.toByte()
                ) {
                    return at
                }
                val major = header[3].toInt() and 0xFF
                val revision = header[4].toInt() and 0xFF
                val flags = header[5].toInt() and 0xFF
                val reservedMask = when (major) {
                    2 -> 0x3F
                    3 -> 0x1F
                    4 -> 0x0F
                    else -> return at
                }
                if (revision == 0xFF || flags and reservedMask != 0) return at
                var size = 0
                for (i in 6 until 10) {
                    val byte = header[i].toInt() and 0xFF
                    if (byte and 0x80 != 0) return at
                    size = (size shl 7) or byte
                }
                // A footer, when the flags say there is one, is ten more bytes.
                val footer = if (flags and 0x10 != 0) 10 else 0
                val blockSize = 10L + size + footer
                if (at > Long.MAX_VALUE - blockSize) {
                    throw CorruptStreamException(
                        "the leading ID3v2 chain overflows 64-bit offsets",
                        at,
                    )
                }
                if (reader.size >= 0 && blockSize > reader.size - at) {
                    if (reader.options.tolerant) return at
                    throw TruncatedStreamException(
                        "a leading ID3v2 block declares $blockSize bytes past end of input",
                        at,
                    )
                }
                at += blockSize
            }
            return at
        }

        /**
         * Where the audio has to stop, which is before any tag block at the end.
         *
         * An ID3v1 block is 128 bytes of `TAG`, and an APE block states its own
         * size. Decoding either as audio produces a burst of noise, which is
         * what a decoder that ignores them does.
         */
        internal fun trailingTagStart(reader: SourceReader, size: Long): Long {
            if (size <= 0) return size
            var end = size
            val tail = ByteArray(256)
            while (true) {
                val want = if (end < tail.size) end.toInt() else tail.size
                if (want < 32) return end
                reader.seek(end - want)
                if (reader.readSome(tail, 0, want) < want) return end

                if (want >= 128 && matches(tail, want - 128, "TAG")) {
                    end -= 128
                    continue
                }
                if (want >= 32 && matches(tail, want - 32, "APETAGEX")) {
                    var declared = 0L
                    for (i in 3 downTo 0) {
                        declared = (declared shl 8) or
                            (tail[want - 32 + 12 + i].toLong() and 0xFF)
                    }
                    // The footer states everything after the header, and the
                    // header itself is another thirty-two bytes when present.
                    val flagsHighByte = tail[want - 32 + 23].toInt() and 0xFF
                    val withHeader = declared + if (flagsHighByte and 0x80 != 0) 32L else 0L
                    if (declared >= 32L && withHeader in 32L..end) {
                        end -= withHeader
                        continue
                    }
                }
                if (want >= 15 && matches(tail, want - 9, "LYRICS200")) {
                    // Lyrics3v2 states its size in the six characters before
                    // its own marker.
                    var declared = 0
                    var valid = want >= 15
                    for (i in 0 until 6) {
                        val c = tail[want - 15 + i].toInt()
                        if (c < '0'.code || c > '9'.code) valid = false
                        declared = declared * 10 + (c - '0'.code)
                    }
                    val total = declared.toLong() + 15L
                    if (valid && declared > 0 && total <= end) {
                        end -= total
                        continue
                    }
                }
                if (want >= 10 && matches(tail, want - 10, "3DI")) {
                    val footerAt = want - 10
                    val major = tail[footerAt + 3].toInt() and 0xFF
                    val revision = tail[footerAt + 4].toInt() and 0xFF
                    val flags = tail[footerAt + 5].toInt() and 0xFF
                    var body = 0L
                    var valid = major == 4 &&
                        revision != 0xFF &&
                        flags and 0x10 != 0 &&
                        flags and 0x0F == 0
                    for (i in 6..9) {
                        val byte = tail[footerAt + i].toInt() and 0xFF
                        if (byte and 0x80 != 0) valid = false
                        body = (body shl 7) or byte.toLong()
                    }
                    val total = body + 20L
                    val start = end - total
                    if (valid && total <= end &&
                        matchingId3v24Header(reader, start, tail, footerAt)
                    ) {
                        end = start
                        continue
                    }
                }
                return end
            }
            return end
        }

        /** Confirms that a trailing ID3v2.4 footer mirrors a real leading header. */
        private fun matchingId3v24Header(
            reader: SourceReader,
            at: Long,
            footer: ByteArray,
            footerAt: Int,
        ): Boolean {
            if (at < 0) return false
            val header = ByteArray(10)
            reader.seek(at)
            if (reader.readSome(header, 0, header.size) != header.size ||
                !matches(header, 0, "ID3")
            ) {
                return false
            }
            for (i in 3 until 10) {
                if (header[i] != footer[footerAt + i]) return false
            }
            return true
        }

        private fun matches(bytes: ByteArray, at: Int, text: String): Boolean {
            if (at < 0 || at + text.length > bytes.size) return false
            for (i in text.indices) {
                if ((bytes[at + i].toInt() and 0xFF) != text[i].code) return false
            }
            return true
        }
    }
}

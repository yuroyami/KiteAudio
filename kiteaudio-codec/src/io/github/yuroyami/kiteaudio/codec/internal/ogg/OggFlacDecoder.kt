package io.github.yuroyami.kiteaudio.codec.internal.ogg

import io.github.yuroyami.kiteaudio.codec.AudioCodec
import io.github.yuroyami.kiteaudio.codec.AudioContainer
import io.github.yuroyami.kiteaudio.codec.AudioDecoder
import io.github.yuroyami.kiteaudio.codec.AudioFrame
import io.github.yuroyami.kiteaudio.codec.AudioInfo
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.IntAudioFrame
import io.github.yuroyami.kiteaudio.codec.IntPcmAccess
import io.github.yuroyami.kiteaudio.codec.Pcm
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.internal.asPacketDamage
import io.github.yuroyami.kiteaudio.codec.internal.flac.FlacFrameReader
import io.github.yuroyami.kiteaudio.codec.internal.flac.FlacMetadata
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.core.AudioFormat

/**
 * Decodes FLAC carried inside Ogg.
 *
 * The audio is the same as in a native FLAC file, one frame per Ogg packet, so
 * the frame decoder is shared. What differs is everything around it: the stream
 * information arrives wrapped in the mapping's own preamble, the frames arrive
 * as packets rather than as a run of bytes, and a position is found through the
 * granule positions the pages carry rather than through a FLAC seek table.
 *
 * Written from RFC 3533 and the Ogg FLAC mapping.
 */
internal class OggFlacDecoder(
    private val reader: SourceReader,
    private val parsed: OggAnalyser.Parsed,
    private val options: DecodeOptions,
) : AudioDecoder, OggLinkDecoder, IntPcmAccess {

    private val stream = parsed.audio
        ?: throw CorruptStreamException("this Ogg file carries no FLAC stream", 0)

    private val streamInfo: FlacMetadata.StreamInfo = readStreamInfo()

    private val frames = FlacFrameReader(reader, streamInfo, options)
    private val ogg = OggReader(reader, options)

    override val format: AudioFormat = stream.format

    override val bitDepth: Int = streamInfo.bitsPerSample

    override val durationFrames: Long? = parsed.durationFrames

    override val info: AudioInfo = AudioInfo(
        container = AudioContainer.OGG,
        codec = AudioCodec.FLAC,
        format = format,
        durationFrames = durationFrames,
        bitDepth = streamInfo.bitsPerSample,
        bitrate = bitrateOf(),
        isVariableBitrate = true,
        dataOffset = reader.absoluteOffset(parsed.audioStartOffset),
        dataSize = (parsed.streamEndOffset - parsed.audioStartOffset).coerceAtLeast(0L),
    )

    override var positionFrames: Long = 0L
        private set

    private var packets: OggReader.PacketReader =
        ogg.packets(stream.serialNumber, parsed.audioStartOffset, parsed.streamEndOffset)

    /** Frames to drop from the front of the next packet after a seek. */
    private var pendingSkip: Long = 0

    private var closed = false
    private var exhausted = false
    override var endedAtDamage: Boolean = false
        private set
    private var decodedAny = false

    private var floatBuffer: FloatArray? = null
    private var intBuffer: IntArray? = null

    /**
     * Rebuilds the stream information block from the mapping's first packet.
     *
     * The packet is nine bytes of preamble, then `fLaC`, then a real metadata
     * block. Handing the block to the ordinary FLAC parser keeps one reading of
     * it rather than two.
     */
    private fun readStreamInfo(): FlacMetadata.StreamInfo {
        val identification = stream.identification
        if (identification.size < 51) {
            throw CorruptStreamException(
                "the Ogg FLAC identification packet is ${identification.size} bytes, " +
                    "which is too short to hold stream information",
                stream.firstPageOffset,
            )
        }
        // Nine bytes of mapping preamble, four of 'fLaC', four of block header.
        return FlacMetadata.parseStreamInfoBody(
            identification,
            at = 13 + 4,
            options = options,
            offset = stream.firstPageOffset,
        )
    }

    override fun nextFrame(): AudioFrame? {
        val block = nextBlock() ?: return null
        val channels = format.channels
        val usable = block.usableFrames
        val samples = usable * channels
        val out = floatBufferOf(samples)
        val scale = (1.0 / scaleOf(block.frame.bitsPerSample)).toFloat()
        for (channel in 0 until channels) {
            val decoded = block.frame.channels[channel]
            for (i in 0 until usable) out[i * channels + channel] = decoded[block.from + i] * scale
        }
        val start = positionFrames
        positionFrames += usable
        return AudioFrame(
            format = format,
            samples = if (options.reuseBuffers) out else out.copyOf(samples),
            frameCount = usable,
            positionFrames = start,
        )
    }

    override fun nextIntFrame(): IntAudioFrame? {
        val block = nextBlock() ?: return null
        val channels = format.channels
        val usable = block.usableFrames
        val samples = usable * channels
        val out = intBufferOf(samples)
        for (channel in 0 until channels) {
            val decoded = block.frame.channels[channel]
            for (i in 0 until usable) out[i * channels + channel] = decoded[block.from + i]
        }
        val start = positionFrames
        positionFrames += usable
        return IntAudioFrame(
            format = format,
            samples = if (options.reuseBuffers) out else out.copyOf(samples),
            frameCount = usable,
            positionFrames = start,
            bitDepth = block.frame.bitsPerSample,
        )
    }

    private class Block(val frame: FlacFrameReader.Frame, val from: Int, val usableFrames: Int)

    private fun nextBlock(): Block? {
        check(!closed) { "this decoder is closed" }
        if (exhausted) return null
        val total = durationFrames
        if (total != null && positionFrames >= total) return null

        while (true) {
            val packet = packets.next()
            if (packet == null) {
                exhausted = true
                endedAtDamage = packets.failure != null
                if (!decodedAny) (packets.failure ?: parsed.terminalFailure)?.let { throw it }
                if (total != null && positionFrames < total &&
                    (!options.tolerant || !decodedAny)
                ) {
                    throw TruncatedStreamException(
                        "the stream declares $total frames and ends after $positionFrames",
                        reader.size,
                    )
                }
                return null
            }
            // An empty packet holds nothing, and a metadata block may arrive
            // after the headers. Any other packet stands for a frame, so one
            // that does not start like a frame is damage: skipping it would
            // play everything behind it early.
            if (packet.length == 0 || OggAnalyser.isFlacMetadataBlock(packet.bytes, packet.length)) continue

            val frame = try {
                frames.decodePacket(packet.bytes, packet.length, packet.startOffset)
                    ?: throw CorruptStreamException("a packet is too short to hold a frame", packet.startOffset)
            } catch (e: AudioKodecException) {
                val damage = e.asPacketDamage() ?: throw e
                exhausted = true
                endedAtDamage = true
                if (options.tolerant && decodedAny) return null
                throw damage.movedTo(packet.startOffset)
            }

            // A seek lands on a page boundary, and a page holds several frames,
            // so the frames to discard can span more than one packet. What is
            // left over has to survive into the next packet rather than being
            // dropped, or the decoder resumes a whole block early.
            val skip = minOf(pendingSkip, frame.blockSize.toLong()).toInt()
            pendingSkip -= skip.toLong()
            var usable = frame.blockSize - skip
            if (total != null) {
                val left = total - positionFrames
                if (left < usable) usable = left.toInt()
            }
            if (usable <= 0) continue
            decodedAny = true
            return Block(frame, skip, usable)
        }
    }

    override fun seek(frameIndex: Long): Long {
        check(!closed) { "this decoder is closed" }
        require(frameIndex >= 0) { "frameIndex must not be negative, was $frameIndex" }
        val total = durationFrames
        val target = if (total != null) frameIndex.coerceAtMost(total) else frameIndex
        if (target == 0L) {
            exhausted = false
            endedAtDamage = false
            packets = ogg.packets(stream.serialNumber, parsed.audioStartOffset, parsed.streamEndOffset)
            pendingSkip = 0L
            positionFrames = 0
            return 0
        }

        val landing = OggSeek.pageAtOrBefore(
            ogg = ogg,
            serialNumber = stream.serialNumber,
            from = parsed.audioStartOffset,
            to = parsed.streamEndOffset,
            target = target,
            options = options,
            granuleOffset = parsed.startGranule,
        )
        // Nothing of the decoder changes before this: a refused seek leaves it where it was.
        exhausted = false
        endedAtDamage = false
        packets = landing.packetsAfter(ogg, stream.serialNumber, parsed.streamEndOffset)
        pendingSkip = (target - landing.startFrame).coerceAtLeast(0L)
        positionFrames = target
        return target
    }

    override fun close() {
        if (closed) return
        closed = true
        floatBuffer = null
        intBuffer = null
        reader.source.close()
    }

    private fun scaleOf(bits: Int): Double = (1L shl (bits - 1)).toDouble()

    private fun bitrateOf(): Int? {
        val total = durationFrames ?: return null
        if (total <= 0 || reader.size <= 0) return null
        val seconds = total.toDouble() / streamInfo.sampleRate
        if (seconds <= 0) return null
        val encodedBytes = parsed.streamEndOffset - parsed.audioStartOffset
        return (encodedBytes.toDouble() * 8.0 / seconds)
            .coerceIn(0.0, Int.MAX_VALUE.toDouble())
            .toInt()
    }

    private fun floatBufferOf(samples: Int): FloatArray {
        val existing = floatBuffer
        if (existing != null && existing.size >= samples) return existing
        options.checkAllocation(samples.toLong() * 4, "decoding $samples samples")
        val fresh = FloatArray(samples)
        floatBuffer = fresh
        return fresh
    }

    private fun intBufferOf(samples: Int): IntArray {
        val existing = intBuffer
        if (existing != null && existing.size >= samples) return existing
        options.checkAllocation(samples.toLong() * 4, "decoding $samples samples")
        val fresh = IntArray(samples)
        intBuffer = fresh
        return fresh
    }
}

/**
 * Finding a position in an Ogg stream.
 *
 * Ogg records positions only as the granule position of each page, and a page's
 * granule position is where the last packet finishing on it ends, even when
 * another packet starts behind that one. So decoding resumes behind the last
 * packet finished on the last page whose granule is at or below the target, and
 * the position to resume at is that page's granule.
 *
 * Pages vary in size, so the search is a bisection over byte offsets rather than
 * arithmetic. That is what every Ogg reader does, and it is why the page
 * checksum matters: a bisection lands in the middle of a page and has to find
 * the next real one.
 */
internal object OggSeek {

    class Landing(
        /** Offset of the first byte after the page that was landed on. */
        val pageOffset: Long,
        /** Granule position of that page, which is where its output ends. */
        val startFrame: Long,
        /** Offset of the page itself, for a decoder that has to re-read it. */
        val pageStart: Long,
        /** True when a packet starts on the page and continues past it. */
        private val leavesPacketOpen: Boolean = false,
    ) {
        /** The packets from [startFrame] on. */
        fun packetsAfter(ogg: OggReader, serialNumber: Int, until: Long): OggReader.PacketReader =
            if (leavesPacketOpen) ogg.packetsAfter(serialNumber, pageStart, until)
            else ogg.packets(serialNumber, pageOffset, until)
    }

    fun pageAtOrBefore(
        ogg: OggReader,
        serialNumber: Int,
        from: Long,
        to: Long,
        target: Long,
        options: DecodeOptions,
        /** Subtracted from every granule position to compare logical positions. */
        granuleOffset: Long = 0L,
        /**
         * When true, only a page that holds a whole packet counts as a
         * landing.
         *
         * A codec whose blocks overlap restarts on the page itself, to have
         * a predecessor for the block after the position. The tail of a
         * packet from the page before is not something it can begin with.
         */
        requireWholePacket: Boolean = false,
    ): Landing {
        require(from >= 0) { "the Ogg seek start must not be negative, was $from" }
        require(target >= 0) { "the Ogg seek target must not be negative, was $target" }
        require(granuleOffset >= 0) {
            "the Ogg granule offset must not be negative, was $granuleOffset"
        }
        var low = from
        var high = if (to > from) to else from
        var best = Landing(from, 0L, from)

        // Every iteration either moves low past a real page or cuts high in
        // half, so this converges across the full Long address space without
        // an arbitrary file-size ceiling.
        while (high - low > 65_536) {
            val middle = low + (high - low) / 2
            val page = findEligiblePage(
                ogg,
                middle,
                high,
                serialNumber,
                requireWholePacket,
            )
            if (page == null) {
                // Nothing useful in the upper half, so look lower.
                high = middle
                continue
            }
            val granule = adjustedGranule(page, granuleOffset)
            if (granule <= target) {
                val pageEnd = pageEnd(page)
                best = Landing(pageEnd, granule, page.offset, page.leavesPacketOpen)
                low = pageEnd
            } else {
                high = page.offset
            }
        }

        // Walk forward from the best guess to the last page that still starts
        // at or before the target. The bisection gets close; this is exact.
        var at = best.pageOffset
        var landing = best
        var unusablePages = false
        while (true) {
            if (to in 1..at) break
            // Pages that finish packets but state no usable position leave
            // only decoding from far back, which the caller may have ruled out.
            if (unusablePages && !options.allowSlowSeek && at - landing.pageOffset > SLOW_SEEK_BYTES) {
                throw UnsupportedFeatureException(
                    "seeking an Ogg stream whose pages state no usable position",
                    "no page near granule position $target can be decoded from, and slow seeking is off",
                )
            }
            val page = try {
                ogg.pageAt(at)
            } catch (e: CorruptStreamException) {
                if (!options.tolerant) throw e
                ogg.findPageFrom(checkedAdvance(at, 4), to)
            } ?: break
            at = pageEnd(page)
            if (page.serialNumber != serialNumber || !page.finishesAPacket) continue
            val granule = adjustedGranule(page, granuleOffset)
            if (page.granulePosition >= 0 && granule > target) break
            if (!isUsable(page, requireWholePacket)) {
                unusablePages = true
                continue
            }
            unusablePages = false
            landing = Landing(at, granule, page.offset, page.leavesPacketOpen)
        }
        return landing
    }

    private fun findEligiblePage(
        ogg: OggReader,
        from: Long,
        to: Long,
        serialNumber: Int,
        requireWholePacket: Boolean,
    ): OggPage? {
        var at = from
        while (at < to) {
            val page = ogg.findPageFrom(at, to) ?: return null
            // The search window can reach past the end. A page found there
            // says nothing about this half, and would not narrow the search.
            if (page.offset >= to) return null
            if (page.serialNumber == serialNumber && isUsable(page, requireWholePacket)) return page
            at = pageEnd(page)
        }
        return null
    }

    /** Whether decoding can resume from [page] at a known position. */
    private fun isUsable(page: OggPage, requireWholePacket: Boolean): Boolean =
        page.granulePosition >= 0 && if (requireWholePacket) page.holdsAWholePacket else page.finishesAPacket

    private fun adjustedGranule(page: OggPage, offset: Long): Long =
        (page.granulePosition - offset).coerceAtLeast(0L)

    /** How far behind the target decoding may resume before a seek counts as slow. */
    private const val SLOW_SEEK_BYTES = 256L * 1024

    private fun pageEnd(page: OggPage): Long =
        checkedAdvance(page.offset, page.byteLength)

    private fun checkedAdvance(at: Long, count: Int): Long {
        if (count < 0 || at > Long.MAX_VALUE - count) {
            throw CorruptStreamException("an Ogg page offset overflows 64 bits", at)
        }
        return at + count
    }
}

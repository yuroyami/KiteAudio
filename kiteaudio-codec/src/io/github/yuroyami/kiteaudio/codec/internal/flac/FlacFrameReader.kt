package io.github.yuroyami.kiteaudio.codec.internal.flac

import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.AudioSourceException
import io.github.yuroyami.kiteaudio.codec.internal.bits.BitReaderMsb
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import kotlin.math.abs
import kotlin.math.floor

private const val INITIAL_FRAME_BYTES = 256

/** The deepest samples whose side channel, sums and residuals `Int`s hold. */
private const val MAX_NARROW_BITS = 24

/**
 * True on JavaScript, where every step of a `Long` is a call and a `Double`
 * is the fast wide number. Elsewhere it is the other way around. JavaScript
 * gives itself away by keeping a `Float` in double precision.
 */
private val LONGS_ARE_OBJECTS: Boolean = floatArrayOf(16_777_216f, 1f).let { val sum = it[0] + it[1]; sum != it[0] }

/**
 * Decodes FLAC frames into integer samples.
 *
 * A frame stands on its own: its header states the block size, the sample
 * rate, the channel arrangement and the bit depth, so a decoder can start at
 * any frame without having read the ones before it. That is what makes
 * seeking cheap, and it is why this class takes a byte offset rather than a
 * position in a stream.
 *
 * Written from RFC 9639.
 */
internal class FlacFrameReader(
    private val reader: SourceReader,
    private val streamInfo: FlacMetadata.StreamInfo,
    private val options: DecodeOptions,
    /** Metadata timing needs headers without reserving a decoder's PCM working space. */
    headersOnly: Boolean = false,
) {
    /** One decoded frame. */
    class Frame(
        /** One array per channel, each holding [blockSize] samples. */
        val channels: Array<IntArray>,
        val blockSize: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        /** Frame number for a fixed-size stream, or -1 for a variable one. */
        val frameNumber: Long,
        /** First sample of the frame for a variable-size stream, or -1. */
        val sampleNumber: Long,
        /** Bytes the frame occupied, so the caller knows where the next one is. */
        val byteLength: Int,
    )

    /** Timing fields from a CRC-8-checked header, without decoding samples. */
    class Position(val blockSize: Int, val frameNumber: Long, val sampleNumber: Long)

    class LocatedHeader(val byteOffset: Long, val position: Position)

    private val headerBuffer = ByteArray(16)

    fun headerAt(at: Long): Position? {
        reader.seek(at)
        val available = reader.readSome(headerBuffer, 0, headerBuffer.size)
        if (available == 0) return null
        return packetHeader(headerBuffer, available, at)
    }

    /** Finds a sync and matching header CRC without decoding its subframes. */
    fun findHeaderFrom(from: Long, until: Long): LocatedHeader? {
        var at = from
        while (at < until) {
            reader.seek(at)
            val first = reader.readByteOrEof()
            if (first < 0) return null
            if (first == 255 && at < Long.MAX_VALUE && reader.readByteOrEof() and 0xFE == 0xF8) {
                val header = try {
                    headerAt(at)
                } catch (failure: AudioKodecException) {
                    if (failure is AudioSourceException) throw failure
                    // A false sync can name an invalid or guarded stream
                    // shape. No samples are allocated while reading headers.
                    null
                }
                if (header != null) return LocatedHeader(at, header)
            }
            if (at == Long.MAX_VALUE) return null
            at++
        }
        return null
    }

    fun packetHeader(bytes: ByteArray, length: Int, at: Long): Position {
        val bits = BitReaderMsb(bytes, 0, length)
        val header = checkedHeader(bits, bytes, at)
        return Position(header.blockSize, header.frameNumber, header.sampleNumber)
    }

    private var buffer = allocateInitialBuffer()

    /** The size of the first read for a frame: the last frame's length and a margin. */
    private var likelyFrameBytes = INITIAL_FRAME_BYTES

    /** Decoder allocation is guarded at open; metadata timing needs no PCM storage. */
    private var channelBuffers: Array<IntArray> = if (headersOnly) emptyArray() else allocateChannelBuffers(
        streamInfo.channels,
        streamInfo.maximumBlockSize,
    )

    /**
     * Room for samples of more than 24 bits, and for the rare subframe whose
     * residuals are too wide for the `Int` path.
     *
     * A 32-bit sample following the opposite integer extreme already needs a
     * 33-bit order-one residual, and a higher-order predictor can be wider
     * still. Keeping such a subframe in `Long` until reconstruction is complete
     * avoids turning a valid residual into a wrapped `Int`.
     */
    private var longChannelBuffers: Array<LongArray> = emptyArray()

    private fun allocateInitialBuffer(): ByteArray {
        val size = initialBufferSize()
        options.checkAllocation(size.toLong(), "allocating the initial FLAC frame buffer")
        return ByteArray(size)
    }

    private fun allocateChannelBuffers(channels: Int, blockSize: Int): Array<IntArray> {
        options.checkAllocation(
            channels.toLong() * blockSize * Int.SIZE_BYTES,
            "allocating FLAC channel buffers",
        )
        return Array(channels) { IntArray(blockSize) }
    }

    private fun allocateLongChannelBuffers(channels: Int, blockSize: Int): Array<LongArray> {
        options.checkAllocation(
            channels.toLong() * blockSize * Long.SIZE_BYTES,
            "allocating wide FLAC predictor buffers",
        )
        return Array(channels) { LongArray(blockSize) }
    }

    private fun ensureLongChannelBuffers(channels: Int, blockSize: Int) {
        if (longChannelBuffers.size < channels || longChannelBuffers[0].size < blockSize) {
            longChannelBuffers = allocateLongChannelBuffers(channels, blockSize)
        }
    }

    private fun initialBufferSize(): Int {
        val stated = streamInfo.maximumFrameSize
        val bound = if (stated > 0) stated + 64L else verbatimFrameBound()
        return minOf(INITIAL_FRAME_BYTES.toLong(), bound, options.maxAllocationBytes).toInt()
    }

    /**
     * The size of the largest block stored verbatim: every sample whole, with
     * a byte to spare for the side channel's extra bit, plus a header. Every
     * encoder falls back to this when prediction would do worse.
     */
    private fun verbatimFrameBound(): Long {
        val perSample = (streamInfo.bitsPerSample + 7) / 8 + 1
        return streamInfo.maximumBlockSize.toLong() * streamInfo.channels * perSample + 256
    }

    /**
     * Decodes the frame that starts at [at].
     *
     * Returns null at end of stream. Throws [CorruptStreamException] when the
     * bytes at [at] are not a frame, which is what a scanning seek relies on
     * to reject a false sync word.
     *
     * Nothing says how long a frame is, so the read starts from the length of
     * the frame before, which is close, and doubles when that falls short.
     */
    fun decodeAt(at: Long): Frame? {
        var wanted = minOf(buffer.size, likelyFrameBytes)
        var available = fill(at, wanted)
        progress.reset()
        while (true) {
            if (available < 5) return null
            try {
                val frame = decodeFrom(buffer, available, at)
                likelyFrameBytes = maxOf(INITIAL_FRAME_BYTES, frame.byteLength + frame.byteLength / 8 + 64)
                return frame
            } catch (short: TruncatedStreamException) {
                // Extend only when the actual frame needs more. A short read
                // means EOF, regardless of the declared maximum frame size.
                if (available < wanted) throw short
                if (wanted == buffer.size) grow()
                wanted = minOf(wanted.toLong() * 2, buffer.size.toLong()).toInt()
                available += reader.readSome(buffer, available, wanted - available).coerceAtLeast(0)
            }
        }
    }

    /**
     * Decodes a frame that is already in memory.
     *
     * FLAC inside Ogg arrives as packets rather than as a run of bytes in the
     * file, one frame per packet, so there is nothing to seek to. [at] is only
     * used in error messages.
     */
    fun decodePacket(bytes: ByteArray, length: Int, at: Long): Frame? {
        if (length < 5) return null
        progress.reset()
        return decodeFrom(bytes, length, at)
    }

    /** How far into a frame decoding has come, so that a longer read goes on instead of starting over. */
    private class Progress {
        var header: Header? = null

        /** Channels decoded, and the bit where the next one starts. */
        var channels = 0
        var bits = 0

        fun reset() {
            header = null
            channels = 0
            bits = 0
        }
    }

    private val progress = Progress()

    private fun decodeFrom(frame: ByteArray, available: Int, at: Long): Frame {
        val reading = BitReaderMsb(frame, 0, available)
        val header = progress.header ?: checkedHeader(reading, frame, at).also {
            progress.header = it
            progress.bits = reading.bitPosition
        }
        reading.seekBits(progress.bits)

        val channels = header.channels
        if (channelBuffers.size < channels || channelBuffers[0].size < header.blockSize) {
            channelBuffers = allocateChannelBuffers(channels, header.blockSize)
        }

        // On JavaScript a Long is an object, so the common depths stay away from it.
        val narrow = header.bitsPerSample <= MAX_NARROW_BITS
        if (!narrow) ensureLongChannelBuffers(channels, header.blockSize)

        while (progress.channels < channels) {
            val channel = progress.channels
            // The side channel of a decorrelated pair carries one extra bit,
            // because a difference needs one more bit than its operands.
            val extra = when (header.stereoMode) {
                StereoMode.LEFT_SIDE, StereoMode.MID_SIDE -> if (channel == 1) 1 else 0
                StereoMode.RIGHT_SIDE -> if (channel == 0) 1 else 0
                StereoMode.INDEPENDENT -> 0
            }
            val subframeBits = header.bitsPerSample + extra
            if (!narrow) {
                readSubframeLong(reading, longChannelBuffers[channel], header.blockSize, subframeBits, at)
            } else if (!readSubframe(reading, channelBuffers[channel], header.blockSize, subframeBits, at)) {
                // A residual here takes more than 31 bits, which only a contrived stream has.
                reading.seekBits(progress.bits)
                ensureLongChannelBuffers(channels, header.blockSize)
                readSubframeLong(reading, longChannelBuffers[channel], header.blockSize, subframeBits, at)
                for (i in 0 until header.blockSize) channelBuffers[channel][i] = longChannelBuffers[channel][i].toInt()
            }
            progress.channels++
            progress.bits = reading.bitPosition
        }

        reading.alignToByte()
        val frameBytes = reading.bytePosition + 2
        if (frameBytes > available) {
            throw TruncatedStreamException("the frame runs past the end of the file", at)
        }
        val storedCrc16 = ((frame[frameBytes - 2].toInt() and 0xFF) shl 8) or
            (frame[frameBytes - 1].toInt() and 0xFF)
        val actualCrc16 = FlacCrc.crc16(frame, 0, frameBytes - 2)
        if (storedCrc16 != actualCrc16) {
            throw CorruptStreamException(
                "the frame checksum is $storedCrc16 but the frame hashes to $actualCrc16", at,
            )
        }

        if (narrow) {
            undecorrelate(header.stereoMode, channelBuffers, header.blockSize, header.bitsPerSample, at)
        } else {
            undecorrelateLong(header.stereoMode, longChannelBuffers, channelBuffers, header.blockSize, header.bitsPerSample, at)
        }

        return Frame(
            channels = channelBuffers,
            blockSize = header.blockSize,
            sampleRate = header.sampleRate,
            bitsPerSample = header.bitsPerSample,
            frameNumber = header.frameNumber,
            sampleNumber = header.sampleNumber,
            byteLength = frameBytes,
        )
    }

    /**
     * Doubles the frame buffer, for a frame that did not fit in it.
     *
     * The buffer starts with a small prefix and retains bytes when extended.
     * It grows because one frame needs it, never because the source or a
     * declared maximum has more bytes to give.
     */
    private fun grow() {
        // With a stated maximum, a frame beyond both it and the size of the
        // same samples stored verbatim is damaged, or a sync word that was
        // never a frame. More memory would not help, and a seek scanning for
        // frames needs to hear that it is corrupt. Some files understate the
        // maximum, which is why the verbatim size is allowed as well.
        val stated = streamInfo.maximumFrameSize
        if (stated > 0 && buffer.size >= maxOf(stated + 64L, verbatimFrameBound())) {
            throw CorruptStreamException(
                "a FLAC frame runs past both the $stated-byte maximum its stream information " +
                    "states and the size of a verbatim frame",
            )
        }
        val next = minOf(buffer.size.toLong() * 2L, Int.MAX_VALUE.toLong() - 8)
        if (next <= buffer.size) {
            throw CorruptStreamException("a FLAC frame is larger than any array can hold")
        }
        options.checkAllocation(next, "growing the FLAC frame buffer")
        buffer = buffer.copyOf(next.toInt())
    }

    private fun fill(at: Long, count: Int): Int {
        reader.seek(at)
        return reader.readSome(buffer, 0, count).coerceAtLeast(0)
    }

    private enum class StereoMode { INDEPENDENT, LEFT_SIDE, RIGHT_SIDE, MID_SIDE }

    private class Header(
        val blockSize: Int,
        val sampleRate: Int,
        val channels: Int,
        val bitsPerSample: Int,
        val stereoMode: StereoMode,
        val frameNumber: Long,
        val sampleNumber: Long,
    )

    private fun checkedHeader(reading: BitReaderMsb, bytes: ByteArray, at: Long): Header {
        val header = readHeader(reading, at)
        val headerBytes = reading.bytePosition
        val expected = bytes[headerBytes - 1].toInt() and 0xFF
        val actual = FlacCrc.crc8(bytes, 0, headerBytes - 1)
        if (expected != actual) {
            throw CorruptStreamException(
                "the frame header checksum is $expected but the header hashes to $actual",
                at,
            )
        }
        return header
    }

    private fun readHeader(reading: BitReaderMsb, at: Long): Header {
        val sync = reading.readBits(14)
        if (sync != 0x3FFE) {
            throw CorruptStreamException("no frame sync word at this position", at)
        }
        if (reading.readBits(1) != 0) {
            throw CorruptStreamException("a reserved frame header bit is set", at)
        }
        val variableBlockSize = reading.readBits(1) == 1

        val blockSizeCode = reading.readBits(4)
        val sampleRateCode = reading.readBits(4)
        val channelCode = reading.readBits(4)
        val bitDepthCode = reading.readBits(3)
        if (reading.readBits(1) != 0) {
            throw CorruptStreamException("a reserved frame header bit is set", at)
        }

        // The frame or sample number is coded the way UTF-8 codes a character,
        // extended to seven bytes so a 36-bit sample number fits.
        val number = readUtf8Number(reading, at)

        val blockSize = when (blockSizeCode) {
            0 -> throw CorruptStreamException("the frame block size code is reserved", at)
            1 -> 192
            in 2..5 -> 576 shl (blockSizeCode - 2)
            6 -> reading.readBits(8) + 1
            7 -> reading.readBits(16) + 1
            else -> 256 shl (blockSizeCode - 8)
        }

        val sampleRate = when (sampleRateCode) {
            0 -> streamInfo.sampleRate
            1 -> 88_200
            2 -> 176_400
            3 -> 192_000
            4 -> 8_000
            5 -> 16_000
            6 -> 22_050
            7 -> 24_000
            8 -> 32_000
            9 -> 44_100
            10 -> 48_000
            11 -> 96_000
            12 -> reading.readBits(8) * 1_000
            13 -> reading.readBits(16)
            14 -> reading.readBits(16) * 10
            else -> throw CorruptStreamException("the frame sample rate code is invalid", at)
        }

        val channels: Int
        val stereoMode: StereoMode
        when (channelCode) {
            in 0..7 -> {
                channels = channelCode + 1
                stereoMode = StereoMode.INDEPENDENT
            }
            8 -> {
                channels = 2
                stereoMode = StereoMode.LEFT_SIDE
            }
            9 -> {
                channels = 2
                stereoMode = StereoMode.RIGHT_SIDE
            }
            10 -> {
                channels = 2
                stereoMode = StereoMode.MID_SIDE
            }
            else -> throw CorruptStreamException(
                "the frame channel arrangement code $channelCode is reserved", at,
            )
        }

        val bitsPerSample = when (bitDepthCode) {
            0 -> streamInfo.bitsPerSample
            1 -> 8
            2 -> 12
            4 -> 16
            5 -> 20
            6 -> 24
            7 -> 32
            else -> throw CorruptStreamException("the frame bit depth code is reserved", at)
        }

        // The checksum byte is consumed here so the caller's byte position is
        // past the whole header.
        reading.readBits(8)

        options.checkStreamShape(sampleRate, channels, at)
        // The final frame of a fixed-block stream may be shorter than the
        // STREAMINFO minimum (many encoders leave both fields at the regular
        // block size), but no frame may exceed the stated maximum.
        if (blockSize > streamInfo.maximumBlockSize) {
            throw CorruptStreamException(
                "a FLAC frame holds $blockSize samples, above STREAMINFO's maximum of " +
                    "${streamInfo.maximumBlockSize}",
                at,
            )
        }
        if (channels != streamInfo.channels) {
            throw CorruptStreamException(
                "a FLAC frame carries $channels channels, but STREAMINFO declares " +
                    "${streamInfo.channels}",
                at,
            )
        }
        if (bitsPerSample != streamInfo.bitsPerSample) {
            throw CorruptStreamException(
                "a FLAC frame uses $bitsPerSample bits per sample, but STREAMINFO declares " +
                    "${streamInfo.bitsPerSample}",
                at,
            )
        }
        if (sampleRate != streamInfo.sampleRate) {
            throw CorruptStreamException(
                "a FLAC frame uses $sampleRate Hz, but STREAMINFO declares " +
                    "${streamInfo.sampleRate} Hz",
                at,
            )
        }

        return Header(
            blockSize = blockSize,
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            stereoMode = stereoMode,
            frameNumber = if (variableBlockSize) -1L else number,
            sampleNumber = if (variableBlockSize) number else -1L,
        )
    }

    /**
     * Reads the extended UTF-8 number a frame header carries.
     *
     * The coding is UTF-8's, with one more length added so that a 36-bit
     * sample number fits in seven bytes.
     */
    private fun readUtf8Number(reading: BitReaderMsb, at: Long): Long {
        val first = reading.readBits(8)
        var length = 0
        var value: Long
        when {
            first and 0x80 == 0 -> return first.toLong()
            first and 0xE0 == 0xC0 -> {
                length = 1
                value = (first and 0x1F).toLong()
            }
            first and 0xF0 == 0xE0 -> {
                length = 2
                value = (first and 0x0F).toLong()
            }
            first and 0xF8 == 0xF0 -> {
                length = 3
                value = (first and 0x07).toLong()
            }
            first and 0xFC == 0xF8 -> {
                length = 4
                value = (first and 0x03).toLong()
            }
            first and 0xFE == 0xFC -> {
                length = 5
                value = (first and 0x01).toLong()
            }
            first == 0xFE -> {
                length = 6
                value = 0L
            }
            else -> throw CorruptStreamException("the frame number is not validly coded", at)
        }
        repeat(length) {
            val next = reading.readBits(8)
            if (next and 0xC0 != 0x80) {
                throw CorruptStreamException("the frame number is not validly coded", at)
            }
            value = (value shl 6) or (next and 0x3F).toLong()
        }
        return value
    }

    /**
     * Reads a subframe of at most 25 bits, a 24-bit side channel, in `Int`s.
     *
     * Returns false when a residual needs more than 31 bits. Below that, a
     * residual and a prediction add up without wrapping back into the range of
     * a sample, so the first sample out of range is always seen.
     */
    private fun readSubframe(
        reading: BitReaderMsb,
        out: IntArray,
        blockSize: Int,
        bitsPerSample: Int,
        at: Long,
    ): Boolean {
        val type = readSubframeType(reading, at)
        val wastedBits = readWastedBits(reading)
        val effectiveBits = effectiveBits(bitsPerSample, wastedBits, at)

        when {
            type == 0 -> out.fill(reading.readSignedBits(effectiveBits), 0, blockSize)

            type == 1 -> for (i in 0 until blockSize) out[i] = reading.readSignedBits(effectiveBits)

            type < 32 -> {
                val order = type - 8
                checkPredictorOrder(order, blockSize, at)
                for (i in 0 until order) out[i] = reading.readSignedBits(effectiveBits)
                if (!readResidual(reading, out, blockSize, order, at)) return false
                restoreFixed(out, blockSize, order)
            }

            else -> {
                val order = type - 31
                checkPredictorOrder(order, blockSize, at)
                for (i in 0 until order) out[i] = reading.readSignedBits(effectiveBits)
                val predictor = readPredictor(reading, order, at)
                if (!readResidual(reading, out, blockSize, order, at)) return false
                // The largest sum the predictor can reach decides what must hold it.
                val narrow = predictor.magnitude.toDouble() * (1 shl (effectiveBits - 1)) <= Int.MAX_VALUE
                when {
                    narrow -> restoreLpc(out, blockSize, order, predictor.coefficients, predictor.shift)
                    LONGS_ARE_OBJECTS -> restoreLpcDouble(out, blockSize, order, predictor.coefficients, predictor.shift)
                    !restoreLpcLong(out, blockSize, order, predictor.coefficients, predictor.shift) ->
                        throw outOfRange(bitsPerSample, wastedBits, at)
                }
            }
        }

        if (!fits(out, blockSize, effectiveBits)) throw outOfRange(bitsPerSample, wastedBits, at)
        if (wastedBits > 0) for (i in 0 until blockSize) out[i] = out[i] shl wastedBits
        return true
    }

    /** A constant, verbatim, fixed or linear subframe's type: 0, 1, 8 to 12 or 32 to 63. */
    private fun readSubframeType(reading: BitReaderMsb, at: Long): Int {
        if (reading.readBits(1) != 0) {
            throw CorruptStreamException("a reserved subframe bit is set", at)
        }
        val type = reading.readBits(6)
        // No published version of the format gives a reserved value a
        // meaning. The frame cannot be read as far as its checksum, and
        // damage is far likelier than a feature.
        if (type in 2..7 || type in 13..31) throw CorruptStreamException("a subframe has the reserved type $type", at)
        return type
    }

    private fun readWastedBits(reading: BitReaderMsb): Int = if (reading.readBits(1) == 1) reading.readUnary() + 1 else 0

    private fun effectiveBits(bitsPerSample: Int, wastedBits: Int, at: Long): Int {
        val effectiveBits = bitsPerSample - wastedBits
        if (effectiveBits !in 1..33) {
            throw CorruptStreamException(
                "a subframe claims $wastedBits wasted bits of $bitsPerSample", at,
            )
        }
        return effectiveBits
    }

    private class Predictor(val coefficients: IntArray, val shift: Int) {
        /** What the prediction can be at most, in units of the largest sample. */
        val magnitude: Int = coefficients.sumOf { abs(it) }
    }

    private fun readPredictor(reading: BitReaderMsb, order: Int, at: Long): Predictor {
        val precision = reading.readBits(4) + 1
        if (precision == 16) {
            throw CorruptStreamException("the predictor precision code is invalid", at)
        }
        val shift = reading.readSignedBits(5)
        if (shift < 0) {
            throw CorruptStreamException("a negative predictor shift is not allowed", at)
        }
        return Predictor(IntArray(order) { reading.readSignedBits(precision) }, shift)
    }

    private fun fits(samples: IntArray, blockSize: Int, bits: Int): Boolean {
        val half = 1 shl (bits - 1)
        var beyond = 0
        for (i in 0 until blockSize) beyond = beyond or ((samples[i] + half) ushr bits)
        return beyond == 0
    }

    private fun outOfRange(bitsPerSample: Int, wastedBits: Int, at: Long): CorruptStreamException = CorruptStreamException(
        if (wastedBits > 0) {
            "a FLAC subframe sample overflows when its wasted bits are restored"
        } else {
            "a FLAC side-channel sample does not fit in $bitsPerSample bits"
        },
        at,
    )

    /**
     * The 32-bit stereo mappings carry a 33-bit side channel, and predictor
     * residuals can be wider than their reconstructed PCM samples. Keep the
     * complete subframe in `Long`s; public integer PCM remains 32-bit.
     */
    private fun readSubframeLong(
        reading: BitReaderMsb,
        out: LongArray,
        blockSize: Int,
        bitsPerSample: Int,
        at: Long,
    ) {
        val type = readSubframeType(reading, at)
        val wastedBits = readWastedBits(reading)
        val effectiveBits = effectiveBits(bitsPerSample, wastedBits, at)

        when {
            type == 0 -> {
                val value = reading.readSignedBitsLong(effectiveBits)
                for (i in 0 until blockSize) out[i] = value
            }

            type == 1 -> {
                for (i in 0 until blockSize) {
                    out[i] = reading.readSignedBitsLong(effectiveBits)
                }
            }

            type < 32 -> {
                val order = type - 8
                checkPredictorOrder(order, blockSize, at)
                for (i in 0 until order) {
                    out[i] = reading.readSignedBitsLong(effectiveBits)
                }
                readResidualLong(reading, out, blockSize, order, at)
                restoreFixedLong(out, blockSize, order)
            }

            else -> {
                val order = type - 31
                checkPredictorOrder(order, blockSize, at)
                for (i in 0 until order) {
                    out[i] = reading.readSignedBitsLong(effectiveBits)
                }
                val predictor = readPredictor(reading, order, at)
                readResidualLong(reading, out, blockSize, order, at)
                restoreLpcLong(out, blockSize, order, predictor.coefficients, predictor.shift)
            }
        }

        val minimum = -(1L shl (effectiveBits - 1))
        val maximum = (1L shl (effectiveBits - 1)) - 1L
        for (i in 0 until blockSize) {
            if (out[i] !in minimum..maximum) throw outOfRange(bitsPerSample, wastedBits, at)
        }
        if (wastedBits > 0) for (i in 0 until blockSize) out[i] = out[i] shl wastedBits
    }

    /**
     * A predictor's warm-up samples are the first samples of the block, so an
     * order larger than the block would write past its end before anything
     * else about the subframe could be checked.
     */
    private fun checkPredictorOrder(order: Int, blockSize: Int, at: Long) {
        if (order > blockSize) {
            throw CorruptStreamException(
                "a predictor of order $order cannot fit a $blockSize-sample block",
                at,
            )
        }
    }

    /** How a subframe's residual is coded, which stands before the residual itself. */
    private class ResidualCoding(val parameterBits: Int, val partitions: Int, val partitionSize: Int) {
        /** The parameter that says a partition is stored plainly. */
        val escapeValue: Int = (1 shl parameterBits) - 1
    }

    private fun readResidualCoding(reading: BitReaderMsb, blockSize: Int, predictorOrder: Int, at: Long): ResidualCoding {
        val method = reading.readBits(2)
        if (method > 1) {
            throw CorruptStreamException("a subframe has the reserved residual coding method $method", at)
        }
        val partitionOrder = reading.readBits(4)
        val partitions = 1 shl partitionOrder
        if (blockSize % partitions != 0) {
            throw CorruptStreamException(
                "a block of $blockSize samples does not divide into $partitions partitions", at,
            )
        }
        val partitionSize = blockSize shr partitionOrder
        if (partitionSize < predictorOrder) {
            throw CorruptStreamException(
                "the first partition is shorter than the predictor order", at,
            )
        }
        return ResidualCoding(if (method == 0) 4 else 5, partitions, partitionSize)
    }

    /** Reads the residual behind the warm-up samples in [out], or returns false when part of it needs more than 31 bits. */
    private fun readResidual(
        reading: BitReaderMsb,
        out: IntArray,
        blockSize: Int,
        predictorOrder: Int,
        at: Long,
    ): Boolean {
        val coding = readResidualCoding(reading, blockSize, predictorOrder, at)
        var position = predictorOrder
        for (partition in 0 until coding.partitions) {
            val end = (partition + 1) * coding.partitionSize
            val parameter = reading.readBits(coding.parameterBits)
            if (parameter == coding.escapeValue) {
                val width = reading.readBits(5)
                if (width == 0) {
                    out.fill(0, position, end)
                } else {
                    for (i in position until end) out[i] = reading.readSignedBits(width)
                }
            } else if (!reading.readRice(parameter, out, position, end)) {
                return false
            }
            position = end
        }
        return true
    }

    private fun readResidualLong(
        reading: BitReaderMsb,
        out: LongArray,
        blockSize: Int,
        predictorOrder: Int,
        at: Long,
    ) {
        val coding = readResidualCoding(reading, blockSize, predictorOrder, at)
        var position = predictorOrder
        for (partition in 0 until coding.partitions) {
            val count = if (partition == 0) coding.partitionSize - predictorOrder else coding.partitionSize
            val parameter = reading.readBits(coding.parameterBits)
            if (parameter == coding.escapeValue) {
                val width = reading.readBits(5)
                if (width == 0) {
                    for (i in 0 until count) out[position++] = 0
                } else {
                    for (i in 0 until count) {
                        out[position++] = reading.readSignedBitsLong(width)
                    }
                }
            } else {
                for (i in 0 until count) {
                    val quotient = reading.readUnary()
                    val remainder = if (parameter > 0) {
                        reading.readBits(parameter).toLong() and 0xFFFF_FFFFL
                    } else {
                        0L
                    }
                    val folded = (quotient.toLong() shl parameter) or remainder
                    out[position++] = if (folded and 1L != 0L) {
                        -(folded ushr 1) - 1
                    } else {
                        folded ushr 1
                    }
                }
            }
        }
    }

    private fun restoreFixed(out: IntArray, blockSize: Int, order: Int) {
        when (order) {
            0 -> Unit
            1 -> for (i in 1 until blockSize) out[i] += out[i - 1]
            2 -> for (i in 2 until blockSize) out[i] += 2 * out[i - 1] - out[i - 2]
            3 -> for (i in 3 until blockSize) out[i] += 3 * (out[i - 1] - out[i - 2]) + out[i - 3]
            else -> for (i in 4 until blockSize) out[i] += 4 * (out[i - 1] + out[i - 3]) - 6 * out[i - 2] - out[i - 4]
        }
    }

    private fun restoreLpc(out: IntArray, blockSize: Int, order: Int, coefficients: IntArray, shift: Int) {
        for (i in order until blockSize) {
            var sum = 0
            for (j in 0 until order) sum += coefficients[j] * out[i - 1 - j]
            out[i] += sum shr shift
        }
    }

    /**
     * The same where the sum outgrows an `Int`. It stays far below 2^53, so a
     * `Double` holds it exactly. A prediction past the range of an `Int` stops
     * at its end, which leaves the sample out of range too.
     */
    private fun restoreLpcDouble(out: IntArray, blockSize: Int, order: Int, coefficients: IntArray, shift: Int) {
        val scale = 1.0 / (1 shl shift)
        for (i in order until blockSize) {
            var sum = 0.0
            for (j in 0 until order) sum += coefficients[j].toDouble() * out[i - 1 - j]
            out[i] += floor(sum * scale).toInt()
        }
    }

    /** The same in 64-bit integers. Returns false when a sample does not even fit an `Int`. */
    private fun restoreLpcLong(out: IntArray, blockSize: Int, order: Int, coefficients: IntArray, shift: Int): Boolean {
        var beyond = 0L
        for (i in order until blockSize) {
            var sum = 0L
            for (j in 0 until order) sum += coefficients[j].toLong() * out[i - 1 - j]
            val sample = out[i] + (sum shr shift)
            out[i] = sample.toInt()
            beyond = beyond or (sample - out[i])
        }
        return beyond == 0L
    }

    private fun restoreFixedLong(out: LongArray, blockSize: Int, order: Int) {
        for (i in order until blockSize) {
            val predicted = when (order) {
                0 -> 0L
                1 -> out[i - 1]
                2 -> 2L * out[i - 1] - out[i - 2]
                3 -> 3L * out[i - 1] - 3L * out[i - 2] + out[i - 3]
                else -> {
                    4L * out[i - 1] - 6L * out[i - 2] +
                        4L * out[i - 3] - out[i - 4]
                }
            }
            out[i] += predicted
        }
    }

    private fun restoreLpcLong(
        out: LongArray,
        blockSize: Int,
        order: Int,
        coefficients: IntArray,
        shift: Int,
    ) {
        for (i in order until blockSize) {
            var sum = 0L
            for (j in 0 until order) {
                sum += coefficients[j].toLong() * out[i - 1 - j]
            }
            out[i] += sum shr shift
        }
    }

    /**
     * Undoes stereo decorrelation.
     *
     * Two channels of music are highly correlated, so FLAC often stores one of
     * them as a difference. The mid and side case has to put back a bit that
     * the encoder dropped, which is what the shift and the low bit of the side
     * channel are doing.
     */
    private fun undecorrelate(mode: StereoMode, channels: Array<IntArray>, blockSize: Int, bitsPerSample: Int, at: Long) {
        if (mode == StereoMode.INDEPENDENT) return // Each subframe is checked against the depth already.
        val first = channels[0]
        val second = channels[1]
        when (mode) {
            StereoMode.LEFT_SIDE -> for (i in 0 until blockSize) second[i] = first[i] - second[i]
            StereoMode.RIGHT_SIDE -> for (i in 0 until blockSize) first[i] += second[i]
            else -> for (i in 0 until blockSize) {
                val side = second[i]
                // The encoder threw away the low bit of the mid channel,
                // and the low bit of the side channel is what tells the
                // decoder what it was.
                val mid = (first[i] shl 1) or (side and 1)
                first[i] = (mid + side) shr 1
                second[i] = (mid - side) shr 1
            }
        }
        for (channel in 0..1) {
            if (!fits(channels[channel], blockSize, bitsPerSample)) {
                val side = if (channel == 0) "left" else "right"
                throw CorruptStreamException("a decorrelated FLAC $side-channel sample does not fit in $bitsPerSample bits", at)
            }
        }
    }

    /** The same for samples of more than 24 bits, whose side channel does not fit an `Int`. */
    private fun undecorrelateLong(
        mode: StereoMode,
        encoded: Array<LongArray>,
        channels: Array<IntArray>,
        blockSize: Int,
        bitsPerSample: Int,
        at: Long,
    ) {
        when (mode) {
            StereoMode.INDEPENDENT -> {
                for (channel in channels.indices) {
                    for (i in 0 until blockSize) {
                        channels[channel][i] = checkedInt(
                            encoded[channel][i],
                            bitsPerSample,
                            "a FLAC sample",
                            at,
                        )
                    }
                }
            }

            StereoMode.LEFT_SIDE -> {
                val encodedLeft = encoded[0]
                val encodedSide = encoded[1]
                val left = channels[0]
                val right = channels[1]
                for (i in 0 until blockSize) {
                    left[i] = checkedInt(
                        encodedLeft[i],
                        bitsPerSample,
                        "a decorrelated FLAC left-channel sample",
                        at,
                    )
                    right[i] = checkedInt(
                        encodedLeft[i] - encodedSide[i],
                        bitsPerSample,
                        "a decorrelated FLAC right-channel sample",
                        at,
                    )
                }
            }

            StereoMode.RIGHT_SIDE -> {
                val encodedSide = encoded[0]
                val encodedRight = encoded[1]
                val left = channels[0]
                val right = channels[1]
                for (i in 0 until blockSize) {
                    left[i] = checkedInt(
                        encodedSide[i] + encodedRight[i],
                        bitsPerSample,
                        "a decorrelated FLAC left-channel sample",
                        at,
                    )
                    right[i] = checkedInt(
                        encodedRight[i],
                        bitsPerSample,
                        "a decorrelated FLAC right-channel sample",
                        at,
                    )
                }
            }

            StereoMode.MID_SIDE -> {
                val encodedMid = encoded[0]
                val encodedSide = encoded[1]
                val left = channels[0]
                val right = channels[1]
                for (i in 0 until blockSize) {
                    val s = encodedSide[i]
                    val m = (encodedMid[i] shl 1) or (s and 1L)
                    left[i] = checkedInt(
                        (m + s) shr 1,
                        bitsPerSample,
                        "a decorrelated FLAC left-channel sample",
                        at,
                    )
                    right[i] = checkedInt(
                        (m - s) shr 1,
                        bitsPerSample,
                        "a decorrelated FLAC right-channel sample",
                        at,
                    )
                }
            }
        }
    }

    private fun checkedInt(value: Long, bits: Int, what: String, at: Long): Int {
        val minimum = -(1L shl (bits - 1))
        val maximum = (1L shl (bits - 1)) - 1
        if (value !in minimum..maximum) {
            throw CorruptStreamException("$what does not fit in $bits bits", at)
        }
        return value.toInt()
    }
}

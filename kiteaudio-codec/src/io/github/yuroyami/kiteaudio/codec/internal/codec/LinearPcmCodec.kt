package io.github.yuroyami.kiteaudio.codec.internal.codec

import io.github.yuroyami.kiteaudio.codec.Dither
import io.github.yuroyami.kiteaudio.codec.Pcm
import kotlin.math.roundToInt

/**
 * How a container stores one uncompressed sample.
 *
 * The three axes are width, byte order, and whether the value is signed. They
 * are independent, and containers pick different combinations: WAV stores
 * 8-bit unsigned but 16-bit signed, AIFF stores everything signed and
 * big-endian, and AIFF-C `sowt` is AIFF with little-endian samples.
 */
internal data class PcmLayout(
    /** Significant bits per sample. Integer PCM may use any width from 1 to 32. */
    val bitDepth: Int,
    /** True for little-endian storage, false for big-endian. */
    val littleEndian: Boolean,
    /** True when the stored integers are signed. Ignored when [isFloat]. */
    val signed: Boolean,
    /** True when samples are IEEE 754 floats rather than integers. */
    val isFloat: Boolean = false,
    /** Bytes occupied by one sample, which may exceed the significant width. */
    val storageBytes: Int = (bitDepth + 7) / 8,
    /** Whether significant integer bits sit at the high end of their storage word. */
    val highAligned: Boolean = false,
) {
    init {
        if (isFloat) {
            require(bitDepth == 32 || bitDepth == 64) {
                "float PCM is 32 or 64 bits, not $bitDepth"
            }
            require(storageBytes == bitDepth / 8) {
                "$bitDepth-bit float PCM occupies ${bitDepth / 8} bytes, not $storageBytes"
            }
            require(!highAligned) { "floating-point PCM cannot be high-aligned" }
        } else {
            require(bitDepth in 1..32) {
                "integer PCM is 1 to 32 bits, not $bitDepth"
            }
            require(storageBytes in ((bitDepth + 7) / 8)..4) {
                "$bitDepth-bit integer PCM cannot occupy $storageBytes bytes"
            }
        }
    }

    /** Bytes one stored sample occupies. */
    val bytesPerSample: Int get() = storageBytes

    /** How this layout is described in an error message. */
    val displayName: String get() = when {
        isFloat -> "${bitDepth}-bit float"
        signed -> "${bitDepth}-bit signed"
        else -> "${bitDepth}-bit unsigned"
    }
}

/**
 * Uncompressed PCM in any of the widths and byte orders the containers use.
 *
 * One block is one frame, so a container can seek to any sample by
 * multiplying.
 */
internal class LinearPcmCodec(
    override val channels: Int,
    val layout: PcmLayout,
    /** Noise added before rounding when encoding. Ignored when decoding. */
    private val dither: Dither = Dither.None,
) : SampleCodec, SampleEncoder {

    override val blockBytes: Int = layout.bytesPerSample * channels

    override val framesPerBlock: Int = 1

    override val storedBitDepth: Int? = if (layout.isFloat) null else layout.bitDepth

    /** The width of a sample that fills its bytes and needs no change of sign past 8 bits, or 0. */
    private val plainWidth: Int = when {
        layout.isFloat || layout.bitDepth != layout.storageBytes * 8 -> 0
        layout.signed || layout.bitDepth == 8 -> layout.bitDepth
        else -> 0
    }

    override fun decode(
        src: ByteArray,
        srcOffset: Int,
        blocks: Int,
        out: FloatArray,
        outOffset: Int,
    ): Int {
        val samples = blocks * channels
        var input = srcOffset
        var output = outOffset
        val step = layout.bytesPerSample
        if (layout.isFloat) {
            if (layout.bitDepth == 32) {
                repeat(samples) {
                    out[output++] = Float.fromBits(readInt32(src, input, layout.littleEndian))
                    input += step
                }
            } else {
                repeat(samples) {
                    out[output++] = Double.fromBits(readInt64(src, input, layout.littleEndian))
                        .toFloat()
                    input += step
                }
            }
            return blocks
        }
        val scale = (1.0 / integerScale(layout.bitDepth)).toFloat()
        readIntSamples(src, srcOffset, samples) { index, value -> out[outOffset + index] = value * scale }
        return blocks
    }

    override fun decodeInt(
        src: ByteArray,
        srcOffset: Int,
        blocks: Int,
        out: IntArray,
        outOffset: Int,
    ): Int {
        if (layout.isFloat) {
            throw UnsupportedOperationException("float PCM has no exact integer form")
        }
        readIntSamples(src, srcOffset, blocks * channels) { index, value -> out[outOffset + index] = value }
        return blocks
    }

    override fun encode(
        src: FloatArray,
        srcOffset: Int,
        frames: Int,
        out: ByteArray,
        outOffset: Int,
    ): Int {
        val samples = frames * channels
        var input = srcOffset
        var output = outOffset
        if (layout.isFloat) {
            if (layout.bitDepth == 32) {
                repeat(samples) {
                    writeInt32(out, output, src[input++].toRawBits(), layout.littleEndian)
                    output += 4
                }
            } else {
                repeat(samples) {
                    writeInt64(out, output, src[input++].toDouble().toRawBits(), layout.littleEndian)
                    output += 8
                }
            }
            return samples * layout.bytesPerSample
        }
        val scale = integerScale(layout.bitDepth)
        val min = integerMinimum(layout.bitDepth)
        val max = integerMaximum(layout.bitDepth)
        when (val d = dither) {
            Dither.None -> writeIntSamples(out, outOffset, samples) { index ->
                quantise(src[srcOffset + index].toDouble() * scale, min, max)
            }
            is Dither.Tpdf -> writeIntSamples(out, outOffset, samples) { index ->
                quantise(src[srcOffset + index].toDouble() * scale + d.nextSample().toDouble(), min, max)
            }
        }
        return samples * layout.bytesPerSample
    }

    /** Encodes samples that are already integers of the layout's depth. */
    fun encodeInt(
        src: IntArray,
        srcOffset: Int,
        frames: Int,
        out: ByteArray,
        outOffset: Int,
    ): Int {
        require(!layout.isFloat) { "encodeInt is for integer layouts only" }
        val samples = frames * channels
        writeIntSamples(out, outOffset, samples) { index -> src[srcOffset + index] }
        return samples * layout.bytesPerSample
    }

    /**
     * Reads [samples] integers from [src] at [srcOffset] and hands each to
     * [store] with its index.
     *
     * The layout is looked at once for each call. Samples that fill 1 to 4
     * bytes, which is what nearly every file holds, get a loop of their own.
     * Only a layout with padding bits, or unsigned samples wider than a byte,
     * takes the general path.
     */
    private inline fun readIntSamples(src: ByteArray, srcOffset: Int, samples: Int, store: (index: Int, value: Int) -> Unit) {
        val littleEndian = layout.littleEndian
        val step = layout.bytesPerSample
        when (plainWidth) {
            8 -> {
                // Flipping the top bit of an unsigned byte subtracts the midpoint.
                val flip = if (layout.signed) 0 else 0x80
                for (i in 0 until samples) store(i, (src[srcOffset + i].toInt() xor flip).toByte().toInt())
            }
            16 -> if (littleEndian) {
                for (i in 0 until samples) store(i, readInt16(src, srcOffset + 2 * i, littleEndian = true))
            } else {
                for (i in 0 until samples) store(i, readInt16(src, srcOffset + 2 * i, littleEndian = false))
            }
            24 -> if (littleEndian) {
                for (i in 0 until samples) store(i, readInt24(src, srcOffset + 3 * i, littleEndian = true))
            } else {
                for (i in 0 until samples) store(i, readInt24(src, srcOffset + 3 * i, littleEndian = false))
            }
            32 -> if (littleEndian) {
                for (i in 0 until samples) store(i, readInt32(src, srcOffset + 4 * i, littleEndian = true))
            } else {
                for (i in 0 until samples) store(i, readInt32(src, srcOffset + 4 * i, littleEndian = false))
            }
            else -> for (i in 0 until samples) store(i, readPaddedSample(src, srcOffset + step * i))
        }
    }

    /** Writes [samples] integers, each from [value] by its index, into [out] at [outOffset]. */
    private inline fun writeIntSamples(out: ByteArray, outOffset: Int, samples: Int, value: (index: Int) -> Int) {
        val littleEndian = layout.littleEndian
        val step = layout.bytesPerSample
        when (plainWidth) {
            8 -> {
                val flip = if (layout.signed) 0 else 0x80
                for (i in 0 until samples) out[outOffset + i] = (value(i) xor flip).toByte()
            }
            16 -> if (littleEndian) {
                for (i in 0 until samples) writeInt16(out, outOffset + 2 * i, value(i), littleEndian = true)
            } else {
                for (i in 0 until samples) writeInt16(out, outOffset + 2 * i, value(i), littleEndian = false)
            }
            24 -> if (littleEndian) {
                for (i in 0 until samples) writeInt24(out, outOffset + 3 * i, value(i), littleEndian = true)
            } else {
                for (i in 0 until samples) writeInt24(out, outOffset + 3 * i, value(i), littleEndian = false)
            }
            32 -> if (littleEndian) {
                for (i in 0 until samples) writeInt32(out, outOffset + 4 * i, value(i), littleEndian = true)
            } else {
                for (i in 0 until samples) writeInt32(out, outOffset + 4 * i, value(i), littleEndian = false)
            }
            else -> for (i in 0 until samples) writePaddedSample(out, outOffset + step * i, value(i))
        }
    }

    private fun readPaddedSample(src: ByteArray, at: Int): Int {
        var raw = 0
        if (layout.littleEndian) {
            for (index in layout.storageBytes - 1 downTo 0) {
                raw = (raw shl 8) or (src[at + index].toInt() and 0xFF)
            }
        } else {
            for (index in 0 until layout.storageBytes) {
                raw = (raw shl 8) or (src[at + index].toInt() and 0xFF)
            }
        }
        // The significant bits go to the top of the word, and come back down with their sign.
        val unused = 32 - layout.bitDepth
        val top = if (layout.highAligned) raw shl (32 - layout.storageBytes * 8) else raw shl unused
        return (if (layout.signed) top else top xor Int.MIN_VALUE) shr unused
    }

    private fun writePaddedSample(out: ByteArray, at: Int, value: Int) {
        val unused = 32 - layout.bitDepth
        var raw = value shl unused
        if (!layout.signed) raw = raw xor Int.MIN_VALUE
        raw = if (layout.highAligned) raw ushr unused shl (layout.storageBytes * 8 - layout.bitDepth) else raw ushr unused
        for (index in 0 until layout.storageBytes) {
            val byte = if (layout.littleEndian) index else layout.storageBytes - 1 - index
            out[at + index] = (raw ushr (8 * byte)).toByte()
        }
    }
}

private fun integerScale(bitDepth: Int): Double = (1L shl (bitDepth - 1)).toDouble()

private fun integerMinimum(bitDepth: Int): Int = -(1L shl (bitDepth - 1)).toInt()

private fun integerMaximum(bitDepth: Int): Int = ((1L shl (bitDepth - 1)) - 1).toInt()

/**
 * Rounds [value], a sample in steps of the integer grid with its dither, onto
 * the grid, clamping anything outside [min] to [max].
 *
 * It is a Double: a Float has no room for the noise under a loud 24-bit
 * sample, nor for a 32-bit integer, and Kotlin/JS does not round to Float.
 */
private fun quantise(value: Double, min: Int, max: Int): Int {
    if (value.isNaN()) return 0
    val r = value.roundToInt()
    return if (r < min) min else if (r > max) max else r
}

private fun readInt16(src: ByteArray, at: Int, littleEndian: Boolean): Int {
    val a = src[at].toInt() and 0xFF
    val b = src[at + 1].toInt() and 0xFF
    val raw = if (littleEndian) a or (b shl 8) else (a shl 8) or b
    return raw.toShort().toInt()
}

private fun readInt24(src: ByteArray, at: Int, littleEndian: Boolean): Int {
    val a = src[at].toInt() and 0xFF
    val b = src[at + 1].toInt() and 0xFF
    val c = src[at + 2].toInt() and 0xFF
    val raw = if (littleEndian) a or (b shl 8) or (c shl 16) else (a shl 16) or (b shl 8) or c
    // Sign-extend from bit 23.
    return (raw shl 8) shr 8
}

private fun readInt32(src: ByteArray, at: Int, littleEndian: Boolean): Int {
    val a = src[at].toInt() and 0xFF
    val b = src[at + 1].toInt() and 0xFF
    val c = src[at + 2].toInt() and 0xFF
    val d = src[at + 3].toInt() and 0xFF
    return if (littleEndian) {
        a or (b shl 8) or (c shl 16) or (d shl 24)
    } else {
        (a shl 24) or (b shl 16) or (c shl 8) or d
    }
}

private fun readInt64(src: ByteArray, at: Int, littleEndian: Boolean): Long {
    var result = 0L
    if (littleEndian) {
        for (i in 7 downTo 0) result = (result shl 8) or (src[at + i].toLong() and 0xFF)
    } else {
        for (i in 0 until 8) result = (result shl 8) or (src[at + i].toLong() and 0xFF)
    }
    return result
}

private fun writeInt16(out: ByteArray, at: Int, value: Int, littleEndian: Boolean) {
    if (littleEndian) {
        out[at] = value.toByte()
        out[at + 1] = (value ushr 8).toByte()
    } else {
        out[at] = (value ushr 8).toByte()
        out[at + 1] = value.toByte()
    }
}

private fun writeInt24(out: ByteArray, at: Int, value: Int, littleEndian: Boolean) {
    if (littleEndian) {
        out[at] = value.toByte()
        out[at + 1] = (value ushr 8).toByte()
        out[at + 2] = (value ushr 16).toByte()
    } else {
        out[at] = (value ushr 16).toByte()
        out[at + 1] = (value ushr 8).toByte()
        out[at + 2] = value.toByte()
    }
}

private fun writeInt32(out: ByteArray, at: Int, value: Int, littleEndian: Boolean) {
    if (littleEndian) {
        out[at] = value.toByte()
        out[at + 1] = (value ushr 8).toByte()
        out[at + 2] = (value ushr 16).toByte()
        out[at + 3] = (value ushr 24).toByte()
    } else {
        out[at] = (value ushr 24).toByte()
        out[at + 1] = (value ushr 16).toByte()
        out[at + 2] = (value ushr 8).toByte()
        out[at + 3] = value.toByte()
    }
}

private fun writeInt64(out: ByteArray, at: Int, value: Long, littleEndian: Boolean) {
    if (littleEndian) {
        for (i in 0 until 8) out[at + i] = (value ushr (8 * i)).toByte()
    } else {
        for (i in 0 until 8) out[at + i] = (value ushr (8 * (7 - i))).toByte()
    }
}

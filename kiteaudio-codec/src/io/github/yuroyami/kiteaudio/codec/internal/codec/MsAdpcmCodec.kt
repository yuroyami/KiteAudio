package io.github.yuroyami.kiteaudio.codec.internal.codec

import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import kotlin.math.abs

/**
 * Microsoft ADPCM, the other four-bit coding WAV carries.
 *
 * Where IMA predicts from the previous sample alone, this one predicts from
 * the two previous samples with a pair of coefficients chosen per block. The
 * file may carry its own coefficient sets in the format header; the seven
 * standard ones are used when it does not.
 *
 * Block layout, per channel first and then interleaved nibbles: one byte of
 * coefficient set index per channel, then a 16-bit delta per channel, then the
 * second sample and the first sample per channel. The first two frames of the
 * block therefore come out of the header, and the nibbles that follow are
 * high nibble first.
 */
internal class MsAdpcmCodec(
    override val channels: Int,
    override val blockBytes: Int,
    /** Coefficient pairs, scaled by 256. */
    private val coefficients: Array<IntArray> = STANDARD_COEFFICIENTS,
) : SampleCodec, SampleEncoder {

    init {
        val header = 7 * channels
        if (blockBytes <= header) {
            throw CorruptStreamException(
                "a Microsoft ADPCM block of $blockBytes bytes cannot hold the " +
                    "$header-byte header for $channels channels",
            )
        }
    }

    override val framesPerBlock: Int = 2 + (blockBytes - 7 * channels) * 2 / channels

    override val storedBitDepth: Int? = null

    override fun decode(
        src: ByteArray,
        srcOffset: Int,
        blocks: Int,
        out: FloatArray,
        outOffset: Int,
    ): Int {
        var output = outOffset
        for (block in 0 until blocks) {
            decodeOneBlock(src, srcOffset + block * blockBytes, out, output)
            output += framesPerBlock * channels
        }
        return blocks * framesPerBlock
    }

    override fun decodeInt(
        src: ByteArray,
        srcOffset: Int,
        blocks: Int,
        out: IntArray,
        outOffset: Int,
    ): Int {
        throw UnsupportedOperationException("ADPCM is lossy and has no exact integer form")
    }

    private fun decodeOneBlock(src: ByteArray, at: Int, out: FloatArray, outOffset: Int) {
        var read = at
        val coefficient1 = IntArray(channels)
        val coefficient2 = IntArray(channels)
        val delta = IntArray(channels)
        val sample1 = IntArray(channels)
        val sample2 = IntArray(channels)

        for (c in 0 until channels) {
            val index = src[read++].toInt() and 0xFF
            if (index >= coefficients.size) {
                throw CorruptStreamException(
                    "Microsoft ADPCM coefficient set $index is beyond the " +
                        "${coefficients.size} the file declares",
                    (read - 1).toLong(),
                )
            }
            coefficient1[c] = coefficients[index][0]
            coefficient2[c] = coefficients[index][1]
        }
        for (c in 0 until channels) {
            delta[c] = readInt16Le(src, read)
            read += 2
        }
        for (c in 0 until channels) {
            sample1[c] = readInt16Le(src, read)
            read += 2
        }
        for (c in 0 until channels) {
            sample2[c] = readInt16Le(src, read)
            read += 2
        }

        // The header's two samples are the first two frames, oldest first.
        var write = outOffset
        for (c in 0 until channels) out[write++] = sample2[c] * (1f / 32_768f)
        for (c in 0 until channels) out[write++] = sample1[c] * (1f / 32_768f)

        val remaining = framesPerBlock - 2
        for (frame in 0 until remaining) {
            for (c in 0 until channels) {
                val nibbleIndex = frame * channels + c
                val byte = src[read + (nibbleIndex shr 1)].toInt() and 0xFF
                val nibble = if (nibbleIndex and 1 == 0) byte shr 4 else byte and 0x0F
                val signed = if (nibble >= 8) nibble - 16 else nibble

                var predictor = predict(
                    sample1[c],
                    sample2[c],
                    coefficient1[c],
                    coefficient2[c],
                )
                predictor += signed * delta[c]
                if (predictor > 32_767) predictor = 32_767
                if (predictor < -32_768) predictor = -32_768

                sample2[c] = sample1[c]
                sample1[c] = predictor
                delta[c] = adaptDelta(delta[c], nibble)

                out[write++] = predictor * (1f / 32_768f)
            }
        }
    }

    override fun encode(
        src: FloatArray,
        srcOffset: Int,
        frames: Int,
        out: ByteArray,
        outOffset: Int,
    ): Int {
        require(frames in 2..framesPerBlock) {
            "a block holds 2..$framesPerBlock frames, not $frames"
        }
        val pcm = IntArray(framesPerBlock * channels)
        for (i in 0 until frames * channels) {
            pcm[i] = clampToInt16(src[srcOffset + i])
        }

        var write = outOffset
        val search = CodeSearch(framesPerBlock - 2)
        val chosen = Array(channels) { c -> bestCoding(pcm, c, search) }
        for (c in 0 until channels) out[write++] = chosen[c].set.toByte()
        for (c in 0 until channels) {
            writeInt16Le(out, write, chosen[c].startingDelta)
            write += 2
        }
        for (frame in 1 downTo 0) {
            for (c in 0 until channels) {
                writeInt16Le(out, write, pcm[frame * channels + c])
                write += 2
            }
        }

        val remaining = framesPerBlock - 2
        var pending = 0
        var pendingHigh = true
        for (frame in 0 until remaining) {
            for (c in 0 until channels) {
                val code = chosen[c].codes[frame].toInt()
                if (pendingHigh) {
                    pending = code shl 4
                    pendingHigh = false
                } else {
                    out[write++] = (pending or code).toByte()
                    pendingHigh = true
                }
            }
        }
        if (!pendingHigh) out[write++] = pending.toByte()
        return blockBytes
    }

    /** One channel of a block, coded with one coefficient set. */
    private class Coding(val set: Int, val startingDelta: Int, val codes: ByteArray)

    /**
     * Codes one channel of a block with each of [roundingFreeSets] in the
     * plain way, and then looks for better codes with the set that came
     * closest to the source. The first of two equally good sets wins, so
     * silence keeps set 0.
     */
    private fun bestCoding(pcm: IntArray, channel: Int, search: CodeSearch): Coding {
        var best = 0
        var least = Double.POSITIVE_INFINITY
        for (set in roundingFreeSets) {
            val error = search.run(pcm, channels, channel, coefficients[set], startingDelta(pcm, channel, set), 1, least)
            if (error < least) {
                least = error
                best = set
            }
        }
        val delta = startingDelta(pcm, channel, best)
        search.run(pcm, channels, channel, coefficients[best], delta, PATHS, Double.POSITIVE_INFINITY)
        return Coding(best, delta, search.codes())
    }

    /**
     * The coefficient sets the encoder chooses from: those of whole numbers.
     *
     * With any other the prediction has a fraction, which ffmpeg drops
     * towards zero and sox towards minus infinity. The predictor feeds on
     * itself, so within a block the two drift apart, in set 3 by hundreds of
     * steps of a 16-bit sample. An encoder cannot know who will decode.
     */
    private val roundingFreeSets: List<Int> = coefficients.indices.filter { set -> coefficients[set].all { it % 256 == 0 } }

    /**
     * Picks a starting delta from how far coefficient [set] is off at the
     * first sample it predicts.
     *
     * The delta adapts quickly, so the only thing this has to avoid is
     * starting so small that the first few samples cannot be reached.
     */
    private fun startingDelta(pcm: IntArray, channel: Int, set: Int): Int {
        if (pcm.size <= 2 * channels + channel) return 16
        val predicted = predict(pcm[channels + channel], pcm[channel], coefficients[set][0], coefficients[set][1])
        return (abs(pcm[2 * channels + channel] - predicted) / 4).coerceIn(16, 16_384)
    }

    /**
     * Finds codes for one channel of a block, [length] samples behind the two
     * in its header.
     *
     * A code decides the next step size as well as its own sample, so the
     * nearest code now can cost more later. The search therefore carries the
     * best few ways of coding the block so far, tries the nearest code and its
     * two neighbors behind each, and keeps the best again.
     */
    private class CodeSearch(private val length: Int) {
        private var paths = Paths()
        private var next = Paths()

        /** For each sample and path the code, below the number of the path it continues. */
        private val history = ByteArray(length * PATHS)

        /**
         * Carries [width] paths through the block, where 1 takes the nearest
         * code each time, and returns the sum of the squared errors of the
         * best. Gives up with a number no less than [limit] once it is sure
         * to reach that.
         */
        fun run(
            pcm: IntArray, channels: Int, channel: Int, coefficients: IntArray, startingDelta: Int, width: Int, limit: Double,
        ): Double {
            val coefficient1 = coefficients[0]
            val coefficient2 = coefficients[1]
            paths.width = width
            next.width = width
            paths.count = 0
            paths.offer(pcm[channels + channel], pcm[channel], startingDelta, 0.0, 0)
            for (i in 0 until length) {
                val target = pcm[(i + 2) * channels + channel]
                val from = paths
                val to = next
                to.count = 0
                for (path in 0 until from.count) {
                    val delta = from.delta[path]
                    val predictor = predict(from.sample1[path], from.sample2[path], coefficient1, coefficient2)
                    val nearest = roundedDivide(target - predictor, delta).coerceIn(-8, 7)
                    for (nibble in maxOf(nearest - 1, -8)..minOf(nearest + 1, 7)) {
                        val sample = (predictor + nibble * delta).coerceIn(-32_768, 32_767)
                        val off = (target - sample).toDouble()
                        val code = nibble and 0x0F
                        to.offer(sample, from.sample1[path], adaptDelta(delta, code), from.error[path] + off * off, (path shl 4) or code)
                    }
                }
                if (to.error[0] >= limit) return to.error[0]
                to.step.copyInto(history, i * PATHS)
                paths = to
                next = from
            }
            return paths.error[0]
        }

        /** The codes of the best path, a nibble in each byte. */
        fun codes(): ByteArray {
            val codes = ByteArray(length)
            var path = 0
            for (i in length - 1 downTo 0) {
                val step = history[i * PATHS + path].toInt()
                codes[i] = (step and 0x0F).toByte()
                path = step shr 4
            }
            return codes
        }
    }

    /** Up to [width] decoder states with the error it took to get to each, the least first. */
    private class Paths {
        var width = PATHS
        var count = 0
        val sample1 = IntArray(PATHS)
        val sample2 = IntArray(PATHS)
        val delta = IntArray(PATHS)
        val error = DoubleArray(PATHS)
        val step = ByteArray(PATHS)

        /** Adds a state unless [width] better ones are here. Of two ways to the same state only the better stays. */
        fun offer(newSample1: Int, newSample2: Int, newDelta: Int, newError: Double, newStep: Int) {
            if (count == width && error[width - 1] <= newError) return
            var gap = 0
            while (gap < count && !(sample1[gap] == newSample1 && delta[gap] == newDelta && sample2[gap] == newSample2)) gap++
            if (gap < count) {
                if (error[gap] <= newError) return
            } else if (count < width) {
                count++
            } else {
                gap = width - 1
            }
            while (gap > 0 && error[gap - 1] > newError) {
                sample1[gap] = sample1[gap - 1]
                sample2[gap] = sample2[gap - 1]
                delta[gap] = delta[gap - 1]
                error[gap] = error[gap - 1]
                step[gap] = step[gap - 1]
                gap--
            }
            sample1[gap] = newSample1
            sample2[gap] = newSample2
            delta[gap] = newDelta
            error[gap] = newError
            step[gap] = newStep.toByte()
        }
    }

    internal companion object {

        /** The most ways of coding a block the encoder follows at once. */
        private const val PATHS = 4

        /**
         * The seven coefficient pairs every decoder knows, scaled by 256.
         *
         * A file may declare its own set in the format header, in which case
         * those are used instead. In practice almost every file uses these.
         */
        val STANDARD_COEFFICIENTS: Array<IntArray> = arrayOf(
            intArrayOf(256, 0),
            intArrayOf(512, -256),
            intArrayOf(0, 0),
            intArrayOf(192, 64),
            intArrayOf(240, 0),
            intArrayOf(460, -208),
            intArrayOf(392, -232),
        )

        /** Delta adaptation, indexed by nibble, scaled by 256. */
        val ADAPTATION: IntArray = intArrayOf(
            230, 230, 230, 230, 307, 409, 512, 614,
            768, 614, 512, 409, 307, 230, 230, 230,
        )
    }
}

private fun readInt16Le(src: ByteArray, at: Int): Int {
    val low = src[at].toInt() and 0xFF
    val high = src[at + 1].toInt() and 0xFF
    return (low or (high shl 8)).toShort().toInt()
}

private fun writeInt16Le(out: ByteArray, at: Int, value: Int) {
    out[at] = value.toByte()
    out[at + 1] = (value shr 8).toByte()
}

private fun roundedDivide(numerator: Int, denominator: Int): Int {
    if (denominator == 0) return 0
    return if (numerator >= 0) {
        (numerator + denominator / 2) / denominator
    } else {
        -((-numerator + denominator / 2) / denominator)
    }
}

/**
 * The step size for the next sample, from the current one and the code just
 * read.
 *
 * The specification multiplies by the adaptation factor and then divides by
 * 256, with a floor of 16. Nothing in it stops a run of large codes from
 * tripling the step every sample, and a 32-bit product then wraps negative and
 * the floor turns a huge step into a tiny one. So the step is held to the
 * largest value whose next product still fits in 32 bits, which is also what
 * ffmpeg's decoder does sample for sample. A
 * step that large already drives every nonzero code to full scale, so the
 * bound changes nothing a real encoder could produce. It also keeps the
 * predictor correction, at most eight steps, inside an `Int`.
 */
private fun adaptDelta(delta: Int, code: Int): Int =
    ((MsAdpcmCodec.ADAPTATION[code] * delta) shr 8).coerceIn(MIN_DELTA, MAX_DELTA)

private const val MIN_DELTA: Int = 16

/** The largest step whose product with the largest adaptation factor fits in 32 bits. */
private const val MAX_DELTA: Int = Int.MAX_VALUE / 768

private fun predict(sample1: Int, sample2: Int, coefficient1: Int, coefficient2: Int): Int {
    // Signed 8.8 prediction truncates towards zero; a shift floors negative sums.
    // The samples and coefficients are 16 bits wide, so each product fits in 32 bits, but
    // their sum may not. A Double holds it exactly, and is cheap in Kotlin/JS, where a Long is an object.
    return (((sample1 * coefficient1).toDouble() + (sample2 * coefficient2).toDouble()) / 256.0).toInt()
}

private fun clampToInt16(value: Float): Int {
    if (value.isNaN()) return 0
    val scaled = value * 32_768f
    return when {
        scaled <= -32_768f -> -32_768
        scaled >= 32_767f -> 32_767
        else -> kotlin.math.round(scaled).toInt()
    }
}

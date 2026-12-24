package io.github.yuroyami.kiteaudio.codec.internal.mpeg

import kotlin.math.PI
import kotlin.math.cos

/**
 * The synthesis filterbank all three MPEG audio layers share.
 *
 * Thirty-two subband values go in and thirty-two samples come out, and the
 * running history is what makes it a filter rather than a transform: each
 * output sample is a weighted sum over the last sixteen blocks, which is what
 * gives the subbands their sharp edges. It is also the expensive part of every
 * MPEG audio decoder, and the reason they are written the way they are.
 *
 * The three layers differ only in how many times they call it per frame and in
 * what they did to the subband values first. Layer I calls it twelve times,
 * Layer II thirty-six, and Layer III eighteen per granule.
 *
 * Written from ISO/IEC 11172-3 clause 2.4.3.2, which Layers II and III both
 * refer back to rather than restating.
 */
internal class PolyphaseFilter(private val channels: Int) {

    private val history = Array(channels) { DoubleArray(1024) }
    private val historyAt = IntArray(channels)
    private val slot = DoubleArray(32)
    private val half = DoubleArray(16)
    private val quarter = DoubleArray(8)
    private val coefficients = DoubleArray(32)

    fun reset() {
        for (channel in 0 until channels) {
            history[channel].fill(0.0)
            historyAt[channel] = 0
        }
    }

    /**
     * Runs one step of the filterbank.
     *
     * [input] is read at `inOffset + subband * inStride`, which lets a caller
     * hand over either thirty-two values in a row or one value from each of
     * thirty-two blocks without copying first. The samples are written at
     * `outOffset + i * outStride`, so an interleaved buffer needs no copy
     * either.
     */
    fun step(
        input: DoubleArray,
        inOffset: Int,
        inStride: Int,
        channel: Int,
        out: FloatArray,
        outOffset: Int,
        outStride: Int,
    ) {
        for (subband in 0 until 32) slot[subband] = input[inOffset + subband * inStride]

        transform()
        // The matrixing step's outputs are cos((16 + i)(2k + 1)π/64) sums, each a coefficient of the transform
        // or its negative. A step starts at a multiple of 64, so its 64 outputs never wrap.
        val buffer = history[channel]
        val at = (historyAt[channel] - 64) and 1023
        for (i in 0 until 16) buffer[at + i] = coefficients[16 + i]
        buffer[at + 16] = 0.0
        for (i in 17 until 48) buffer[at + i] = -coefficients[48 - i]
        for (i in 48 until 64) buffer[at + i] = -coefficients[i - 48]

        // The window runs over sixteen half-blocks of the history, taken from
        // alternating halves of each pair of blocks. That shuffle is what the
        // standard writes as building U from V.
        val window = Mp3Tables.SYNTHESIS_WINDOW
        var write = outOffset
        for (j in 0 until 32) {
            var even = 0.0
            var odd = 0.0
            for (m in 0 until 8) {
                val base = at + (m shl 7)
                even += buffer[(base + j) and 1023] * window[j + 64 * m]
                odd += buffer[(base + 96 + j) and 1023] * window[j + 32 + 64 * m]
            }
            out[write] = (even + odd).toFloat()
            write += outStride
        }
        historyAt[channel] = at
    }

    /**
     * The 32 sums of `slot[k] * cos(n(2k + 1)π/64)` into [coefficients].
     *
     * An even `n` weighs the last input like the first and an odd one like its
     * negative, so half the inputs do for each once they are added or
     * subtracted in pairs. The even ones fold the same way once more.
     */
    private fun transform() {
        for (k in 0 until 8) {
            val outer = slot[k] + slot[31 - k]
            val inner = slot[15 - k] + slot[16 + k]
            quarter[k] = outer + inner
            half[k] = outer - inner
        }
        for (n in 0 until 8) {
            coefficients[4 * n] = sum(quarter, FOURTHS, n * 8, 8)
            coefficients[4 * n + 2] = sum(half, SECONDS, n * 8, 8)
        }
        for (k in 0 until 16) half[k] = slot[k] - slot[31 - k]
        for (n in 0 until 16) coefficients[2 * n + 1] = sum(half, ODDS, n * 16, 16)
    }

    /**
     * Four running sums instead of one, which would make each addition wait
     * for the one before. The order of the additions is not part of the
     * standard's definition, and the difference is far below a float.
     */
    private fun sum(values: DoubleArray, matrix: DoubleArray, row: Int, count: Int): Double {
        var s0 = 0.0
        var s1 = 0.0
        var s2 = 0.0
        var s3 = 0.0
        var k = 0
        while (k < count) {
            s0 += values[k] * matrix[row + k]
            s1 += values[k + 1] * matrix[row + k + 1]
            s2 += values[k + 2] * matrix[row + k + 2]
            s3 += values[k + 3] * matrix[row + k + 3]
            k += 4
        }
        return (s0 + s1) + (s2 + s3)
    }

    private companion object {
        /** The rows of the transform for `n` a multiple of 4, for the other even `n`, and for the odd ones. */
        val FOURTHS = DoubleArray(8 * 8) { cosine(4 * (it / 8), it % 8) }
        val SECONDS = DoubleArray(8 * 8) { cosine(4 * (it / 8) + 2, it % 8) }
        val ODDS = DoubleArray(16 * 16) { cosine(2 * (it / 16) + 1, it % 16) }

        fun cosine(n: Int, k: Int): Double = cos(n * (2 * k + 1) * PI / 64.0)
    }
}

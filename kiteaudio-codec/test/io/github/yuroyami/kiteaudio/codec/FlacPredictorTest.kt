package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.bits.BitWriterMsb
import io.github.yuroyami.kiteaudio.codec.internal.flac.FlacCrc
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull

/**
 * Frames written by hand with predictors no encoder would choose, so that every width of sum and residual the
 * decoder has a path of its own for is decoded, and compared with the samples the frame was made from.
 */
class FlacPredictorTest {

    private class Predictor(val coefficients: IntArray, val shift: Int)

    @Test
    fun everyWidthOfPredictorSumGivesBackTheSamples() {
        val random = Random(338)
        for (depth in intArrayOf(8, 12, 16, 20, 24, 32)) for (precision in intArrayOf(5, 10, 15)) for (order in intArrayOf(1, 2, 8, 12, 13, 32)) {
            val reach = 1 shl (precision - 1)
            // Shifts that scale the prediction down to a sample, and none, which makes the residual far wider than one.
            for (shift in intArrayOf(precision - 1, 0)) {
                val channels = List(2) { samples(random, depth, 200) }
                val predictors = List(2) { Predictor(IntArray(order) { random.nextInt(-reach, reach) }, shift) }
                assertDecodes("$depth-bit, order $order, precision $precision, shift $shift", depth, 1, channels, channels, predictors)
            }
        }
    }

    @Test
    fun everyStereoModeGivesBackTheSamples() {
        val random = Random(41)
        for (depth in intArrayOf(8, 16, 24, 32)) {
            val left = samples(random, depth, 200)
            val right = samples(random, depth, 200)
            val side = LongArray(200) { left[it] - right[it] }
            val mid = LongArray(200) { (left[it] + right[it]) shr 1 }
            val predictors = List(2) { Predictor(intArrayOf(-16_000, 9_000), 14) }
            val expected = listOf(left, right)
            assertDecodes("$depth-bit left and side", depth, 8, listOf(left, side), expected, predictors)
            assertDecodes("$depth-bit side and right", depth, 9, listOf(side, right), expected, predictors)
            assertDecodes("$depth-bit mid and side", depth, 10, listOf(mid, side), expected, predictors)
        }
    }

    @Test
    fun aSampleOutOfRangeIsDamageHoweverFarOut() {
        for (depth in intArrayOf(8, 16, 24)) {
            val limit = 1L shl (depth - 1)
            for (beyond in longArrayOf(limit, 2 * limit, 1L shl 30, 1L shl 31, 1L shl 32, (1L shl 32) + 5, 1L shl 33)) {
                for (coefficient in intArrayOf(1, 16_383)) {
                    for (value in longArrayOf(beyond, -beyond - 1)) {
                        val samples = LongArray(200).also { it[100] = value }
                        val file = file(depth, 0, listOf(samples), listOf(Predictor(intArrayOf(coefficient), 0)))
                        assertFailsWith<CorruptStreamException>("$value at $depth bits") { AudioKodec.decode(file) }
                    }
                }
            }
        }
    }

    /** Noise at full scale with runs at both ends of the range, which make the widest sums. */
    private fun samples(random: Random, depth: Int, count: Int): LongArray {
        val limit = 1L shl (depth - 1)
        return LongArray(count) {
            when (it / 40 % 4) {
                0 -> random.nextLong(-limit, limit)
                1 -> limit - 1
                2 -> if (random.nextBoolean()) limit - 1 else -limit
                else -> -limit
            }
        }
    }

    private fun assertDecodes(
        what: String,
        depth: Int,
        assignment: Int,
        coded: List<LongArray>,
        expected: List<LongArray>,
        predictors: List<Predictor>,
    ) {
        AudioKodec.open(file(depth, assignment, coded, predictors)).use { decoder ->
            val block = assertNotNull(assertIs<IntPcmAccess>(decoder).nextIntFrame(), what)
            val interleaved = IntArray(expected.size * expected[0].size) { expected[it % expected.size][it / expected.size].toInt() }
            assertContentEquals(interleaved, block.samples.copyOf(interleaved.size), what)
        }
    }

    /** One frame of [channels], each coded with its own of [predictors] after the header's channel [assignment]. */
    private fun file(depth: Int, assignment: Int, channels: List<LongArray>, predictors: List<Predictor>): ByteArray {
        val blockSize = channels[0].size
        val frame = BitWriterMsb()
        frame.writeBits(0xFFF8, 16)
        frame.writeBits(6, 4) // The block size, less one, in eight bits.
        frame.writeBits(9, 4) // 44.1 kHz.
        frame.writeBits(assignment, 4)
        frame.writeBits(0, 4) // The depth is in the stream information.
        frame.writeBits(0, 8)
        frame.writeBits(blockSize - 1, 8)
        frame.writeBits(FlacCrc.crc8(frame.rawBuffer(), 0, frame.byteLength), 8)
        channels.forEachIndexed { channel, samples ->
            val isSide = assignment == 8 && channel == 1 || assignment == 9 && channel == 0 || assignment == 10 && channel == 1
            subframe(frame, if (isSide) depth + 1 else depth, samples, predictors[channel])
        }
        frame.alignToByte()
        frame.writeBits(FlacCrc.crc16(frame.rawBuffer(), 0, frame.byteLength), 16)

        val info = BitWriterMsb()
        info.writeBytes("fLaC".encodeToByteArray())
        info.writeBits(0x8000_0022.toInt(), 32)
        info.writeBits(blockSize, 16)
        info.writeBits(blockSize, 16)
        info.writeBits(0, 24)
        info.writeBits(0, 24)
        info.writeBits(44_100, 20)
        info.writeBits(channels.size - 1, 3)
        info.writeBits(depth - 1, 5)
        info.writeBitsLong(blockSize.toLong(), 36)
        info.writeBytes(ByteArray(16))
        return info.toByteArray() + frame.toByteArray()
    }

    private fun subframe(frame: BitWriterMsb, bits: Int, samples: LongArray, predictor: Predictor) {
        val order = predictor.coefficients.size
        frame.writeBit(0)
        frame.writeBits(31 + order, 6)
        frame.writeBit(0)
        for (i in 0 until order) frame.writeBitsLong(samples[i] and ((1L shl bits) - 1), bits)
        frame.writeBits(14, 4) // Coefficients of 15 bits.
        frame.writeBits(predictor.shift, 5)
        for (coefficient in predictor.coefficients) frame.writeBits(coefficient, 15)
        val folded = LongArray(samples.size - order) { at ->
            val i = at + order
            var sum = 0L
            for (j in 0 until order) sum += predictor.coefficients[j] * samples[i - 1 - j]
            val residual = samples[i] - (sum shr predictor.shift)
            (residual shl 1) xor (residual shr 63)
        }
        // One partition with the parameter that keeps the longest quotient below 256.
        val parameter = (64 - 8 - folded.max().countLeadingZeroBits()).coerceIn(0, 30)
        frame.writeBits(1, 2)
        frame.writeBits(0, 4)
        frame.writeBits(parameter, 5)
        for (value in folded) {
            frame.writeUnary((value ushr parameter).toInt())
            frame.writeBits((value and ((1L shl parameter) - 1)).toInt(), parameter)
        }
    }
}

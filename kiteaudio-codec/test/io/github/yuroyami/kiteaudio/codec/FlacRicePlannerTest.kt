package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.flac.FlacRicePlanner
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** The planner adds up partitions and skips hopeless residuals. The answer has to be the one that measuring everything gives. */
class FlacRicePlannerTest {

    @Test
    fun thePlanIsTheCheapestOfEveryPartitionOrder() {
        val random = Random(339)
        for (maxOrder in 0..6) for (wide in listOf(false, true)) {
            val planner = FlacRicePlanner(maxOrder, wide)
            for (frames in intArrayOf(1, 7, 16, 48, 100, 576, 4_096)) for (predictorOrder in intArrayOf(0, 1, 4, 12)) for (width in 0..if (wide) 30 else 24) {
                if (frames <= predictorOrder) continue
                // The width changes along the block, as it does at an attack.
                val folded = IntArray(frames) {
                    val bits = if (it * 5 / frames == 3) width else width * 2 / 3
                    random.nextInt() and ((1 shl bits) - 1)
                }
                val expected = measureEverything(folded, frames, predictorOrder, maxOrder, if (wide) 30 else 14)
                val what = "$frames samples, predictor order $predictorOrder, $width bits, $maxOrder"
                val union = folded.drop(predictorOrder).fold(0) { all, value -> all or value }
                assertEquals(true, planner.plan(folded, frames, predictorOrder, union, expected.bits + 1), what)
                assertEquals(expected.bits, planner.bits, what)
                assertEquals(expected.parameters, planner.parameters.take(1 shl planner.partitionOrder), what)
                assertEquals(if (expected.parameters.max() > 14) 5 else 4, planner.parameterBits, what)
                assertEquals(false, planner.plan(folded, frames, predictorOrder, union, expected.bits), what)
            }
        }
    }

    private class Plan(val parameters: List<Int>, val bits: Int)

    private fun measureEverything(folded: IntArray, frames: Int, predictorOrder: Int, maxOrder: Int, maxParameter: Int): Plan {
        var best = Plan(emptyList(), Int.MAX_VALUE)
        for (order in 0..maxOrder) {
            val size = frames shr order
            if (size shl order != frames || size <= predictorOrder) continue
            var bits = 6L
            val parameters = List(1 shl order) { partition ->
                val part = folded.copyOfRange(if (partition == 0) predictorOrder else partition * size, (partition + 1) * size)
                val costs = LongArray(maxParameter + 1) { parameter -> part.sumOf { (it ushr parameter).toLong() + 1 + parameter } }
                val cheapest = costs.indices.minBy { costs[it] }
                bits += costs[cheapest]
                cheapest
            }
            bits += (if (parameters.max() > 14) 5 else 4) * parameters.size
            if (bits < best.bits) best = Plan(parameters, bits.toInt())
        }
        return best
    }
}

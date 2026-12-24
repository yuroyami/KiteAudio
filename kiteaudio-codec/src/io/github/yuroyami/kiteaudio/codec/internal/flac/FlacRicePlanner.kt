package io.github.yuroyami.kiteaudio.codec.internal.flac

/**
 * Chooses how to partition a residual and what Rice parameter each partition
 * gets.
 *
 * More partitions mean each one can be tuned to its own stretch of audio, and
 * each one costs its own parameter. Every order up to [maxPartitionOrder] is
 * measured in bits, and the first of the cheapest wins.
 *
 * What a parameter costs a partition is the sum of what it costs the two
 * halves. So the residual is only walked at the finest order, and every
 * coarser one adds up pairs. The partitions form a binary tree in which node
 * `n` has the halves `2n` and `2n + 1`, and node 1 is the whole block.
 */
internal class FlacRicePlanner(
    private val maxPartitionOrder: Int,
    /**
     * Whether a parameter may take five bits. That is residual coding method
     * one, which loud 24-bit audio needs: its parameters go past the 14 that
     * four bits hold.
     */
    wideParameters: Boolean = false,
) {
    private val maxParameter = if (wideParameters) MAX_WIDE_PARAMETER else MAX_NARROW_PARAMETER

    private val nodes = 2 shl maxPartitionOrder

    /** The sum of the folded residuals of each partition. A `Double` holds it exactly. */
    private val sums = DoubleArray(nodes)

    /** The parameter that the mean of each partition suggests. */
    private val starts = IntArray(nodes)

    /** The lowest and highest [starts] of each partition and those that contain it. */
    private val lowest = IntArray(nodes)
    private val highest = IntArray(nodes)

    /** For each partition, the sum of its quotients under each parameter that matters. */
    private val quotients = IntArray(nodes * PARAMETERS)

    private val trial = IntArray(1 shl maxPartitionOrder)

    /** The result of the last [plan] that returned true. */
    var partitionOrder = 0
        private set
    val parameters = IntArray(1 shl maxPartitionOrder)
    /** Four, or five when a parameter does not fit in four. */
    var parameterBits = PARAMETER_BITS
        private set
    var bits = 0
        private set

    /**
     * Plans the [folded] residual from [predictorOrder] to [frames], and
     * returns whether it takes fewer than [limit] bits.
     *
     * [union] is every folded value ored together. None may be negative.
     */
    fun plan(folded: IntArray, frames: Int, predictorOrder: Int, union: Int, limit: Int): Boolean {
        var finest = 0
        while (finest < maxPartitionOrder && frames % (2 shl finest) == 0 && frames shr (finest + 1) > predictorOrder) finest++
        val leaves = 1 shl finest
        val leafSize = frames shr finest

        val summable = 64 - union.countLeadingZeroBits() - (leafSize - 1).countLeadingZeroBits() <= 31
        // What the residual costs at the very least, whatever its parameters are.
        var least = 0.0
        for (leaf in 0 until leaves) {
            val from = if (leaf == 0) predictorOrder else leaf * leafSize
            val to = (leaf + 1) * leafSize
            val sum = if (summable) sum(folded, from, to) else wideSum(folded, from, to)
            sums[leaves + leaf] = sum
            least += leastBits(sum, to - from)
        }
        if (least >= limit) return false

        for (node in leaves - 1 downTo 1) sums[node] = sums[2 * node] + sums[2 * node + 1]
        for (node in 1 until 2 * leaves) {
            val start = startFor(sums[node], count(node, frames, predictorOrder))
            starts[node] = start
            lowest[node] = if (node == 1) start else minOf(start, lowest[node shr 1])
            highest[node] = if (node == 1) start else maxOf(start, highest[node shr 1])
        }
        for (leaf in 0 until leaves) {
            val node = leaves + leaf
            val from = if (leaf == 0) predictorOrder else leaf * leafSize
            sumQuotients(folded, from, (leaf + 1) * leafSize, low(lowest[node]), high(highest[node]), node * PARAMETERS)
        }
        for (node in leaves - 1 downTo 1) {
            val at = node * PARAMETERS
            for (parameter in low(lowest[node])..high(highest[node])) {
                quotients[at + parameter] = quotients[2 * at + parameter] + quotients[2 * at + PARAMETERS + parameter]
            }
        }

        var best = limit
        for (order in 0..finest) {
            val partitions = 1 shl order
            // Two bits for the method and four for the order.
            var total = 2 + 4
            var largest = 0
            for (partition in 0 until partitions) {
                val node = partitions + partition
                val count = count(node, frames, predictorOrder)
                var chosen = 0
                var chosenBits = Int.MAX_VALUE
                // The cost curve has one minimum, so the neighbors of the start are enough.
                for (parameter in low(starts[node])..high(starts[node])) {
                    val cost = quotients[node * PARAMETERS + parameter] + count * (1 + parameter)
                    if (cost < chosenBits) {
                        chosenBits = cost
                        chosen = parameter
                    }
                }
                trial[partition] = chosen
                if (chosen > largest) largest = chosen
                total += chosenBits
            }
            val width = if (largest > MAX_NARROW_PARAMETER) PARAMETER_BITS + 1 else PARAMETER_BITS
            total += width * partitions
            if (total < best) {
                best = total
                partitionOrder = order
                parameterBits = width
                trial.copyInto(parameters, 0, 0, partitions)
            }
        }
        bits = best
        return best < limit
    }

    /** The samples in a partition. The first of an order leaves out the warm-up samples. */
    private fun count(node: Int, frames: Int, predictorOrder: Int): Int {
        val order = 31 - node.countLeadingZeroBits()
        val size = frames shr order
        return if (node == 1 shl order) size - predictorOrder else size
    }

    private fun low(start: Int): Int = if (start < REACH) 0 else start - REACH

    private fun high(start: Int): Int = if (start > maxParameter - REACH) maxParameter else start + REACH

    /** The highest parameter whose power of two is not above the mean. */
    private fun startFor(sum: Double, count: Int): Int {
        val mean = (sum / count).toInt()
        val start = if (mean == 0) 0 else 31 - mean.countLeadingZeroBits()
        return if (start > maxParameter) maxParameter else start
    }

    /**
     * A floor under the bits of a partition. The low bits that a parameter
     * keeps are at most all ones, and the rest of the sum is in the quotients.
     */
    private fun leastBits(sum: Double, count: Int): Double {
        val start = startFor(sum, count)
        var least = Double.MAX_VALUE
        for (parameter in low(start)..high(start)) {
            val power = (1 shl parameter).toDouble()
            val quotients = (sum - count * (power - 1)) / power
            val cost = count * (1.0 + parameter) + if (quotients > 0) quotients else 0.0
            if (cost < least) least = cost
        }
        return least
    }

    private fun sum(folded: IntArray, from: Int, to: Int): Double {
        var sum = 0
        for (i in from until to) sum += folded[i]
        return sum.toDouble()
    }

    private fun wideSum(folded: IntArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (i in from until to) sum += folded[i]
        return sum
    }

    /** Sums the quotients of a stretch under every parameter from [low] to [high]. */
    private fun sumQuotients(folded: IntArray, from: Int, to: Int, low: Int, high: Int, at: Int) {
        var parameter = low
        while (parameter + 4 <= high) {
            sumFiveQuotients(folded, from, to, parameter, at + parameter)
            parameter += 5
        }
        while (parameter <= high) {
            var sum = 0
            for (i in from until to) sum += folded[i] ushr parameter
            quotients[at + parameter++] = sum
        }
    }

    private fun sumFiveQuotients(folded: IntArray, from: Int, to: Int, parameter: Int, at: Int) {
        var first = 0
        var second = 0
        var third = 0
        var fourth = 0
        var fifth = 0
        for (i in from until to) {
            val value = folded[i] ushr parameter
            first += value
            second += value ushr 1
            third += value ushr 2
            fourth += value ushr 3
            fifth += value ushr 4
        }
        quotients[at] = first
        quotients[at + 1] = second
        quotients[at + 2] = third
        quotients[at + 3] = fourth
        quotients[at + 4] = fifth
    }

    private companion object {
        /** The highest parameters that four and five bits hold. All ones stands for a partition stored plainly. */
        const val MAX_NARROW_PARAMETER = 14
        const val MAX_WIDE_PARAMETER = 30
        const val PARAMETERS = 32
        const val PARAMETER_BITS = 4

        /** How far from the start a parameter is still measured. */
        const val REACH = 2
    }
}

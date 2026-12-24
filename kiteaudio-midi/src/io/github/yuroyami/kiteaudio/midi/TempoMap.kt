package io.github.yuroyami.kiteaudio.midi

/** A tempo in force from [tick] until the next entry. */
public data class TempoEntry(public val tick: Long, public val microsPerQuarter: Int) {
    init {
        require(tick >= 0) { "tick must be 0 or more, got $tick" }
        require(microsPerQuarter in 1..0xFFFFFF) { "microseconds per quarter must be 1 to 16777215, got $microsPerQuarter" }
    }
}

/**
 * Converts between ticks and microseconds, both ways.
 *
 * A file states its tempo as a list of changes, so the conversion is a walk over the segments
 * between them rather than one multiplication. The map walks them once, when it is built, and
 * each lookup finds its segment with a binary search. When the file states no tempo, the
 * specification's default of 500000 microseconds per quarter note applies, which is 120 beats
 * per minute. A file that counts in SMPTE ticks ignores tempo entirely: its ticks are already
 * real time.
 *
 * Both conversions stop at [Long.MAX_VALUE] instead of overflowing.
 */
public class TempoMap(
    public val division: Division,
    entries: List<TempoEntry>,
) {
    /** The tempo changes, in tick order, always starting at tick 0. */
    public val entries: List<TempoEntry> = buildList {
        val sorted = entries.sortedBy { it.tick }
        if (sorted.firstOrNull()?.tick != 0L) add(TempoEntry(0L, DEFAULT_MICROS_PER_QUARTER))
        addAll(sorted)
    }

    /** Where each entry starts in time: whole microseconds, and the rest in units of 1/ppq. */
    private val startMicros = LongArray(this.entries.size)
    private val startRemainder = LongArray(this.entries.size)

    /** How many entries start before the microsecond count reaches its limit. */
    private val reachable: Int

    init {
        val ppq = (division as? Division.Ppq)?.ticksPerQuarter
        var count = 1
        if (ppq != null) {
            while (count < this.entries.size) {
                val previous = count - 1
                val span = this.entries[count].tick - this.entries[previous].tick
                val mpq = this.entries[previous].microsPerQuarter.toLong()
                val fractional = (span % ppq) * mpq + startRemainder[previous]
                val micros = addScaled(startMicros[previous], fractional / ppq, span / ppq, mpq)
                if (micros == Long.MAX_VALUE) break
                startMicros[count] = micros
                startRemainder[count] = fractional % ppq
                count++
            }
        }
        reachable = count
    }

    /**
     * Microseconds elapsed from tick 0 to [tick], or [Long.MAX_VALUE] when a `Long` cannot hold
     * them.
     */
    public fun tickToMicros(tick: Long): Long {
        require(tick >= 0) { "a tick cannot be negative, got $tick" }
        val ppq = (division as? Division.Ppq)?.ticksPerQuarter
            ?: run {
                val (num, den) = smpteTicksPerSecond()
                val scale = 1_000_000L * den
                return addScaled(0L, (tick % num) * scale / num, tick / num, scale)
            }

        val index = entryAt(tick)
        if (index >= reachable) return Long.MAX_VALUE
        val span = tick - entries[index].tick
        val mpq = entries[index].microsPerQuarter.toLong()
        val fractional = (span % ppq) * mpq + startRemainder[index]
        return addScaled(startMicros[index], fractional / ppq, span / ppq, mpq)
    }

    /**
     * The tick that [micros] lands on, rounded to the nearest one, or [Long.MAX_VALUE] when a
     * `Long` cannot hold it.
     */
    public fun microsToTick(micros: Long): Long {
        require(micros >= 0) { "a duration cannot be negative, got $micros" }
        val ppq = (division as? Division.Ppq)?.ticksPerQuarter
            ?: run {
                val (num, den) = smpteTicksPerSecond()
                val scale = 1_000_000L * den
                return (micros / scale) * num + ((micros % scale) * num + scale / 2) / scale
            }

        // The last entry that starts at or before this moment. A start with a remainder lies
        // after its whole microsecond.
        var low = 0
        var high = reachable - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            val start = startMicros[middle]
            if (start < micros || (start == micros && startRemainder[middle] == 0L)) low = middle else high = middle - 1
        }
        val mpq = entries[low].microsPerQuarter.toLong()
        val remaining = micros - startMicros[low]
        // Divide before multiplying, and subtract the carried fraction before rounding.
        val partial = (remaining % mpq) * ppq - startRemainder[low]
        val rounded = (partial + mpq / 2) / mpq
        return addScaled(entries[low].tick, rounded, remaining / mpq, ppq.toLong())
    }

    /** The tempo in force at [tick], said the way musicians say it. */
    public fun bpmAt(tick: Long): Double = 60_000_000.0 / microsPerQuarterAt(tick)

    /** The tempo in force at [tick], in microseconds per quarter note. */
    public fun microsPerQuarterAt(tick: Long): Int {
        // The first entry sits at tick 0, so only a negative tick comes before every entry.
        return if (tick < 0) DEFAULT_MICROS_PER_QUARTER else entries[entryAt(tick)].microsPerQuarter
    }

    /** The index of the last entry at or before [tick], which must not be negative. */
    private fun entryAt(tick: Long): Int {
        var low = 0
        var high = entries.size - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (entries[middle].tick <= tick) low = middle else high = middle - 1
        }
        return low
    }

    /** [base] + [extra] + [count] * [scale], or [Long.MAX_VALUE] past the limit. Only [extra] may be negative. */
    private fun addScaled(base: Long, extra: Long, count: Long, scale: Long): Long {
        if (extra > 0 && base > Long.MAX_VALUE - extra) return Long.MAX_VALUE
        val start = base + extra
        // A negative extra can only follow a start above zero or a count above zero.
        val room = if (start < 0) Long.MAX_VALUE else Long.MAX_VALUE - start
        return if (count > room / scale) Long.MAX_VALUE else start + count * scale
    }

    /**
     * Ticks per second as a fraction, because one of the four frame rates is not a whole number.
     *
     * A division byte of -29 means 30 drop frame, which really runs at 30000/1001 frames a
     * second. Treating it as 29 makes every conversion for such a file 3.4 percent long.
     */
    private fun smpteTicksPerSecond(): Pair<Long, Long> {
        val smpte = division as Division.Smpte
        val ticksPerFrame = smpte.ticksPerFrame.toLong()
        return if (smpte.framesPerSecond == 29) {
            30_000L * ticksPerFrame to 1001L
        } else {
            smpte.framesPerSecond.toLong() * ticksPerFrame to 1L
        }
    }

    public companion object {
        /** What the specification says to assume when a file states no tempo: 120 beats per minute. */
        public const val DEFAULT_MICROS_PER_QUARTER: Int = 500_000
    }
}

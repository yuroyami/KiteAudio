package io.github.yuroyami.kiteaudio.midi

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TempoMapTest {

    private val ppq = Division.Ppq(96)

    @Test
    fun aSingleTempoConvertsTicksToMicroseconds() {
        val map = TempoMap(ppq, listOf(TempoEntry(0, 500_000)))
        assertEquals(0L, map.tickToMicros(0))
        assertEquals(250_000L, map.tickToMicros(48))
        assertEquals(500_000L, map.tickToMicros(96))
        assertEquals(1_000_000L, map.tickToMicros(192))
    }

    @Test
    fun aTempoChangeAppliesFromItsOwnTick() {
        val map = TempoMap(ppq, listOf(TempoEntry(0, 500_000), TempoEntry(96, 250_000)))
        assertEquals(500_000L, map.tickToMicros(96))
        assertEquals(750_000L, map.tickToMicros(192))
        assertEquals(625_000L, map.tickToMicros(144))
    }

    @Test
    fun microsecondsConvertBackToTicks() {
        val map = TempoMap(ppq, listOf(TempoEntry(0, 500_000), TempoEntry(96, 250_000)))
        for (tick in listOf(0L, 48L, 96L, 144L, 192L, 500L)) {
            assertEquals(tick, map.microsToTick(map.tickToMicros(tick)), "round trip at tick $tick")
        }
    }

    @Test
    fun aFileWithNoTempoUsesTheSpecifiedDefault() {
        val map = TempoMap(ppq, emptyList())
        assertEquals(500_000L, map.tickToMicros(96))
        assertEquals(120.0, map.bpmAt(0))
    }

    @Test
    fun aFirstEntryAfterTickZeroStillStartsAtTheDefault() {
        val map = TempoMap(ppq, listOf(TempoEntry(96, 250_000)))
        assertEquals(500_000L, map.tickToMicros(96))
        assertEquals(120.0, map.bpmAt(0))
        assertEquals(240.0, map.bpmAt(96))
    }

    @Test
    fun beatsPerMinuteFollowsTheTempoInForce() {
        val map = TempoMap(ppq, listOf(TempoEntry(0, 500_000), TempoEntry(96, 250_000)))
        assertEquals(120.0, map.bpmAt(0))
        assertEquals(120.0, map.bpmAt(95))
        assertEquals(240.0, map.bpmAt(96))
        assertEquals(240.0, map.bpmAt(10_000))
    }

    @Test
    fun smpteDivisionConvertsByFramesAndIgnoresTempo() {
        val map = TempoMap(Division.Smpte(25, 40), listOf(TempoEntry(0, 250_000)))
        // 25 frames a second at 40 ticks a frame is 1000 ticks a second.
        assertEquals(1_000_000L, map.tickToMicros(1000))
        assertEquals(500L, map.microsToTick(500_000))
    }

    @Test
    fun aRubatoFileWithHundredsOfTempoChangesStillRoundTrips() {
        // A performance exported with one tempo change per beat is a real thing, and at a high
        // resolution one tick is only a few hundred microseconds. Truncating once per segment
        // would accumulate until a tick were lost.
        val ppq960 = Division.Ppq(960)
        // The tempos are deliberately awkward: none divides evenly into the tick rate, so every
        // segment truncates. Both directions walk the same segments, so those truncations cancel
        // and only the final partial segment needs rounding. This test is what holds that true.
        val entries = (0 until 600).map { index ->
            TempoEntry(tick = index * 240L, microsPerQuarter = 250_000 + (index % 7) * 1_001 + index % 3)
        }
        val map = TempoMap(ppq960, entries)

        for (tick in 0L until 600L * 240L step 240L) {
            assertEquals(tick, map.microsToTick(map.tickToMicros(tick)), "round trip at tick $tick")
        }
        // And on ticks that land inside a segment rather than on its edge.
        for (tick in listOf(37L, 1_001L, 55_555L, 100_000L, 143_999L)) {
            assertEquals(tick, map.microsToTick(map.tickToMicros(tick)), "round trip at tick $tick")
        }
    }

    @Test
    fun aLongPieceDoesNotOverflow() {
        // Two hours at 960 ticks per quarter and 120 beats per minute is about 13.8 million ticks.
        val map = TempoMap(Division.Ppq(960), listOf(TempoEntry(0, 500_000)))
        val twoHoursOfTicks = 13_824_000L
        assertEquals(7_200_000_000L, map.tickToMicros(twoHoursOfTicks))
        assertEquals(twoHoursOfTicks, map.microsToTick(7_200_000_000L))
    }

    @Test
    fun aTimePastTheLimitStopsAtTheLimit() {
        val slowest = TempoMap(Division.Ppq(1), listOf(TempoEntry(0, 0xFFFFFF)))
        assertEquals(Long.MAX_VALUE, slowest.tickToMicros(600_000_000_000))
        assertEquals(Long.MAX_VALUE, slowest.tickToMicros(Long.MAX_VALUE))
        // The last whole quarter note that fits, and the first that does not.
        val last = Long.MAX_VALUE / 0xFFFFFF
        assertEquals(last * 0xFFFFFF, slowest.tickToMicros(last))
        assertEquals(Long.MAX_VALUE, slowest.tickToMicros(last + 1))

        // Entries past the limit cannot be reached by a time, and a tick in them stays at the limit.
        val changes = TempoMap(Division.Ppq(1), listOf(0L, last + 5, last + 9).map { TempoEntry(it, 0xFFFFFF) })
        assertEquals(Long.MAX_VALUE, changes.tickToMicros(last + 7))
        assertEquals(Long.MAX_VALUE, changes.tickToMicros(last + 20))
        assertTrue(changes.microsToTick(Long.MAX_VALUE) in last..last + 1)

        // The other direction, and a file that counts in frames.
        val fastest = TempoMap(Division.Ppq(32767), listOf(TempoEntry(0, 1)))
        assertEquals(Long.MAX_VALUE, fastest.microsToTick(Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE, TempoMap(Division.Smpte(24, 1), emptyList()).tickToMicros(Long.MAX_VALUE))
    }

    @Test
    fun aTimelinePastTheLimitHasADurationThatIsNotNegative() {
        val events = listOf(SmfEvent(0, SetTempo(0xFFFFFF))) + List(2_100) { SmfEvent(0x0FFFFFFF, NoteOn(0, 60, 1)) }
        val file = SmfFile(0, Division.Ppq(1), listOf(SmfTrack(events)))
        val timeline = KiteMidi.readTimeline(KiteMidi.write(file))
        assertEquals(563_714_455_500, timeline.endTick)
        assertEquals(Long.MAX_VALUE, timeline.durationMicros)
        assertTrue(timeline.tempoMap.microsToTick(timeline.durationMicros) in 1..timeline.endTick)
    }

    @Test
    fun aLookupMatchesAWalkFromTheStart() {
        val random = Random(213)
        repeat(300) { round ->
            val division = if (round % 5 == 0) {
                Division.Smpte(listOf(24, 25, 29, 30).random(random), random.nextInt(1, 256))
            } else {
                Division.Ppq(random.nextInt(1, 0x8000))
            }
            // Entries come unsorted, and some share a tick.
            val end = random.nextLong(1, 1_000_000)
            val map = TempoMap(division, List(random.nextInt(0, 80)) {
                TempoEntry(random.nextLong(end), if (random.nextInt(4) == 0) random.nextInt(1, 50) else random.nextInt(1, 0x1000000))
            })
            val walk = TempoWalk(map)
            repeat(100) {
                val tick = random.nextLong(end + end / 4 + 1)
                assertEquals(walk.tickToMicros(tick), map.tickToMicros(tick), "$division tick $tick")
                assertEquals(walk.microsPerQuarterAt(tick), map.microsPerQuarterAt(tick), "$division tick $tick")
                val micros = map.tickToMicros(tick) + random.nextLong(3)
                assertEquals(walk.microsToTick(micros), map.microsToTick(micros), "$division micros $micros")
                val anywhere = random.nextLong(map.tickToMicros(end) + 1)
                assertEquals(walk.microsToTick(anywhere), map.microsToTick(anywhere), "$division micros $anywhere")
            }
            assertEquals(walk.microsPerQuarterAt(-1), map.microsPerQuarterAt(-1))
        }
    }

    /** The conversions as a plain walk over every segment, which is what the lookups must equal. */
    private class TempoWalk(map: TempoMap) {
        private val entries = map.entries
        private val division = map.division
        private val ppq = (division as? Division.Ppq)?.ticksPerQuarter ?: 0

        fun tickToMicros(tick: Long): Long {
            if (division is Division.Smpte) {
                val (num, scale) = smpte(division)
                return tick / num * scale + (tick % num) * scale / num
            }
            var micros = 0L
            var remainder = 0L
            for (index in entries.indices) {
                val start = entries[index].tick
                if (start >= tick) break
                val span = minOf(tick, entries.getOrNull(index + 1)?.tick ?: Long.MAX_VALUE) - start
                val scaled = span * entries[index].microsPerQuarter + remainder
                micros += scaled / ppq
                remainder = scaled % ppq
            }
            return micros
        }

        fun microsToTick(micros: Long): Long {
            if (division is Division.Smpte) {
                val (num, scale) = smpte(division)
                return micros / scale * num + ((micros % scale) * num + scale / 2) / scale
            }
            var elapsed = 0L
            var remainder = 0L
            for (index in entries.indices) {
                val mpq = entries[index].microsPerQuarter.toLong()
                val end = entries.getOrNull(index + 1)?.tick
                if (end != null) {
                    val scaled = (end - entries[index].tick) * mpq + remainder
                    val endMicros = elapsed + scaled / ppq
                    val endRemainder = scaled % ppq
                    if (micros > endMicros || (micros == endMicros && endRemainder == 0L)) {
                        elapsed = endMicros
                        remainder = endRemainder
                        continue
                    }
                }
                val remaining = micros - elapsed
                val partial = (remaining % mpq) * ppq - remainder
                return entries[index].tick + remaining / mpq * ppq + (partial + mpq / 2) / mpq
            }
            error("the last entry has no end")
        }

        fun microsPerQuarterAt(tick: Long): Int =
            entries.lastOrNull { it.tick <= tick }?.microsPerQuarter ?: TempoMap.DEFAULT_MICROS_PER_QUARTER

        private fun smpte(division: Division.Smpte): Pair<Long, Long> =
            if (division.framesPerSecond == 29) 30_000L * division.ticksPerFrame to 1_001_000_000L
            else division.framesPerSecond.toLong() * division.ticksPerFrame to 1_000_000L
    }
}

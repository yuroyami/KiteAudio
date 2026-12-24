package io.github.yuroyami.kiteaudio.midi

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/** What a large file costs in time and memory. The bounds are far from the measured values. */
class CostTest {

    private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean

    /** 40,000 lookups took 10 seconds together when each one walked all the changes before it. */
    @Test
    fun convertingEveryTempoChangeTakesAboutLinearTime() {
        fun millis(count: Int): Long {
            val entries = List(count) { TempoEntry(it * 240L, 400_000 + it % 1_000) }
            val start = threads.currentThreadCpuTime
            val map = TempoMap(Division.Ppq(960), entries)
            for (entry in entries) map.microsToTick(map.tickToMicros(entry.tick))
            return (threads.currentThreadCpuTime - start) / 1_000_000
        }
        repeat(5) { millis(10_000) }
        val times = listOf(10_000, 20_000, 40_000, 80_000).associateWith { millis(it) }
        println("tempo changes to milliseconds, both directions: $times")
        assertTrue(times.getValue(80_000) < 2_000, "80,000 changes took ${times[80_000]} ms")
    }
}

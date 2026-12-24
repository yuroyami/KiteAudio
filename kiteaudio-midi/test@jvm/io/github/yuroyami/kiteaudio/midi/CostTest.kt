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

    @Test
    fun aWriteAllocatesFewBytesForEachByteOfOutput() {
        val events = ArrayList<SmfEvent>()
        for (index in 0 until 200_000) {
            events += SmfEvent(index % 200, NoteOn(index % 16, 40 + index % 40, 100))
            events += SmfEvent(1 + index % 90, NoteOff(index % 16, 40 + index % 40, 64))
        }
        val file = SmfFile(1, Division.Ppq(480), events.chunked(50_000).map(::SmfTrack))
        repeat(10) { KiteMidi.write(file) }

        val allocatedBefore = threads.currentThreadAllocatedBytes
        val timeBefore = threads.currentThreadCpuTime
        var size = 0
        repeat(10) { size = KiteMidi.write(file).size }
        val micros = (threads.currentThreadCpuTime - timeBefore) / 10_000
        val perByte = (threads.currentThreadAllocatedBytes - allocatedBefore) / 10.0 / size
        println("wrote $size bytes in $micros us, allocated $perByte bytes for each")
        assertTrue(perByte < 5.0, "allocated $perByte bytes for each byte of output")
    }
}

package io.github.yuroyami.kiteaudio.midi

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertFailsWith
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

    @Test
    fun aSmallFileThatClaimsToBeLargeAllocatesLittle() {
        // 65,535 tracks in the header, then a track, a meta event and a SysEx that each claim the largest length.
        val header = MINIMAL_SMF.copyOf(14).also { it[10] = -1; it[11] = -1 }
        val claims = listOf(
            header,
            header + bytesOf(0x4D, 0x54, 0x72, 0x6B, 0x7F, 0xFF, 0xFF, 0xFF),
            header + bytesOf(0x4D, 0x54, 0x72, 0x6B, 0, 0, 0, 7, 0, 0xFF, 1, 0xFF, 0xFF, 0xFF, 0x7F),
            header + bytesOf(0x4D, 0x54, 0x72, 0x6B, 0, 0, 0, 6, 0, 0xF0, 0xFF, 0xFF, 0xFF, 0x7F),
        )
        for (bytes in claims) runCatching { KiteMidi.read(bytes) }
        for ((index, bytes) in claims.withIndex()) {
            val before = threads.currentThreadAllocatedBytes
            assertFailsWith<MidiFormatException> { KiteMidi.read(bytes) }
            val allocated = threads.currentThreadAllocatedBytes - before
            assertTrue(allocated < 1_000_000, "file $index of ${bytes.size} bytes allocated $allocated")
        }
    }
}

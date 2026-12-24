package io.github.yuroyami.kiteaudio.midi

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Damaged files, built here and broken with a fixed seed. A file from a stranger may only end in
 * [MidiFormatException], and may not cost more than its size explains.
 */
class DamagedFileTest {

    /** Two tracks with one of everything the reader branches on, running status and a split SysEx included. */
    private val rich: ByteArray = chunk(
        0x4D, 0x54, 0x68, 0x64, body = bytesOf(0, 1, 0, 2, 0x01, 0xE0),
    ) + chunk(
        0x4D, 0x54, 0x72, 0x6B,
        body = bytesOf(
            0x00, 0xFF, 0x00, 0x02, 0x00, 0x01,
            0x00, 0xFF, 0x03, 0x04, 0x4C, 0x65, 0x61, 0x64,
            0x00, 0xFF, 0x20, 0x01, 0x03,
            0x00, 0xFF, 0x21, 0x01, 0x00,
            0x00, 0xFF, 0x51, 0x03, 0x07, 0xA1, 0x20,
            0x00, 0xFF, 0x54, 0x05, 0x21, 0x00, 0x03, 0x00, 0x00,
            0x00, 0xFF, 0x58, 0x04, 0x06, 0x03, 0x18, 0x08,
            0x00, 0xFF, 0x59, 0x02, 0xFD, 0x01,
            0x00, 0xFF, 0x7F, 0x03, 0x00, 0x00, 0x41,
            0x83, 0x60, 0xFF, 0x51, 0x03, 0x05, 0x16, 0x15,
            0x00, 0xFF, 0x2F, 0x00,
        ),
    ) + chunk(0x58, 0x46, 0x49, 0x48, body = bytesOf(1, 2, 3)) + chunk(
        0x4D, 0x54, 0x72, 0x6B,
        body = bytesOf(
            0x00, 0xC0, 0x05,
            0x00, 0xB0, 0x07, 0x64, 0x00, 0x0A, 0x40,
            0x00, 0xE0, 0x00, 0x40,
            0x00, 0x90, 0x3C, 0x64, 0x60, 0x3C, 0x00, 0x00, 0x40, 0x50,
            0x10, 0xD0, 0x20,
            0x00, 0xA0, 0x40, 0x11,
            0x00, 0xF0, 0x05, 0x7E, 0x7F, 0x09, 0x01, 0xF7,
            0x00, 0xF0, 0x03, 0x43, 0x12, 0x00,
            0x81, 0x00, 0xF7, 0x02, 0x01, 0xF7,
            0x00, 0xF8,
            0x20, 0x80, 0x40, 0x40,
            0x00, 0xFF, 0x2F, 0x00,
        ),
    )

    private fun chunk(vararg id: Int, body: ByteArray): ByteArray =
        bytesOf(*id) + bytesOf(0, body.size shr 16 and 0xFF, body.size shr 8 and 0xFF, body.size and 0xFF) + body

    /** One to four small changes: a byte set, a run removed, a run repeated or the end cut off. */
    private fun damaged(original: ByteArray, random: Random): ByteArray {
        var bytes = original.copyOf()
        repeat(1 + random.nextInt(4)) {
            if (bytes.isEmpty()) return bytes
            val at = random.nextInt(bytes.size)
            val run = minOf(1 + random.nextInt(8), bytes.size - at)
            when (random.nextInt(8)) {
                0 -> bytes = bytes.copyOfRange(0, at) + bytes.copyOfRange(at + run, bytes.size)
                1 -> bytes = bytes.copyOfRange(0, at + run) + bytes.copyOfRange(at, bytes.size)
                2 -> if (random.nextInt(4) == 0) bytes = bytes.copyOf(at)
                3, 4 -> bytes[at] = EDGES[random.nextInt(EDGES.size)].toByte()
                else -> bytes[at] = random.nextInt(256).toByte()
            }
        }
        return bytes
    }

    /** Everything a player does with a file. True when the file was readable. */
    private fun use(bytes: ByteArray): Boolean {
        val file = try {
            KiteMidi.read(bytes)
        } catch (refused: MidiFormatException) {
            return false
        }
        // Whatever reads must also work: as a timeline, and through a write that reads back.
        if (file.format != 2) {
            val timeline = file.toTimeline()
            assertTrue(timeline.durationMicros >= 0)
            for (note in timeline.notes) assertTrue(note.endTick >= note.startTick)
        }
        assertEquals(file.tracks.size, KiteMidi.read(KiteMidi.write(file)).tracks.size)
        return true
    }

    @Test
    fun aDamagedFileRaisesTheTypedFailureAndNothingElse() {
        assertTrue(use(rich) && use(MINIMAL_SMF), "the files must read before they are damaged")
        val random = Random(20261224)
        var readable = 0
        val rounds = 20_000
        for (round in 0 until rounds) {
            val bytes = damaged(if (round % 4 == 0) MINIMAL_SMF else rich, random)
            try {
                if (use(bytes)) readable++
            } catch (wrong: Throwable) {
                throw AssertionError("round $round: ${wrong::class.simpleName}: ${wrong.message} for ${hex(bytes)}", wrong)
            }
        }
        // Both ways have to be well covered, or the damage is too hard or too soft.
        assertTrue(readable in rounds / 20..rounds * 19 / 20, "$readable of $rounds damaged files still read")
    }

    @Test
    fun everyTruncationRaisesTheTypedFailure() {
        for (file in listOf(MINIMAL_SMF, rich)) {
            for (size in 0 until file.size) {
                assertFailsWith<MidiFormatException>("cut to $size bytes") { KiteMidi.read(file.copyOf(size)) }
            }
        }
    }

    @Test
    fun aLengthThatTheFileDoesNotHoldIsRefused() {
        for (length in listOf(0x7FFFFFFFL, 0x80000000L, 0xFFFFFFF9L, 0xFFFFFFFFL)) {
            // The header's own length, then the length of the first track.
            for (at in listOf(4, 18)) {
                val bytes = MINIMAL_SMF.copyOf()
                for (i in 0 until 4) bytes[at + i] = (length shr (24 - 8 * i)).toByte()
                assertFailsWith<MidiFormatException>("length $length at $at") { KiteMidi.read(bytes) }
            }
        }
    }

    /** Files that make a careless reader compare every event with every other one. */
    @Test
    fun theCostGrowsWithTheSizeOfTheFile() {
        val count = 150_000
        val presses = ByteArray(count * 3) { bytesOf(0, 60, 100)[it % 3] }
        val releases = ByteArray(count * 3) { bytesOf(0, 60, 0)[it % 3] }
        // A delta, a status and then running status: the first event repeats its own delta byte.
        fun track(events: ByteArray) = chunk(
            0x4D, 0x54, 0x72, 0x6B, body = bytesOf(0, 0x90, 1, 0) + events + bytesOf(0, 0xFF, 0x2F, 0),
        )
        fun file(vararg tracks: ByteArray) =
            tracks.fold(chunk(0x4D, 0x54, 0x68, 0x64, body = bytesOf(0, 1, 0, tracks.size, 0, 96))) { all, one -> all + one }
        val tempos = ByteArray(count * 7) { bytesOf(1, 0xFF, 0x51, 3, 7, it / 7 and 0xFF, 1)[it % 7] }

        val worst = mapOf(
            "one key pressed over and over, released from another track" to file(track(presses), track(releases)),
            "one key pressed over and over, never released" to file(track(presses)),
            "a tempo change on every tick" to file(track(tempos)),
        )
        for ((name, bytes) in worst) {
            val time = measureTime { assertTrue(use(bytes), name) }
            println("$name: ${bytes.size} bytes in $time")
            // Each takes well under a second. At one step for each pair of events, it would take minutes.
            assertTrue(time < 20.seconds, "$name: ${bytes.size} bytes took $time")
        }
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private companion object {
        /** The values that limits and sign bits sit on. */
        val EDGES = intArrayOf(0x00, 0x01, 0x7F, 0x80, 0x81, 0xF0, 0xF7, 0xFF)
    }
}

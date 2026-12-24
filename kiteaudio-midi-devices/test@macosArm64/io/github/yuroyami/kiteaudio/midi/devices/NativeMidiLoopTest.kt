package io.github.yuroyami.kiteaudio.midi.devices

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** The thread that services CoreMIDI, without a CoreMIDI client. */
class NativeMidiLoopTest {

    private suspend fun NativeMidiLoop.runAndWait() {
        val done = CompletableDeferred<Unit>()
        execute { done.complete(Unit) }
        withTimeout(5_000) { done.await() }
    }

    @Test
    fun anIdleLoopSleepsAndWakesForWork() = runBlocking {
        val loop = NativeMidiLoop()
        loop.runAndWait()
        delay(100)
        val before = loop.turns
        delay(500)
        assertEquals(before, loop.turns, "the thread woke up with nothing to do")

        // With a wait of up to 50 ms before each task, these would take more than a second.
        val time = measureTime { repeat(50) { loop.runAndWait() } }
        assertTrue(time < 500.milliseconds, "50 tasks took $time")

        loop.stop()
        withTimeout(5_000) { while (loop.isRunning) delay(1) }
    }

    @Test
    fun workQueuedBeforeStopStillRuns() = runBlocking {
        val loop = NativeMidiLoop()
        val order = CompletableDeferred<Int>()
        loop.execute { loop.execute { order.complete(2) } }
        loop.stop()
        assertEquals(2, withTimeout(5_000) { order.await() })
        withTimeout(5_000) { while (loop.isRunning) delay(1) }
    }

    @Test
    fun callReturnsResultsAndTheLoopOutlivesAFailure() {
        val loop = NativeMidiLoop()
        assertFailsWith<MidiPortException> { loop.call { throw MidiPortException("expected test failure") } }
        // The inner call is already on the thread, so waiting for the queue would never end.
        assertEquals(3, loop.call { 1 + loop.call { 2 } })
        loop.stop()
    }
}

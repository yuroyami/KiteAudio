package io.github.yuroyami.kiteaudio.input

import io.github.yuroyami.kiteaudio.input.internal.OverrunMeter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Checks the estimate of the samples that a platform drops while the capture callback keeps its thread. */
class OverrunMeterTest {
    private var now = 0L
    private val meter = OverrunMeter(bufferSamples = 3840) { now }

    private fun advanceMillis(millis: Long) {
        now += millis * 1_000_000
    }

    @Test
    fun theFirstReadDropsNothing() {
        advanceMillis(500)
        assertEquals(0, meter.droppedBeforeRead())
    }

    @Test
    fun aFastCallbackDropsNothing() {
        meter.readReturned(960)
        advanceMillis(10)
        assertEquals(0, meter.droppedBeforeRead())
    }

    @Test
    fun aCallbackAsLongAsTheBufferDropsNothing() {
        meter.readReturned(960)
        advanceMillis(80)
        assertEquals(0, meter.droppedBeforeRead())
    }

    @Test
    fun aSlowCallbackDropsTheSamplesBeyondTheBuffer() {
        meter.readReturned(960)
        // 100 ms are 4800 samples at 48 kHz, and the buffer holds 3840 of them.
        advanceMillis(100)
        assertEquals(960, meter.droppedBeforeRead())
    }

    /**
     * A microphone with a buffer of 3840 samples that is read by a callback of [callbackNanos] for each read of
     * [readSamples]. [cardRate] is the rate of the sound card by the system clock.
     */
    private class Model(val readSamples: Int, val callbackNanos: Long, val cardRate: Double = 48_000.0) {
        var now = 0L
        var lost = 0.0
        var reported = 0L
        var reports = 0
        private var held = 0.0

        private fun pass(nanos: Long) {
            now += nanos
            held += nanos * cardRate / 1e9
            if (held > 3840) {
                lost += held - 3840
                held = 3840.0
            }
        }

        fun run(seconds: Int) {
            val meter = OverrunMeter(3840) { now }
            while (now < seconds * 1_000_000_000L) {
                val dropped = meter.droppedBeforeRead()
                if (dropped > 0) reports++
                reported += dropped
                meter.readStarts()
                if (held < readSamples) pass(((readSamples - held) * 1e9 / cardRate).toLong() + 1)
                held -= readSamples
                meter.readReturned(readSamples)
                pass(callbackNanos)
            }
        }
    }

    @Test
    fun aCallbackThatIsSteadilyTooSlowReportsTheLoss() {
        for ((readSamples, callbackMicros) in listOf(960 to 25_000L, 960 to 21_000L, 960 to 60_000L, 960 to 90_000L, 120 to 3_000L)) {
            val model = Model(readSamples, callbackMicros * 1_000)
            model.run(seconds = 10)
            assertTrue(model.lost > 10_000, "the model loses sound: ${model.lost}")
            assertTrue(model.reported <= model.lost + 1, "$callbackMicros us: ${model.reported} of ${model.lost}")
            assertTrue(model.reported > model.lost - 3840, "$callbackMicros us: ${model.reported} of ${model.lost}")
        }
    }

    @Test
    fun aCallbackThatIsFastEnoughReportsNothing() {
        // The last callback leaves no time to wait, and the clocks of the sound card differ by 0.03%.
        for (callbackMicros in longArrayOf(1_000, 19_000, 19_990)) for (cardRate in doubleArrayOf(48_000.0, 47_985.0, 48_015.0)) {
            val model = Model(960, callbackMicros * 1_000, cardRate)
            model.run(seconds = 600)
            assertEquals(0.0, model.lost, "the model loses nothing")
            assertEquals(0, model.reports, "$callbackMicros us at $cardRate Hz")
        }
    }

    @Test
    fun aMicrophoneThatPausesDropsNothing() {
        meter.readReturned(960)
        repeat(20) {
            assertEquals(0, meter.droppedBeforeRead())
            meter.readStarts()
            // The read waits for a microphone that delivers nothing for a while.
            advanceMillis(200)
            meter.readReturned(960)
            advanceMillis(5)
        }
        assertEquals(0, meter.droppedBeforeRead())
    }
}

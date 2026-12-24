package io.github.yuroyami.kiteaudio.input.internal

/** The sample rate of every input, in samples per second. */
internal const val SAMPLE_RATE: Int = 48_000

/** A read that takes longer than this waited for the microphone, so it left the buffer about empty. */
private const val WAITED_NANOS = 1_000_000L

/** The balance gives back one part in this many of the sound that was read, for a sound card with a slow clock. */
private const val DRIFT_PARTS = 1_000

/**
 * Works out the samples that a platform dropped while the capture callback kept the capture thread.
 *
 * A platform keeps at most [bufferSamples] samples while nothing reads them. Sound that arrives after the
 * buffer is full is lost, and the platforms do not count it. The meter keeps the balance of the buffer: the
 * sound that arrived by the clock, less the sound that was read. The part of the balance above the size of the
 * buffer is lost. So a callback that is a little too slow each time is noticed as well as one long pause.
 *
 * Two corrections keep the balance from growing without a loss. A read that had to wait sets it to zero. And
 * the balance gives back 0.1% of the sound that was read, because the clock of a sound card can run slower
 * than the system clock. The result is therefore a little below the true loss.
 */
internal class OverrunMeter(bufferSamples: Int, private val nowNanos: () -> Long) {
    private val bufferNanos = nanosOf(bufferSamples)
    private var hasRead = false

    // The balance and the loss are kept as time, so no fraction of a sample is dropped.
    private var held = 0L
    private var lost = 0L
    private var countedTo = 0L

    /** Returns the samples that were lost since the last call, or 0. Call before [readStarts]. */
    fun droppedBeforeRead(): Int {
        count()
        val samples = lost * SAMPLE_RATE / 1_000_000_000
        lost -= samples * 1_000_000_000 / SAMPLE_RATE
        return samples.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    /** Call right before a blocking read. */
    fun readStarts() {
        count()
    }

    /** Call when a blocking read returns with [samples] samples. */
    fun readReturned(samples: Int) {
        val now = nowNanos()
        val took = now - countedTo
        countedTo = now
        val read = nanosOf(samples)
        // A read empties the buffer while it waits, so nothing is lost in it.
        held = if (!hasRead || took > WAITED_NANOS) 0 else (held + took - read - read / DRIFT_PARTS).coerceIn(0, bufferNanos)
        hasRead = true
    }

    private fun count() {
        if (!hasRead) return
        val now = nowNanos()
        held += now - countedTo
        countedTo = now
        if (held > bufferNanos) {
            lost += held - bufferNanos
            held = bufferNanos
        }
    }

    private fun nanosOf(samples: Int): Long = samples * 1_000_000_000L / SAMPLE_RATE
}

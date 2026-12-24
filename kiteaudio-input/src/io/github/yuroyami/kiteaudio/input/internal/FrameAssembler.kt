package io.github.yuroyami.kiteaudio.input.internal

/** Throws [IllegalArgumentException] unless [frameSamples] is 120, 240, 480 or 960. */
internal fun requireFrameSamples(frameSamples: Int) {
    require(frameSamples == 120 || frameSamples == 240 || frameSamples == 480 || frameSamples == 960) {
        "a frame is 120, 240, 480 or 960 samples, not $frameSamples"
    }
}

/**
 * Cuts capture buffers of any size into frames of exactly [frameSamples] mono samples.
 *
 * A platform delivers the sound in buffers of its own size. The assembler keeps the samples that do not
 * fill a frame yet, and calls [sink] once for each full frame, in order. The array that [sink] receives is
 * reused for the next frame. The assembler allocates nothing after its creation and is not thread safe.
 *
 * [isActive] is asked before each frame. Once it is false, the rest of the buffer is dropped, so a callback
 * that stops the stream gets no more frames.
 */
internal class FrameAssembler(
    private val frameSamples: Int,
    private val isActive: () -> Boolean = { true },
    private val sink: (FloatArray, Int) -> Unit,
) {
    private val frame: FloatArray
    private var filled = 0

    init {
        requireFrameSamples(frameSamples)
        frame = FloatArray(frameSamples)
    }

    /** Adds [count] samples of [samples] that start at [offset]. */
    fun push(samples: FloatArray, offset: Int, count: Int) {
        var at = offset
        val end = offset + count
        while (at < end) {
            val take = minOf(end - at, frameSamples - filled)
            samples.copyInto(frame, filled, at, at + take)
            at += take
            filled += take
            if (filled == frameSamples && !emit()) return
        }
    }

    /** Adds [count] signed 16-bit samples of [samples] that start at [offset], scaled to the range -1 to 1. */
    fun pushPcm16(samples: ShortArray, offset: Int, count: Int) {
        var at = offset
        val end = offset + count
        while (at < end) {
            val take = minOf(end - at, frameSamples - filled)
            for (i in 0 until take) frame[filled + i] = samples[at + i] / 32768f
            at += take
            filled += take
            if (filled == frameSamples && !emit()) return
        }
    }

    /** Drops the samples of a frame that is not full yet. */
    fun reset() {
        filled = 0
    }

    // The frame is marked empty first, so a reset from inside the sink holds. Returns false after a stop.
    private fun emit(): Boolean {
        filled = 0
        if (!isActive()) return false
        sink(frame, frameSamples)
        return true
    }
}

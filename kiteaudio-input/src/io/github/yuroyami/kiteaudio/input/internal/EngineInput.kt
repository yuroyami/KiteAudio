@file:OptIn(ExperimentalKiteAudioApi::class, ExperimentalAtomicApi::class)

package io.github.yuroyami.kiteaudio.input.internal

import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import io.github.yuroyami.kiteaudio.input.AudioCaptureCallback
import io.github.yuroyami.kiteaudio.input.AudioInput
import io.github.yuroyami.kiteaudio.input.AudioInputEvent
import io.github.yuroyami.kiteaudio.input.VoiceProcessing
import io.github.yuroyami.kiteaudio.input.deliverInputEvent
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** What a [CaptureEngine] tells its stream. Every function is safe from any thread, also inside [CaptureEngine.prepare]. */
internal interface CaptureSink {
    /**
     * Runs [convert] for one buffer of the platform, unless the stream takes no sound now. [convert] calls [push]
     * and returns null, or what went wrong.
     */
    fun buffer(convert: () -> String?)

    /** Adds [count] mono samples at 48 kHz. Only from inside [buffer]. */
    fun push(samples: FloatArray, count: Int)

    /** The system ended the stream. */
    fun lost(reason: String)
}

/** The platform side of one stream. [EngineInput] calls the functions one after the other, never two at a time. */
internal interface CaptureEngine {
    /** Builds everything and listens for the notices of the system. Returns the voice processing that is on. */
    fun prepare(sink: CaptureSink): VoiceProcessing

    /** Starts to record. */
    fun start()

    /** Stops to record and frees everything. Runs once, also after a [prepare] or a [start] that threw. */
    fun release()
}

/** The queue and the threads that [EngineInput] needs. Tests use a fake. */
internal interface CaptureHost {
    fun newEngine(): CaptureEngine

    /** Runs [block] on the serial control queue and returns at once. */
    fun later(block: () -> Unit)

    /** Runs [block] on the serial control queue and waits for it. */
    fun now(block: () -> Unit)

    /** The thread that calls, to compare with `==`. */
    fun currentThread(): Any
}

/**
 * An input whose platform calls back with sound and with notices of the system, on threads of its own.
 *
 * A notice or a stop can arrive at any time, also while the engine is still being prepared or started. So the
 * end of a stream has two halves: the start has let go of the engine, and something ended the stream. Whichever
 * comes second frees the engine, once. Every event of a stream except a failed start is sent on the control
 * queue, so they arrive in order.
 *
 * iOS uses it. It is common code, so the tests run on every platform.
 */
internal class EngineInput(
    override val frameSamples: Int,
    private val host: CaptureHost,
    private val onEvent: (AudioInputEvent) -> Unit,
) : AudioInput {

    /** Why a stream ended. [event] goes out before Stopped, if there is one. */
    private class Ending(val event: AudioInputEvent?)

    private inner class Stream(callback: AudioCaptureCallback) : CaptureSink {
        var engine: CaptureEngine? = null
        val ending = AtomicReference<Ending?>(null)
        val isActive: Boolean get() = ending.load() == null

        /** True once Started was sent. The sound that arrives before is dropped. */
        val announced = AtomicBoolean(false)

        /** The thread that runs [buffer] now, or null between two buffers. */
        val bufferThread = AtomicReference<Any?>(null)
        private val halves = AtomicInt(0)
        private val assembler = FrameAssembler(frameSamples, { isActive }) { pcm, frames -> callback.captured(pcm, frames) }

        /** Marks one half of the end as done. Returns true for the second one, which then calls [finish]. */
        fun half(): Boolean = halves.incrementAndFetch() == 2

        /** Ends the stream, if nothing did so before. Returns true when the caller must see to [finish]. */
        fun end(event: AudioInputEvent?): Boolean = ending.compareAndSet(null, Ending(event)) && half()

        override fun buffer(convert: () -> String?) {
            if (!isActive || !announced.load()) return
            bufferThread.store(host.currentThread())
            try {
                val problem = convert()
                if (problem != null) endLater(AudioInputEvent.Failed(problem))
            } catch (problem: Throwable) {
                endLater(AudioInputEvent.Failed("the capture callback failed", problem))
            } finally {
                bufferThread.store(null)
            }
        }

        override fun push(samples: FloatArray, count: Int) = assembler.push(samples, 0, count)

        override fun lost(reason: String) = endLater(AudioInputEvent.DeviceLost(reason))

        private fun endLater(event: AudioInputEvent) {
            if (end(event)) control { finish(this) }
        }
    }

    private val current = AtomicReference<Stream?>(null)
    private val closed = AtomicBoolean(false)

    /** The thread that runs the control queue now, or null. A wait for the queue from there would never end. */
    private val controlThread = AtomicReference<Any?>(null)

    override val isRunning: Boolean get() = current.load()?.isActive == true

    init {
        requireFrameSamples(frameSamples)
    }

    override fun start(callback: AudioCaptureCallback) {
        val next = Stream(callback)
        // The stream is the current one before its engine exists, so whatever ends it also clears it.
        do {
            check(!closed.load()) { "the audio input is closed" }
            val previous = current.load()
            if (previous != null && previous.isActive) return
            check(previous == null) { "the previous capture callback is still stopping" }
        } while (!current.compareAndSet(null, next))
        if (closed.load()) {
            val _ = current.compareAndSet(next, null)
            error("the audio input is closed")
        }
        var processing = VoiceProcessing(false, false, false)
        try {
            val engine = host.newEngine()
            next.engine = engine
            processing = engine.prepare(next)
            if (next.isActive) engine.start()
        } catch (problem: Throwable) {
            // After a notice of the system or a stop, the stream ends as any other does.
            if (next.ending.compareAndSet(null, Ending(null))) {
                release(next)
                val _ = current.compareAndSet(next, null)
                deliverInputEvent(onEvent, AudioInputEvent.Failed("the microphone would not start", problem))
                return
            }
        }
        control {
            if (next.isActive) {
                deliverInputEvent(onEvent, AudioInputEvent.Started(processing))
                next.announced.store(true)
            }
        }
        if (next.half()) control { finish(next) }
    }

    override fun stop() {
        val stream = current.load() ?: return
        if (!stream.end(null)) return
        // A call from the capture callback or from the event observer must not wait for itself.
        val thread = host.currentThread()
        if (stream.bufferThread.load() == thread || controlThread.load() == thread) {
            control { finish(stream) }
        } else {
            host.now { marked { finish(stream) } }
        }
    }

    override fun close() {
        closed.store(true)
        stop()
    }

    /** Frees the engine of [stream] and sends the last events. Runs once for each stream, on the control queue. */
    private fun finish(stream: Stream) {
        stream.ending.load()?.event?.let { deliverInputEvent(onEvent, it) }
        release(stream)
        // The stream is cleared first, so the observer can start the next one from Stopped.
        val _ = current.compareAndSet(stream, null)
        deliverInputEvent(onEvent, AudioInputEvent.Stopped)
    }

    private fun release(stream: Stream) {
        val _ = runCatching { stream.engine?.release() }
        stream.engine = null
    }

    private fun control(block: () -> Unit) = host.later { marked(block) }

    private inline fun marked(block: () -> Unit) {
        controlThread.store(host.currentThread())
        try {
            block()
        } finally {
            controlThread.store(null)
        }
    }
}

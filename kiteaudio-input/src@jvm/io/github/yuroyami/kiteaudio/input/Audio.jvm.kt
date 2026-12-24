package io.github.yuroyami.kiteaudio.input

import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import io.github.yuroyami.kiteaudio.input.internal.FrameAssembler
import io.github.yuroyami.kiteaudio.input.internal.OverrunMeter
import io.github.yuroyami.kiteaudio.input.internal.SAMPLE_RATE
import io.github.yuroyami.kiteaudio.input.internal.requireFrameSamples
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.TargetDataLine
import javax.sound.sampled.AudioFormat as JavaAudioFormat

/** The samples that the line keeps while nothing reads them: 80 ms. */
private const val LINE_SAMPLES = 3_840

/** The longest wait for a frame before the worker asks the line itself. Shorter than the line lasts. */
private const val LONGEST_POLL_NANOS = 60_000_000L

/** 48 kHz, 16-bit, mono, signed, little endian. */
private val LINE_FORMAT = JavaAudioFormat(SAMPLE_RATE.toFloat(), 16, 1, true, false)
private val LINE_INFO = DataLine.Info(TargetDataLine::class.java, LINE_FORMAT)

/**
 * A Java Sound microphone line with one worker thread for each stream. [openLine] gives an open line. The input
 * calls it at once, and again for the first start after a loss or a failed start.
 */
@OptIn(ExperimentalKiteAudioApi::class)
internal class JvmAudioInput(
    override val frameSamples: Int,
    private val openLine: () -> TargetDataLine,
    private val onEvent: (AudioInputEvent) -> Unit,
) : AudioInput {

    private class Generation {
        @Volatile var active: Boolean = false
        lateinit var worker: Thread
    }

    private val stateLock = Any()

    /** Keeps Stopped of one stream before Started of the next. Never taken while [stateLock] is held. */
    private val eventLock = Any()
    @Volatile private var generation: Generation? = null
    private var closed = false
    override val isRunning: Boolean get() = generation?.active == true

    // Both are guarded by the state lock. A worker reads the line, and it is replaced only between two streams.
    @Volatile private var line: TargetDataLine

    /** True when the line stopped delivering sound or did not start. The next start opens a new one. */
    private var lineIsDead = false

    init {
        requireFrameSamples(frameSamples)
        line = openLine()
    }

    override fun start(callback: AudioCaptureCallback) {
        var failure: Throwable? = null
        var failedGeneration: Generation? = null
        synchronized(stateLock) {
            check(!closed) { "the audio input is closed" }
            val previous = generation
            if (previous != null && previous.active) return
            check(previous == null) { "the previous capture callback is still stopping" }
            val next = Generation()
            next.worker = Thread({ pump(next, callback) }, "kiteaudio-input").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY + 2
            }
            generation = next
            try {
                if (lineIsDead) {
                    val _ = runCatching { line.close() }
                    line = openLine()
                    lineIsDead = false
                }
                line.start()
                next.active = true
                next.worker.start()
            } catch (problem: Throwable) {
                next.active = false
                haltLine()
                lineIsDead = true
                failedGeneration = next
                failure = problem
            }
        }
        failure?.let {
            try { deliverInputEvent(onEvent, AudioInputEvent.Failed("the microphone would not start", it)) }
            finally { synchronized(stateLock) { if (generation === failedGeneration) generation = null } }
        }
    }

    private fun pump(current: Generation, callback: AudioCaptureCallback) {
        try {
            val assembler = FrameAssembler(frameSamples, { current.active }) { pcm, frames -> callback.captured(pcm, frames) }
            // One frame for each read, so a short frame reaches the callback as soon as it is recorded.
            val bytes = ByteArray(frameSamples * 2)
            val samples = ShortArray(frameSamples)
            val overruns = OverrunMeter(line.bufferSize / 2, System::nanoTime)
            everAvailable = false
            var polls = true
            // Java Sound has no voice processing, so the source changes nothing.
            synchronized(eventLock) {
                if (current.active) deliverInputEvent(onEvent, AudioInputEvent.Started(VoiceProcessing(false, false, false)))
            }
            while (current.active) {
                val dropped = overruns.droppedBeforeRead()
                if (dropped > 0) deliverInputEvent(onEvent, AudioInputEvent.Overrun(dropped))
                overruns.readStarts()
                val count = try {
                    // A line that was slow to begin says what it holds once its sound comes.
                    if (!polls) polls = line.available() > 0
                    if (polls) polls = awaitBytes(current, bytes.size) || everAvailable
                    line.read(bytes, 0, bytes.size)
                } catch (problem: Exception) {
                    lose(current, "TargetDataLine.read failed: $problem")
                    break
                }
                overruns.readReturned(if (count > 0) count / 2 else 0)
                // A stop by the app ends the read early. That is not a loss.
                if (!current.active) break
                val whole = if (count > 0) count / 2 else 0
                for (i in 0 until whole) {
                    samples[i] = ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
                }
                assembler.pushPcm16(samples, 0, whole)
                // A read blocks until it has every byte. It returns fewer only when the line stopped.
                if (count != bytes.size && current.active) lose(current, "TargetDataLine.read returned $count of ${bytes.size} bytes")
            }
        } catch (problem: Throwable) {
            current.active = false
            deliverInputEvent(onEvent, AudioInputEvent.Failed("the capture callback failed", problem))
        } finally {
            current.active = false
            synchronized(stateLock) { haltLine() }
            // The stream is cleared first, so the observer can start the next one from Stopped. The event lock
            // holds back Started of that stream until the observer has returned.
            synchronized(eventLock) {
                synchronized(stateLock) { if (generation === current) generation = null }
                deliverInputEvent(onEvent, AudioInputEvent.Stopped)
            }
        }
    }

    /** True once the line of this stream reported sound. Only the worker uses it. */
    private var everAvailable = false

    /**
     * Waits until the line holds [wanted] bytes. `TargetDataLine.read` sleeps for a quarter of the buffer of the
     * line, 20 ms, when bytes are missing, so short frames would come in bursts.
     *
     * Returns false when the line gave no sound for a while. The blocking read then finds out whether the line
     * stopped, or whether it just does not say what it holds.
     */
    private fun awaitBytes(current: Generation, wanted: Int): Boolean {
        var seen = -1
        var progressAt = System.nanoTime()
        while (current.active) {
            val available = line.available()
            if (available > 0) everAvailable = true
            if (available >= wanted) return true
            val now = System.nanoTime()
            if (available != seen) {
                seen = available
                progressAt = now
            } else if (now - progressAt > LONGEST_POLL_NANOS) {
                return false
            }
            Thread.sleep(1)
        }
        return true
    }

    /** Ends the stream for a line that stopped delivering sound. */
    private fun lose(current: Generation, reason: String) {
        current.active = false
        synchronized(stateLock) { lineIsDead = true }
        deliverInputEvent(onEvent, AudioInputEvent.DeviceLost(reason))
    }

    // A stopped line ends a read that blocks, and the flush drops the sound that nothing read.
    private fun haltLine() {
        val _ = runCatching { line.stop() }
        val _ = runCatching { line.flush() }
    }

    override fun stop() {
        val current = synchronized(stateLock) {
            generation?.also {
                it.active = false
                haltLine()
            }
        } ?: return
        // A call from the worker returns at once, and the worker ends after the callback returns.
        if (Thread.currentThread() === current.worker) return
        try { current.worker.join(500) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        synchronized(stateLock) { closed = true }
        stop()
        synchronized(stateLock) { val _ = runCatching { line.close() } }
    }
}

@ExperimentalKiteAudioApi
@Throws(Exception::class)
public actual fun openAudioInput(
    frameSamples: Int,
    source: AudioInputSource,
    onEvent: (AudioInputEvent) -> Unit,
): AudioInput {
    requireFrameSamples(frameSamples)
    if (!audioInputAvailable()) {
        throw UnsupportedOperationException("Java Sound offers no input line for 48 kHz mono 16-bit PCM")
    }
    return JvmAudioInput(
        frameSamples,
        {
            // The line keeps more than one frame, so a short pause of the worker loses no sound.
            (AudioSystem.getLine(LINE_INFO) as TargetDataLine).also { it.open(LINE_FORMAT, LINE_SAMPLES * 2) }
        },
        onEvent,
    )
}

@ExperimentalKiteAudioApi
public actual fun audioInputAvailable(): Boolean = runCatching { AudioSystem.isLineSupported(LINE_INFO) }.getOrDefault(false)

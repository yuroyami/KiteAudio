@file:OptIn(ExperimentalKiteAudioApi::class)

package io.github.yuroyami.kiteaudio.input

import android.media.AudioDeviceInfo
import android.media.AudioFormat as AndroidAudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import io.github.yuroyami.kiteaudio.input.internal.FrameAssembler
import io.github.yuroyami.kiteaudio.input.internal.OverrunMeter
import io.github.yuroyami.kiteaudio.input.internal.SAMPLE_RATE
import io.github.yuroyami.kiteaudio.input.internal.requireFrameSamples

/** The samples that the record keeps at least while nothing reads them: 80 ms. */
private const val RECORD_SAMPLES = 3_840

/** The calls that [AndroidAudioInput] makes on the platform. Tests drive the input with a fake. */
internal interface AndroidPcmRecord {
    /** The samples that the record keeps while nothing reads them. */
    val bufferSizeInFrames: Int

    /** The effects that are attached and enabled now. */
    val processing: VoiceProcessing

    /** Starts to record. Returns false when the system did not start it. */
    fun startRecording(): Boolean
    fun stop()
    fun release()

    /** Blocks until it has [count] samples, as `AudioRecord.read` does. Returns the samples read, or an error code below 0. */
    fun read(data: ShortArray, offset: Int, count: Int): Int

    /** Runs once on the worker thread before the first read. */
    fun raiseWorkerPriority()
    fun preferDevice(device: AudioDeviceInfo?): Boolean
}

private class PlatformPcmRecord(private val record: AudioRecord, source: AudioInputSource) : AndroidPcmRecord {
    // An effect is null when the device has none, or when it did not attach to this record.
    private val echoCanceler: AcousticEchoCanceler?
    private val noiseSuppressor: NoiseSuppressor?
    private val gainControl: AutomaticGainControl?

    init {
        val voice = source == AudioInputSource.Voice
        val session = record.audioSessionId
        echoCanceler = if (voice && AcousticEchoCanceler.isAvailable()) attach { AcousticEchoCanceler.create(session) } else null
        noiseSuppressor = if (voice && NoiseSuppressor.isAvailable()) attach { NoiseSuppressor.create(session) } else null
        gainControl = if (voice && AutomaticGainControl.isAvailable()) attach { AutomaticGainControl.create(session) } else null
    }

    private fun <T : AudioEffect> attach(create: () -> T?): T? = runCatching { create()?.also { it.setEnabled(true) } }.getOrNull()

    private fun isOn(effect: AudioEffect?): Boolean = effect != null && runCatching { effect.enabled }.getOrDefault(false)

    override val bufferSizeInFrames: Int get() = record.bufferSizeInFrames
    override val processing: VoiceProcessing get() = VoiceProcessing(isOn(echoCanceler), isOn(noiseSuppressor), isOn(gainControl))

    override fun startRecording(): Boolean {
        record.startRecording()
        return record.recordingState == AudioRecord.RECORDSTATE_RECORDING
    }

    override fun stop() = record.stop()

    override fun release() {
        for (effect in arrayOf(echoCanceler, noiseSuppressor, gainControl)) {
            val _ = runCatching { effect?.release() }
        }
        record.release()
    }

    override fun read(data: ShortArray, offset: Int, count: Int): Int = record.read(data, offset, count)
    override fun raiseWorkerPriority() = Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
    override fun preferDevice(device: AudioDeviceInfo?): Boolean = record.setPreferredDevice(device)
}

/**
 * An `AudioRecord` microphone with one worker thread for each stream. [openRecord] makes a record. The input
 * calls it at once, and again for the first start after a loss or a failed start, because Android never revives
 * a dead record.
 */
internal class AndroidAudioInput(
    override val frameSamples: Int,
    private val openRecord: () -> AndroidPcmRecord,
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

    // All three are guarded by the state lock. A worker reads the record, and it is replaced only between two streams.
    @Volatile private var record: AndroidPcmRecord

    /** True when the record stopped delivering sound or did not start. The next start makes a new one. */
    private var recordIsDead = false

    /** The device that the app chose. A new record gets it too. */
    private var preferred: AudioDeviceInfo? = null

    init {
        requireFrameSamples(frameSamples)
        record = openRecord()
    }

    fun preferDevice(device: AudioDeviceInfo?): Boolean = synchronized(stateLock) {
        if (closed || !record.preferDevice(device)) return@synchronized false
        preferred = device
        true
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
            next.worker = Thread({ pump(next, callback) }, "kiteaudio-input").apply { isDaemon = true }
            generation = next
            try {
                if (recordIsDead) {
                    val _ = runCatching { record.release() }
                    record = openRecord()
                    recordIsDead = false
                    preferred?.let { device -> val _ = runCatching { record.preferDevice(device) } }
                }
                check(record.startRecording()) { "AudioRecord did not start to record" }
                next.active = true
                next.worker.start()
            } catch (problem: Throwable) {
                next.active = false
                val _ = runCatching { record.stop() }
                recordIsDead = true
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
            val _ = runCatching { record.raiseWorkerPriority() }
            val assembler = FrameAssembler(frameSamples, { current.active }) { pcm, frames -> callback.captured(pcm, frames) }
            // One frame for each read, so a short frame reaches the callback as soon as it is recorded.
            val samples = ShortArray(frameSamples)
            val overruns = OverrunMeter(record.bufferSizeInFrames, System::nanoTime)
            var noProgress = 0
            synchronized(eventLock) {
                if (current.active) deliverInputEvent(onEvent, AudioInputEvent.Started(record.processing))
            }
            while (current.active) {
                val dropped = overruns.droppedBeforeRead()
                if (dropped > 0) deliverInputEvent(onEvent, AudioInputEvent.Overrun(dropped))
                overruns.readStarts()
                val count = record.read(samples, 0, samples.size)
                overruns.readReturned(if (count > 0) count else 0)
                // A stop by the app ends the read early. That is not a loss.
                if (!current.active) break
                if (count < 0 || count > samples.size) {
                    lose(current, "AudioRecord.read returned $count")
                } else if (count == 0) {
                    if (++noProgress >= 10) lose(current, "AudioRecord.read made no progress") else Thread.sleep(1)
                } else {
                    noProgress = 0
                    assembler.pushPcm16(samples, 0, count)
                }
            }
        } catch (problem: Throwable) {
            current.active = false
            deliverInputEvent(onEvent, AudioInputEvent.Failed("the capture callback failed", problem))
        } finally {
            current.active = false
            synchronized(stateLock) { val _ = runCatching { record.stop() } }
            // The stream is cleared first, so the observer can start the next one from Stopped. The event lock
            // holds back Started of that stream until the observer has returned.
            synchronized(eventLock) {
                synchronized(stateLock) { if (generation === current) generation = null }
                deliverInputEvent(onEvent, AudioInputEvent.Stopped)
            }
        }
    }

    /** Ends the stream for a record that stopped delivering sound. */
    private fun lose(current: Generation, reason: String) {
        current.active = false
        synchronized(stateLock) { recordIsDead = true }
        deliverInputEvent(onEvent, AudioInputEvent.DeviceLost(reason))
    }

    override fun stop() {
        val current = synchronized(stateLock) {
            generation?.also {
                it.active = false
                // A stopped record ends a read that blocks.
                val _ = runCatching { record.stop() }
            }
        } ?: return
        // A call from the worker returns at once, and the worker ends after the callback returns.
        if (Thread.currentThread() === current.worker) return
        try { current.worker.join(500) } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    override fun close() {
        val first = synchronized(stateLock) { !closed.also { closed = true } }
        stop()
        if (first) synchronized(stateLock) { val _ = runCatching { record.release() } }
    }
}

private fun openPlatformRecord(source: AudioInputSource): AndroidPcmRecord {
    val channel = AndroidAudioFormat.CHANNEL_IN_MONO
    val encoding = AndroidAudioFormat.ENCODING_PCM_16BIT
    val minBytes = AudioRecord.getMinBufferSize(SAMPLE_RATE, channel, encoding)
    if (minBytes <= 0) throw UnsupportedOperationException("this device does not record 48 kHz mono 16-bit PCM")
    // Voice asks Android for the microphone path of a call. The phone stays out of call mode.
    val androidSource = when (source) {
        AudioInputSource.Voice -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
        AudioInputSource.Raw -> MediaRecorder.AudioSource.MIC
    }
    val notOpen = "The microphone did not open. Is RECORD_AUDIO granted?"
    // The record keeps 80 ms at least, so a short pause of the worker loses no sound.
    val record = try {
        AudioRecord(androidSource, SAMPLE_RATE, channel, encoding, maxOf(minBytes, RECORD_SAMPLES * 2))
    } catch (problem: Exception) {
        throw IllegalStateException(notOpen, problem)
    }
    if (record.state != AudioRecord.STATE_INITIALIZED) {
        record.release()
        throw IllegalStateException(notOpen)
    }
    return PlatformPcmRecord(record, source)
}

@ExperimentalKiteAudioApi
@Throws(Exception::class)
public actual fun openAudioInput(
    frameSamples: Int,
    source: AudioInputSource,
    onEvent: (AudioInputEvent) -> Unit,
): AudioInput {
    requireFrameSamples(frameSamples)
    return AndroidAudioInput(frameSamples, { openPlatformRecord(source) }, onEvent)
}

/** True when the device records 48 kHz mono 16-bit PCM. It does not check the `RECORD_AUDIO` permission. */
@ExperimentalKiteAudioApi
public actual fun audioInputAvailable(): Boolean = runCatching {
    AudioRecord.getMinBufferSize(SAMPLE_RATE, AndroidAudioFormat.CHANNEL_IN_MONO, AndroidAudioFormat.ENCODING_PCM_16BIT) > 0
}.getOrDefault(false)

/**
 * Records from [device], for example the built-in microphone while a Bluetooth headset is connected. Null
 * clears the choice. The choice also holds for the new `AudioRecord` that a start after a loss makes.
 *
 * Returns the result of `AudioRecord.setPreferredDevice`. Returns false for a closed input, and for an input
 * that [openAudioInput] did not open.
 */
@ExperimentalKiteAudioApi
public fun AudioInput.preferDevice(device: AudioDeviceInfo?): Boolean = (this as? AndroidAudioInput)?.preferDevice(device) ?: false

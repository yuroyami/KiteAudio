package io.github.yuroyami.kiteaudio.input

import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi

/**
 * Receives the sound of the microphone, one frame at a time.
 *
 * The input calls it serially on the capture thread of the platform. Return quickly: a slow callback makes
 * the platform drop sound. Do not allocate, lock, log or read files in it.
 */
@ExperimentalKiteAudioApi
public fun interface AudioCaptureCallback {
    /**
     * Runs on the capture thread with exactly [frames] mono samples at the start of [pcm].
     *
     * [frames] always equals [AudioInput.frameSamples]. The samples are in the range -1 to 1. The input reuses
     * [pcm] for the next frame, so copy the samples that you keep.
     */
    public fun captured(pcm: FloatArray, frames: Int)
}

/** What the microphone sound is for. */
@ExperimentalKiteAudioApi
public enum class AudioInputSource {
    /**
     * Speech for a call. The input asks the platform for its echo canceller and its noise suppressor.
     * [AudioInputEvent.Started] says which of them are on.
     */
    Voice,

    /** The sound of the microphone with no voice processing. */
    Raw,
}

/** The voice processing that the platform applies to the microphone sound. */
@ExperimentalKiteAudioApi
public data class VoiceProcessing(
    /** True when the platform removes the sound of the loudspeaker from the microphone sound. */
    val echoCanceller: Boolean,
    /** True when the platform lowers steady background noise. */
    val noiseSuppressor: Boolean,
    /** True when the platform levels the volume of the voice. */
    val gainControl: Boolean,
)

/** Something has changed about the microphone stream. */
@ExperimentalKiteAudioApi
public sealed interface AudioInputEvent {
    /** The stream started. [processing] is the voice processing that is really on. */
    public data class Started(val processing: VoiceProcessing) : AudioInputEvent

    /**
     * The stream has stopped, and the capture callback runs no more. May follow [DeviceLost] or [Failed].
     *
     * It is the last event of a stream. The observer can call [AudioInput.start] right here.
     */
    public data object Stopped : AudioInputEvent

    /**
     * The capture callback was too slow, so the buffer of the platform was full and the platform dropped
     * sound. One long call can cause it, and so can many calls that each take a little longer than their
     * frame lasts.
     *
     * The JVM and Android send this event before the next read, so a callback that stays too slow gets one
     * event after another. The platforms do not count the lost samples. The input works them out from the
     * time that passed and the samples that it read. iOS does not send this event.
     */
    public data class Overrun(
        /** An estimate of the samples that were lost since the last event. It is usually a little too low. */
        val droppedFrames: Int,
    ) : AudioInputEvent

    /**
     * The system ended the stream: the microphone went away, or another app took it.
     *
     * The input sends this event once, then [Stopped] once, and [AudioInput.isRunning] is false. The input
     * does not resume by itself. To record again, call [AudioInput.start] when [Stopped] arrives. The
     * observer can do that itself.
     */
    public data class DeviceLost(val reason: String) : AudioInputEvent

    /** Something failed and the stream cannot continue. */
    public data class Failed(val reason: String, val cause: Throwable? = null) : AudioInputEvent
}

/**
 * A microphone that delivers mono Float32 samples at 48 kHz.
 *
 * Open it with [openAudioInput], start it, and it calls the capture callback for each frame until it is
 * stopped. The microphone records only between [start] and [stop].
 */
@ExperimentalKiteAudioApi
public interface AudioInput {

    /** The samples in each frame that the capture callback receives. */
    public val frameSamples: Int

    /** True while the stream records. False after a stop by the app or an end by the system. */
    public val isRunning: Boolean

    /**
     * Begins to record and to call [callback]. A call on a running input is ignored.
     *
     * A microphone that does not start arrives as [AudioInputEvent.Failed]. After
     * [AudioInputEvent.DeviceLost] the stream is over. Call this function again after
     * [AudioInputEvent.Stopped] to record. The event observer can call it from [AudioInputEvent.Stopped].
     * A start after a loss opens the microphone again, and sends [AudioInputEvent.Failed] when that fails.
     *
     * @throws IllegalStateException when the input is closed, or when the previous stream is still stopping.
     */
    @Throws(IllegalStateException::class)
    public fun start(callback: AudioCaptureCallback)

    /**
     * Ends the stream. The input sends [AudioInputEvent.Stopped] once.
     *
     * [isRunning] is false when this function returns. The samples of a frame that is not full yet are
     * dropped. Safe from any thread, also from the capture callback, which then gets no more frames. Safe when
     * already stopped.
     */
    public fun stop()

    /** Permanently closes this input. A running stream stops first. Safe to call more than once. */
    public fun close()
}

/**
 * Opens the default microphone at 48 kHz mono. The app asks for the microphone permission first.
 *
 * The open does not start to record. Call [AudioInput.start] for that.
 *
 * ```kotlin
 * val input = openAudioInput { event -> println(event) }
 * input.start { pcm, frames -> encoder.encode(pcm, 0, packet) }
 * // later
 * input.close()
 * ```
 *
 * @param frameSamples the samples in each frame: 120, 240, 480 or 960 (2.5, 5, 10 or 20 ms).
 * @param source what the sound is for. [AudioInputSource.Voice] asks for the voice processing of the platform.
 * @param onEvent receives every [AudioInputEvent] of the input. It can run on the capture thread.
 * @throws IllegalArgumentException for another frame size.
 * @throws UnsupportedOperationException when the platform has no microphone that this module can open.
 * @throws IllegalStateException on Android and iOS, when the microphone does not open, for example
 * because the app has no microphone permission.
 */
@ExperimentalKiteAudioApi
@Throws(Exception::class)
public expect fun openAudioInput(
    frameSamples: Int = 960,
    source: AudioInputSource = AudioInputSource.Voice,
    onEvent: (AudioInputEvent) -> Unit = {},
): AudioInput

/**
 * True when this platform has a microphone that [openAudioInput] can open. It does not check the microphone
 * permission. On the JVM, true when Java Sound offers an input line for 48 kHz mono 16-bit PCM.
 */
@ExperimentalKiteAudioApi
public expect fun audioInputAvailable(): Boolean

/** Observer failures never escape a capture thread or a native callback. */
@OptIn(ExperimentalKiteAudioApi::class)
internal fun deliverInputEvent(observer: (AudioInputEvent) -> Unit, event: AudioInputEvent) {
    try { observer(event) } catch (_: Throwable) { }
}

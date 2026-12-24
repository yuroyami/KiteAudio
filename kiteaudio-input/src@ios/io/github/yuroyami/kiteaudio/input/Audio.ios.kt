@file:OptIn(
    ExperimentalKiteAudioApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
    kotlin.concurrent.atomics.ExperimentalAtomicApi::class,
)

package io.github.yuroyami.kiteaudio.input

import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import io.github.yuroyami.kiteaudio.input.internal.FrameAssembler
import io.github.yuroyami.kiteaudio.input.internal.SAMPLE_RATE
import io.github.yuroyami.kiteaudio.input.internal.requireFrameSamples
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicReference
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.cValue
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterInputStatus_NoDataNow
import platform.AVFAudio.AVAudioConverterOutputStatus_Error
import platform.AVFAudio.AVAudioConverterOutputStatus_HaveData
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioEngineConfigurationChangeNotification
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryMultiRoute
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionCategoryRecord
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionMediaServicesWereLostNotification
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.AVFAudio.AVAudioVoiceProcessingOtherAudioDuckingConfiguration
import platform.AVFAudio.AVAudioVoiceProcessingOtherAudioDuckingLevelMin
import platform.AVFAudio.inputAvailable
import platform.Foundation.NSError
import platform.Foundation.NSLock
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSProcessInfo
import platform.Foundation.NSThread
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create
import platform.darwin.dispatch_sync

/** The samples that one pass of the converter can hold: 200 ms at 48 kHz. */
private const val CONVERTED_CAPACITY = 9_600

/**
 * An `AVAudioEngine` microphone. Each start builds a new engine, so a start also works after the system
 * ended the stream. The app owns the shared `AVAudioSession`, and nothing here sets its category.
 */
internal class IosAudioInput(
    override val frameSamples: Int,
    private val source: AudioInputSource,
    private val onEvent: (AudioInputEvent) -> Unit,
) : AudioInput {

    private class Generation(val engine: AVAudioEngine) {
        val active = AtomicBoolean(true)

        /** True once Started was sent. The tap drops the sound that arrives before. */
        val announced = AtomicBoolean(false)
        val finished = AtomicBoolean(false)

        /** The thread that runs the tap block now, or null between two blocks. */
        val tapThread = AtomicReference<NSThread?>(null)
        var tapInstalled = false
        var observers: List<NSObjectProtocol> = emptyList()
    }

    // The lock guards the state of start and close. It is never held while an engine is freed.
    private val stateLock = NSLock()
    private val controlQueue = dispatch_queue_create("kiteaudio-input", null)
    private val generation = AtomicReference<Generation?>(null)
    private val closed = AtomicBoolean(false)

    override val isRunning: Boolean get() = generation.load()?.active?.load() == true

    init {
        requireFrameSamples(frameSamples)
    }

    private inline fun <T> locked(block: () -> T): T {
        stateLock.lock()
        try {
            return block()
        } finally {
            stateLock.unlock()
        }
    }

    override fun start(callback: AudioCaptureCallback) {
        var failure: Throwable? = null
        var started: Generation? = null
        var processing = VoiceProcessing(false, false, false)
        locked {
            check(!closed.load()) { "the audio input is closed" }
            val previous = generation.load()
            if (previous != null && previous.active.load()) return
            check(previous == null) { "the previous capture callback is still stopping" }
            val next = Generation(AVAudioEngine())
            try {
                processing = open(next, callback)
                generation.store(next)
                started = next
            } catch (problem: Throwable) {
                next.active.store(false)
                release(next)
                failure = problem
            }
        }
        failure?.let { deliverInputEvent(onEvent, AudioInputEvent.Failed("the microphone would not start", it)) }
        started?.let {
            deliverInputEvent(onEvent, AudioInputEvent.Started(processing))
            it.announced.store(true)
        }
    }

    /** Builds the engine of [current] and starts it. Returns the voice processing that is on. */
    private fun open(current: Generation, callback: AudioCaptureCallback): VoiceProcessing {
        val category = AVAudioSession.sharedInstance().category
        check(
            category == AVAudioSessionCategoryPlayAndRecord || category == AVAudioSessionCategoryRecord ||
                category == AVAudioSessionCategoryMultiRoute,
        ) { "the audio session category $category does not record. Set a category that records before the start" }
        val engine = current.engine
        val node = engine.inputNode
        var voice = false
        if (source == AudioInputSource.Voice) {
            voice = memScoped {
                val error = alloc<ObjCObjectVar<NSError?>>()
                node.setVoiceProcessingEnabled(true, error.ptr) && node.voiceProcessingEnabled
            }
            val major = NSProcessInfo.processInfo.operatingSystemVersion.useContents { majorVersion }
            if (voice && major >= 17) {
                // Voice processing lowers the other sound of the device. iOS 17 can keep that to the smallest step.
                node.voiceProcessingOtherAudioDuckingConfiguration = cValue<AVAudioVoiceProcessingOtherAudioDuckingConfiguration> {
                    enableAdvancedDucking = false
                    duckingLevel = AVAudioVoiceProcessingOtherAudioDuckingLevelMin
                }
            }
        }
        val hardware = node.outputFormatForBus(0u)
        check(hardware.sampleRate > 0.0 && hardware.channelCount > 0u) {
            "the microphone gives no sound format. The audio session has no input route"
        }
        val target = AVAudioFormat(
            commonFormat = AVAudioPCMFormatFloat32, sampleRate = SAMPLE_RATE.toDouble(), channels = 1u, interleaved = false,
        )
        val converter = AVAudioConverter(fromFormat = hardware, toFormat = target)
        val converted = AVAudioPCMBuffer(pCMFormat = target, frameCapacity = CONVERTED_CAPACITY.toUInt())
        val scratch = FloatArray(CONVERTED_CAPACITY)
        val assembler = FrameAssembler(frameSamples, { current.active.load() }) { pcm, frames -> callback.captured(pcm, frames) }
        // The tap asks for buffers of 20 ms. The system can choose another size.
        node.installTapOnBus(0u, (hardware.sampleRate / 50).toUInt(), hardware) { buffer, _ ->
            if (buffer != null && current.active.load() && current.announced.load()) {
                current.tapThread.store(NSThread.currentThread)
                try {
                    val problem = autoreleasepool { convert(buffer, converter, converted, scratch, assembler) }
                    if (problem != null) fail(current, problem, null)
                } catch (problem: Throwable) {
                    fail(current, "the capture callback failed", problem)
                } finally {
                    current.tapThread.store(null)
                }
            }
        }
        current.tapInstalled = true
        current.observers = watch(current)
        engine.prepare()
        memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            check(engine.startAndReturnError(error.ptr)) { "AVAudioEngine did not start: ${error.value?.localizedDescription}" }
        }
        return VoiceProcessing(voice, voice, voice && node.voiceProcessingAGCEnabled)
    }

    /**
     * Converts one tap buffer to 48 kHz mono Float32 and pushes it into [assembler].
     * Returns null, or what went wrong in the converter.
     */
    private fun convert(
        buffer: AVAudioPCMBuffer,
        converter: AVAudioConverter,
        converted: AVAudioPCMBuffer,
        scratch: FloatArray,
        assembler: FrameAssembler,
    ): String? {
        var supplied = false
        while (true) {
            var message: String? = null
            val status = memScoped {
                val error = alloc<ObjCObjectVar<NSError?>>()
                // The converter asks for input until it has enough. The tap buffer goes in once.
                val result = converter.convertToBuffer(converted, error.ptr) { _, inputStatus ->
                    if (supplied) {
                        inputStatus?.pointed?.value = AVAudioConverterInputStatus_NoDataNow
                        null
                    } else {
                        supplied = true
                        inputStatus?.pointed?.value = AVAudioConverterInputStatus_HaveData
                        buffer
                    }
                }
                if (result == AVAudioConverterOutputStatus_Error) message = error.value?.localizedDescription ?: "no reason given"
                result
            }
            if (status == AVAudioConverterOutputStatus_Error) return "AVAudioConverter failed: $message"
            val frames = minOf(converted.frameLength.toInt(), scratch.size)
            val channel = converted.floatChannelData?.get(0)
            if (frames > 0 && channel != null) {
                for (i in 0 until frames) scratch[i] = channel[i]
                assembler.push(scratch, 0, frames)
            }
            // A full pass means that the converter still holds sound of this tap buffer.
            if (status != AVAudioConverterOutputStatus_HaveData || frames == 0) return null
        }
    }

    // The observers only read the notice and hand it on. A nil queue runs each block on the posting thread.
    private fun watch(current: Generation): List<NSObjectProtocol> {
        val center = NSNotificationCenter.defaultCenter
        return listOf(
            // The engine stops by itself when the hardware changes its sample rate or its channel count.
            center.addObserverForName(AVAudioEngineConfigurationChangeNotification, current.engine, null) {
                lose(current, "the audio hardware changed its configuration")
            },
            center.addObserverForName(AVAudioSessionInterruptionNotification, null, null) { note ->
                if (note.unsignedValue(AVAudioSessionInterruptionTypeKey) == AVAudioSessionInterruptionTypeBegan) {
                    lose(current, "an audio session interruption began")
                }
            },
            center.addObserverForName(AVAudioSessionMediaServicesWereLostNotification, null, null) {
                lose(current, "the system media services were lost")
            },
            center.addObserverForName(AVAudioSessionMediaServicesWereResetNotification, null, null) {
                lose(current, "the system media services were reset")
            },
        )
    }

    /** Ends the stream that the system ended. */
    private fun lose(current: Generation, reason: String) {
        if (!current.active.compareAndSet(true, false)) return
        dispatch_async(controlQueue) {
            deliverInputEvent(onEvent, AudioInputEvent.DeviceLost(reason))
            finish(current)
        }
    }

    /** Ends the stream after a failure. The caller can be the tap block, so the engine is freed later. */
    private fun fail(current: Generation, reason: String, cause: Throwable?) {
        if (!current.active.compareAndSet(true, false)) return
        dispatch_async(controlQueue) {
            deliverInputEvent(onEvent, AudioInputEvent.Failed(reason, cause))
            finish(current)
        }
    }

    /** Frees the engine of [current] and sends Stopped, once for each stream. */
    private fun finish(current: Generation) {
        if (!current.finished.compareAndSet(false, true)) return
        release(current)
        // The stream is cleared first, so the observer can start the next one from Stopped.
        val _ = generation.compareAndSet(current, null)
        deliverInputEvent(onEvent, AudioInputEvent.Stopped)
    }

    private fun release(current: Generation) {
        val center = NSNotificationCenter.defaultCenter
        current.observers.forEach { center.removeObserver(it) }
        current.observers = emptyList()
        if (current.tapInstalled) {
            current.tapInstalled = false
            current.engine.inputNode.removeTapOnBus(0u)
        }
        current.engine.stop()
    }

    override fun stop() {
        val current = generation.load() ?: return
        if (!current.active.compareAndSet(true, false)) return
        // A call from the tap block must not wait for the tap to end, so the engine is freed after the block.
        if (current.tapThread.load() == NSThread.currentThread) {
            dispatch_async(controlQueue) { finish(current) }
        } else {
            dispatch_sync(controlQueue) { finish(current) }
        }
    }

    override fun close() {
        locked { closed.store(true) }
        stop()
    }
}

private fun NSNotification?.unsignedValue(key: String?): ULong? = when (val value = this?.userInfo?.get(key)) {
    is NSNumber -> value.unsignedLongValue
    is Number -> value.toLong().toULong()
    else -> null
}

@ExperimentalKiteAudioApi
@Throws(Exception::class)
public actual fun openAudioInput(
    frameSamples: Int,
    source: AudioInputSource,
    onEvent: (AudioInputEvent) -> Unit,
): AudioInput {
    requireFrameSamples(frameSamples)
    check(AVAudioSession.sharedInstance().recordPermission == AVAudioSessionRecordPermissionGranted) {
        "The app has no microphone permission. Ask for it before the open"
    }
    return IosAudioInput(frameSamples, source, onEvent)
}

/** True when the audio session has an input route now. It does not check the microphone permission. */
@ExperimentalKiteAudioApi
public actual fun audioInputAvailable(): Boolean = AVAudioSession.sharedInstance().inputAvailable

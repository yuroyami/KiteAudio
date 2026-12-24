@file:OptIn(
    ExperimentalKiteAudioApi::class,
    kotlinx.cinterop.ExperimentalForeignApi::class,
    kotlinx.cinterop.BetaInteropApi::class,
)

package io.github.yuroyami.kiteaudio.input

import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import io.github.yuroyami.kiteaudio.input.internal.CaptureEngine
import io.github.yuroyami.kiteaudio.input.internal.CaptureHost
import io.github.yuroyami.kiteaudio.input.internal.CaptureSink
import io.github.yuroyami.kiteaudio.input.internal.EngineInput
import io.github.yuroyami.kiteaudio.input.internal.SAMPLE_RATE
import io.github.yuroyami.kiteaudio.input.internal.requireFrameSamples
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

/** The control queue and the engines of the iOS input. The app owns the shared `AVAudioSession`. */
private class IosCaptureHost(private val source: AudioInputSource) : CaptureHost {
    private val controlQueue = dispatch_queue_create("kiteaudio-input", null)
    override fun newEngine(): CaptureEngine = IosCaptureEngine(source)
    override fun later(block: () -> Unit) = dispatch_async(controlQueue, block)
    override fun now(block: () -> Unit) = dispatch_sync(controlQueue, block)
    override fun currentThread(): Any = NSThread.currentThread
}

/**
 * One `AVAudioEngine`. Each start of the input builds a new one, so a start also works after the system ended
 * the stream. Nothing here sets the category of the audio session.
 */
private class IosCaptureEngine(private val source: AudioInputSource) : CaptureEngine {
    private val engine = AVAudioEngine()
    private var tapInstalled = false
    private var observers: List<NSObjectProtocol> = emptyList()

    override fun prepare(sink: CaptureSink): VoiceProcessing {
        val category = AVAudioSession.sharedInstance().category
        check(
            category == AVAudioSessionCategoryPlayAndRecord || category == AVAudioSessionCategoryRecord ||
                category == AVAudioSessionCategoryMultiRoute,
        ) { "the audio session category $category does not record. Set a category that records before the start" }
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
        // The tap asks for buffers of 20 ms. The system can choose another size.
        node.installTapOnBus(0u, (hardware.sampleRate / 50).toUInt(), hardware) { buffer, _ ->
            if (buffer != null) sink.buffer { autoreleasepool { convert(buffer, converter, converted, scratch, sink) } }
        }
        tapInstalled = true
        observers = watch(sink)
        engine.prepare()
        return VoiceProcessing(voice, voice, voice && node.voiceProcessingAGCEnabled)
    }

    override fun start() = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        check(engine.startAndReturnError(error.ptr)) { "AVAudioEngine did not start: ${error.value?.localizedDescription}" }
    }

    override fun release() {
        val center = NSNotificationCenter.defaultCenter
        observers.forEach { center.removeObserver(it) }
        observers = emptyList()
        if (tapInstalled) {
            tapInstalled = false
            engine.inputNode.removeTapOnBus(0u)
        }
        engine.stop()
    }

    /**
     * Converts one tap buffer to 48 kHz mono Float32 and pushes it into [sink].
     * Returns null, or what went wrong in the converter.
     */
    private fun convert(
        buffer: AVAudioPCMBuffer,
        converter: AVAudioConverter,
        converted: AVAudioPCMBuffer,
        scratch: FloatArray,
        sink: CaptureSink,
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
                sink.push(scratch, frames)
            }
            // A full pass means that the converter still holds sound of this tap buffer.
            if (status != AVAudioConverterOutputStatus_HaveData || frames == 0) return null
        }
    }

    // The observers only read the notice and hand it on. A nil queue runs each block on the posting thread.
    private fun watch(sink: CaptureSink): List<NSObjectProtocol> {
        val center = NSNotificationCenter.defaultCenter
        return listOf(
            // The engine stops by itself when the hardware changes its sample rate or its channel count.
            center.addObserverForName(AVAudioEngineConfigurationChangeNotification, engine, null) {
                sink.lost("the audio hardware changed its configuration")
            },
            center.addObserverForName(AVAudioSessionInterruptionNotification, null, null) { note ->
                if (note.unsignedValue(AVAudioSessionInterruptionTypeKey) == AVAudioSessionInterruptionTypeBegan) {
                    sink.lost("an audio session interruption began")
                }
            },
            center.addObserverForName(AVAudioSessionMediaServicesWereLostNotification, null, null) {
                sink.lost("the system media services were lost")
            },
            center.addObserverForName(AVAudioSessionMediaServicesWereResetNotification, null, null) {
                sink.lost("the system media services were reset")
            },
        )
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
    return EngineInput(frameSamples, IosCaptureHost(source), onEvent)
}

/** True when the audio session has an input route now. It does not check the microphone permission. */
@ExperimentalKiteAudioApi
public actual fun audioInputAvailable(): Boolean = AVAudioSession.sharedInstance().inputAvailable

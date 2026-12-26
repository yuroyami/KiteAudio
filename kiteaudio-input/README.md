# kiteaudio-input

`kiteaudio-input` is the microphone module of [KiteAudio](../README.md). It records the default
microphone as mono Float32 samples at 48 kHz, and it calls your code in `commonMain` with frames of
one fixed size.

<sub>AI tools wrote much of the code, tests and documentation in this project, under the direction
and review of its author.</sub>

[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](../LICENSE)

> [!WARNING]
> This module is experimental. Every declaration needs `@OptIn(ExperimentalKiteAudioApi::class)`, and
> the API can change in any release. No Android or iOS device has run the capture code yet.

## What you get

`kiteaudio-input` provides one small capture API backed by Java Sound on the JVM, `AudioRecord` on
Android and `AVAudioEngine` on iOS. Every platform delivers the same thing: mono Float32 samples in
the range -1 to 1, at 48 kHz, in frames of 120, 240, 480 or 960 samples (2.5, 5, 10 or 20 ms).

| Part | What it does |
| --- | --- |
| `openAudioInput` | Opens the default microphone with a frame size, an `AudioInputSource` and an event observer. The open does not record. |
| `AudioInput` | Starts, stops and closes the microphone stream. `frameSamples` is the frame size. `isRunning` is true while the stream records. |
| `AudioCaptureCallback` | Receives each frame on the capture thread of the platform. The array is reused for the next frame. |
| `AudioInputSource` | `Voice` asks the platform for its echo canceller and its noise suppressor. `Raw` asks for no voice processing. |
| `VoiceProcessing` | Says which voice processing the platform really turned on: the echo canceller, the noise suppressor and the gain control. |
| `AudioInputEvent` | Reports a start (with its `VoiceProcessing`), a stop, lost samples (`Overrun`), a stream that the system ended (`DeviceLost`) and failures. |
| `audioInputAvailable()` | Says whether the platform has a microphone that the module can open. It does not check the permission. |
| `AudioInput.preferDevice` | Android only. Records from a chosen `AudioDeviceInfo`, for example the built-in microphone while a Bluetooth headset is connected. |

`kiteaudio-core` is the KiteAudio module that holds the types that several KiteAudio modules share,
`ExperimentalKiteAudioApi` among them. `kiteaudio-input` depends on it and exposes it, so you do not
add it yourself.

There is no Compose dependency, UI, permission request, audio session setup, resampler or
encoder. Pair it with [`kiteaudio-output`](../kiteaudio-output/README.md) to play sound, and with
the Opus packet encoder of [`kiteaudio-codec`](../kiteaudio-codec/README.md) to compress the frames.

## Install

`kiteaudio-input` is on Maven Central. Add the dependency in a Kotlin Multiplatform application:

```kotlin
kotlin {
    sourceSets {
        commonMain.dependencies {
            implementation("io.github.yuroyami:kiteaudio-input:0.5.0")
        }
    }
}
```

The module builds for `jvm`, `android`, `iosArm64` and `iosSimulatorArm64` only. A project that
also targets other platforms adds the dependency to a source set that holds only these platforms.

With the Kotlin Toolchain, add it to `module.yaml`:

```yaml
dependencies:
  - io.github.yuroyami:kiteaudio-input:0.5.0
```

A project needs Kotlin 2.5.0 or newer with Gradle, or the Kotlin Toolchain 0.15.0 or newer.

## A quick tour

### Record frames

This code records 20 ms frames and encodes each frame into one Opus packet. Ask for the microphone
permission before the open (see [Permissions and the audio session](#permissions-and-the-audio-session)).

```kotlin
import io.github.yuroyami.kiteaudio.codec.OpusPacketEncoder
import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import io.github.yuroyami.kiteaudio.input.AudioInput
import io.github.yuroyami.kiteaudio.input.AudioInputEvent
import io.github.yuroyami.kiteaudio.input.AudioInputSource
import io.github.yuroyami.kiteaudio.input.openAudioInput

@OptIn(ExperimentalKiteAudioApi::class)
fun startMicrophone(send: (ByteArray, Int) -> Unit): AudioInput {
    // Make everything that the callback needs before the start.
    val encoder = OpusPacketEncoder(frameSamples = 960)
    val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)

    val input = openAudioInput(frameSamples = 960, source = AudioInputSource.Voice) { event ->
        when (event) {
            is AudioInputEvent.Started -> println("echo canceller: ${event.processing.echoCanceller}")
            is AudioInputEvent.DeviceLost -> println("the system ended the stream: ${event.reason}")
            is AudioInputEvent.Failed -> println("the stream failed: ${event.reason}")
            else -> Unit
        }
    }
    input.start { pcm, frames ->
        // Runs on the capture thread. frames is always 960 here.
        val length = encoder.encode(pcm, 0, packet)
        send(packet, length)   // hand the bytes to a queue. Do not wait here.
    }
    return input
}

val input = startMicrophone { bytes, length -> /* copy and queue */ }
// Later:
input.stop()    // sends Stopped once
input.close()
```

The callback receives the same `FloatArray` for every frame. Copy the samples that you keep after
the callback returns. The samples of a frame that is not full when the stream stops are dropped.

### Check the voice processing

`AudioInputSource.Voice` is a request. The platform decides what it turns on, and
`AudioInputEvent.Started` tells you the result:

```kotlin
is AudioInputEvent.Started -> {
    val p = event.processing
    if (!p.echoCanceller) showHeadphoneHint()
}
```

| Platform | `Voice` gives | `Raw` gives |
| --- | --- | --- |
| JVM | No voice processing. Java Sound has none. | No voice processing. |
| Android | The `VOICE_COMMUNICATION` source, with `AcousticEchoCanceler`, `NoiseSuppressor` and `AutomaticGainControl` where the device has them. | The `MIC` source, with no effects. |
| iOS | The voice processing of `AVAudioEngine`: echo cancellation and noise suppression together, and gain control when the system turns it on. | No voice processing. |

On iOS, the voice processing lowers the volume of other sound on the device. On iOS 17 and later,
the module asks iOS for the smallest step of this ducking.

### Choose a device on Android

`preferDevice` is an extension in the same package. It passes the device to
`AudioRecord.setPreferredDevice` and returns its result:

```kotlin
val builtIn = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
input.preferDevice(builtIn)   // null clears the choice
```

The JVM and iOS always record from the default input.

### Permissions and the audio session

The module never asks for a permission and never changes the audio setup of the app.

- **Android:** your app declares and asks for `RECORD_AUDIO`. Without it, `openAudioInput` throws
  `IllegalStateException("The microphone did not open. Is RECORD_AUDIO granted?")`. The module never
  calls `AudioManager.setMode`, so the phone stays out of call mode.
- **iOS:** your app sets `NSMicrophoneUsageDescription` and asks for the record permission. Without
  it, `openAudioInput` throws `IllegalStateException`. Your app also sets an `AVAudioSession` category
  that records (`playAndRecord`, `record` or `multiRoute`) before `start`. With another category,
  `start` sends `AudioInputEvent.Failed`.
- **JVM:** the operating system can ask the user for microphone access the first time a line opens.

## Platforms

| Target | Backend | Integration requirements and current coverage |
| --- | --- | --- |
| JVM | `javax.sound.sampled.TargetDataLine` | Java 21 or later. A Java Sound input line for 48 kHz mono signed 16-bit PCM. The line holds 80 ms. The repository has tests with a fake line, and tests with a real line that are skipped on a machine with none. |
| Android | `AudioRecord` | minSdk 23. The record holds at least 80 ms. The repository has host tests that drive the input with a fake record. They are not a device test. |
| iOS arm64 | `AVAudioEngine` with a tap on the input node | `.github/scripts/apple_frameworks.py` links a dynamic framework named `KiteAudioInput`. An `AVAudioConverter` changes the hardware rate to 48 kHz mono. Each `start` builds a new engine. The order of starts, stops and system notices has tests with a fake engine that run on the JVM. There are no tests on iOS itself. |
| iOS simulator arm64 | `AVAudioEngine` | The script links the same framework. The simulator does not show how a physical device behaves. |

iOS x64, macOS, tvOS, watchOS, native Linux and Windows, and the web platforms are not configured.

`audioInputAvailable()` returns true on the JVM when Java Sound offers an input line in the format
above. On Android it returns true when the device records that format. On iOS it returns true when
the audio session has an input route now. It does not prove that a stream can start or that the
microphone hears sound.

## Resource and thread contracts

- Make the state of the callback before `start()`. Keep the callback short: no file access,
  logging, waits or locks. A slow callback makes the platform drop sound.
- The JVM and Android read on a worker thread of their own, one for each stream. iOS calls the
  callback from the tap block of `AVAudioEngine`.
- iOS sends the events from a private queue, and `Started` can arrive just after `start()` returns.
- The event observer can run on the capture thread. Move UI work to the UI thread.
- `stop()` ends the stream and sends `Stopped` once. `isRunning` is false when `stop()` returns. It is
  safe from any thread, also from the callback, and safe when the stream is already stopped. A callback
  that calls `stop()` gets no more frames.
- `start()` on a running input does nothing. `start()` while the previous stream is still stopping
  throws `IllegalStateException`. Call `start()` again when `Stopped` arrives. The
  observer can do that itself, from inside the event.
- `close()` stops the stream and frees the microphone for good. It is safe to call more than once.
  `start()` after `close()` throws `IllegalStateException`.
- A start that fails sends `Failed`. It does not throw, and no `Stopped` follows.
- A callback that throws ends the stream with `Failed`, then `Stopped`.
- When the system ends a stream, the input sends `DeviceLost` and then `Stopped`, each once, and
  `isRunning` turns false. The input does not resume by itself. The next `start()` opens the
  microphone again, and sends `Failed` when that fails. These events end a stream:
  - JVM: a line that stops delivering sound, or a read that throws.
  - Android: a read error, or a record that makes no progress for 10 reads.
  - iOS: an audio session interruption that begins, for example a phone call. A change of the
    hardware configuration, for example a new sample rate after a route change. A loss or a reset
    of the system media services.
- `Overrun` reports samples that the platform dropped because the callback was too slow: once for
  longer than the buffer lasts, or a little in every call. The JVM and Android send it before the next
  read. The platforms do not count the lost samples, so the input estimates them from the time that
  passed and the samples that it read. The estimate is usually a little too low. iOS does not send it.

## Good to know

| Topic | Current limit |
| --- | --- |
| Format | Mono, 48 kHz, Float32 only. There is no stereo capture and no other sample rate. |
| Frame size | 120, 240, 480 or 960 samples. Another size throws `IllegalArgumentException` before the microphone opens. |
| Frame timing | The JVM and Android read one frame at a time. The JVM looks about once per millisecond whether the line holds a frame. A sound card or a device that delivers longer periods than the frame still gives a few frames at once. |
| iOS timing | An `AVAudioEngine` tap can deliver about 100 ms per buffer. Then frames arrive in bursts. A consumer that needs a steady pace keeps a buffer of its own. |
| Devices | Android can choose a device with `preferDevice`. The JVM and iOS record from the default input. There is no list of input devices. |
| Recovery | No automatic recovery. After `DeviceLost`, the app calls `start()` again. |
| Full duplex | Input and output are separate streams. Nothing aligns the clock of `kiteaudio-input` with the clock of `kiteaudio-output`. |
| Device coverage | Neither the Android nor the iOS capture code has run on a physical device yet. |

Java callers see declared checked exceptions on the `@Throws` entry points and may need to catch or
declare them. Kotlin callers keep the ordinary exception rules of Kotlin.

## Build and test

Use the `./kotlin` script in the repository root (`kotlin.bat` on Windows). It downloads the JDK
and Kotlin/Native that it needs. Android compilation needs an Android SDK with API level 37.2.
iOS compilation and linking need macOS and an Xcode SDK.

```sh
./kotlin build -m kiteaudio-input -p jvm -p android
./kotlin build -m kiteaudio-input -p iosSimulatorArm64
```

The Kotlin Toolchain does not link Apple frameworks. After a build of an iOS platform,
`python3 .github/scripts/apple_frameworks.py --frameworks KiteAudioInput --platforms iosSimulatorArm64 --build-type debug --no-xcframework`
links `KiteAudioInput.framework` from the klibs.

Run the tests:

```sh
./kotlin test -m kiteaudio-input -p jvm
./kotlin test -m kiteaudio-input -p android
```

Most JVM tests use a fake input line. The tests with `aLine` in their name open the default
microphone, and they are skipped on a machine with none. A skip is not proof that recording works.
The Android tests run on the host JVM with a fake record, and they need the Android SDK in
`ANDROID_HOME`. They do not open a microphone.

The workflow `.github/workflows/instruments.yml` runs these checks in CI: the JVM tests, the public
API checks, the Android build and host tests, and the iOS builds. No CI job records from a physical
microphone.

## Contribute

File one root cause per [GitHub issue](https://github.com/yuroyami/KiteAudio/issues/new). Include
your OS and device, the target, the frame size, the `AudioInputSource`, the `VoiceProcessing` that
`Started` reported, and the events that arrived. For a device report, include the microphone or
headset and whether the failure occurs on open, start, stop, restart or an interruption.

## License

[Apache-2.0](../LICENSE).

`kiteaudio-input` is part of [KiteAudio](../README.md). The other KiteAudio modules are listed
there, among them [`kiteaudio-output`](../kiteaudio-output/README.md) and
[`kiteaudio-synth`](../kiteaudio-synth/README.md).

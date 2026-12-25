# Record from the microphone

**Depends on** `io.github.yuroyami:kiteaudio-input:0.5.0` and
`io.github.yuroyami:kiteaudio-codec:0.5.0`. See [Install](../index.md#install).

`kiteaudio-input` records the default microphone on the JVM, Android and iOS (`iosArm64` and
`iosSimulatorArm64`). It delivers mono Float32 samples at 48 kHz, in frames of 120, 240, 480 or
960 samples, through a callback. The module is experimental, so each call needs
`@OptIn(ExperimentalKiteAudioApi::class)`, and its API can change in any release.

## Record a WAV file

This code records a fixed length of sound and encodes it as a WAV file with AudioKodec:

```kotlin
--8<-- "InputSample.kt:imports"

--8<-- "InputSample.kt:record"
```

`openAudioInput` opens the microphone but does not record. `start` records, `stop` ends the
stream, and `close` frees the microphone. The callback runs on the capture thread of the
platform, so it must not block. It receives the same array for every frame, so copy the samples
that you keep. The sample waits with a `CountDownLatch`, so it is code for the JVM and Android.
The `openAudioInput` call and the callback are the same on iOS.

## Before the open

The module asks for no permission and changes no audio setup:

- On Android, your app asks for `RECORD_AUDIO` first. Without it, the open throws
  `IllegalStateException`.
- On iOS, your app asks for the record permission first. It also sets an `AVAudioSession`
  category that records, such as `playAndRecord`, before `start`. Without the category, the
  stream ends with `AudioInputEvent.Failed`.

## Voice processing

`AudioInputSource.Voice`, the default, asks the platform for its echo canceller and its noise
suppressor. `AudioInputSource.Raw` asks for no processing. `AudioInputEvent.Started` says what the
platform really turned on. Java Sound on the JVM has no voice processing.

## Send the frames over a network

A frame of 960 samples is one frame of the Opus packet encoder of `kiteaudio-codec`. See
[Single packets for real time](../encoding.md#single-packets-for-real-time).

The [README of kiteaudio-input](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-input/README.md)
describes the events, the thread rules and the limits of each platform.

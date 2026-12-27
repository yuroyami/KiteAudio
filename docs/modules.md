# All modules

KiteAudio is a set of artifacts. Every artifact has the group `io.github.yuroyami` and the same version, so add only the
ones that you need.

| Artifact | What it does | Targets |
|---|---|---|
| `kiteaudio-core` | The audio format types that the codec, output and input modules share: `AudioFormat`, `ChannelLayout`, `AudioChannel` and `PcmSource`. Depends on kotlin-stdlib only. | 21: JVM, Android, JS, wasmJs, wasmWasi, Apple, Linux, Windows, Android Native |
| [`kiteaudio-codec`](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-codec/README.md) | Audio containers, codecs and tags: decodes 22 containers, encodes nine formats and edits tags. Depends on kotlin-stdlib and `kiteaudio-core` only. | The same 21 |
| [`kiteaudio-codec-io`](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-codec/README.md#files-on-disk) | The kotlinx-io bridge of the codec: reads a `Path` or `RawSource` and writes to a `Sink` or a `Path`. | The same 21 |
| [`kiteaudio-midi`](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-midi/README.md) | Standard MIDI Files, typed MIDI messages, a tempo map and note pairing. Depends on kotlin-stdlib only. | The same 21 |
| [`kiteaudio-midi-devices`](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-midi/README.md) | MIDI ports through MidiManager on Android, CoreMIDI on Apple and `javax.sound.midi` on the JVM. | JVM, Android, iOS, macOS |
| [`kiteaudio-midi-coremidi`](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-midi/README.md) | CoreMIDI ports for a macOS desktop JVM, through the foreign function API. Needs JDK 22 or later at runtime. | JVM |
| [`kiteaudio-synth`](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-synth/README.md) | SoundFont reading and writing, and a sample-based synthesizer that renders Float32 PCM. Depends on kotlin-stdlib only. | The same 21 |
| [`kiteaudio-output`](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-output/README.md) | Callback-based mono and stereo audio output through Java Sound, AudioTrack, AudioQueue and Web Audio. | JVM, Android, iOS, macOS, JS, Wasm |
| [`kiteaudio-input`](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-input/README.md) | Experimental microphone capture: mono Float32 PCM at 48 kHz through Java Sound, AudioRecord and AVAudioEngine. | JVM, Android, iOS (iosArm64, iosSimulatorArm64) |

## The 21 targets

| Family | Targets |
| --- | --- |
| Android, JVM | Android, `jvm` (Java 21 or newer) |
| Apple | `iosArm64`, `iosSimulatorArm64`, `iosX64`, `macosArm64`, `tvosArm64`, `tvosSimulatorArm64`, `watchosArm64`, `watchosDeviceArm64`, `watchosSimulatorArm64` |
| Other native | `linuxX64`, `linuxArm64`, `mingwX64`, `androidNativeArm32`, `androidNativeArm64`, `androidNativeX64`, `androidNativeX86` |
| Web | `js` and `wasmJs` (browser and Node), `wasmWasi` (Node) |

The build leaves out `macosX64`, because Kotlin deprecates Intel macOS. An app on an Intel Mac can use the JVM artifact.

## Kotlin versions

A project needs Kotlin 2.5.0 or newer with Gradle, or the Kotlin Toolchain 0.15.0 or newer. The JS, Wasm and native code
comes as a Kotlin Archive (KAR), which older versions cannot read. With the Kotlin Toolchain, list the artifact in
`module.yaml`:

```yaml
dependencies:
  - io.github.yuroyami:kiteaudio-codec:0.5.0
```

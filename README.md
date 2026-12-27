<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/readme/hero-dark.svg">
    <img src="art/readme/hero-light.svg" width="100%" alt="KiteAudio, audio in pure Kotlin for Kotlin Multiplatform. Three areas: codecs (MP3, FLAC, Opus, WAV and more), MIDI and synth (MIDI files and SoundFonts), input and output (microphone and speaker). The artifacts are io.github.yuroyami:kiteaudio-codec, kiteaudio-midi, kiteaudio-synth, kiteaudio-input and kiteaudio-output, version 0.5.0.">
  </picture>
</p>

Audio libraries written in Kotlin for Kotlin Multiplatform. KiteAudio decodes and encodes
audio files, reads and writes MIDI, renders SoundFont instruments to PCM, plays PCM on an
output device and records PCM from a microphone. Each library is a separate artifact, so a project
adds only the parts it needs.

<sub>AI tools wrote much of the code, tests and documentation in this project, under the
direction and review of its author.</sub>

[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE)

## Pick a module

| You want to | Use |
|---|---|
| Decode or encode an audio file, or edit its tags | [`kiteaudio-codec`](kiteaudio-codec/README.md) |
| Play samples on a speaker | [`kiteaudio-output`](kiteaudio-output/README.md) |
| Record from a microphone | [`kiteaudio-input`](kiteaudio-input/README.md) |
| Read, write or connect MIDI | [`kiteaudio-midi`](kiteaudio-midi/README.md) |
| Turn MIDI notes into sound with a SoundFont | [`kiteaudio-synth`](kiteaudio-synth/README.md) |

Each link opens the README of that module, with examples and limits.

## Install

0.5.0 is on Maven Central. Every artifact has the group `io.github.yuroyami` and the same version.
For example, for the codec with Gradle:

```kotlin
dependencies {
    implementation("io.github.yuroyami:kiteaudio-codec:0.5.0")
}
```

With the Kotlin Toolchain, in `module.yaml`:

```yaml
dependencies:
  - io.github.yuroyami:kiteaudio-codec:0.5.0
```

The JVM artifacts need Java 21 or newer.
Your project needs Kotlin 2.5.0 or newer with Gradle, or the Kotlin Toolchain 0.15.0 or newer. The
JS, Wasm and native code comes as a Kotlin Archive (KAR), which older versions cannot read.

## Example

Decode an audio file to samples, in common code:

```kotlin
val audio = AudioKodec.decode(bytes)
println("${audio.format.sampleRate} Hz, ${audio.format.channels} channels")
println("${audio.durationSeconds} seconds")
```

`audio.samples` is interleaved Float32. [Play decoded audio](docs/tasks/play-audio.md) sends the
samples to a speaker with `kiteaudio-output`.

## All artifacts

| Artifact | What it does | Targets |
|---|---|---|
| `kiteaudio-core` | The audio format types that the codec, output and input modules share: `AudioFormat`, `ChannelLayout`, `AudioChannel` and `PcmSource`. Depends on kotlin-stdlib only. | 21: JVM, Android, JS, wasmJs, wasmWasi, Apple, Linux, Windows, Android Native |
| [`kiteaudio-codec`](kiteaudio-codec/README.md) | Audio containers, codecs and tags: decodes 22 containers, encodes nine formats and edits tags. Depends on kotlin-stdlib and `kiteaudio-core` only. | The same 21 |
| [`kiteaudio-codec-io`](kiteaudio-codec/README.md#files-on-disk) | The kotlinx-io bridge of the codec: reads a `Path` or `RawSource` and writes to a `Sink` or a `Path`. | The same 21 |
| [`kiteaudio-midi`](kiteaudio-midi/README.md) | Standard MIDI Files, typed MIDI messages, a tempo map and note pairing. Depends on kotlin-stdlib only. | The same 21 |
| [`kiteaudio-midi-devices`](kiteaudio-midi/README.md) | MIDI ports through MidiManager on Android, CoreMIDI on Apple and `javax.sound.midi` on the JVM. | JVM, Android, iOS, macOS |
| [`kiteaudio-midi-coremidi`](kiteaudio-midi/README.md) | CoreMIDI ports for a macOS desktop JVM, through the foreign function API. Needs JDK 22 or later at runtime. | JVM |
| [`kiteaudio-synth`](kiteaudio-synth/README.md) | SoundFont reading and writing, and a sample-based synthesizer that renders Float32 PCM. Depends on kotlin-stdlib only. | The same 21 |
| [`kiteaudio-output`](kiteaudio-output/README.md) | Callback-based mono and stereo audio output through Java Sound, AudioTrack, AudioQueue and Web Audio. | JVM, Android, iOS, macOS, JS, Wasm |
| [`kiteaudio-input`](kiteaudio-input/README.md) | Experimental microphone capture: mono Float32 PCM at 48 kHz through Java Sound, AudioRecord and AVAudioEngine. | JVM, Android, iOS (iosArm64, iosSimulatorArm64) |

## Documentation

- The [codec guides](docs/index.md) have a page per task and per format, and the full support tables.
- The README of each module describes the MIDI, synth, output and input modules.
- The [changelog](CHANGELOG.md) lists what each version changes.

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) covers the build, the tests and the reference tools that
check each codec. Report a security problem as [SECURITY.md](SECURITY.md) describes. Open work
is in [GitHub Issues](https://github.com/yuroyami/KiteAudio/issues).

## License

Apache-2.0. See [LICENSE](LICENSE).

Parts of the code are translations of permissively licensed reference code. [NOTICE](NOTICE) gives
the attribution and license terms for each, and
[reference/REFERENCES.md](reference/REFERENCES.md) records the sources.

Part of the Kite family: [KiteCore](https://github.com/yuroyami/KiteCore),
[ImageKodec](https://github.com/yuroyami/ImageKodec),
[KitePDF](https://github.com/yuroyami/KitePDF),
[ArchiveKodec](https://github.com/yuroyami/ArchiveKodec),
[KiteQR](https://github.com/yuroyami/KiteQR).

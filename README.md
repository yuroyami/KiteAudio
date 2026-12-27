<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="art/readme/hero-dark.svg">
    <img src="art/readme/hero-light.svg" width="100%" alt="KiteAudio, audio in pure Kotlin for Kotlin Multiplatform. Three areas: codecs (MP3, FLAC, Opus, WAV and more), MIDI and synth (MIDI files and SoundFonts), input and output (microphone and speaker). The artifacts are io.github.yuroyami:kiteaudio-codec, kiteaudio-midi, kiteaudio-synth, kiteaudio-input and kiteaudio-output, version 0.5.0.">
  </picture>
</p>

<p align="center">
  A set of audio libraries for Kotlin Multiplatform.<br>
  They decode and encode audio files, play MIDI notes, and use the microphone and the speaker from <code>commonMain</code>.
</p>

<p align="center">
  <sub>AI tools wrote much of the code, tests and documentation in this project, under the
  direction and review of its author.</sub>
</p>

<p align="center">
  <a href="https://central.sonatype.com/artifact/io.github.yuroyami/kiteaudio-codec"><img src="https://img.shields.io/maven-central/v/io.github.yuroyami/kiteaudio-codec?label=Maven%20Central" alt="Maven Central"></a>
  <a href="https://kotlinlang.org"><img src="https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin 2.5.0"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-Apache--2.0-blue" alt="License: Apache-2.0"></a>
</p>

<p align="center">
  <b><a href="docs/index.md">Codec guides</a></b> ·
  <a href="docs/modules.md">All modules</a> ·
  <a href="CHANGELOG.md">Changelog</a>
</p>

## Pick what you need

Each part is an artifact of its own, so your app gets only the parts that you add.

| | Add | To |
| --- | --- | --- |
| **Codecs** | [`kiteaudio-codec`](kiteaudio-codec/README.md) | Decode and encode audio files, and edit their tags |
| **MIDI and synth** | [`kiteaudio-midi`](kiteaudio-midi/README.md) | Read and write MIDI files |
| | [`kiteaudio-synth`](kiteaudio-synth/README.md) | Turn notes into sound with a SoundFont |
| **Input and output** | [`kiteaudio-output`](kiteaudio-output/README.md) | Play samples on the speaker |
| | [`kiteaudio-input`](kiteaudio-input/README.md) | Record from the microphone |

A SoundFont is a file with recorded instruments. Four smaller artifacts, for files on disk and MIDI devices among others,
are in [All modules](docs/modules.md).

## Install

```kotlin
commonMain.dependencies {
    implementation("io.github.yuroyami:kiteaudio-codec:0.5.0")
}
```

The other artifacts have the same group and version. You need Kotlin 2.5.0 or newer, and Java 21 or newer on the JVM.

## Convert an audio file

```kotlin
val audio = AudioKodec.decode(mp3Bytes)
val flac = AudioKodec.encode(audio.samples, audio.format, EncodeTarget.flac())
```

`decode` finds the format by itself. It reads MP3, AAC, FLAC, Opus, Vorbis, WAV and many more, and `audio.samples` holds
the sound as floats. `encode` writes nine formats, MP3 and Opus among them. [Formats](docs/formats.md) has the full list.

## Read a MIDI file

```kotlin
val song = KiteMidi.read(midiBytes).toTimeline()
for (note in song.notes) {
    println("Key ${note.key} at ${song.tempoMap.tickToMicros(note.startTick)} microseconds")
}
```

## Play a note

This uses `kiteaudio-synth` for the sound and `kiteaudio-output` for the speaker.

```kotlin
val synth = Synth(KiteSynth.readFont(soundFontBytes), sampleRate = 48_000)
synth.noteOn(channel = 0, key = 60, velocity = 100) // middle C

val output = openAudioOutput(AudioFormat(48_000, 2))
output.start { buffer, frames ->
    synth.render(buffer, frames)
    frames
}
```

The output calls your code each time it needs more sound. Call `output.close()` when you are done. The library has no
instruments inside, so you bring the SoundFont file.

## Platforms

| | Android | iOS | macOS | JVM | Browser | Linux and Windows, native |
| --- | :---: | :---: | :---: | :---: | :---: | :---: |
| Codecs | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| MIDI files and synth | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| Output | ✓ | ✓ | ✓ | ✓ | ✓ | |
| Input | ✓ | ✓ | | ✓ | | |

A JVM app on macOS, Linux or Windows can use all of them. [All modules](docs/modules.md) has the exact targets.

## Guides

| I want to | Read |
| --- | --- |
| Decode a file, or stream a long one | [Decoding](docs/decoding.md) |
| Write FLAC, MP3, Opus and others | [Encoding](docs/encoding.md) |
| Read and edit tags and cover art | [Tags](docs/tags.md) |
| Play a decoded file | [Play decoded audio](docs/tasks/play-audio.md) |
| Record to a file | [Record from the microphone](docs/tasks/record-audio.md) |
| Connect a MIDI keyboard | [MIDI README](kiteaudio-midi/README.md) |
| Use a SoundFont | [Synth README](kiteaudio-synth/README.md) |

## Good to know

- KiteAudio is not at 1.0 yet, so the API can still change.
- Microphone input is experimental. It has not run on a real Android or iOS device yet.
- Your app asks for the microphone permission, and it sets up the audio session on iOS.
- Output plays one or two channels.

For a complete media player, use [KitePlayer](https://github.com/yuroyami/KitePlayer).

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) covers the build and the tests. Bugs and missing features are in the
[issues](https://github.com/yuroyami/KiteAudio/issues). For a security problem, read [SECURITY.md](SECURITY.md).

## License

KiteAudio is Apache-2.0. Some parts are translations of code with other permissive licenses. [NOTICE](NOTICE) lists
every part.

Part of the Kite family: [KitePlayer](https://github.com/yuroyami/KitePlayer),
[ImageKodec](https://github.com/yuroyami/ImageKodec) and
[ArchiveKodec](https://github.com/yuroyami/ArchiveKodec).

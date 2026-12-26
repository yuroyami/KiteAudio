# kiteaudio-codec

`kiteaudio-codec` is the codec module of [KiteAudio](../README.md). It decodes 22 audio containers to
Float32 PCM, writes FLAC, WavPack, WAV, AIFF, AU, Apple Lossless, Ogg Vorbis, Ogg Opus and MP3, and
edits tags without touching the audio. The same code runs on every target.

`AudioKodec` is the object that your code calls to decode, encode and edit tags. The docs also use
that name for the codec as a whole.

<sub>AI tools wrote much of the code, tests and documentation in this project, under the
direction and review of its author.</sub>

[![Kotlin](https://img.shields.io/badge/Kotlin-2.5.0-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](../LICENSE)

**[Documentation](../docs/index.md)**: a guide per task, a page for each format, and the full
support tables.

Kotlin Multiplatform has no built-in way to decode audio in common code. The player of each
platform gives you playback and not samples, and it does not exist in a WASI runtime. AudioKodec
decodes in `commonMain`, so the same call works on Android, iOS, the JVM, Linux, Windows, watchOS,
in a browser and in a WASI runtime. It has no third-party dependency. It depends on `kotlin-stdlib`
and on `kiteaudio-core`, the KiteAudio module that holds the shared audio format types.

Every format listed here has tests, and most are checked sample for sample against ffmpeg or
the codec's own reference decoder.

This README covers two artifacts:

| Artifact | What it does |
|---|---|
| `kiteaudio-codec` | Containers, codecs and tags. It works on bytes in memory and on your own byte source. |
| `kiteaudio-codec-io` | Optional. Reads and writes files and streams through kotlinx-io. |

## Install

0.5.0 is on Maven Central. Add the artifacts you need:

With Gradle:

```kotlin
dependencies {
    implementation("io.github.yuroyami:kiteaudio-codec:0.5.0")
    // Optional, for files through kotlinx-io:
    implementation("io.github.yuroyami:kiteaudio-codec-io:0.5.0")
}
```

With the Kotlin Toolchain, in `module.yaml`:

```yaml
dependencies:
  - io.github.yuroyami:kiteaudio-codec:0.5.0
  # Optional, for files through kotlinx-io:
  - io.github.yuroyami:kiteaudio-codec-io:0.5.0
```

The JVM artifacts need Java 21 or newer.
Your project needs Kotlin 2.5.0 or newer with Gradle, or the Kotlin Toolchain 0.15.0 or newer. The
JS, Wasm and native code comes as a Kotlin Archive (KAR), which older versions cannot read.

## Usage

### Decode a file

```kotlin
val audio = AudioKodec.decode(bytes)
println("${audio.format.sampleRate} Hz, ${audio.format.channels} channels")
println("${audio.durationSeconds} seconds")
```

`audio.samples` is interleaved Float32, nominally between -1.0 and 1.0. A lossless coding can
also hand back its stored integers untouched through `IntPcmAccess`. See [Decoding](../docs/decoding.md).

### Read the header first

`probe` reads the header and the index tables without decoding the audio:

```kotlin
val info = AudioKodec.probe(bytes)
println(info.codec.displayName)       // FLAC
println(info.durationSeconds)
```

### Stream and seek

A whole-file decode allocates the whole file. For anything long, pull blocks instead. Seeking
is sample accurate, so the decoder lands on the frame you asked for and not on the block that
holds it.

```kotlin
AudioKodec.open(bytes).use { decoder ->
    decoder.seek(decoder.format.sampleRate * 30L)
    while (true) {
        val block = decoder.nextFrame() ?: break
        play(block.samples, block.frameCount)
    }
}
```

### Write a file

```kotlin
val wav = AudioKodec.encode(samples, AudioFormat(44_100, 2), EncodeTarget.wav(16))
val flac = AudioKodec.encode(samples, AudioFormat(44_100, 2), EncodeTarget.flac(bitDepth = 24))
val ogg = AudioKodec.encode(samples, AudioFormat(44_100, 2), EncodeTarget.vorbis(quality = 4f))
```

The encoders write FLAC, WavPack, WAV, AIFF, AU, Apple Lossless in an `.m4a` file, Vorbis
and Opus in Ogg, and MP3, with tags and cover art. See [Encoding](../docs/encoding.md).

### Read and edit tags

Tags work on any file, including one that AudioKodec cannot decode. An edit rewrites the tag
blocks and copies the audio across byte for byte, so a lossy file loses nothing.

```kotlin
val tags = AudioKodec.readTags(bytes)
println(tags[TagField.TITLE])

val edited = tags.edit {
    set(TagField.TITLE, "New title")
    set(TagField.TRACK_NUMBER, 4)
}
val updated = AudioKodec.writeTags(bytes, edited)
```

See [Tags](../docs/tags.md) for merged and raw views, pictures, chapters and loudness values.

### Files on disk

`kiteaudio-codec` never touches the filesystem. `kiteaudio-codec-io` adds the bridge to kotlinx-io, with a
seekable file source and an atomic write:

```kotlin
val info = Path("song.flac").openAudioSource().use { AudioKodec.probe(it) }

Path("out.wav").writeAudioAtomically { sink ->
    AudioKodec.encode(samples.asPcmSource(format), EncodeTarget.wav(24), sink)
}
```

See [Files and kotlinx-io](../docs/files.md).

### More

[Change the sample rate](../docs/resample.md), [mix channels](../docs/mix.md),
[measure loudness](../docs/loudness.md), [draw a waveform](../docs/waveform.md), and
[apply levels and fades](../docs/levels.md). The [task pages](../docs/tasks/index.md) each answer
one "how do I" question in a few minutes, with code that runs in the build.

### Try it

The repository has a sample desktop viewer. Drop a file on its window, or use File > Open, to
see the container and coding, the format and duration, the tags and cover art, and the
waveform, and to play the file through Java Sound:

```sh
./kotlin run -m sample
./kotlin run -m sample -- path/to/song.flac
```

Without a display, it prints the same summary for the file named on the command line.

## Formats

- **Read and write:** FLAC, WavPack, WAV and RF64, AIFF and AIFF-C, AU, Apple Lossless in
  MP4, Vorbis and Opus (mono and stereo) in Ogg, and MP3 (MPEG-1 Layer III, mono and
  stereo). BW64 is read as well.
- **Read only:** Ogg with FLAC and Speex, MPEG audio Layers I and II and the MPEG-2 rates of
  Layer III,
  AAC-LC in MP4 and ADTS, AC-3, Matroska and WebM, Wave64, CAF, Monkey's Audio, True
  Audio, Musepack, AMR, GSM 06.10, iLBC, G.722, G.726, and DSD in DSF and DSDIFF.
- **Tags:** ID3v2, APE, Vorbis comments, MP4 items, RIFF INFO and `bext`, and AIFF text
  chunks are read and written. An ID3v1 block is kept up to date when a file has one. Lyrics3
  and Matroska tags are read.

HE-AAC, Enhanced AC-3, DTS and WMA are refused by name. [Formats](../docs/formats.md) describes
each format, and [Format support](../docs/support.md) has the full tables and how each one is
checked.

## Platforms

Both modules build for 21 targets:

| Family | Targets |
| --- | --- |
| Android, JVM | Android (minSdk 21), `jvm` (Java 21 or newer) |
| Apple | `iosArm64`, `iosSimulatorArm64`, `iosX64`, `macosArm64`, `tvosArm64`, `tvosSimulatorArm64`, `watchosArm64`, `watchosDeviceArm64`, `watchosSimulatorArm64` |
| Other native | `linuxX64`, `linuxArm64`, `mingwX64`, `androidNativeArm32`, `androidNativeArm64`, `androidNativeX64`, `androidNativeX86` |
| Web | `js` and `wasmJs` (browser and Node), `wasmWasi` (Node) |

`macosX64` is not built, because Kotlin deprecates Intel macOS. In a browser, `kiteaudio-codec-io`
reads and writes buffers and streams only, because a browser has no filesystem for kotlinx-io.

## Limits

- AudioKodec decodes and does not play. [`kiteaudio-output`](../kiteaudio-output/README.md) plays the
  samples on the JVM, Android, iOS, macOS and in a browser. [Play decoded audio](../docs/tasks/play-audio.md)
  shows how to connect the two, and what to use on the other platforms.
- Vorbis, Opus and MP3 are the only lossy encoders: Opus in its music mode (CELT) with one or
  two channels, and MP3 as MPEG-1 Layer III with one or two channels at 32, 44.1 and 48 kHz.
  AAC decodes only.
- A header cannot make AudioKodec allocate more than `DecodeOptions.maxAllocationBytes`, which
  defaults to 1 GiB.

## License

Apache-2.0. See [LICENSE](../LICENSE).

Most formats are written from their published specifications. Several decoders are
translations of permissively licensed reference code: Opus from libopus, Apple Lossless from
Apple's reference, WavPack, Monkey's Audio, True Audio, Musepack from libmpcdec, Speex from
libspeex, AMR from opencore-amr, GSM 06.10 from libgsm and iLBC from WebRTC. The Apple
Lossless and WavPack encoders come from the same references. The resampler comes from
speexdsp and the loudness meter from libebur128. [NOTICE](../NOTICE) gives the
attribution and license terms for each, and
[reference/REFERENCES.md](../reference/REFERENCES.md) records the sources.

`kiteaudio-codec` is part of [KiteAudio](../README.md). The other KiteAudio modules are listed
there, among them [`kiteaudio-output`](../kiteaudio-output/README.md) and
[`kiteaudio-input`](../kiteaudio-input/README.md).

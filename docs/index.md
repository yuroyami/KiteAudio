# AudioKodec

Audio containers, codecs and tags written in Kotlin for Kotlin Multiplatform. AudioKodec decodes
22 containers to Float32 PCM, writes FLAC, WavPack, WAV, AIFF, AU, Apple Lossless, Ogg Vorbis,
Ogg Opus and MP3, and edits tags without touching the audio. The same code runs on every target.

AudioKodec is the codec of [KiteAudio](https://github.com/yuroyami/KiteAudio) and comes in the
artifact `kiteaudio-codec`. KiteAudio also has modules for
[sound output](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-output/README.md),
[microphone input](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-input/README.md),
[MIDI](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-midi/README.md) and
[SoundFont synthesis](https://github.com/yuroyami/KiteAudio/blob/main/kiteaudio-synth/README.md).

## Install

0.5.0 is on Maven Central. Add the artifacts you need:

```kotlin
dependencies {
    implementation("io.github.yuroyami:kiteaudio-codec:0.5.0")
    // Optional, for files through kotlinx-io:
    implementation("io.github.yuroyami:kiteaudio-codec-io:0.5.0")
}
```

The JVM artifacts need Java 21 or newer.
Your project needs Kotlin 2.5.0 or newer with Gradle, or the Kotlin Toolchain 0.15.0 or newer. The
JS, Wasm and native code comes as a Kotlin Archive (KAR), which older versions cannot read.

## Quick start

```kotlin
--8<-- "GuideSamples.kt:quick-start"
```

## Try it

The repository has a sample desktop viewer built on the library. Drop a file on its window,
or use File > Open, to see the container and coding, the format and duration, the tags and
cover art, and the waveform, and to play the file through Java Sound:

```sh
./kotlin run -m sample
./kotlin run -m sample -- path/to/song.flac
```

Without a display, it prints the same summary for the file named on the command line.

## Tasks

Short pages that each end in code to paste: [decode a file](tasks/decode.md),
[stream and seek](tasks/stream-and-seek.md), [play gapless](tasks/gapless.md),
[read tags](tasks/read-tags.md), [edit tags](tasks/edit-tags.md),
[cover art](tasks/cover-art.md), [encode FLAC](tasks/encode-flac.md),
[use kotlinx-io](tasks/kotlinx-io.md), [play decoded audio](tasks/play-audio.md) and
[record from the microphone](tasks/record-audio.md). Every
code sample on those pages is included from a test that runs in the build.

## Guides

- [Decoding](decoding.md): decode a file, read a header, stream and seek, handle bad input
  and play the result.
- [Encoding](encoding.md): write FLAC, WavPack, WAV, AIFF, AU, Apple Lossless, Ogg Vorbis, Ogg Opus
  and MP3, with tags and artwork.
- [Exact integer PCM](integer-pcm.md): encode integer samples without a round trip through
  floats.
- [Tags](tags.md): read and edit every tag format, with pictures, chapters and loudness values.
- [MP4 metadata](mp4-tags.md) and [Broadcast Wave metadata](broadcast-wave.md): the details of
  those two carriers.
- [Files and kotlinx-io](files.md) and [Seekable file input](file-input.md): read from and write
  to files with the `kiteaudio-codec-io` module.

## Processing

- [Change the sample rate](resample.md)
- [Mix channels](mix.md)
- [Measure loudness](loudness.md)
- [Draw a waveform](waveform.md)
- [Levels, fades and test signals](levels.md)

## Formats

[Formats](formats.md) lists what AudioKodec reads and writes and describes each container
and coding. [Format support](support.md) has the full support tables and how each format is
checked. Several codings have their own page:
[AAC](aac.md), [AC-3](ac3.md), [AMR](amr.md), [DSD](dsd.md),
[G.722 and G.726](g722-g726.md), [GSM 06.10](gsm.md), [iLBC](ilbc.md),
[Matroska and WebM](matroska.md), [Monkey's Audio](ape.md),
[MPEG audio in MP4](mpeg-in-mp4.md), [free-format MPEG audio](mpeg-free-format.md),
[Musepack](musepack.md), [chained Ogg](ogg-chains.md), [Speex](speex.md),
[True Audio](tta.md), [Vorbis floor zero](vorbis-floor-zero.md) and [WavPack](wavpack.md).

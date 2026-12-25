# Changelog

## 0.5.0 - 2026-12-25

- Breaking: the JS, Wasm and native code of each library comes as one Kotlin Archive (KAR). A project
  needs Kotlin 2.5.0 or newer with Gradle, or the Kotlin Toolchain 0.15.0 or newer. The artifacts of
  single JS, Wasm and native platforms, such as `kiteaudio-codec-iosarm64`, are gone, so depend on
  `kiteaudio-codec` instead. The `-jvm` and `-android` artifacts stay.
- The mu-law encoder takes the nearest of the 255 values for both signs. Before, negative samples were
  rounded away from zero, which added an offset and up to 3.6 dB of noise. Both G.711 encoders round
  floats to 16 bits instead of cutting them off.
- The Microsoft ADPCM encoder picks a predictor for each channel of each block and searches for the
  best codes. Tones gain 1 to 23 dB and noise about 1 dB. Encoding takes longer.
- QuickTime IMA ADPCM (`ima4` in AIFF-C and CAF) decodes to ffmpeg's samples, with up to 19 dB less
  noise in quiet audio. A seek back decodes from the start, so with `allowSlowSeek = false` it throws.
- Integer PCM decodes and encodes several times as fast on the JVM and 5 to 35 times as fast in
  JavaScript.
- DSD converts nearly twice as fast on the JVM and about 15 times as fast in JavaScript.
- An MP3 cut out of a longer one keeps its full length: the first frames, whose data stayed behind,
  are silent instead of missing. The same cut in MP4 or Matroska decodes instead of throwing.
- MP3 seeks start as far back as the bit reservoir reaches, so they are exact at 8 kbit/s too. All
  three MPEG layers skip an ID3 tag between joined files when seeking, and a damaged frame header
  costs one frame instead of the rest of the stream.
- MP3, ADTS and AC-3 streams that change their sampling rate or channel count throw
  `CorruptStreamException` at the change, or end there in tolerant mode. Before, the changed part was
  left out without a word.
- AAC in channel configurations 11 (6.1) and 12 (7.1 with side and back pairs) decodes. 13 and 14 are
  refused by name. All four were reported as a corrupt file.
- AC-3 decodes 1.3 to 1.5 times as fast on the JVM, and with `reuseBuffers` allocates a tenth or less.
- MP3 and MP2 decode 1.6 to 1.9 times as fast as before on the JVM.
- Native FLAC decodes 1.4 to 2 times as fast on the JVM: a frame decodes in one attempt instead of six to
  eight.
- On JavaScript, FLAC up to 24 bits decodes about 20 times as fast, and WavPack and True Audio about 5
  times. On the JVM all three are up to 1.4 times as fast.
- The MP3 encoder is about a fifth faster. The speedup itself does not change a byte.
- The FLAC encoder is 8 to 15 times as fast on the JVM and allocates a tenth or less at the default effort.
  The speedup itself does not change a byte.
- Loud or noisy 24-bit FLAC files come out up to 20 percent smaller. Such blocks were stored uncompressed.
- The FLAC encoder leaves out low bits that are zero in a whole block, so 16-bit audio in a 24-bit file takes
  about as much space as in a 16-bit one, half of what it took.
- The MP3 encoder keeps samples past full scale, as the Vorbis and Opus encoders do. Before, it clipped
  them.
- The MP3 encoder at a constant bitrate divides each frame by what its channels need. Centered stereo
  gains up to 12 dB at 320 kbit/s.
- `DecodeOptions(tolerant = true)`: a seek in MPEG audio, in packet codings, in `ima4` and in iLBC passes
  over damage in the frames before its target.
- `DecodeOptions(tolerant = true)`: a damaged AAC block that reads as spectral band replication or a
  coupling channel ends the stream like other damage. Before, it threw `UnsupportedFeatureException`.
- An Ogg FLAC packet whose start is damaged throws `CorruptStreamException`, or ends a tolerant decode
  after the frames before it. Before, it was skipped as metadata and the rest played one block early.
- `DecodeOptions(tolerant = true)`: a chained Ogg file ends at the first damage, as its guide says.
  Before, playback went on with the next recording at a wrong position.
- A reserved value in a FLAC frame throws `CorruptStreamException`, or ends a tolerant decode after the
  frames before it. Before, one flipped bit could throw `UnsupportedFeatureException` in both modes.
- `DecodeOptions(tolerant = true)`: a damaged packet that runs out of bits, or a damaged frame header in
  Matroska, no longer loses the audio before it. Strict mode reports the packet's place in the file.
- `DecodeOptions(tolerant = true)`: a True Audio or Monkey's Audio file cut off inside its first frame
  throws, as FLAC and WavPack do. Before, it opened as an empty file.
- The build moves to the Kotlin Toolchain 0.15.0.
- The AAC decoder takes the noise of each block from the block's number, so a seek gives the samples
  that playing through gives. A file that uses noise substitution decodes to other noise samples than
  in 0.4.0, with the same energy. Other AAC files decode as before.
- `kiteaudio-midi-devices` and `kiteaudio-midi-coremidi` depend on kotlinx.coroutines 1.12.0-rc01, up from 1.11.0.
- `kiteaudio-input`: a capture callback that is a little too slow every time now raises `Overrun`, with a
  count near the real loss. Before, only a single call longer than the 80 ms buffer did.
- Breaking: `DeviceInquiryReply.manufacturerId` has the new bit `LONG_ID` set for an id of three
  bytes, so `0E` and `00 00 0E` are no longer the same maker.
- Breaking: `SysEx` throws `IllegalArgumentException` for a data byte above 0x7F, and
  `SysExChunk.toMessage` returns null for a chunk that holds one.
- A system message stored bare in a MIDI file track, such as a clock byte, reads as a `SysExChunk`
  of kind `F7`. Such a file now writes back.
- `TempoMap` finds a tempo with a binary search instead of a walk from tick 0. A time past the limit
  of a `Long` stops at `Long.MAX_VALUE` instead of turning negative.
- `KiteMidi.write` writes into one growing array. It allocates a tenth of the memory and runs about
  five times faster.
- `kiteaudio-input` reads one frame at a time on the JVM and Android, so frames of 2.5, 5 and 10 ms no
  longer arrive in bursts every 20 ms. A capture callback that calls `stop()` gets no more frames.
- `kiteaudio-input`: the event observer can call `start()` from inside `Stopped`. Before, the call threw.
- `kiteaudio-output` and `kiteaudio-input`: on the JVM and Android, a `start()` after `DeviceLost` or after a
  failed start opens a new line, `AudioTrack` or `AudioRecord`. Before, it used the dead one again and failed.
- `kiteaudio-input` on iOS: an interruption or a `stop()` while the microphone starts no longer leaves the
  input stuck, possibly with the microphone on. `Started` now comes from the event queue, always before `Stopped`.
- `MidiStreamParser` loses only one message when its callback throws. Before, the next notes came
  out with key and velocity swapped.
- Android MIDI: `close()` fails an open that is still in flight, a closed object leaves memory while
  its scope lives on, and a note no longer lands inside a long SysEx from another thread.
- MIDI inputs on every backend log an exception from the message callback and go on with the next
  message. On Android it ended the app, and on the JVM the sequencer played its tick twice.
- JVM MIDI: `close()` empties `ports`, as on the other backends.
- JVM MIDI: a SysEx that `javax.sound.midi` delivers in several parts arrives as one complete
  message instead of a cut one.
- `kiteaudio-output` in a browser: `close()` from the `Started` event no longer leaves a page timer running.
- `kiteaudio-output` in a browser: only the entry with the id `default`, or an empty id, has `isDefault`. A
  listed device that is not the default no longer plays on the system speakers. A list can hold no default.
- MIDI on Android and Apple: when two scans of the device list overlap, the newest reading wins.
  Before, an older one could finish last and leave a wrong `ports` list.
- The Apple MIDI backend sleeps while nothing happens. It woke up 20 times a second, and a closed
  input waited up to 50 ms for its cleanup.
- `kiteaudio-output` rounds to the nearest 16-bit sample on the JVM, Android and Apple. Decoded 16-bit audio
  now reaches the device bit for bit. Before, every sample was one step closer to zero, which distorted quiet sound.
- `kiteaudio-output` on Android: an `AudioTrack` that the system cannot create now sends `Failed` with its
  cause, and `AudioFormatPolicy.Nearest` goes on to the next format.
- `kiteaudio-output` on Android: `latency` keeps its last value after `close()`. Before, it threw.
- `kiteaudio-output` on the JVM: an open that finds no line for the format, also on a machine with no sound
  device, sends `Failed` and throws `LineUnavailableException`. Before, it threw `IllegalArgumentException`.
- Opus in Matroska with channel mapping family 3, ambisonics by projection, now decodes. It was
  refused.
- `probe`, `open` and `decode` name an MPEG transport stream when they refuse it, as `sniff` does.
  The 192-byte packets of a Blu-ray disc are recognized too.
- Bytes that are no audio are refused with `UnsupportedFormatException`. Some were reported as a
  corrupt free-format MPEG recording.
- Binary files with sync-shaped words at equal distances are no longer reported as MPEG audio. MPEG
  frames that do not start the file need more evidence before they are accepted.
- The sample player no longer reports that it still plays while it tells its listener that playback stopped.
- The sample viewer prints a summary of a file with no frames instead of an error.
- Synth: the low-pass filter no longer clicks when a sweep crosses 13500 cents, where it turns off.
- Synth: a bank select (CC 0) waits for the next program change, as MIDI says. Before, it changed the
  instrument of the next note at once.
- Synth: controllers 124 to 127, the omni and mono messages, release all notes like controller 123.
- Breaking: every `Synth` call that takes a channel throws `IllegalArgumentException` for a number
  outside 0 to 15. `noteOn(16, ...)` played on channel 0. In Swift, `setPercussion`, `reset` and the
  one-channel `allSoundOff` and `allNotesOff` now need `try`.
- Synth: the pan keeps the power of both channels constant. A centered sound is 3 dB louder than in
  0.4.0, and a hard-panned one plays as before.
- Synth: the attack of the modulation envelope is convex, as SoundFont 2.04 says. Pitch and filter
  sweeps on the attack rise fast and then level off, and no longer rise in a straight line.
- Synth: the font reader skips generators that SoundFont 2.04 says to ignore: any after the sample
  or instrument record, a key range that is not first and a misplaced velocity range.
- Synth: a sample in a sound card's ROM is silent. Before, a note on it played whatever audio lies
  at the same address in the font file.
- Synth: a font can replace the default pitch wheel modulator. One that stores the default bent
  twice as far, and one with an amount of 0 still bent. A modulator with an undefined curve,
  controller or transform is now ignored.
- Synth: a note that an exclusive class cuts, or whose voice another note takes, fades out over 5
  ms. Before, it stopped within one sample, which is a click.
- Probing or opening a Matroska or WebM file reads the header of each block and steps over the rest.
  It read almost the whole file, video included.
- A Matroska or WebM file that is cut short can be probed, and tolerant mode decodes its whole
  blocks. It was refused in both modes.
- DiscardPadding in Matroska is dropped from the block that states it. The end of the file lost
  audio instead when an earlier block had it, as in files that mkvmerge appended.
- MIDI: pairing the notes of a timeline takes time in proportion to the file. A 900 KB file with one
  key pressed over and over took 41 seconds, and now takes 0.6.
- Synth: the font reader refuses a font whose zone records go back, or whose zones hold more than
  1,048,576 generators or modulators with their global zones. A 480 KB font could take over a minute
  to read.
- `TagBundle`, `TagPicture`, `TagChapter`, `ReplayGain`, `RawTagEntry`, `RawTagBlock` and `RawTags`
  compare by content, so two reads of one file are equal.
- `AudioKodec.writeTags` for a byte array takes `decodeOptions`, so its allocation limit can be
  lowered. The old signature stays for compiled code.
- Ogg Vorbis files whose comment header has padding behind its framing bit, which mutagen writes,
  open and can be tagged.
- A source that fails to deliver its bytes raises the new `AudioSourceException`. `readTags`
  returned an empty bundle, and `writeTags` replaced the tags of the file.
- `AudioKodec.writeTags` refuses a file it does not recognize when that file carries no tag. It put
  an ID3 tag in front of anything, which broke MP4 files that start with a `styp` box. Those are now
  recognized as MP4.
- A Wave64 or CAF file that sox wrote with an odd number of audio bytes opens, and so does an AU
  file whose audio starts at an offset that is not a multiple of 8. Alignment bytes that ffmpeg and
  sox count as audio in 24-bit and GSM files no longer make a strict decode fail.
- WAV files whose sizes were never written, or were written by sox to a pipe, play to the end of the
  file. Sizes of piped sox AIFF files are recognized too. `writeTags` refuses a WAV file like that
  before it writes anything.
- `AudioInfo.durationFrames` and `dataSize` of a WAV, Wave64, AIFF, CAF or AU file that was cut
  short now give what the file holds and not what its header promises. A strict decode still throws.
- The frame count that RF64, BW64 and `fact` state is used only for codings with padded blocks, such
  as ADPCM and GSM, and the field is ignored in BW64. A wrong count no longer shortens PCM, A-law or
  mu-law.
- A WAV or Wave64 channel mask that names more or fewer speakers than there are channels, or
  reserved bits, is read as `ChannelLayout.fromWaveMask` documents instead of being refused.
- AIFF reads its speakers from the `CHAN` chunk and writes that chunk for three or more channels.
  Without it, three or more channels are now `UNKNOWN`; they were given the canonical layout before.
- The 7.1 layout tag of Core Audio is understood in AIFF, CAF and MP4 files, in the order Apple gives it.
- A last G.726 block that is cut short counts in `durationFrames`, so the length matches what is
  decoded.
- DSF and DSDIFF files behind an ID3v2 tag decode from the right place; they gave noise before.
  Missing DSD bytes are reported instead of being replaced with zeros.
- An encode to WAV that passes 4 GiB is marked as RF64 at its own start when the sink already held
  other bytes.
- An AIFF encode of unknown length stops at the last frame that fits into 4 GiB, before it writes
  more, and leaves a valid file.
- On WASI, a relative path opens from the `.` preopen when the host also grants `/`. Before, `/` always won.
- `Dither.Tpdf` gives the same samples on JavaScript as on every other platform, and no longer shifts loud 24-bit samples up by a quarter step. Dithered 16 and 24-bit output differs from before.
- `Pcm.remapChannels` fills the given output array also when both layouts are the same.
- `WaveformReducer.pull` takes time for the buckets that it hands out, not for all that wait.
- `LoudnessMeter`, `Levels.scan` and `WaveformReducer` count a sample that is NaN or infinite as zero. Before, one such sample made `LoudnessMeter` report silence for the rest of the audio.
- `LoudnessMeter` weights the back pair of a layout that also has a side pair, such as 7.1, by 1 as BS.1770-5 does. Before, it was 1.41.
- `LoudnessMeter` refuses sample rates below 4,000 Hz, where its filter does not work. Before, it reported silence or nonsense.
- Matroska chapters come from the edition marked as default, and from the first one only when none
  is. The index of a Matroska file takes 12 bytes for each frame instead of 20.
- `AudioKodec.decode` allocates little more than the samples it returns. One minute of 44.1 kHz
  stereo WAV allocated 105.5 MB for 21.2 MB of samples, and now takes 25.6 MB.
- Output in memory can pass 1 GiB on the JVM. `ByteArrayAudioSink` asked for an array of a size that
  no JVM hands out there.
- CoreMIDI, on the JVM and on Apple targets: the port list follows changes for every `MidiDevices`
  of the process. Before, only the first one saw a port come or go, and none did once that one was
  closed.
- `Path.asAudioSink` and `Path.writeAudioAtomically` can go back and correct a header, so every
  encode target works on a file, with or without a known frame count, and gives the bytes it gives
  in memory. ALAC was refused before, and FLAC files had no MD5.
- `Path.openAudioSource` opens a file on WASI while another file is open.
- Tag edits write back every entry you did not change with its own bytes, name and flags, in ID3,
  Vorbis, APE, MP4, RIFF and AIFF tags. Before, an edit renamed, converted or dropped entries that
  AudioKodec does not model or cannot read. A new value goes where the file kept the old one.
- A tag that is there and cannot be read, such as an ID3 block with a damaged header or a damaged
  `id3 ` chunk, is no longer shadowed or dropped. The edit raises `UnsupportedFeatureException`
  before any output until you call `removeRaw` or `clear()`.
- Breaking: a slash in an artist, composer or lyricist of an ID3v2.2 or 2.3 tag no longer splits the
  value, so `AC/DC` stays one artist. Several values are still written with slashes in version 2.3.
- ID3v2.4 tags whose frame sizes are plain numbers, as old iTunes wrote them, are read completely.
- ID3 text with one zero byte behind UTF-16, UTF-8 text in v2.3 and later strings without their own
  byte order mark are read. A picture frame that links to an address is not a picture anymore.
- Upgrading an ID3v2.2 tag keeps the sort names and refuses a frame it cannot convert by name
  instead of dropping it. Changing between v2.3 and v2.4 converts `IPLS` and `TIPL`, and refuses
  `RVAD` and `EQUA`.
- The iTunes grouping frame `GRP1` gives `GROUPING`. Two ID3 comments with one language and
  description both survive an edit.
- Chapters and private frames no longer multiply when a WAV, AIFF or MP4 file with two tags is
  edited.
- `ReplayGain` that you did not change stays as stored, also with a decimal comma or in two forms.
  Opus files get R128 names and all other formats get ReplayGain names, converted between the two
  references. Gains and peaks are written without rounding errors or exponents.
- FLAC picture blocks with small mistakes and comments without an equals sign survive an edit, and
  `TagWriteOptions.padding` sets the size of the FLAC padding block.
- An Ogg file without a marked end, as an interrupted recording leaves, can be tagged with tolerant
  options when its last page is whole.
- An APE tag with one unreadable item gives the others, keeps item kinds and flags, and is found at
  any size. `album_artist` and `disc`, as FFmpeg writes them, are read.
- MP4 files with zeros at the end of `moov`, `udta` or `meta` can be tagged and keep the title. BMP
  and WebP covers without a type survive an edit.
- WAV and AIFF files whose odd last chunk has no pad byte decode and can be tagged. `IPRT` with
  `3/12` gives track and total, and a damaged INFO list loses no text
  and no unread bytes. A WAV file whose RIFF size leaves out its pad bytes is read with all its tags
  and can be tagged.
- Tag writes check everything before the first byte of output, also when the file starts with an ID3
  tag. A file with many small chunks no longer costs a 64 KiB buffer for each.
- New: `TagBundle.custom` and `TagEditor.setCustom` hold text under a name of your own in every tag
  format. `TagEditor.remove(field, value)`, `removePicture`, `removeCustom` and `removeRaw` drop one
  thing.
- An error in a damaged packet names one position, the one in the file. The text also held a second one,
  an offset inside the packet. The first exception is now the cause.
- `probe` reports a Speex file as stereo when its header states three or more channels, as the decoder
  and speexdec play it.
- An Ogg file whose last page holds no packet keeps its duration and bitrate, and Speex its end trim. The
  position comes from the last page that states one. `probe` falls back to STREAMINFO for Ogg FLAC, as `open` did.
- Speex keeps its start trim and full length when another stream shares the Ogg file. It played 5 to 20 ms
  late with a cut end.
- Seeks in Ogg streams whose packets are larger than a page read a few pages. A seek in 6-channel 24-bit
  FLAC read most of the file. With `allowSlowSeek = false`, a seek that would have to scan is refused.
- A Vorbis file with a codebook that has no used entry decodes when no packet reads from that codebook. It
  was refused, and libvorbis plays it.
- `OpusPacketEncoder` refuses 2.5 ms frames at a constant rate below 8,000 bit/s in its constructor. It
  accepted them and then failed on every frame.
- `OpusPacketDecoder.recover` rebuilds a lost speech frame from the redundant copy in the next packet. The
  support table listed this, and no public function did it.
- Opus decodes four to six times as fast on JavaScript for speech and hybrid audio, and three times for
  music, with the same samples. Its integer arithmetic no longer uses emulated 64-bit numbers.
- A second of 128 kbit/s stereo Opus allocates about 75 KiB with `reuseBuffers`, down from 1.3 MiB.
- The documentation promised samples and packets identical to libopus on every target. They are on the JVM,
  and it now says what JavaScript does.
- Vorbis encodes single instruments, drums and speech much smaller. Twelve rendered items at the default quality
  take 88 kbit/s in the mean, down from 134, with less than half the measured error, and quality 0 now takes
  half of that. The files differ from those of earlier versions.
- Every function of the codec and its file module that can fail says so with `@Throws`. A bad file
  no longer ends a Swift program, where these are now `throws` methods and need `try`, and Java can
  catch `AudioKodecException`. Java code that ignored it has to handle it now, and has to handle
  `Exception` for the functions that write to an `AudioSink`.
- `Path.encodeAudioAtomically` and `Path.writeTagsAtomically` write a file in one call that reports
  every failure, also one on closing. Swift cannot catch that one from a sink.
- Security: a small damaged or hostile file no longer costs far more time or memory than its size
  justifies. This covers the setup headers of Vorbis, the indexes and chapters of MP4 and Matroska, the
  stream headers of True Audio, Musepack, Monkey's Audio and WavPack, chained Ogg files and files with
  thousands of tags. They are read in line with their size, or refused with an `AudioKodecException`.
- True Audio, Musepack and AMR files are held to the same highest sample rate and channel count as the other
  formats.
- `probe` and `open` no longer read the chapters of an MP4 file. `readTags` does, and ignores a chapter track
  of more than 4,096 chapters.
- MP4 files that state more packets than their chunks hold are refused before memory is taken for the index.
- A Vorbis stream whose codebooks have more than 262,144 entries together can be probed but not decoded.
  Encoders write some tens of thousands at most.
- Opus: `open` checks the decoders of all streams in a file against `maxAllocationBytes` and creates each one
  when it is first needed.
- Probing a Matroska file with compressed frames inflates only the start of each frame, except for PCM. A frame
  that inflates to more than 8 MiB is refused.
- `durationFrames` of a Matroska file that cannot be decoded and states no usable duration is null. It was 0
  or a meaningless number.
- A Matroska tag without a name is skipped. It made `readTags` throw `IllegalArgumentException`.
- At most 64 tags are read from the end of a file. Files in use have three or four.
- A cover whose media type is empty or not plain text no longer blocks every edit of a FLAC or Ogg file.
  AudioKodec takes the type from the image, or throws `UnsupportedFeatureException`.
- Synth: `pruned` and `merged` take time in proportion to the font when many samples are linked in a chain.
- The sample viewer shows text from a file as plain text. A title could contain a page that loaded images from
  the network.
- Java callers can leave out default arguments and reach the factories and constants of companions
  without `Companion`: `AudioKodec.INSTANCE.decode(file)`, `new DecodeOptions(true)`,
  `EncodeTarget.flac()`.

## 0.4.0 - 2026-12-05

KiteAudio 0.4.0 adds two experimental parts for sound that travels over a network in real
time, such as a voice chat: a module that records the microphone, and an Opus codec for
single packets. The API of 0.3.0 does not change. KiteAudio is now built with Kotlin 2.5.0,
and that has two effects on a project that uses 0.3.0: see "Changed: Kotlin 2.5.0". All nine
artifacts have version 0.4.0: the eight artifacts of 0.3.0 and the new `kiteaudio-input`.

### Experimental API

- `kiteaudio-core` has the new annotation `ExperimentalKiteAudioApi`. It marks an API that can
  change or disappear in any release.
- Code that calls such an API needs `@OptIn(ExperimentalKiteAudioApi::class)`. Without the
  opt-in, the code does not compile.
- Everything that 0.4.0 adds is experimental: the whole `kiteaudio-input` module and the two
  Opus packet classes.

### Added: the input module

- The new artifact `io.github.yuroyami:kiteaudio-input` records the default microphone. Its
  package is `io.github.yuroyami.kiteaudio.input`. It builds for `jvm`, `android`, `iosArm64` and
  `iosSimulatorArm64`. It depends on `kiteaudio-core` and exposes it.
- `openAudioInput` opens the microphone and returns an `AudioInput`. `start` records, `stop`
  ends the stream, and `close` frees the microphone.
- An `AudioCaptureCallback` receives mono Float32 samples at 48 kHz, in frames of one fixed
  size: 120, 240, 480 or 960 samples (2.5, 5, 10 or 20 ms).
- `AudioInputSource.Voice` asks the platform for its echo canceller and its noise suppressor.
  `AudioInputSource.Raw` asks for no voice processing. `AudioInputEvent.Started` carries a
  `VoiceProcessing` value that says what the platform really turned on.
- `AudioInputEvent` also reports a stop (`Stopped`), lost samples (`Overrun`), a stream that
  the system ended (`DeviceLost`) and a failure (`Failed`).
- When the system ends a stream, the input sends `DeviceLost` and then `Stopped`, and it does
  not resume by itself. The app calls `start()` again. `kiteaudio-output` follows the same rule.
- `audioInputAvailable()` says whether the platform has a microphone that the module can open.
- On Android, `AudioInput.preferDevice` records from a chosen `AudioDeviceInfo`.
- The backends are Java Sound on the JVM, `AudioRecord` on Android and `AVAudioEngine` on iOS.
- The module asks for no permission and changes no audio session. The app asks for the
  microphone permission. On iOS the app also sets an `AVAudioSession` category that records.
- For Swift, `.github/scripts/apple_frameworks.py` links the framework `KiteAudioInput` for
  `iosArm64` and `iosSimulatorArm64`.
- The tests drive the JVM and Android code with a fake line and a fake record. No Android or
  iOS device has run the capture code yet, and iOS has no tests.
- The [README of kiteaudio-input](kiteaudio-input/README.md) describes the thread rules and the
  limits of each platform. The new docs page "Record from the microphone" records a WAV file.

### Added in the codec

- `OpusPacketEncoder` encodes Float32 PCM at 48 kHz into single Opus packets, one frame in each
  packet, with no container. Use it for sound that travels over a network in real time.
- The encoder takes 1 or 2 channels, a bit rate from 6,000 to 510,000 bit/s, a frame of 120,
  240, 480 or 960 samples, and a complexity from 0 to 10. With `vbr = false` every packet has
  the same size. A packet is at most `OpusPacketEncoder.MAX_PACKET_BYTES` (1275) bytes long.
- The encoder uses the CELT mode of Opus at full bandwidth, as the Ogg Opus file encoder does.
- `OpusPacketDecoder` decodes single packets of every Opus mode into Float32 PCM at 8, 12, 16,
  24 or 48 kHz, in mono or stereo. `conceal` fills the place of a lost packet, and `reset`
  starts a new stream.
- The Ogg Opus file encoder, `EncodeTarget.opus`, writes the same files as in 0.3.0.
- The encoding guide has the new section "Single packets for real time".

### Changed: Kotlin 2.5.0

- KiteAudio is built with Kotlin 2.5.0. Version 0.3.0 was built with Kotlin 2.4.21.
- A project that uses KiteAudio on iOS, macOS, tvOS, watchOS, Linux, Windows, Android Native,
  JS or Wasm needs Kotlin 2.5.0 or later. A Kotlin 2.4 compiler cannot read the libraries
  that Kotlin 2.5.0 builds for these platforms.
- A project that uses KiteAudio only on the JVM or on Android can stay on Kotlin 2.4.
- The `watchosArm32` target is removed, because Kotlin 2.5.0 does not compile it. In 0.3.0,
  `kiteaudio-core`, `kiteaudio-codec`, `kiteaudio-codec-io`, `kiteaudio-midi` and
  `kiteaudio-synth` had this target. A project that builds for `watchosArm32` stays on 0.3.0.
- The other watchOS targets do not change: `watchosArm64`, `watchosDeviceArm64` and
  `watchosSimulatorArm64`.

### Build

- The publish workflow, the consumer check and the API site include `kiteaudio-input`.
- The workflow for the MIDI, synth and output modules also runs the checks of `kiteaudio-input`.

## 0.3.0 - 2026-11-27

The first release of KiteAudio. KiteAudio holds the codec, MIDI, synth and output
libraries in one repository. Each library is its own artifact, and all eight artifacts
have version 0.3.0. No earlier version of any of them is on Maven Central.

### Changed in the merge

The artifacts and packages have new names:

| Artifact before | Artifact now | Package now |
|---|---|---|
| `io.github.yuroyami:audiokodec` | `io.github.yuroyami:kiteaudio-codec` | `io.github.yuroyami.kiteaudio.codec` |
| `io.github.yuroyami:audiokodec-io` | `io.github.yuroyami:kiteaudio-codec-io` | `io.github.yuroyami.kiteaudio.codec.io` |
| `io.github.yuroyami:kitemidi` | `io.github.yuroyami:kiteaudio-midi` | `io.github.yuroyami.kiteaudio.midi` |
| `io.github.yuroyami:kitemidi-io` | `io.github.yuroyami:kiteaudio-midi-devices` | `io.github.yuroyami.kiteaudio.midi.devices` |
| `io.github.yuroyami:kitemidi-io-coremidi` | `io.github.yuroyami:kiteaudio-midi-coremidi` | `io.github.yuroyami.kiteaudio.midi.coremidi` |
| `io.github.yuroyami:kitesynth` | `io.github.yuroyami:kiteaudio-synth` | `io.github.yuroyami.kiteaudio.synth` |
| `io.github.yuroyami:kitert` | `io.github.yuroyami:kiteaudio-output` | `io.github.yuroyami.kiteaudio.output` |

- The public types and objects keep their names, for example `AudioKodec`, `KiteMidi`,
  `KiteSynth` and `AudioKodecException`. The `AUDIOKODEC_*` environment variables also stay.
- The Apple frameworks `AudioKodec`, `AudioKodecIO` and `KiteSynth` keep their names. Three
  frameworks have new names: `KiteMidi` (was `KiteMIDI`), `KiteMidiDevices` (was `KiteMIDIIO`)
  and `KiteAudioOutput` (was `KiteRT`). Swift code imports the new names.
- The names that a debugger, a profiler or a MIDI tool shows now start with `KiteAudio`. The
  CoreMIDI client is `KiteAudio`. Its port names start with `KiteAudio in` or `KiteAudio out`.
  The threads and dispatch queues are `KiteAudio-output-*` and `KiteAudio-midi-*`.
- The default `clientName` of `coreMidiDevices` is `KiteAudio`. Its log messages go to the
  logger `io.github.yuroyami.kiteaudio.midi.coremidi`.
- The klib names follow the artifact names, for example `io.github.yuroyami:kiteaudio-codec`.
- The temporary files of the codec use the prefix `kiteaudio-codec-`. The benchmark reads the
  system property `kiteaudio-codec.benchmark.cache`.
- The MIDI corpus test reads its folder from the environment variable `KITEAUDIO_MIDI_CORPUS`.

### Added: the core module

- The new artifact `io.github.yuroyami:kiteaudio-core` holds the audio format types that the codec and the
  output module share: `AudioChannel`, `ChannelLayout`, `AudioFormat` and the `PcmSource` interface. Its
  package is `io.github.yuroyami.kiteaudio.core`. It depends on kotlin-stdlib only and builds for the 22
  targets of the codec.
- The codec and the output module depend on `kiteaudio-core` and expose it, so a project does not add it
  itself.
- These four types moved out of the codec package. Change their imports from
  `io.github.yuroyami.kiteaudio.codec` to `io.github.yuroyami.kiteaudio.core`.
- `AudioFormat` has `framesToMicros`, for an `Int` and for a `Long` frame count, and `microsToFrames`. They
  round down. They throw `IllegalArgumentException` for a negative value and for a result that does not fit
  a `Long`.
- `AudioFormat.floatFrameBytes` is removed. Nothing used it.
- The output takes a decoded format with no conversion: `openAudioOutput(decoded.format)`.

### Added in the MIDI modules

- `kiteaudio-midi` reads and writes Standard MIDI Files of formats 0, 1 and 2 with
  `KiteMidi.read` and `KiteMidi.write`. A file has PPQ or SMPTE timing (`Division`). The module
  depends on kotlin-stdlib only.
- Typed MIDI 1.0 messages: the channel messages, such as `NoteOn`, `ControlChange` and
  `PitchBend`, the system common and real-time messages, and `SysEx`. `toBytes()` encodes a
  message, and `KiteMidi.parseMessage` decodes one.
- Typed meta events, such as `SetTempo`, `TimeSignature`, `KeySignature` and `TextEvent`. An
  unknown meta event reads as `UnknownMeta`, and system exclusive data in a file reads as
  `SysExChunk`. Both keep their bytes.
- `SmfFile.toTimeline()` and `KiteMidi.readTimeline` give a `MidiTimeline`. It holds the events of
  every track at absolute ticks, the notes paired from presses and releases (`MidiNote`), and a
  `TempoMap` that converts ticks to microseconds and back.
- `UniversalSysEx` builds device inquiry, master volume and master tuning messages, and reads a
  device inquiry reply.
- `kiteaudio-midi-devices` lists MIDI ports, opens them and sends and receives typed messages
  through one `MidiDevices` interface. It uses MidiManager on Android (`androidMidiDevices`),
  CoreMIDI on iOS and macOS (`appleMidiDevices`) and `javax.sound.midi` on the JVM
  (`jvmMidiDevices`). On Android, `openBluetoothMidiDevice` connects a Bluetooth instrument.
- `MidiStreamParser` turns a byte stream into messages. It handles running status, system
  exclusive messages split across packets, and real-time bytes between them.
- `kiteaudio-midi-coremidi` gives a macOS desktop JVM CoreMIDI ports through the foreign function
  API (`coreMidiDevices`). It needs JDK 22 or later at runtime. `coreMidiAvailable()` checks for
  macOS, that JDK and the CoreMIDI framework.
- `kiteaudio-midi` builds for the 22 platforms of the codec.
  `kiteaudio-midi-devices` builds for the JVM, Android, iOS and macOS.

### Changed in the MIDI module

- `SequenceNumber`, `ChannelPrefix`, `PortPrefix`, `SmpteOffset` and `TempoEntry` reject values that a
  Standard MIDI File cannot store. They throw `IllegalArgumentException`, and the message names the range.
- `TimeSignature` also rejects a `clocksPerClick` or a `thirtySecondsPerQuarter` outside 0 to 255. Before,
  the writer cut these values to one byte.
- `SmpteOffset` has a new last parameter, `framesPerSecond`, with a default of 24. It takes the values of
  `Division.Smpte.framesPerSecond`, and the file stores it in bits 5 and 6 of the hours byte.
- The reader keeps a meta event whose values the typed model cannot hold as `UnknownMeta` with its raw
  bytes, so the file loads and the event writes back unchanged. Before, a tempo of 0, a key signature
  of more than 7 sharps or a time signature that `TimeSignature` rejects failed the file. A channel prefix
  above 15 lost its high bits, and a key signature mode above 1 was written back as 1.
- A payload that is too short still fails with `MidiFormatException`.
- `TempoMap.microsToTick` can no longer divide by zero, because `TempoEntry` rejects a tempo of 0.
- `MidiOutput.send` and `MidiOutput.sendRaw` on a closed output throw `MidiPortException`, also for an
  empty array. Before, the JVM backends dropped the bytes, and the Apple backend ignored an empty array
  before it checked for close. This applies to the JVM, Android, Apple and CoreMIDI for the JVM backends.
- No `MidiInput` callback starts after `close()` returns. `close()` waits for a callback that already
  runs on another thread. Before, a callback could still start just after `close()` returned.
- On the JVM `javax.sound.midi` backend, a port of a device that is unplugged while open is lost. Its
  `send` and `sendRaw` throw `MidiPortException`, and its input delivers nothing. Before, a handle could
  stay on the dead device, and after one of two identical devices was unplugged, a new open of the
  other one could reach that dead device.
- When a group of identical devices on the JVM gets smaller, every open port of that group is lost. The
  JDK gives no way to tell identical devices apart, so this can also end a port whose device still works.

### Added in the output module

- `kiteaudio-output` plays mono or stereo PCM. `openAudioOutput` opens an output, and an
  `AudioRenderCallback` fills interleaved Float32 frames on demand.
- The backends are Java Sound on the JVM, `AudioTrack` on Android, AudioQueue on iOS and macOS,
  and Web Audio in a browser for JS and wasmJs. The native backends write signed 16-bit PCM. The
  browser plays Float32 through an `AudioWorkletNode`, or through scheduled `AudioBuffer`s where a
  page cannot run a worklet.
- `audioOutputDevices()` lists the output devices, and `openAudioOutput` plays on the default
  device or on a chosen one. `AudioFormatPolicy.Nearest` opens the closest format that the
  device accepts. `AudioOutput.format` holds the format to render in, and
  `AudioOutput.deviceFormat` holds the format of the hardware, or null.
- `AudioOutputEvent` reports a start, a stop, a short render (`Underrun`), a slow render
  (`Overrun`), a dropout of the device (`DeviceUnderrun`), a stream that the system ended
  (`DeviceLost`) and a failure.
- `AudioOutput.latency` gives a `Latency` value, and its `LatencyQuality` says whether the value is
  an estimate or a measurement.
- `audioOutputAvailable()` is a quick check before an open. It does not prove that a stream can
  open.
- The module depends on `kiteaudio-core` and exposes it.

### Changed in the output module

- The device API has new names: `AudioSink` is now `AudioOutput`, `AudioSinkEvent` is now `AudioOutputEvent`
  and `openAudioSink` is now `openAudioOutput`. `AudioSink` stays the name of the byte sink of the codec.
- The module's own `AudioFormat` and `ChannelLayout` are removed. The module uses the types of
  `kiteaudio-core`. `ChannelLayout.Mono` and `ChannelLayout.Stereo` are now `ChannelLayout.MONO` and
  `ChannelLayout.STEREO`, and `AudioFormat.layout` is now `AudioFormat.channelLayout`.
- `AudioFormat` has no default layout. Write `AudioFormat(48_000, ChannelLayout.STEREO)` or
  `AudioFormat(48_000, 2)`.
- `openAudioOutput` plays a layout of one or two channels and ignores the speaker positions. A layout of
  more channels throws `IllegalArgumentException`.
- `AudioFormat.microsToFrames` returns `Long`. Before, it returned `Int` and gave a negative or zero frame
  count for a long duration, for example 13 hours at 48 kHz.
- On iOS and macOS, a stream that the system ends sends `DeviceLost` and then `Stopped`, and `isRunning` turns
  false, as on the other platforms. This covers a queue that stops running, and on iOS an interruption, a lost
  output device and a loss or reset of the media services. Call `start()` again to play. The app still owns the
  `AVAudioSession`.
- The new event `AudioOutputEvent.DeviceUnderrun(count, total)` reports a device that ran out of sound although
  every render was full. `Underrun` still means a render that returned fewer frames. In the browser, silence after
  full renders and a page timer that fired late now send `DeviceUnderrun` instead of `Underrun`.
- The `preferredFormat` parameter of `openAudioOutput` is now `format`. `openAudioOutput` has two new
  parameters: `device`, an entry of the new `audioOutputDevices()`, and `formatPolicy`. With
  `AudioFormatPolicy.Nearest` the output opens the closest format that the device accepts, and
  `AudioOutput.format` holds it. The new `AudioOutput.deviceFormat` is the format of the hardware, or null.
  On Android, `audioOutputDevices(context)` lists the devices of `AudioManager`.
- On the JVM, `audioOutputAvailable()` is true when any mixer offers an output line for signed 16-bit PCM.
  Before, it checked one fixed format.
- `AudioOutput.stop()` fades the sound out over 5 ms and plays out the queued sound before it halts, so a stop
  no longer clicks. `close()` still ends at once.

### Added in the synth module

`kiteaudio-synth` brings these parts to 0.3.0. It depends on kotlin-stdlib only and builds for the
22 platforms of the codec.

- `KiteSynth.readFont` reads an SF2 font into a `SoundFont`, with its presets, instruments, zones,
  generators, modulators, INFO text and samples. With `keepCompressed = true` it also reads an SF3
  font, and `SoundFont.decoded` turns the compressed samples into frames with a decoder that the
  caller passes in.
- `SoundFontWriter.write` writes a font back as SF2, or as SF3 when samples are still compressed.
  `merged` joins two fonts. `pruned` drops the instruments that no preset uses and the samples
  that no instrument uses.
- `Synth` renders stereo interleaved Float32 PCM from 16 MIDI channels. It plays layered sample
  voices with volume and modulation envelopes, two LFOs, a resonant low-pass filter, modulators,
  reverb and chorus, from a fixed voice pool with voice stealing.
- `Synth` takes channel voice messages, also at a frame offset inside the next render. It handles
  bank and program selection, percussion channels, the sustain and sostenuto pedals, pressure,
  pitch bend and RPN tuning. `referenceA4` and `tuningCents` set the tuning.
- `Synth.interpolation` chooses `Interpolation.Linear`, `Cubic` or `BandLimited`.
- The reader and `Synth` limit the sample bytes, regions, modulator entries and zone pairs that a
  font can claim. Overloads take larger limits for a trusted font.

These parts are new since 0.2.0, the last version in [KiteSynth before the merge](#kitesynth-before-the-merge):

- 24-bit SoundFonts keep every bit. `SampleHeader.lowBytes` holds the low byte of each frame from the `sm24` chunk, `SampleHeader.frame24` gives the full signed value, and `SoundFontWriter` writes the chunk back. Playback still uses the 16-bit frames. The new constructor parameter changes the JVM signature of the `SampleHeader` constructor.
- `Synth.loopBoundary` sets how voices read the frames next to a loop boundary. `LoopBoundary.GuardFrames` is the default and reads the guard frames that the font stores, as before. `LoopBoundary.Wrapped` reads the loop as a circle after the first wrap, so guard frames that do not match the loop cannot change its sound.
- A left and a right sample that link to each other now play as one stereo pair, as SoundFont 2.04 section 7.10 says. Both sides start on the same frame and take their pitch from the right sample's zone, also through a bend, the modulation envelope, the LFOs and the release. Each side keeps its own volume, filter, sends and pan. Before, each side took the pitch of its own zone. A font whose two zones have different pitch settings now sounds different, because its left side follows the right side. A link that is broken, or that has no partner zone for the note, still plays each zone on its own.
- `Interpolation.BandLimited` reads samples through a windowed sinc low-pass whose cutoff follows the step. A note above the pitch of its sample no longer folds its high content back as aliases. Up to a step of 4, aliases that land below 0.8 of the output's Nyquist limit stay at least 96 dB below the tone. The mode adds no latency. For a General MIDI load on the JVM, it costs about 2.2 times the CPU time of `Cubic` on an Apple M2 and about 3.4 times on an x64 Linux machine. `Cubic` stays the default, and `Linear` and `Cubic` render the same samples as before.
- Linked modulators now take effect, as SoundFont 2.04 section 9.5.4 says. A modulator whose destination is a link feeds its output to the target modulator, and the target moves its own generator. A chain of links works in any list order. A cycle, a link to itself and a link past the end of the list add nothing, and neither does a modulator that feeds one of them. Before, every linked route did nothing, so a font with linked modulators now sounds different. The reader now stores a link past the end of its zone's list as `0x7FFF`, so a global zone's link cannot land on a modulator of the zone below it.

### Added in the codec

The uncompressed family end to end, plus FLAC, Vorbis, MPEG audio and Ogg.


- Read and write WAV, including WAVE_FORMAT_EXTENSIBLE, RF64 and BW64.
- Read and write AIFF and AIFF-C, and Sun AU.
- Read Wave64.
- Decode integer PCM at 8, 16, 24 and 32 bits in both byte orders, IEEE float
  at 32 and 64 bits, A-law, mu-law, IMA ADPCM in the WAV and QuickTime block
  layouts, and Microsoft ADPCM.
- Encode all of those except QuickTime IMA.
- Float32 PCM model with an exact integer view for lossless codings, sample
  format conversion, TPDF dither, interleaving and channel remapping.
- Pull-based streaming decoder with sample-accurate seeking.
- Header-only probing.
- A sniffer that names 30 audio formats.
- Guards for truncated, corrupt and hostile input, with a typed exception
  hierarchy and an allocation ceiling.
- Tag reading on any file, decodable or not: ID3v2.2, 2.3 and 2.4, ID3v1 and
  v1.1, APEv1 and APEv2, Lyrics3v2, RIFF `LIST INFO`, Broadcast Wave `bext`,
  AIFF text chunks, and an ID3v2 chunk inside a RIFF or AIFF file.
- A merged tag view with format precedence, alongside every block exactly as
  it was stored.
- Tag writing for ID3v2.3 and 2.4, RIFF `LIST INFO` and AIFF text chunks, with
  the audio payload copied byte for byte.
- Pictures, chapters, numbered genres, ReplayGain and the Opus R128
  convention.
- FLAC, decoded bit-exactly at 8 to 32 bits and encoded at 8, 16 or 24, with
  sample-accurate seeking with or without a seek table, and verification against
  the MD5 the encoding program stored.
- Apple Core Audio Format, read, including packet-table priming and remainder
  trimming, and named channel layouts reordered into AudioKodec's channel
  order.
- The Ogg container, read in full: pages and checksums, packet reassembly
  across pages, several logical streams at once, chained streams and granule
  positions. Vorbis, Opus, FLAC and Speex inside Ogg all decode and seek.
- MP4, M4A, M4B, 3GP and QuickTime, read: the box tree, sample tables, a
  `moov` before or after the audio, fragmented files, edit lists, and
  chapters from a chapter track or a Nero `chpl` list. ALAC, Opus, FLAC and
  uncompressed audio inside decode and seek, and so do AMR and AC-3.
- MP4 item lists, read and written: the standard atoms, freeform items,
  track, disc, tempo and compilation numbers, ReplayGain and cover art, with
  unmodelled items kept and only the `moov` box rebuilt. Changed chapters are
  written as a Nero `chpl` list.
- The iTunes `iTunSMPB` gapless record applied when decoding an MP4 file
  whose edit list does not trim it.
- Apple Lossless encoding into `.m4a` at 16, 20, 24 and 32 bits with one to
  eight channels, translated from Apple's reference encoder and writing the
  same packets, with tags, cover art and chapters.
- Opus encoding into Ogg with `EncodeTarget.opus`: the CELT music mode at full
  bandwidth, mono and stereo, 10 or 20 ms frames, at a constant, constrained
  variable or variable (the default) bit rate from 6 to 510 kbit/s.
  Translated from libopus 1.5.2's CELT encoder and writing the same packets.
  The pre-skip and end trim make the decoded length exactly the input's,
  other sample rates are resampled to 48 kHz, and tags go into the OpusTags
  header.
- Ogg Vorbis encoding, the first lossy encoder, written from the Vorbis I
  specification: `EncodeTarget.vorbis(quality)` on oggenc's 0 to 10 scale,
  one to eight channels in Vorbis's speaker order at 8 to 192 kHz, block
  switching at onsets, a masking model, floor 1, residue types 1 and 2 and
  lossless stereo coupling, with tags in the comment header. It streams to any
  sink, and libvorbisfile, ffmpeg and AudioKodec decode exactly the input's
  length. At the default quality a music-like test signal takes 145 kbit/s and
  scores an `opus_compare` error of 0.38 against libvorbisfile's decode.
- MP3 encoding with `EncodeTarget.mp3(bitrate)` and `EncodeTarget.mp3Vbr(quality)`,
  written from ISO/IEC 11172-3: MPEG-1 Layer III, mono or stereo at 32, 44.1 and
  48 kHz, constant bitrates from 32 to 320 kbit/s and a variable bitrate by
  quality 0 to 9, with psychoacoustic model 2, block switching at onsets, the
  Annex C quantization loops, the bit reservoir and mid-side stereo chosen
  frame by frame. An `Info` or `Xing` frame with the LAME extension makes the
  files gapless in AudioKodec, ffmpeg and libmpg123, and tags go into an
  ID3v2.4 tag. On a music-like test signal, 192 kbit/s scores an
  `opus_compare` error of 0.27 against ffmpeg's decode, where LAME scores
  0.29, and the default variable quality 0.27 at 179 kbit/s.
- A shared Ogg page writer, a forward MDCT and a codec-neutral psychoacoustic
  toolkit (Bark and ERB scales, the absolute threshold of hearing, spreading,
  tonality, masking thresholds and a transient detector) for the encoders that
  follow.
- Raw AAC in ADTS and ADIF framing, probed: rate, channels and bitrate, and
  for ADTS the exact length from its frame headers.
- AAC-LC, decoded from MP4 and ADTS: every tool of the low complexity
  profile, every sampling rate, fixed and program channel configurations
  reordered into AudioKodec's channel order, edit-list trimming and
  sample-exact seeking. Written from ISO/IEC 14496-3 in floating point and
  agreeing with ffmpeg's decoder to within float rounding. HE-AAC, AAC Main,
  SSR and LTP, 960-sample frames and coupling channels are refused by name.
- WavPack, decoded: every encoding mode at 8 to 32 bits and 32-bit float,
  mono to multichannel in AudioKodec's speaker order, exact integers through
  `IntPcmAccess`, block checksums verified, and exact seeking. Hybrid files
  decode to their lossy stream. Translated from WavPack 5.9.0 and identical
  to `wvunpack`. DSD inside WavPack is refused by name.
- WavPack, encoded losslessly at 8, 16, 24 and 32 bits with one to eight
  channels in the fast, normal, high and very high modes, with the RIFF
  header, MD5 sum and APEv2 tags the reference writes. Translated from
  WavPack 5.9.0, and byte-identical to `wavpack -m --no-threads`. Tags of
  WavPack files can be rewritten.
- Musepack, decoded: stream version 8 at every quality, mono and stereo,
  with mid/side coding and noise substitution, the exact length its header
  states, and seeking. Translated from libmpcdec, BSD-licensed, and on the
  JVM identical to it float for float. Stream version 7 and older are refused
  by name.
- GSM 06.10, decoded from WAV files in Microsoft's layout and from
  QuickTime and MP4 in the plain one, translated from libgsm in its
  fixed-point arithmetic and identical to it sample for sample on every
  target, with seeking.
- iLBC, decoded in both frame sizes from `.lbc` files in the storage format
  of RFC 3952 and from CAF and QuickTime, translated from WebRTC in its
  fixed-point arithmetic and identical to it sample for sample on every
  target, with exact seeking.
- Tag writing into Ogg files that interleave several logical streams: the
  first audio stream's headers are rebuilt in place and every other
  stream's pages are copied byte for byte, in their original order.
- `Levels` for peak, RMS and clipping scans, silence at the ends, gain and
  linear or logarithmic fades, and `Signals` for sine, square, noise and
  silence.
- Waveform data, `WaveformReducer`: per-bucket minimum, maximum and RMS
  of each channel, pushed a block at a time and pulled in bounded memory,
  identical however the audio is split.
- Loudness measurement, `LoudnessMeter`: integrated, momentary and
  short-term loudness, loudness range and sample and true peak as EBU R 128
  defines them, translated from libebur128 1.2.6 and matching it, with
  ReplayGain 2 track and album values for the tag writers.
- Channel mixing between layouts, `Pcm.mixChannels`, with the downmix
  coefficients of ITU-R BS.775 and ffmpeg's rules for the positions BS.775
  leaves out, refusing a conversion with no defined answer; per-channel gain
  and mid-side conversion.
- Sample rate conversion: `Resampler`, streaming and allocation-free, and
  `Pcm.resample` for a whole buffer. The default mode is speexdsp 1.2.1's
  windowed sinc resampler at quality 10, translated sample for sample, with
  the output aligned to the input; a straight-line mode serves previews.
- DSD, read from DSF and DSDIFF files and converted to PCM at a
  thirty-second of its rate through three linear-phase decimating filters,
  stated in full, with channels in AudioKodec's order, the ID3v2 tags of
  both containers read, and exact seeking. Agrees with ffmpeg's conversion
  tone by tone within the filters' difference. DST compression is refused
  by name.
- Matroska and WebM, read from RFC 9559: Opus, Vorbis, FLAC, MPEG audio,
  AAC-LC, AC-3 and PCM from the first audio track, with a length counted from
  the frames and trimmed by CodecDelay and DiscardPadding that agrees with
  ffmpeg's decode, exact seeking, elements of unknown size, all three lacing
  schemes, zlib-compressed and header-stripped frames, tags and chapters.
  Encrypted tracks are refused by name.
- AC-3, decoded from raw `.ac3` streams, MP4 and Matroska: the three sampling
  rates, every coding mode from dual mono to 3/2 with the low frequency
  channel, all three exponent strategies, the parametric bit allocation with
  delta bit allocation, channel coupling with phase flags and master
  coordinates, rematrixing, block switching channel by channel, dynamic range
  words, CRC checks, and exact seeking. Written from ATSC A/52:2012 in float.
  It agrees with ffmpeg's decoder to within the rounding of that decoder's
  fixed-point coefficients, and exactly once that rounding is reproduced, on
  encoder-written files and on frames that use every element of the format.
  Enhanced AC-3 is refused by name.
- G.722 and G.726, decoded from WAV and AU files, written from the ITU
  Recommendations and exact on every one of the ITU's test sequences, with
  exact seeking. `DecodeOptions.g722Mode` selects G.722's mode 2 or 3.
- AMR-NB and AMR-WB, decoded at every rate, from `.amr` and `.awb` files,
  multichannel ones included, and from 3GP and MP4: comfort noise,
  concealment of frames without data, AMR-WB decoder homing, and seeking.
  Translated from opencore-amr, Apache-licensed, in its fixed-point
  arithmetic, and identical to it sample for sample on every target.
- Speex inside Ogg, decoded: narrowband, wideband and ultra-wideband at every
  quality, variable bitrate, discontinuous transmission and in-band stereo,
  to the samples and length `speexdec` gives, and seeking. Translated from
  libspeex 1.2.1, BSD-licensed, and on the JVM identical to its float build
  float for float.
- True Audio, decoded: 8 to 24 bits including 20-bit audio, any number of
  channels, exact integers through `IntPcmAccess`, every CRC verified, and
  exact seeking. Translated from the format authors' BSD-licensed decoder
  and identical to both `tta -d` and ffmpeg. Password-protected files are
  refused by name.
- Monkey's Audio, decoded: every compression level from fast to insane, 8 to
  32 bits and 32-bit float, one to eight channels in AudioKodec's speaker
  order except seven, exact integers through `IntPcmAccess`, frame checksums
  verified, and exact seeking. Translated from the Monkey's Audio SDK 13.27
  and identical to `mac -d`. Files from before version 3.99 are refused by
  name.
- Apple Lossless, decoded from MP4 and CAF at 16, 20, 24 and 32 bits with one
  to eight channels, exactly, with integers through `IntPcmAccess`.
- Opus, decoded: SILK, CELT and the hybrid of the two, the redundant frames
  that smooth a change of codec, and every channel mapping,
  surround in AudioKodec's channel order and ambisonics with or without a
  demixing matrix. Pre-skip, end trim and the header's output gain are
  applied, and seeking runs 80 ms ahead of its target. Identical to libopus,
  sample for sample, and passes the RFC 8251 conformance vectors.
  The codec core also supports concealment of lost packets and recovery from
  the redundant copy the next packet carries.
- Tolerant Ogg playback preserves the complete prefix before a damaged page,
  missing page or broken continuation, with its duration and seek range.
- Vorbis, decoded: floor type 1, residue types 0, 1 and 2, channel coupling,
  block switching, and up to eight channels reordered into AudioKodec's channel
  order. Checked against libvorbis sample for sample at every quality level.
  Floor type 0 is decoded as well, although no encoder has emitted it since
  the format's 2001 beta releases.
- An inverse MDCT and a complex FFT in `commonMain`, checked against the
  transforms' own definitions rather than only against another decoder.
- Ogg comment headers, written, by rebuilding the header pages and renumbering
  the pages after them with the audio packets left untouched.
- Vorbis comments and FLAC picture blocks, read and written, with seek tables,
  cue sheets and application blocks carried across a tag edit untouched.
- The MPEG audio framing layer: frame headers for MPEG-1, 2 and 2.5 in all
  three layers, sync words confirmed against the frames that follow them,
  `Xing`, `Info` and `VBRI` headers, LAME gapless trimming, and exact
  durations for constant and variable bitrate files alike. Layers I, II and
  III all decode, with sample-accurate seeking.
- `kiteaudio-codec-io`, the optional kotlinx-io bridge.

### Build

- The project builds with the Kotlin Toolchain (`./kotlin`) instead of Gradle,
  on Kotlin 2.4.21.
- `kiteaudio-midi` and `kiteaudio-synth` also build for `js` and `wasmJs`, and
  their tests run there in Node through `.github/scripts/web-tests/run.py` (#164).
- `kiteaudio-midi` and `kiteaudio-synth` also build for `linuxX64`, `linuxArm64` and
  `mingwX64`. Their common tests run on `linuxX64` and `mingwX64` in CI (#164).
- `kiteaudio-midi` and `kiteaudio-synth` also build for `wasmWasi`, tvOS, watchOS and Android
  Native, so they build for the 22 platforms of the codec. Their tests run on `wasmWasi` in Node.
  CI builds the tvOS, watchOS and Android Native klibs but runs no tests on them (#164).
- `kiteaudio-output` builds for `js` and `wasmJs` and plays in the browser through a Web Audio worklet, or through scheduled `AudioBuffer`s where a page cannot run one, through `openAudioOutput` and no other new API. A context the browser suspends or interrupts while playing ends the stream with `DeviceLost`. Its tests run in Node the same way, and `kiteaudio-output/verification/web` checks playback in a browser.
- The tests of the Android output run on the host JVM through `./kotlin test -m kiteaudio-output -p android`, and CI runs them.
- `.github/workflows/publish.yml` publishes the eight artifacts to Maven Central as one deployment, so a
  release goes out complete or not at all. Before the upload, the project in `consumer-check/` tests the
  signed artifacts on the JVM and on `linuxX64` (#174).
- `reference/REFERENCES.md` covers the core, MIDI, synth and output modules. Each section lists the
  specifications that the code names, the numbers it takes from Freeverb and the implementations that
  must stay unopened (#176).
- `kiteaudio-output/verification/android` and `kiteaudio-output/verification/ios` hold two small apps that
  check the output on a real phone: the `DeviceUnderrun` count on Android (#162), and interruptions and
  lost routes on iOS (#161).

## KiteSynth before the merge

These entries come from the changelog of the KiteSynth repository. They name the
artifact `kitesynth`, which is `kiteaudio-synth` now.

### After 0.2.0

Build:

- The project builds with the Kotlin Toolchain (`./kotlin`) instead of Gradle, on Kotlin 2.4.21.
- Android builds compile against API level 37.2.

### 0.2.0

Breaking changes:

- `SampleHeader` holds its own frames in `data`. `start` and `end` are gone, and loop points count from the first frame of the sample.
- `SoundFont.sampleData` is gone. `SoundFont` gains `info`, the INFO text of the file.
- `Voice.start` no longer takes a sample pool.
- Channel 9 is a drum channel from the start. When the font has no kit, it is silent instead of playing the first preset.
- Controller 121, Reset All Controllers, keeps volume, pan, bank, program and the effect sends, as General MIDI says. `Synth.reset(channel)` still resets everything except program and bank.
- `referenceA4` now tunes every melodic note. A note keeps the table tuning and A4 it started with; pitch bend and RPN tuning still move it.
- Controller values are 7-bit, as MIDI's are. A bank select above 127 no longer reaches bank 128: use `setPercussion` for drums.
- `SoundFont.voicesFor(bank, program, ...)` picks a preset the way a channel does. Bank 128 is drums, and a missing bank tries bank 0 before the first preset.
- A note plays its zone's filter, modulation envelope, LFOs and modulators. A font now sounds as its author programmed it, which is often darker and moves more than in 0.1.
- Volume (controller 7) and expression (controller 11) follow the concave curve of the SoundFont default modulators. A middle value is quieter than before.
- `VoicePlan` has two more constructor parameters, `generators` and `modulators`. Both have defaults.

Added:

- `SoundFontWriter`, which writes a font that reads back unchanged. In 0.2.0 this held for 16-bit samples only: the reader ignored the `sm24` chunk, so a 24-bit font lost the low 8 bits of each frame. 0.3.0 keeps them.
- `SoundFont.merged` and `SoundFont.pruned`. The merged font is pruned. Both keep stereo and linked samples together, and a link to a missing sample becomes a mono sample.
- Modulators on every zone.
- Percussion channels with `setPercussion` and `isPercussion`, and bank 128 kits.
- `presetOn`, `bankOn`, `programOn`, `controller`, `bendRangeSemitones`, `channelPressure` and `polyPressure` on `Synth`.
- Pitch bend range, fine tune and coarse tune through RPN data entry.
- The sostenuto pedal, pan from controller 10 for new notes, and channel and key pressure.
- Pitch bend moves notes that are already sounding.
- The volume envelope moves in decibels, as the format means it. The attack rises in amplitude, and the key number scales hold and decay around middle C.
- A resonant low-pass filter on every voice, `LowPassFilter`.
- The modulation envelope and both LFOs, `Lfo`. Vibrato, tremolo and filter sweeps now sound.
- Modulators change the sound. `DefaultModulators` holds the SoundFont 2.04 defaults. A zone's own modulator adds to them, or replaces the default it matches.
- Controllers, channel pressure, key pressure and the pitch wheel move notes that are already sounding, through the modulators that read them.
- Reverb and chorus sends on every voice, and a stereo chorus on `Synth.chorus`. Controllers 91 and 93 set each channel's sends.
- Cubic interpolation, on by default. `Synth.interpolation = Interpolation.Linear` costs less.
- `Units.gainOf`, which turns centibels into a gain from a table.
- SF3 fonts. `KiteSynth.readFont(bytes, keepCompressed = true)` keeps each sample's Ogg Vorbis bytes in `SampleHeader.compressed`. `SoundFont.decoded` turns them into frames with a decoder you pass in, and `SoundFontWriter` writes a font that is still compressed as an SF3 file. KiteSynth still depends on nothing.

Fixed:

- A sample header that claims frames past the data is cut to the frames that exist.
- An SF3 font read without `keepCompressed` is refused with a message instead of playing noise. A `Synth` refuses a font whose samples are still compressed.
- A NaN or an infinity in a voice or in the room's input comes out as silence and no longer stays in the filter or the reverb. A value that overflows inside the room empties it.
- The reverb stops working once its input and its tail both stay under -120 dB, and empties itself. A silent room then costs almost nothing and gives out exact zeros.
- A released note ends once its sound stays under -90 dB for 50 ms. Before, it ran until its envelope alone had fallen 96 dB, often seconds after anyone could hear it.

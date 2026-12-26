# Contributing

## Before writing code

Read [reference/REFERENCES.md](reference/REFERENCES.md). It lists the source
trees this project may be written from and the ones it must never open. That
boundary is what keeps the Apache-2.0 license honest, and a contribution that
crosses it cannot be accepted whatever its quality.

Prefer implementing from a specification over porting from an implementation,
even a permissive one. The result reads like Kotlin instead of like translated
C.

## What a format needs before it is merged

1. Tests that compare against another implementation, not against
   hand-written expectations. Lossless codings must match bit for bit. Lossy
   ones need a stated numeric bound and a comment explaining the number.
2. Malformed-input coverage: truncation at every interesting boundary, and
   mutation of the header fields. No input may produce a throwable outside
   `AudioKodecException`, and none may hang. A new container goes into the
   shared sweep in `HostileInputTest` rather than getting its own hand-written
   cases.
   Add a short valid file to `HostileInputFixtures` when a container gains a
   decoder. Its coverage check follows `AudioContainer.isDecodable`; the shared
   tests visit every truncation boundary and every byte's eight individual bit
   flips, in strict and tolerant probing, streaming and complete decoding.
3. Seeking and duration tests where the format supports them.
4. Tag round-trips where the format carries tags, with the audio payload
   proved byte-identical across a tag write.
5. An entry in [docs/support.md](docs/support.md) and [docs/formats.md](docs/formats.md),
   and an update of [the codec README](kiteaudio-codec/README.md) if its claims change.
6. A page in `docs/` for anything a caller would have to guess at.
7. `./kotlin do updateAbi` and `./kotlin do updateKlibAbi` run, and the result committed.
   The klib dump needs a macOS build of every platform first (`./kotlin build`).
   The output, input and MIDI device modules have public API that only Android has, so they
   have an Android dump as well: `./kotlin do updateAndroidAbi` writes it.

A public function or constructor that gains a parameter keeps its old signatures, because a
library compiled against the previous release links to them. Add the parameter last, with a
default, and mark it `@IntroducedAt("<next version>")`; the compiler generates the older
signatures and the dumps change by added lines only. A function can have `@JvmOverloads` as
well. On a constructor the two clash, so a type that grows, such as `DecodeOptions` or
`TagWriteOptions`, has no `@JvmOverloads` there and gives Java short constructors by hand.

A public function that throws as a normal outcome declares it with `@Throws`. Without it the
exception ends a Swift program, and Java cannot catch `AudioKodecException`.

A decoder ships before its encoder, always. The decoder is the encoder's first
test harness, and an encoder whose output nothing can read is untestable.

## Order of work

Finish what is started before starting the next thing. A group of related
issues is a label, and the tracking issue inside it, where one exists, holds
the order and the hazards. Do not open work in the next group while the
current one has a failing test on any target.

The library uses `0.x` versions with an honest feature table. `1.0.0` waits
until no known conformance failure is open against any format that the docs
list.

## Dependencies

Latest versions are fine, including alpha and beta ones, as long as every
target still builds and the suite still passes on all of them.

## Style

Two documentation rules catch people out: no em dashes anywhere, and no claim
that the committed code does not support. The documentation uses American
spelling.

A code sample added to `docs/` is not typed into the page. It lives in a test under
`docs-samples/test/io/github/yuroyami/kiteaudio/codec/docs/`, a module
that sees only the published modules, between `// --8<-- [start:name]` and
`// --8<-- [end:name]` markers, and the page includes it with
`--8<-- "File.kt:name"`. The test must run the sample on input it makes itself
and assert what the page says it does. `./kotlin test -m docs-samples` runs the
samples, and `mkdocs build --strict` fails on a missing file or marker. The
Web Audio sample is the one exception to the location: it is Kotlin/JS, so it
lives in `kiteaudio-codec/test@js` and runs with
`python3 .github/scripts/web-tests/run.py --platform js`.

Code follows the official Kotlin style.

## Running the tests

The project builds with the [Kotlin Toolchain](https://github.com/JetBrains/kotlin-toolchain).
The `./kotlin` script in the root downloads the toolchain on its first run, and the
toolchain downloads its own JDK, Kotlin/Native, Node.js and Chrome. `./kotlin build`
builds every module, and `./kotlin test` runs the tests. Android steps need the
Android SDK in `ANDROID_HOME`.

The MIDI, synth, output and input modules have their own JVM tests:

```sh
./kotlin test -m kiteaudio-midi -m kiteaudio-midi-devices -m kiteaudio-midi-coremidi -p jvm
./kotlin test -m kiteaudio-midi-devices -p android
./kotlin test -m kiteaudio-synth -p jvm
./kotlin test -m kiteaudio-output -p jvm
./kotlin test -m kiteaudio-output -p android
./kotlin test -m kiteaudio-input -p jvm
./kotlin test -m kiteaudio-input -p android
python3 .github/scripts/web-tests/run.py --module kiteaudio-midi --module kiteaudio-synth --module kiteaudio-output
```

The last command runs the MIDI, synth and output tests on JS and wasmJs in Node, as the
codec modules' web tests run below. It also runs the MIDI and synth tests on wasmWasi.

The `kiteaudio-output` JVM tests open the default output device and play a quiet tone.
Most `kiteaudio-input` JVM tests use a fake input line. The tests with `aLine` in their name
record from the default microphone, and they are skipped on a machine with none. The
`kiteaudio-input` Android tests use a fake record, and iOS has no tests yet. The
`kiteaudio-midi-devices` Android tests use a fake MIDI service.
Set `KITEAUDIO_MIDI_CORPUS` to a folder of `.mid` files to run the MIDI corpus tests.
The rest of this section is about the codec modules.

To regenerate every JVM fixture and record the exact tool versions, executable
SHA-256, argument arrays, caller recipes and input/output hashes, run:

```sh
python3 generate-test-fixtures.py --output kiteaudio-codec/build/fixtures-first
python3 generate-test-fixtures.py --output kiteaudio-codec/build/fixtures-second --compare kiteaudio-codec/build/fixtures-first
```

Prepare the executable oracles first using the instructions below and
`.github/scripts/prepare-codec-oracles.sh`. The generator uses Python 3.11 or
later, downloads the pinned FLAC corpus, gives the test JVM a fresh temporary
directory, and forces both JVM suites to execute. Recording directories must
be empty. `--tests '*VorbisOracleTest'` selects a smaller recipe; repeat the
option for several suites. Matching versions and build identities are required
for a byte-for-byte comparison. A mismatch saves both normalized manifests
for inspection rather than overwriting an earlier recording.

`test-data/fixture-tools.json` states the last locally qualified versions and
build hashes. Each CI run publishes its own Linux or macOS provenance artifact,
including exact commands and inline Python scripts. `run.json` fingerprints
the owned Kotlin fixture generators, resources and build configuration, so
hand-built data and AudioKodec-generated PCM also have a reproducible recipe.
`runtime-*.json` records the actual test JVM and Kotlin versions.
`commands.json` records files before and after every process, including files
later deleted by tests; consumed pipes have separate byte counts and hashes.
Argument arrays are data, never shell commands to paste or evaluate. No audio
blobs are added to version control by the generator.

Use `oracleStart()` for every JVM test process. The generator checks for
unrecorded calls. Ordinary runs need no recording directory; FFmpeg and FLAC Ogg
fixtures use deterministic stream serials in either mode. Large published
inputs live in ignored caches with pinned manifests and retrieval commands,
including the exact upstream bytes of the two committed FLAC vectors. Their
original upstream encoder invocations are not asserted. The permissive
reference build recipe pins its source revisions; copyleft tools remain
executables only and their implementation source stays unopened.

For tests without provenance recording:

```
./kotlin test -m kiteaudio-core -p jvm
./kotlin test -m kiteaudio-codec -p jvm
./kotlin test -m kiteaudio-codec -p macosArm64
python3 .github/scripts/web-tests/run.py
```

`./kotlin test` cannot run the JS and wasmWasi tests. It runs the wasmJs tests
only in a browser, with a 30-second limit that the malformed-input sweeps
exceed. The script links the JS, wasmJs and wasmWasi tests with the toolchain
and runs them in Node. Add `--module` or `--platform` to run only part of them,
for example `--module kiteaudio-codec-io --platform js`.

This command measures decode speed against the floors recorded in
[docs/support.md](docs/support.md#decode-speed):

```sh
./kotlin run -m sample --main-class=io.github.yuroyami.kiteaudio.codec.sample.BenchmarkKt --jvm-args=-Xmx2g
```

A change to a decoder's inner loops should be measured before and after.
`./kotlin run -m sample` opens the sample viewer.
`./kotlin test -m sample` checks the benchmark's helpers and
the viewer: its summary of a file of every decodable container, its waveform
and playback conversion, and its panel painted off screen. Set
`AUDIOKODEC_SAMPLE_SCREENS` to a directory to keep those pictures; they go to
`sample/build/sample-screens` otherwise. Files ffmpeg writes are skipped when it
is not on `PATH`.

The oracle suites compare against outside tools: `ffmpeg` and `ffprobe`
for most formats, the reference `flac` tools for FLAC, and Apple's `afconvert`
for Core Audio Format files on macOS. Missing tools produce explicit JUnit
skips, which must be reported separately from comparisons that ran. CI prepares
the Linux and macOS dependencies with `.github/scripts/prepare-codec-oracles.sh`
and checks JVM reports with `.github/scripts/check-oracle-results.py`. Linux
permits the eight macOS-only `afconvert` skips; the macOS job runs them as well.

The published FLAC decoder corpus is pinned by commit, byte lengths and
SHA-256 in `test-data/flac-conformance/manifest.tsv`. Its two small committed
vectors run without a download; prepare all 86 licensed vectors with:

```sh
python3 .github/scripts/prepare-flac-conformance.py
./kotlin test -m kiteaudio-codec -p jvm --include-classes='*FlacConformanceTest'
```

The complete corpus occupies about 310 MB in the ignored build cache. Use
`--destination PATH` and `AUDIOKODEC_FLAC_CONFORMANCE_DIR=PATH` to share it between
checkouts. Missing unconfigured vectors are individual skips; a configured
cache with a missing or changed file fails. CI prepares the full corpus and
requires a report for every vector. Exact PCM comparisons, typed refusals for
unsupported stream shapes, and faulty-file safety checks are reported separately.

The ID3 identity and mixed-artwork suites also run Mutagen through Python. It reports an actual
test skip when the module is unavailable. Use an isolated interpreter:

```sh
python3 -m venv /tmp/kiteaudio-codec-tag-oracle
/tmp/kiteaudio-codec-tag-oracle/bin/python -m pip install mutagen==1.47.0
AUDIOKODEC_MUTAGEN_PYTHON=/tmp/kiteaudio-codec-tag-oracle/bin/python ./kotlin test -m kiteaudio-codec -p jvm
```

Mutagen is a test executable only. Its implementation source must stay
unopened under the same boundary as every other copyleft oracle.

The native text suite also needs ExifTool on `PATH` to read every repeated
RIFF INFO and AIFF text chunk. It reports an actual skip when ExifTool is
missing. On macOS, install it with `brew install exiftool`. Only its public
command-line interface is used; implementation source stays unopened.

The R128 suite also calls libopusfile's documented tag and gain API through
Python. Install libopusfile or set `AUDIOKODEC_OPUSFILE_LIBRARY` to its shared
library. A missing library produces an actual test skip; a configured library
that cannot load fails the test. On macOS:

```sh
brew install opusfile
AUDIOKODEC_OPUSFILE_LIBRARY="$(brew --prefix opusfile)/lib/libopusfile.0.dylib" \
AUDIOKODEC_MUTAGEN_PYTHON=/tmp/kiteaudio-codec-tag-oracle/bin/python ./kotlin test -m kiteaudio-codec -p jvm
```

Only its public API is used. No implementation source is read.

Free-format MPEG comparisons also use libmpg123's documented float output and
length APIs through Python. Install `libmpg123-dev` on Ubuntu or
`brew install mpg123` on macOS. `AUDIOKODEC_MPG123_LIBRARY` can supply the shared
library path; a configured library that cannot load fails the test. The fixture
generator records its binary SHA-256, and reproduction checks require that
identity to match. Its implementation source stays unopened.

## Releasing

`.github/workflows/publish.yml` publishes all nine modules to Maven Central. It starts when a
GitHub release is published. The release tag must name the version in
`library.module-template.yaml`, for example `0.5.0` or `v0.5.0`. Started by hand from the
Actions tab, it is a dry run: it does every step except the upload.

The workflow has five jobs. `upload` starts only after the other four pass:

1. `bundle` runs on macOS. It compiles the release klibs of every platform and checks the
   public JVM, Android and klib API against the committed dumps. Then `scripts/central-zip.sh` packs
   and signs each module and merges the nine Maven Central zips into one, and
   `scripts/check-central-zip.py` checks that no file and no platform is missing.
2. `consumer` runs on Linux. It unpacks the zip as a Maven repository and runs the tests of
   `consumer-check/` on the JVM and on `linuxX64`. `consumer-check/` is a separate project that
   uses the published artifacts, as a user's project does.
3. `codec-tests` runs on Linux. It runs the JVM tests of the codec modules and compares the
   codecs with the reference tools, as `ci.yml` does.
4. `tests` runs on Linux. It runs the JVM tests of the other modules, the sample and the
   documentation samples.
5. `upload` runs for a release only. `scripts/central-upload.sh` uploads the zip as one
   deployment, so the release goes out complete or not at all. `publishingMode` in
   `library.module-template.yaml` sets what Central does after its checks: `auto` publishes
   the deployment, `manual` waits for a click on the Central Portal.

The multiplatform modules go out as Kotlin Archives (KAR): one file holds the JS, Wasm and native
code of a module. The Kotlin Toolchain cannot write that format, so the plugin
[kar-publish](https://github.com/yuroyami/kar-publish) does it. `build-plugins/kar-publish` is a
copy of its release v0.1.0. Do not edit the copy. `kiteaudio-midi-coremidi` is a JVM library and keeps
the standard format.

The workflow reads four repository secrets: `SIGNING_KEY` (the armored secret key),
`SIGNING_KEY_PASSWORD`, `MAVEN_CENTRAL_USERNAME` and `MAVEN_CENTRAL_PASSWORD` (the two parts
of a Central Portal user token). Only the signing step and the upload step see them.

To run the consumer tests against a folder of artifacts, such as an unpacked zip:

```sh
KOTLIN_CLI_JAVA_OPTIONS=-Dmaven.repo.local=/path/to/folder ./kotlin test --project-dir=consumer-check -p jvm
```

The toolchain reads Maven repositories over https only. So the folder takes the place of the
Maven Local repository, and `~/.m2` is not read.

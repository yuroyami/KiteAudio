package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.mpeg.MpegFrameHeader
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MPEG streams that lost frames: cut out of a longer recording, with a
 * damaged header, or joined with a tag between them. Each frame counts and
 * takes its time, and a seek plays what a continuous decode plays.
 */
class MpegCutTest {
    /** A frame whose bit reservoir was cut off is silent and keeps its length, bare and in MP4. */
    @Test
    fun aCutRecordingKeepsItsLengthAndItsTimeline() {
        for (channels in 1..2) {
            val packets = MpegCutFixtures.packets(channels)
            val whole = AudioKodec.decode(MpegCutFixtures.join(packets))
            // A frame that reaches back for main data, which the cut takes away.
            val from = (20 until packets.size).first { MpegCutFixtures.mainDataBegin(packets[it]) > 0 }
            val kept = packets.drop(from)
            // Every frame that reaches back past the cut is lost, and the one after it lacks its overlap.
            var pool = 0
            val sound = 1 + kept.indices.last { i ->
                (MpegCutFixtures.mainDataBegin(kept[i]) > pool).also { pool += MpegFrameHeader.parse(kept[i], 0)!!.mainDataBytes }
            }
            assertTrue(sound in 1..4, "$sound frames are lost")
            val expected = whole.samples.copyOfRange((from + sound + 1) * 1152 * channels, whole.samples.size)
            for (file in listOf(MpegCutFixtures.join(kept), MpegMp4Fixtures.file(kept, "mp4a", channels = channels))) {
                assertEquals(kept.size * 1152L, AudioKodec.probe(file).durationFrames)
                for (tolerant in listOf(false, true)) {
                    val cut = AudioKodec.decode(file, DecodeOptions(tolerant = tolerant))
                    assertEquals(kept.size * 1152, cut.frames)
                    TestSignals.assertClose(expected, cut.samples.copyOfRange((sound + 1) * 1152 * channels, cut.samples.size), 1e-6f, "cut")
                    assertTrue(cut.samples.take(1152 * channels).all { it == 0f }, "a first frame without its data is silent")
                    MpegCutFixtures.checkSeeks(file, cut.samples, channels, listOf(0, 1, 700, 1152, 1153, 3000, 5000, 20_000, cut.frames - 1))
                }
            }
        }
    }

    /** A tag between two joined recordings is one step for a seek, whatever its body looks like. */
    @Test
    fun aSeekPastATagFindsTheFramesPlaybackFinds() {
        val bodies = listOf(
            MpegCutFixtures.join(MpegCutFixtures.packets(2).take(60)) to 2,
            MpegTest().silentFrames(2, count = 60) to 2,
            MpegMp4Fixtures.layerOne(200, 44_100) to 1,
        )
        for ((audio, channels) in bodies) for (size in listOf(1_000, 60_000, 500_000)) {
            // Random bytes hold words shaped like a frame header, and these two make sure of it.
            val body = Random(size).nextBytes(size)
            for (at in listOf(10, size / 2)) audio.copyInto(body, at, 0, 4)
            val tag = MpegEmbeddedTagFixtures.tag(size).also { body.copyInto(it, 40, 0, size - 40) }
            val file = audio + tag + audio
            val whole = AudioKodec.decode(file)
            assertEquals(2 * AudioKodec.decode(audio).frames, whole.frames)
            val source = MpegXingFixtures.CountingSource(file, true)
            AudioKodec.open(source).use { decoder ->
                source.transferred = 0
                val target = whole.frames * 3 / 4 + 5
                assertEquals(target.toLong(), decoder.seek(target.toLong()))
                assertTrue(source.transferred < 2 * audio.size + 4 * 65_536, "a seek read ${source.transferred} bytes")
                val block = assertNotNull(decoder.nextFrame())
                assertContentEquals(whole.samples.copyOfRange(target * channels, (target + block.frameCount) * channels), block.samples)
            }
            val half = whole.frames / 2
            MpegCutFixtures.checkSeeks(file, whole.samples, channels, listOf(half - 1, half, half + 1, half + 2400, whole.frames - 1))
        }
    }

    /** What the search for the next frame passes over must be believed by the frames behind it, in playback too. */
    @Test
    fun aHeaderShapedWordBehindADamagedHeaderIsNotAFrame() {
        val header = byteArrayOf(-1, 0xFB.toByte(), 0x90.toByte(), 0)
        val file = ByteArray(40 * 417) { if (it % 417 < 4) header[it % 417] else 0 }
        file.fill(0, 10 * 417, 10 * 417 + 4)
        header.copyInto(file, 10 * 417 + 100)
        file.fill(-1, 10 * 417 + 104, 10 * 417 + 136)
        assertEquals(39L * 1152, AudioKodec.probe(file).durationFrames)
        for (tolerant in listOf(false, true)) {
            assertEquals(39 * 1152, AudioKodec.decode(file, DecodeOptions(tolerant = tolerant)).frames)
            MpegCutFixtures.checkSeeks(file, FloatArray(39 * 1152 * 2), 2, listOf(9 * 1152, 10 * 1152, 11 * 1152, 30 * 1152, 39 * 1152 - 1))
        }
    }

    /** One header lost costs one frame of the recording and the frames that borrowed from it, never the rest. */
    @Test
    fun everySingleDamagedHeaderCostsOnlyItsFrame() {
        val packets = MpegCutFixtures.packets(2).take(50)
        val whole = AudioKodec.decode(MpegCutFixtures.join(packets))
        // The first frames are what the stream is recognized by, so damage there moves its start.
        for (lost in 4 until packets.size - 1) {
            val file = MpegCutFixtures.join(packets)
            val at = packets.take(lost).sumOf { it.size }
            file.fill(0, at, at + 4)
            val frames = (packets.size - 1) * 1152
            assertEquals(frames.toLong(), AudioKodec.probe(file).durationFrames, "header $lost")
            for (tolerant in listOf(false, true)) {
                val decoded = AudioKodec.decode(file, DecodeOptions(tolerant = tolerant))
                assertEquals(frames, decoded.frames, "header $lost")
                assertContentEquals(whole.samples.copyOf(lost * 2304), decoded.samples.copyOf(lost * 2304))
                val settled = lost + 5
                if (settled < packets.size - 1) {
                    TestSignals.assertClose(whole.samples.copyOfRange((settled + 1) * 2304, whole.samples.size),
                        decoded.samples.copyOfRange(settled * 2304, decoded.samples.size), 1e-6f, "after header $lost")
                }
                if (lost % 7 == 1) MpegCutFixtures.checkSeeks(file, decoded.samples, 2, List(12) { (lost - 4 + it) * 1152 }.filter { it in 0 until frames })
            }
        }
    }

    /** Damage in the frames a seek decodes only to settle does not stop it. */
    @Test
    fun aTolerantSeekPassesOverDamageInItsRunUp() {
        val packets = MpegCutFixtures.packets(2)
        val whole = AudioKodec.decode(MpegCutFixtures.join(packets))
        val damaged = packets.map { it.copyOf() }
        damaged[40].fill(-1, 4, 36)
        val options = DecodeOptions(tolerant = true)
        for (file in listOf(MpegCutFixtures.join(damaged), MpegMp4Fixtures.file(damaged, "mp4a", channels = 2))) {
            for (used in listOf(false, true)) for (frame in 42..60) {
                AudioKodec.open(file, options).use { decoder ->
                    if (used) assertNotNull(decoder.nextFrame())
                    val target = frame * 1152 + 11
                    assertEquals(target.toLong(), decoder.seek(target.toLong()))
                    val block = assertNotNull(decoder.nextFrame(), "frame $frame")
                    assertContentEquals(whole.samples.copyOfRange(target * 2, (target + block.frameCount) * 2), block.samples, "frame $frame")
                }
            }
            // Playing into the damage still ends there.
            assertEquals(40 * 1152, AudioKodec.decode(file, options).frames)
            AudioKodec.open(file, options).use { decoder ->
                assertNotNull(decoder.nextFrame())
                decoder.seek(40L * 1152)
                assertNull(decoder.nextFrame())
            }
        }
    }

    /** Frames of another shape are not junk to step over. */
    @Test
    fun aStreamThatChangesItsShapeSaysSo() {
        val stereo = MpegCutFixtures.join(MpegCutFixtures.packets(2).take(60))
        val mono = MpegCutFixtures.join(MpegCutFixtures.packets(1))
        val layers = listOf(stereo to mono, mono to stereo, stereo to MpegTest().silentFrames(2, count = 30), stereo to mono.copyOf(mono.size / 7),
            MpegTest().silentFrames(2, count = 30) to MpegTest().silentFrames(2, count = 9, compact = true))
        for ((body, other) in layers) for (gap in listOf(ByteArray(0), ByteArray(300) { 0x55 })) {
            // Cut at a whole frame: what follows the last one is the first body again.
            val whole = MpegCutFixtures.join(MpegMp4Fixtures.packets(other.copyOf(wholeFrames(other))))
            val file = body + gap + whole + body
            val at = (body.size + gap.size).toLong()
            assertEquals(at, assertFailsWith<CorruptStreamException> { AudioKodec.probe(file) }.offset)
            assertEquals(at, assertFailsWith<CorruptStreamException> { AudioKodec.decode(file) }.offset)
            assertContentEquals(AudioKodec.decode(body).samples, AudioKodec.decode(file, DecodeOptions(tolerant = true)).samples)
        }
        // A stored frame count leaves the change to playback.
        val fixture = MpegXingFixtures.file(3, count = 40)
        val file = fixture.bytes + stereo
        MpegXingFixtures.put32(file, fixture.tocOffset - 8, 200)
        AudioKodec.open(file).use { decoder ->
            repeat(40) { assertNotNull(decoder.nextFrame()) }
            assertEquals(fixture.bytes.size.toLong(), assertFailsWith<CorruptStreamException> { decoder.nextFrame() }.offset)
        }
    }

    private fun wholeFrames(bytes: ByteArray): Int {
        var at = 0
        while (at < bytes.size) {
            val next = at + MpegFrameHeader.parse(bytes, at)!!.frameBytes
            if (next > bytes.size) break
            at = next
        }
        return at
    }
}

internal object MpegCutFixtures {
    /** Noise and tones that swell and stop, so that the encoder's bit reservoir fills and drains. */
    fun packets(channels: Int): List<ByteArray> {
        val random = Random(7)
        val samples = FloatArray(44_100 * 2 * channels) { i ->
            val t = i / channels
            val level = 0.1 + 0.9 * ((t / 5000) % 3) / 2
            val tone = 0.3 * sin(2 * PI * (330 + 150 * (i % channels)) * t / 44_100)
            (level * (tone + 0.2 * (random.nextDouble() - 0.5))).toFloat()
        }
        val file = AudioKodec.encode(samples, AudioFormat(44_100, channels), EncodeTarget.mp3(if (channels == 1) 64_000 else 128_000))
        // The first frame only describes the file.
        return MpegMp4Fixtures.packets(file).drop(1)
    }

    fun join(packets: List<ByteArray>): ByteArray {
        val bytes = ByteArray(packets.sumOf { it.size })
        var at = 0
        for (packet in packets) {
            packet.copyInto(bytes, at)
            at += packet.size
        }
        return bytes
    }

    fun mainDataBegin(packet: ByteArray): Int = ((packet[4].toInt() and 255) shl 1) or ((packet[5].toInt() and 255) ushr 7)

    /** On a decoder that was just opened and on one that has played, a seek gives what [expected] has there. */
    fun checkSeeks(file: ByteArray, expected: FloatArray, channels: Int, targets: List<Int>) {
        AudioKodec.open(file).use { used ->
            for (target in targets) AudioKodec.open(file).use { fresh ->
                for (decoder in listOf(fresh, used)) {
                    assertEquals(target.toLong(), decoder.seek(target.toLong()))
                    var at = target
                    repeat(3) {
                        val block = decoder.nextFrame() ?: return@repeat
                        assertEquals(at.toLong(), block.positionFrames)
                        assertContentEquals(expected.copyOfRange(at * channels, (at + block.frameCount) * channels), block.samples, "seek to $target")
                        at += block.frameCount
                    }
                    assertTrue(at > target, "nothing plays at $target")
                }
            }
        }
    }
}

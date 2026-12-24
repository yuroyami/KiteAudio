package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Checks the packet encoder and the packet decoder against each other, one packet at a time. */
@OptIn(ExperimentalKiteAudioApi::class)
class OpusPacketCodecTest {

    @Test
    fun aToneSurvivesEncodeAndDecode() {
        val frames = 50
        val input = tone(frames * 960, 1_000.0, 48_000)
        val encoder = OpusPacketEncoder()
        val decoder = OpusPacketDecoder()
        val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
        val frame = FloatArray(960)
        val decoded = FloatArray(frames * 960)
        for (i in 0 until frames) {
            val length = encoder.encode(input, i * 960, packet)
            assertTrue(length in 1..1275, "packet $i has $length bytes")
            assertEquals(960, decoder.decode(packet, 0, length, frame), "packet $i")
            frame.copyInto(decoded, i * 960)
        }
        val at = goertzel(decoded, 1_000.0, 48_000)
        val off = goertzel(decoded, 3_000.0, 48_000)
        assertTrue(at > 20 * off, "1 kHz $at against 3 kHz $off")
    }

    @Test
    fun everyFrameSizeDecodesToItsOwnLength() {
        for (frameSamples in intArrayOf(120, 240, 480, 960)) {
            val encoder = OpusPacketEncoder(frameSamples = frameSamples)
            assertEquals(frameSamples, encoder.frameSamples)
            assertEquals(1, encoder.channels)
            val decoder = OpusPacketDecoder()
            val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
            val length = encoder.encode(tone(frameSamples, 1_000.0, 48_000), 0, packet)
            assertEquals(frameSamples, decoder.decode(packet, 0, length, FloatArray(960)), "$frameSamples samples")
        }
    }

    /** Every corner of the range that the documentation states either works or is refused by the constructor. */
    @Test
    fun everyAcceptedSettingEncodesAFrameThatDecodes() {
        var refused = 0
        for (channels in 1..2) for (bitrate in intArrayOf(6_000, 7_999, 8_000, 510_000)) {
            for (frameSamples in intArrayOf(120, 240, 480, 960)) for (vbr in listOf(true, false)) {
                val what = "$channels channels, $bitrate bit/s, $frameSamples samples, vbr $vbr"
                val encoder = try {
                    OpusPacketEncoder(channels, bitrate, frameSamples, vbr = vbr)
                } catch (_: IllegalArgumentException) {
                    assertTrue(!vbr && frameSamples == 120 && bitrate < 8_000, "$what is refused")
                    refused++
                    continue
                }
                val decoder = OpusPacketDecoder(channels = channels)
                val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
                val input = tone(3 * frameSamples * channels, 1_000.0, 48_000)
                for (frame in 0 until 3) {
                    val length = encoder.encode(input, frame * frameSamples * channels, packet)
                    assertEquals(frameSamples, decoder.decode(packet, 0, length, FloatArray(960 * channels)), what)
                }
            }
        }
        assertEquals(4, refused, "two bit rates in mono and stereo")
    }

    @Test
    fun aBadFrameSizeIsRefused() {
        assertFailsWith<IllegalArgumentException> { OpusPacketEncoder(frameSamples = 1000) }
    }

    @Test
    fun aBadComplexityIsRefused() {
        assertFailsWith<IllegalArgumentException> { OpusPacketEncoder(complexity = 11) }
        assertFailsWith<IllegalArgumentException> { OpusPacketEncoder(complexity = -1) }
    }

    @Test
    fun lowComplexityStillDecodes() {
        val encoder = OpusPacketEncoder(complexity = 0)
        val decoder = OpusPacketDecoder()
        val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
        val pcm = FloatArray(960)
        val length = encoder.encode(tone(960, 1_000.0, 48_000), 0, packet)
        assertEquals(960, decoder.decode(packet, 0, length, pcm))
        assertTrue(pcm.all { it.isFinite() }, "finite samples")
    }

    @Test
    fun aLostPacketIsConcealedWithAFullFrame() {
        val input = tone(10 * 960, 1_000.0, 48_000)
        val encoder = OpusPacketEncoder()
        val decoder = OpusPacketDecoder()
        val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
        val pcm = FloatArray(960)
        for (i in 0 until 10) {
            val length = encoder.encode(input, i * 960, packet)
            decoder.decode(packet, 0, length, pcm)
        }
        assertEquals(960, decoder.conceal(960, pcm))
        assertTrue(pcm.all { it.isFinite() }, "finite samples")
    }

    @Test
    fun silenceStaysSilent() {
        val encoder = OpusPacketEncoder()
        val decoder = OpusPacketDecoder()
        val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
        val silence = FloatArray(960)
        val pcm = FloatArray(960)
        var peak = 0f
        for (i in 0 until 5) {
            val length = encoder.encode(silence, 0, packet)
            assertEquals(960, decoder.decode(packet, 0, length, pcm))
            for (sample in pcm) peak = maxOf(peak, abs(sample))
        }
        assertTrue(peak < 1e-3f, "the decoded peak is $peak")
    }

    @Test
    fun anEmptyPacketIsRefused() {
        val decoder = OpusPacketDecoder()
        assertFailsWith<IllegalArgumentException> { decoder.decode(ByteArray(0), 0, 0, FloatArray(960)) }
    }

    @Test
    fun aTruncatedPacketIsRefused() {
        val encoder = OpusPacketEncoder()
        val decoder = OpusPacketDecoder()
        val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
        val length = encoder.encode(tone(960, 1_000.0, 48_000), 0, packet)
        assertTrue(length > 1, "the whole packet has $length bytes")
        assertFails { decoder.decode(packet, 0, 1, FloatArray(960)) }
    }

    @Test
    fun noPacketIsLongerThanTheMaximum() {
        // Loud noise in stereo at the highest bit rate makes the largest packets.
        val random = Random(7)
        val encoder = OpusPacketEncoder(channels = 2, bitrate = 510_000)
        val packet = ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES)
        val frame = FloatArray(2 * 960)
        var longest = 0
        repeat(20) {
            for (i in frame.indices) frame[i] = random.nextFloat() * 1.8f - 0.9f
            longest = maxOf(longest, encoder.encode(frame, 0, packet))
        }
        assertTrue(longest in 1000..OpusPacketEncoder.MAX_PACKET_BYTES, "the longest packet has $longest bytes")
    }

    private companion object {
        fun tone(frames: Int, frequency: Double, rate: Int): FloatArray =
            FloatArray(frames) { 0.4f * sin(2 * PI * frequency * it / rate).toFloat() }

        fun goertzel(x: FloatArray, frequency: Double, rate: Int): Double {
            val coefficient = 2 * cos(2 * PI * frequency / rate)
            var s1 = 0.0
            var s2 = 0.0
            for (value in x) {
                val s0 = value + coefficient * s1 - s2
                s2 = s1
                s1 = s0
            }
            return s1 * s1 + s2 * s2 - coefficient * s1 * s2
        }
    }
}

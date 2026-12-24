package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.tag.Base64
import io.github.yuroyami.kiteaudio.core.ExperimentalKiteAudioApi
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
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

    /** Drops each packet in turn that the next one carries a copy of, and compares what both functions make of it. */
    @Test
    fun aLostSpeechFrameComesBackFromTheCopyInTheNextPacket() {
        val packets = SPEECH.map { Base64.decodeOrNull(it)!! }
        val whole = OpusPacketDecoder()
        val sound = packets.map { packet -> FloatArray(960).also { assertEquals(960, whole.decode(packet, 0, packet.size, it)) } }
        for (lost in 2 until packets.size - 1) {
            val next = packets[lost + 1]
            fun error(fill: OpusPacketDecoder.(FloatArray) -> Int): Double {
                val decoder = OpusPacketDecoder()
                val pcm = FloatArray(960)
                for (i in 0 until lost) decoder.decode(packets[i], 0, packets[i].size, pcm)
                assertEquals(960, decoder.fill(pcm))
                val difference = pcm.indices.sumOf { (pcm[it] - sound[lost][it]).toDouble().pow(2) }
                assertEquals(960, decoder.decode(next, 0, next.size, pcm), "the next packet still decodes")
                return difference / sound[lost].sumOf { it.toDouble().pow(2) }
            }
            // The offset moves the packet inside a larger array.
            val recovered = error { recover(ByteArray(7) + next, 7, next.size, 960, it) }
            val concealed = error { conceal(960, it) }
            assertTrue(recovered < 0.5, "packet $lost recovers with a relative error of $recovered")
            assertTrue(recovered < concealed, "packet $lost: recovered $recovered, concealed $concealed")
        }
    }

    @Test
    fun recoveryWithoutACopyIsConcealment() {
        val encoder = OpusPacketEncoder()
        val input = tone(6 * 960, 1_000.0, 48_000)
        val packets = List(6) { ByteArray(OpusPacketEncoder.MAX_PACKET_BYTES).let { out -> out.copyOf(encoder.encode(input, it * 960, out)) } }
        val results = listOf<OpusPacketDecoder.(FloatArray) -> Int>(
            { recover(packets[5], 0, packets[5].size, 960, it) },
            { conceal(960, it) },
        ).map { fill ->
            val decoder = OpusPacketDecoder()
            val pcm = FloatArray(960)
            for (i in 0 until 4) decoder.decode(packets[i], 0, packets[i].size, pcm)
            assertEquals(960, decoder.fill(pcm))
            pcm
        }
        assertContentEquals(results[1], results[0])
    }

    @Test
    fun recoveryRefusesWhatItCannotUse() {
        val decoder = OpusPacketDecoder()
        val packet = Base64.decodeOrNull(SPEECH[1])!!
        val pcm = FloatArray(960)
        assertFailsWith<IllegalArgumentException> { decoder.recover(packet, 0, 1, 960, pcm) }
        assertFailsWith<IllegalArgumentException> { decoder.recover(packet, 1, packet.size, 960, pcm) }
        assertFailsWith<IllegalArgumentException> { decoder.recover(packet, 0, packet.size, 1_920, pcm) }
        assertFailsWith<IllegalArgumentException> { decoder.recover(packet, 0, packet.size, 100, pcm) }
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
        /**
         * The first packets of a synthetic vowel from opus_demo of libopus 1.5.2: 20 ms SILK frames, narrowband,
         * made with -inbandfec -loss 20. Each from the second on carries a copy of the frame before it.
         */
        val SPEECH = listOf(
            "CIAKVe8+VgGDBwPugRWjBffbDri3rDPGPGX2",
            "CMBXGnGR2wzZomF6epcM/R0+w6uAzDDLmIiyl9sfSZ0c4vNJaPmPIMA=",
            "CPpdNUZS3wzi3VKGidmKzi08dKZpHZFqXwZ0V9tCj9d+tPCUNLSyBvoYlhKLAg==",
            "CPnlHDWqh23AegOQVlAf+QeNHEk+MWw2qqTQeBmSHHiPziQtFl5UJFV4",
            "CPtqFQj6fN4G7VCojTutVM4MKCy+DGEtfKpouhqT0/uQM+gddTheUdL59Sg=",
            "CPtt6hVGhcW9ER7ZI07+/WQtSkxHgIyAe0t1V/itSniEgkkflpK/KG+f8A==",
            "CPtF8ECHJCyBA/Ycb0GKsKTxRxcOfgb3bIQMUuovEdUL5ARALwe4sZ0CwA==",
            "CPtt6q5B2F3GZHgZTHgQS5LEd3kJvhSIX3+7GniKBva1wn+M1Tw=",
            "CPtxSHBuuXKRlgqcOWs/262snpoSuCPsZz375CjlIdzla8I5nYocGgjyzYA=",
        )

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

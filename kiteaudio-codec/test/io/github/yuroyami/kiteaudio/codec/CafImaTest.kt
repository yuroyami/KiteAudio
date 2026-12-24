package io.github.yuroyami.kiteaudio.codec

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class CafImaTest {
    @Test
    fun codedAndUnspecifiedWidthsUseTheSamePackets() {
        for (channels in 1..2) {
            val original = file(channels, 0)
            val expected = AudioKodec.decode(original).samples
            for (width in intArrayOf(0, 4)) {
                val bytes = file(channels, width)
                assertEquals(192L, AudioKodec.probe(bytes).durationFrames)
                assertContentEquals(expected, AudioKodec.decode(bytes).samples)
                AudioKodec.open(bytes).use { decoder ->
                    assertEquals(192L, decoder.durationFrames)
                    for (target in longArrayOf(0, 1, 63, 64, 127, 128, 191, 192)) {
                        assertEquals(target, decoder.seek(target))
                        val frame = decoder.nextFrame()
                        if (target == 192L) {
                            assertEquals(null, frame)
                        } else {
                            assertNotNull(frame)
                            assertEquals(target, frame.positionFrames)
                            for (channel in 0 until channels) {
                                assertEquals(expected[target.toInt() * channels + channel], frame.samples[channel])
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun acceptingCodedWidthKeepsThePacketGeometryChecks() {
        for (channels in 1..2) {
            val original = file(channels, 4)
            val mutations = listOf(
                32 to intArrayOf(1, 2, 4, -1), // Format flags.
                36 to intArrayOf(0, 33 * channels, 35 * channels, -1), // Bytes per packet.
                40 to intArrayOf(0, 1, 63, 65, -1), // Frames per packet.
                48 to intArrayOf(1, 8, 16, 32, -1), // Bits per channel.
            )
            for ((at, values) in mutations) {
                for (value in values) {
                    val bytes = original.copyOf().also { putBigEndian(it, at, value.toLong(), 4) }
                    for (tolerant in listOf(false, true)) {
                        val options = DecodeOptions(tolerant = tolerant)
                        assertFailsWith<CorruptStreamException>("$channels channels, field $at, value $value") {
                            AudioKodec.probe(bytes, options)
                        }
                        assertFailsWith<CorruptStreamException> { AudioKodec.open(bytes, options).close() }
                    }
                }
            }
        }
    }

    @Test
    fun aPacketGoesOnFromTheFullPredictor() {
        val bytes = file(1, 4)
        fun set(packet: Int, preamble: Int, fill: Int) {
            val at = 68 + packet * 34
            bytes[at] = (preamble shr 8).toByte()
            bytes[at + 1] = preamble.toByte()
            for (i in 2 until 34) bytes[at + i] = fill.toByte()
        }
        // Nibble 1 adds (7 shr 3) + (7 shr 2) = 1 at index 0 and stays there, so the packets end at
        // 64, 128 and 192. The preamble of the second can only say 0.
        set(0, 0, 0x11)
        set(1, 0, 0x11)
        set(2, 128, 0x11)
        val steps = AudioKodec.decode(bytes).samples.map { (it * 32_768).toInt() }
        assertEquals((1..192).toList(), steps)

        // A preamble that cannot continue the last sample, by its predictor or its step index, starts anew.
        set(1, 256, 0x11)
        assertEquals(257, (AudioKodec.decode(bytes).samples[64] * 32_768).toInt())
        set(1, 1, 0x00)
        assertEquals(1, (AudioKodec.decode(bytes).samples[64] * 32_768).toInt())
    }

    @Test
    fun aSeekThatWouldDecodeFromTheStartNeedsSlowSeeking() {
        val bytes = file(1, 4)
        AudioKodec.open(bytes, DecodeOptions(allowSlowSeek = false)).use { decoder ->
            assertEquals(130L, decoder.seek(130L))
            assertNotNull(decoder.nextFrame())
            assertFailsWith<UnsupportedFeatureException> { decoder.seek(100L) }
            assertEquals(0L, decoder.seek(0L))
        }
    }

    @Test
    fun aDamagedPacketLeavesTheOnesBeforeItAsTheyAre() {
        val bytes = file(1, 4)
        val expected = AudioKodec.decode(bytes).samples.copyOf(128)
        bytes[68 + 2 * 34 + 1] = 89
        assertFailsWith<CorruptStreamException> { AudioKodec.decode(bytes) }
        assertContentEquals(expected, AudioKodec.decode(bytes, DecodeOptions(tolerant = true)).samples)
    }

    @Test
    fun aTolerantSeekPassesOverADamagedPacketBeforeItsTarget() {
        for (channels in 1..2) {
            val packet = 34 * channels
            // One damaged packet inside the first read of 128 packets, and one behind it.
            for (damaged in intArrayOf(100, 200)) {
                val bytes = file(channels, 4, packets = 300)
                bytes[68 + damaged * packet + 1] = 89
                // The damaged packet changes no state, so what follows decodes as if it were not there.
                val without = file(channels, 4, packets = 299)
                val expected = AudioKodec.decode(without).samples
                AudioKodec.open(bytes, DecodeOptions(tolerant = true)).use { decoder ->
                    val behind = (damaged + 1) * 64L
                    for (target in longArrayOf(behind, behind + 1, 19_000, behind + 64)) {
                        assertEquals(target, decoder.seek(target))
                        val first = (target.toInt() - 64) * channels
                        assertContentEquals(expected.copyOfRange(first, expected.size), rest(decoder), "$damaged, $target")
                    }
                    // Damage at the target or behind it still ends the stream.
                    decoder.seek(behind - 1)
                    assertEquals(0, rest(decoder).size)
                    decoder.seek(behind - 74)
                    assertEquals(10 * channels, rest(decoder).size)
                }
                AudioKodec.open(bytes).use { decoder ->
                    decoder.seek(19_000)
                    assertFailsWith<CorruptStreamException> { decoder.nextFrame() }
                }
            }
        }
    }

    @Test
    fun damageInTheFirstPacketToBePlayedThrows() {
        // Packets 0 to 2 decode, but a decoder that goes straight to packet 3 has played none of them.
        val bytes = file(1, 4, packets = 10)
        bytes[68 + 3 * 34 + 1] = 89
        val tolerant = DecodeOptions(tolerant = true)
        for (target in longArrayOf(192, 193, 255)) {
            AudioKodec.open(bytes, tolerant).use { decoder ->
                decoder.seek(target)
                assertFailsWith<CorruptStreamException>("frame $target") { decoder.nextFrame() }
            }
        }
        // One frame of packet 2 is enough to end quietly instead.
        AudioKodec.open(bytes, tolerant).use { decoder ->
            decoder.seek(191)
            assertEquals(1, rest(decoder).size)
        }
    }

    private fun rest(decoder: AudioDecoder): FloatArray {
        var all = FloatArray(0)
        while (true) all += (decoder.nextFrame() ?: return all).samples
    }

    internal fun file(channels: Int, width: Int, packets: Int = 3): ByteArray {
        val dataBytes = packets * channels * 34
        return ByteArray(68 + dataBytes).also { bytes ->
            "caff".encodeToByteArray().copyInto(bytes)
            bytes[5] = 1
            "desc".encodeToByteArray().copyInto(bytes, 8)
            putBigEndian(bytes, 12, 32, 8)
            putBigEndian(bytes, 20, 44_100.0.toRawBits(), 8)
            "ima4".encodeToByteArray().copyInto(bytes, 28)
            putBigEndian(bytes, 36, 34L * channels, 4)
            putBigEndian(bytes, 40, 64, 4)
            putBigEndian(bytes, 44, channels.toLong(), 4)
            putBigEndian(bytes, 48, width.toLong(), 4)
            "data".encodeToByteArray().copyInto(bytes, 52)
            putBigEndian(bytes, 56, 4L + dataBytes, 8)
            for (at in 0 until dataBytes) {
                bytes[68 + at] = if (at % 34 < 2) 0 else if (at / 34 % channels == 0) 0x18 else 0x81.toByte()
            }
        }
    }

    private fun putBigEndian(bytes: ByteArray, at: Int, value: Long, size: Int) {
        for (i in 0 until size) bytes[at + i] = (value ushr ((size - 1 - i) * 8)).toByte()
    }
}

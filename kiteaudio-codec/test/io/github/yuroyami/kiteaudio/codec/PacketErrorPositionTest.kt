package io.github.yuroyami.kiteaudio.codec

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A damaged packet is reported at one position, the one in the file. */
class PacketErrorPositionTest {

    @Test
    fun aDamagedOpusPacketNamesOnlyItsPlaceInTheFile() {
        val packets = OggPageTools.packets(OggDamageFixtures.opus()).toMutableList()
        packets[5] = byteArrayOf(-1) + ByteArray(11) // code 3 with a frame count of zero
        checkPosition(rebuilt(packets, 31, 960), packets[5], "an Opus packet states no frames at all")
    }

    @Test
    fun aDamagedSpeexPacketNamesOnlyItsPlaceInTheFile() {
        val packets = OggPageTools.packets(SpeexTest().narrowband()).toMutableList()
        packets[7] = packets[7].copyOf(9)
        checkPosition(rebuilt(packets, 77, 160), packets[7], "a Speex frame reads past the end of its packet")
    }

    @Test
    fun movingAFailureKeepsItsTextAndItsCause() {
        val inPacket = CorruptStreamException("a bad field", 3)
        val inFile = inPacket.movedTo(1_784)
        assertEquals("a bad field (at byte 1784)", inFile.message)
        assertEquals(1_784L, inFile.offset)
        assertEquals(inPacket, inFile.cause)
        assertEquals("the last packet: a bad field (at byte 5)", inFile.movedTo(5, "the last packet: ").message)
        assertEquals("no place (at byte 9)", CorruptStreamException("no place").movedTo(9).message)
    }

    private fun checkPosition(bytes: ByteArray, packet: ByteArray, text: String) {
        val at = (0..bytes.size - packet.size).first { from -> packet.indices.all { bytes[from + it] == packet[it] } }
        val failure = assertFailsWith<CorruptStreamException> { AudioKodec.decode(bytes) }
        assertEquals("$text (at byte $at)", failure.message)
        assertEquals(at.toLong(), failure.offset)
        assertTrue(assertIs<CorruptStreamException>(failure.cause).message.orEmpty().startsWith(text))
    }

    /** One page for each packet, two of them headers. */
    private fun rebuilt(packets: List<ByteArray>, serial: Int, frames: Int): ByteArray {
        val builder = OggBuilder()
        packets.forEachIndexed { index, packet ->
            val flags = if (index == 0) 2 else if (index == packets.lastIndex) 4 else 0
            builder.page(serial, index, maxOf(0, index - 1) * frames.toLong(), flags, listOf(packet))
        }
        return builder.build()
    }
}

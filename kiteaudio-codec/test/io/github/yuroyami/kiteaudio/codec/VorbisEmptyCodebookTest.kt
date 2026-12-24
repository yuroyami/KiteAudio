package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.bits.BitWriterLsb
import io.github.yuroyami.kiteaudio.codec.internal.tag.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A codebook in which every entry is unused harms nothing until a packet reads
 * a codeword from it. libvorbisfile, oggdec and ffmpeg all play such a file.
 */
class VorbisEmptyCodebookTest {

    @Test
    fun anEmptyCodebookThatNothingUsesChangesNoSample() {
        val setup = setupBits()
        assertEquals(2, valueAt(setup, 56, 8), "three books, stored less one")
        assertEquals(0x564342, valueAt(setup, EMPTY_BOOK.first, 24))
        val without = withSetup(setup.filterIndexed { at, _ -> at !in EMPTY_BOOK }.toBooleanArray().also { put(it, 56, 8, 1) })
        val expected = AudioKodec.decode(without)
        val actual = AudioKodec.decode(file())
        assertEquals(640, expected.frames)
        assertTrue(expected.samples.any { it != 0f })
        assertContentEquals(expected.samples, actual.samples)
    }

    @Test
    fun readingFromAnEmptyCodebookIsCorruption() {
        // The residue takes its classifications from the empty book instead of the first one.
        val setup = setupBits()
        assertEquals(0, valueAt(setup, RESIDUE_CLASSBOOK, 8))
        val bytes = withSetup(setup.also { put(it, RESIDUE_CLASSBOOK, 8, 2) })
        assertEquals(8_000, AudioKodec.probe(bytes).format.sampleRate)
        assertFailsWith<CorruptStreamException> { AudioKodec.decode(bytes) }
    }

    private fun file(): ByteArray = Base64.decodeOrNull(FILE)!!

    private fun setupBits(): BooleanArray {
        val setup = OggPageTools.packets(file())[2]
        return BooleanArray(setup.size * 8) { (setup[it / 8].toInt() ushr (it % 8)) and 1 == 1 }
    }

    private fun valueAt(bits: BooleanArray, at: Int, count: Int): Int =
        (0 until count).sumOf { if (bits[at + it]) 1 shl it else 0 }

    private fun put(bits: BooleanArray, at: Int, count: Int, value: Int) {
        for (i in 0 until count) bits[at + i] = (value ushr i) and 1 == 1
    }

    /** The file with another setup header on its third page. */
    private fun withSetup(bits: BooleanArray): ByteArray {
        val writer = BitWriterLsb()
        for (bit in bits) writer.writeBit(bit)
        val pages = OggPageTools.split(file()).toMutableList()
        pages[2] = OggBuilder().page(1, 2, 0, 0, listOf(writer.toByteArray())).build()
        return OggPageTools.join(pages)
    }

    private companion object {
        /** Bits of the setup header that hold the third codebook: three entries, all unused. */
        val EMPTY_BOOK = 304 until 377

        /** The bit at which the only residue names its classification book. */
        const val RESIDUE_CLASSBOOK = 532

        /** Mono at 8 kHz, 640 frames, written by hand. */
        const val FILE: String =
                "T2dnUwACAAAAAAAAAAABAAAAAAAAAF+ZCBwBHgF2b3JiaXMAAAAAAUAfAAAAAAAAAAAAAAAAAACIAU9nZ1MAAAAAAAAAAAAAAQAAAAEA" +
                "AAC088ZDAREDdm9yYmlzAQAAAHgAAAAAAU9nZ1MAAAAAAAAAAAAAAQAAAAIAAACWfSUbAVIFdm9yYmlzAkJDVgEAAgAAAABCQ1YBAAMA" +
                "AIAQAgCACBwAgAgskEJDVgEAAwAAAgAAACAAAHRAAAAAAAAgAMADAEAAABEAAAAAAAAAAAAAAAAgT2dnUwAAAAEAAAAAAAABAAAAAwAA" +
                "ALsBvZQDNDQ0aqH1sWUiSli3kd9q8dgwPmHNxLuGw9HEJxA8NExBiesvHnvV1H5Eb87Co9gRc2EQ5XjOpmqhlnYuYRbG6cktmb81jC4H" +
                "GIIs5Hyox0EH5myw5LKz9NWNgspjhtLJbnYOgZuFySTDZMRqoaYFigBYGiKyLeUEckM9LkT+2La4NX5EzTEpkDrB1FWXokL98R+PKxo5" +
                "88PmkxFDUdQHT2dnUwAEgAIAAAAAAAABAAAABAAAAItys70DNDQ0aqHj5rYFuZ6DBt2nSKYeApqKP0FbAkoUbPDZipjhz5mWYflnva/f" +
                "DnM3QgwT+PXUD2zRuWqhhzdvB7y4Eof9yMA4j+iBw6BmGXDvP23wFI3tfoo0iI05bKs7gNJ/WN8RGjs98kWtAjhqoZp4zcKUkqh190rG" +
                "86ogL0rZiS/tdVmABbrEimqegmvW8KiQ6kfKc460jBTsU2dtpJkZ"
    }
}

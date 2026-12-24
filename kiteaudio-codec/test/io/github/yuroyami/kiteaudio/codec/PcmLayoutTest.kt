package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.codec.LinearPcmCodec
import io.github.yuroyami.kiteaudio.codec.internal.codec.PcmLayout
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

/** Holds the loops for each width of integer PCM to the definition of a layout, one byte at a time. */
class PcmLayoutTest {

    private val layouts = buildList {
        for (depth in 1..32) for (storage in (depth + 7) / 8..4) for (littleEndian in listOf(true, false)) {
            for (signed in listOf(true, false)) for (highAligned in listOf(true, false)) {
                add(PcmLayout(depth, littleEndian, signed, storageBytes = storage, highAligned = highAligned))
            }
        }
    }

    @Test
    fun everyLayoutReadsAsItIsDefined() {
        val bytes = Random(275).nextBytes(4 * SAMPLES + 3)
        for (layout in layouts) {
            val codec = LinearPcmCodec(2, layout)
            val expected = IntArray(SAMPLES) { read(bytes, 3 + it * layout.storageBytes, layout) }
            val integers = IntArray(SAMPLES + 5)
            assertEquals(SAMPLES / 2, codec.decodeInt(bytes, 3, SAMPLES / 2, integers, 5))
            assertContentEquals(IntArray(5) + expected, integers, "$layout")
            val floats = FloatArray(SAMPLES + 5)
            assertEquals(SAMPLES / 2, codec.decode(bytes, 3, SAMPLES / 2, floats, 5))
            assertContentEquals(FloatArray(5) + Pcm.floatFromInt(expected, layout.bitDepth), floats, "$layout")
        }
    }

    @Test
    fun everyLayoutWritesAsItIsDefined() {
        val random = Random(276)
        val special = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1f, -1f, 0f, -0f)
        val floats = FloatArray(SAMPLES) { if (it < special.size) special[it] else (random.nextFloat() * 2 - 1) * 1.05f }
        for (layout in layouts) {
            for (dither in listOf(Dither.None, Dither.Tpdf(9))) {
                val integers = Pcm.intFromFloat(floats, layout.bitDepth, dither = dither.fresh())
                val expected = ByteArray(3 + SAMPLES * layout.storageBytes)
                for (i in integers.indices) write(expected, 3 + i * layout.storageBytes, integers[i], layout)
                val codec = LinearPcmCodec(2, layout, dither.fresh())
                val bytes = ByteArray(expected.size)
                assertEquals(expected.size - 3, codec.encode(floats, 0, SAMPLES / 2, bytes, 3))
                assertContentEquals(expected, bytes, "$layout, $dither")
                bytes.fill(0)
                assertEquals(expected.size - 3, codec.encodeInt(integers, 0, SAMPLES / 2, bytes, 3))
                assertContentEquals(expected, bytes, "$layout")
            }
        }
    }

    private fun read(bytes: ByteArray, at: Int, layout: PcmLayout): Int {
        var word = 0L
        for (i in 0 until layout.storageBytes) {
            val place = if (layout.littleEndian) i else layout.storageBytes - 1 - i
            word = word or ((bytes[at + i].toLong() and 0xFF) shl (8 * place))
        }
        if (layout.highAligned) word = word shr (layout.storageBytes * 8 - layout.bitDepth)
        val range = 1L shl layout.bitDepth
        val value = word and (range - 1)
        return (if (!layout.signed) value - range / 2 else if (value >= range / 2) value - range else value).toInt()
    }

    private fun write(bytes: ByteArray, at: Int, value: Int, layout: PcmLayout) {
        val range = 1L shl layout.bitDepth
        var word = (if (layout.signed) value.toLong() else value + range / 2) and (range - 1)
        if (layout.highAligned) word = word shl (layout.storageBytes * 8 - layout.bitDepth)
        for (i in 0 until layout.storageBytes) {
            val place = if (layout.littleEndian) i else layout.storageBytes - 1 - i
            bytes[at + i] = (word shr (8 * place)).toByte()
        }
    }

    private companion object {
        const val SAMPLES = 400
    }
}

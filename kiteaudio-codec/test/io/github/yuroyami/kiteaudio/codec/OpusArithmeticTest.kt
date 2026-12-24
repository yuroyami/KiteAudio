package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.opus.RangeDecoder
import io.github.yuroyami.kiteaudio.codec.internal.opus.RangeEncoder
import io.github.yuroyami.kiteaudio.codec.internal.opus.celt.CeltMath
import io.github.yuroyami.kiteaudio.codec.internal.opus.silk.smlawb
import io.github.yuroyami.kiteaudio.codec.internal.opus.silk.smlaww
import io.github.yuroyami.kiteaudio.codec.internal.opus.silk.smulwb
import io.github.yuroyami.kiteaudio.codec.internal.opus.silk.smulww
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Holds the 32-bit arithmetic of the Opus decoder to the 64-bit definitions it
 * replaces, which JavaScript would emulate.
 */
class OpusArithmeticTest {

    private val random = Random(227)

    private val edges = intArrayOf(
        0, 1, -1, 2, -2, 0x7FFF, 0x8000, 0x8001, -0x7FFF, -0x8000, -0x8001, 0xFFFF, 0x10000, 0x10001, -0xFFFF, -0x10000,
        0x7FFF7FFF, 0x7FFF8000, 0x3FFFFFFF, 0x40000000, Int.MAX_VALUE, Int.MIN_VALUE, Int.MIN_VALUE + 1,
    )

    private fun forPairs(check: (Int, Int) -> Unit) {
        for (a in edges) for (b in edges) check(a, b)
        repeat(20_000) { check(random.nextInt() shr random.nextInt(32), random.nextInt() shr random.nextInt(32)) }
    }

    @Test
    fun theSilkProductsMatchTheir64BitDefinitions() = forPairs { a, b ->
        val byHalf = ((a.toLong() * b.toShort()) shr 16).toInt()
        val byWhole = ((a.toLong() * b) shr 16).toInt()
        assertEquals(byHalf, smulwb(a, b), "smulwb($a, $b)")
        assertEquals(byWhole, smulww(a, b), "smulww($a, $b)")
        val acc = a xor b
        assertEquals(acc + byHalf, smlawb(acc, a, b), "smlawb($acc, $a, $b)")
        assertEquals(acc + byWhole, smlaww(acc, a, b), "smlaww($acc, $a, $b)")
    }

    @Test
    fun theUnsignedDivisionMatchesIts64BitDefinition() = forPairs { a, b ->
        val divisor = (b and Int.MAX_VALUE).coerceAtLeast(1)
        assertEquals(((a.toLong() and 0xFFFF_FFFFL) / divisor).toInt(), CeltMath.udiv(a, divisor), "$a / $divisor")
    }

    @Test
    fun uniformValuesAboveTheSignedRangeComeBack() {
        val totals = longArrayOf(2, 255, 256, 257, 65_536, 0x7FFF_FFFF, 0x8000_0000, 0x8000_0001, 0xC000_0000, 0xFFFF_FFFF)
        val values = totals.flatMap { total -> listOf(0L, 1L, total / 2, total - 1, random.nextLong(total)).map { it to total } }
        val buffer = ByteArray(1_000)
        val encoder = RangeEncoder(buffer)
        for ((value, total) in values) encoder.encodeUniform(value, total)
        encoder.done()
        val decoder = RangeDecoder(buffer)
        for ((value, total) in values) {
            assertEquals(value, decoder.decodeUniform(total.toInt()).toLong() and 0xFFFF_FFFFL, "a value under $total")
        }
        assertEquals(encoder.finalRange, decoder.finalRange, "final range")
    }
}

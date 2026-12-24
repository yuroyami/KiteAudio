package io.github.yuroyami.kiteaudio.output

import kotlin.test.Test
import kotlin.test.assertEquals

/** The step from Float32 to the 16-bit samples that the native outputs write. */
class Pcm16Test {
    @Test
    fun everySixteenBitValueComesBackUnchanged() {
        for (sample in -32_768..32_767) assertEquals(sample, toPcm16(sample / 32_768f))
    }

    @Test
    fun aValueBetweenTwoStepsGoesToTheNearestOne() {
        assertEquals(100, toPcm16(100.4f / 32_768f))
        assertEquals(101, toPcm16(100.6f / 32_768f))
        assertEquals(-100, toPcm16(-100.4f / 32_768f))
        assertEquals(-101, toPcm16(-100.6f / 32_768f))
    }

    @Test
    fun loudAndBrokenValuesAreClamped() {
        for (loud in listOf(1f, 1.5f, 1e30f, Float.POSITIVE_INFINITY)) {
            assertEquals(32_767, toPcm16(loud))
            assertEquals(-32_768, toPcm16(-loud))
        }
        assertEquals(0, toPcm16(Float.NaN))
    }
}

package io.github.yuroyami.kiteaudio.codec

import kotlin.test.Test
import kotlin.test.assertEquals

class ArrayGrowthTest {

    @Test
    fun growthDoublesAndNeverAsksForMoreThanAnArrayCanHold() {
        val half = 1 shl 30
        assertEquals(32, grownArraySize(16, 17))
        assertEquals(1_024, grownArraySize(16, 1_000))
        assertEquals(half, grownArraySize(half / 2, half))
        assertEquals(half, grownArraySize(half, half))
        assertEquals(half + half / 2, grownArraySize(half, half + 1))
        assertEquals(Int.MAX_VALUE - 8, grownArraySize(half + half / 2, half + half / 2 + 1))
        assertEquals(Int.MAX_VALUE - 8, grownArraySize(16, Int.MAX_VALUE - 8))
    }
}

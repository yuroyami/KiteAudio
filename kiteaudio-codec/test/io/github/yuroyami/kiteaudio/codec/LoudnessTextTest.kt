package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.tag.LoudnessText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Loudness values are written the way ReplayGain defines their text. */
class LoudnessTextTest {
    @Test
    fun everyHundredthKeepsItsText() {
        for (hundredths in -5100..5100) {
            val magnitude = if (hundredths < 0) -hundredths else hundredths
            val text = "${if (hundredths < 0) "-" else "+"}${magnitude / 100}.${(magnitude % 100).toString().padStart(2, '0')}"
            assertEquals("$text dB", LoudnessText.decibels(text.toDouble()))
        }
        assertEquals("+0.00 dB", LoudnessText.decibels(-0.001))
        assertEquals("-7.00 dB", LoudnessText.decibels(-7.0))
    }

    @Test
    fun peaksAreWrittenWithoutAnExponent() {
        assertEquals("0.000010", LoudnessText.peak(0.00001))
        assertEquals("0.988553", LoudnessText.peak(0.988553))
        assertEquals("1.000000", LoudnessText.peak(1.0))
        assertEquals("12.500000", LoudnessText.peak(12.5))
        assertFailsWith<UnsupportedFeatureException> { LoudnessText.peak(1e300) }
    }
}

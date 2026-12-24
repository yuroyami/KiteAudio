package io.github.yuroyami.kiteaudio.synth

import io.github.yuroyami.kiteaudio.synth.ToneFont.take
import kotlin.math.abs
import kotlin.math.log10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The pan keeps the power of both channels constant, as the MIDI Association's RP-036 recommends. */
class PanTest {

    /** Both channels of a constant sample, after its start. */
    private fun levels(pan: Int = 0, controller: Int? = null): Pair<Float, Float> {
        val synth = ToneFont.synth(ToneFont.of(ToneFont.flat(), mapOf(Generator.Pan.id to (pan and 0xFFFF))))
        if (controller != null) synth.controlChange(0, 10, controller)
        synth.noteOn(0, 60, 127)
        val out = synth.take(1_000)
        return out[1_998] to out[1_999]
    }

    private fun power(levels: Pair<Float, Float>): Double =
        10 * log10(levels.first.toDouble() * levels.first + levels.second.toDouble() * levels.second)

    @Test
    fun thePowerOfBothChannelsStaysConstant() {
        val side = power(levels(-500))
        for (pan in -500..500 step 25) {
            val power = power(levels(pan))
            assertTrue(abs(power - side) < 0.01, "pan $pan is ${power - side} dB from a hard pan")
        }
        for (controller in listOf(0, 1, 32, 64, 96, 126, 127)) {
            val power = power(levels(controller = controller))
            assertTrue(abs(power - side) < 0.01, "controller 10 at $controller is ${power - side} dB from a hard pan")
        }
    }

    @Test
    fun aHardPanPlaysOnlyOnItsSideAndTheCenterOnBothAlike() {
        assertEquals(0.5f to 0f, levels(-500))
        assertEquals(0f to 0.5f, levels(500))
        val (left, right) = levels(0)
        assertEquals(0.35355f, left, 1e-4f)
        assertEquals(left, right, 1e-6f)
        val quarter = levels(-250)
        assertTrue(quarter.first > left && quarter.second < right && quarter.second > 0f)
    }
}

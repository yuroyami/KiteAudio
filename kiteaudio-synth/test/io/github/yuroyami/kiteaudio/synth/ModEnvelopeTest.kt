package io.github.yuroyami.kiteaudio.synth

import io.github.yuroyami.kiteaudio.synth.ToneFont.hertz
import io.github.yuroyami.kiteaudio.synth.ToneFont.side
import io.github.yuroyami.kiteaudio.synth.ToneFont.take
import kotlin.math.abs
import kotlin.math.log10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The modulation envelope attacks along the format's convex curve and falls in straight lines (SoundFont 2.04, section 9.1.7). */
class ModEnvelopeTest {

    private fun envelope(attack: Int = 0, decay: Int = 0, release: Int = 0, sustain: Double = 1.0) =
        ModEnvelope().apply { start(0, attack, 0, decay, release, sustain) }

    @Test
    fun theAttackFollowsTheConvexCurve() {
        val envelope = envelope(attack = 1_600)
        assertEquals(0.0, envelope.value)
        var last = 0.0
        for (step in 1..100) {
            envelope.advance(16)
            val curve = 1.0 + 40.0 / 96.0 * log10(step / 100.0)
            assertEquals(curve.coerceAtLeast(0.0), envelope.value, 1e-9, "at $step percent")
            assertTrue(envelope.value >= last)
            last = envelope.value
            if (step == 50) assertTrue(envelope.value > 0.85, "half way it is ${envelope.value}")
        }
        assertEquals(1.0, envelope.value)
    }

    @Test
    fun theDecayAndTheReleaseStayStraight() {
        val envelope = envelope(decay = 1_600, release = 800, sustain = 0.5)
        assertEquals(1.0, envelope.value)
        envelope.advance(400)
        assertEquals(0.75, envelope.value, 1e-9)
        envelope.advance(1_600)
        assertEquals(0.5, envelope.value)
        envelope.release()
        envelope.advance(200)
        assertEquals(0.25, envelope.value, 1e-9)
    }

    @Test
    fun aPitchSweepRisesFastAndLevelsOff() {
        // One octave over an attack of one second.
        val font = ToneFont.of(ToneFont.sine(1_000), mapOf(Generator.ModEnvToPitch.id to 1_200, Generator.AttackModEnv.id to 0))
        val synth = ToneFont.synth(font)
        synth.noteOn(0, 60, 127)
        val out = synth.take(48_000).side(0)
        // Milliseconds after the start, and the cents that the convex curve gives there.
        for ((at, expected) in listOf(100 to 700.0, 250 to 899.0, 500 to 1_049.5, 750 to 1_137.5)) {
            val middle = at * 48
            val cents = ToneFont.cents(out.copyOfRange(middle - 480, middle + 480).hertz(), 1_000.0)
            assertTrue(abs(cents - expected) < 6, "at $at ms the pitch is $cents cents up, expected $expected")
        }
    }
}

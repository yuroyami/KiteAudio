package io.github.yuroyami.kiteaudio.synth

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A two-pole resonant low-pass, the one every SoundFont synthesiser has. The coefficients are
 * the standard biquad low-pass. Its state belongs to one voice; its coefficients change at the
 * control rate.
 */
public class LowPassFilter {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var x1 = 0.0
    private var x2 = 0.0
    private var y1 = 0.0
    private var y2 = 0.0

    /** True when the last cutoff and resonance ask for no filter at all. */
    private var open = true

    /**
     * How much of the filter is in the output, 0 to 1. Even at the top of its range the filter delays
     * the signal by a part of a frame, so a plain switch between it and the input is a click.
     */
    private var mix = 0.0

    /** True until the first sample after a [reset]. There is nothing to blend from, so [mix] can jump. */
    private var fresh = true

    /**
     * True at the top of the range with no resonance: the signal passes untouched, at next to no cost.
     * A filter that turns off in the middle of a signal gets here after a blend of [BLEND_FRAMES] frames.
     */
    public val bypassed: Boolean get() = open && mix == 0.0

    /** Forgets the last samples, so a new note does not start with the old one's ring. */
    public fun reset() {
        x1 = 0.0
        x2 = 0.0
        y1 = 0.0
        y2 = 0.0
        fresh = true
        mix = if (open) 0.0 else 1.0
    }

    /** Cutoff in absolute cents (8.176 Hz times two to the cents over 1200), resonance in centibels. */
    public fun set(cutoffCents: Double, resonanceCb: Double, sampleRate: Int) {
        if (!cutoffCents.isFinite() || !resonanceCb.isFinite() || sampleRate <= 0) {
            // An invalid control value must not leave recursive coefficients poisoned after
            // the producer corrects it. Keep valid incoming audio available until then.
            open = true
            reset()
            return
        }
        if (cutoffCents >= 13500.0 && resonanceCb <= 0.0) {
            // The coefficients stay for the blend.
            open = true
            if (fresh) mix = 0.0
            return
        }
        if (bypassed) {
            // The signal passed untouched until now, so the last outputs were the last inputs.
            y1 = x1
            y2 = x2
        }
        open = false
        if (fresh) mix = 1.0
        val hertz = min(8.176 * 2.0.pow(cutoffCents.coerceAtLeast(1500.0) / 1200.0), 0.45 * sampleRate)
        // 3.01 dB less, so no resonance is a flat Butterworth response rather than a small peak.
        val q = 10.0.pow((resonanceCb.coerceIn(0.0, 960.0) / 10.0 - 3.01) / 20.0)
        // Pulls a resonant peak back down, and never lifts: an unresonant filter must match the bypass exactly,
        // or turning it on by a hair is a jump in loudness.
        val gain = if (q > 1.0) 1.0 / sqrt(q) else 1.0
        val omega = 2.0 * PI * hertz / sampleRate
        val alpha = sin(omega) / (2.0 * q)
        val a0 = 1.0 + alpha
        val c = cos(omega)
        a1 = -2.0 * c / a0
        a2 = (1.0 - alpha) / a0
        b1 = (1.0 - c) / a0 * gain
        b0 = b1 / 2.0
        b2 = b0
    }

    public fun process(x: Float): Float {
        // x - x is 0 only for a finite x. Unlike isFinite(), it needs no native call in an Android debug build.
        if (x - x != 0f) {
            reset()
            return 0f
        }
        fresh = false
        if (open && mix == 0.0) {
            // Remembered, so a filter that turns on again goes on from the signal that was playing.
            x2 = x1
            x1 = x.toDouble()
            return x
        }
        val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
        val output = y.toFloat()
        if (output - output != 0f) {
            // Check before committing history, including a finite Double that overflows
            // Float PCM. One failed sample must not poison every later note or effect send.
            reset()
            return 0f
        }
        x2 = x1
        x1 = x.toDouble()
        y2 = y1
        y1 = y
        if (open) {
            mix = max(0.0, mix - 1.0 / BLEND_FRAMES)
        } else if (mix < 1.0) {
            mix = min(1.0, mix + 1.0 / BLEND_FRAMES)
        } else {
            return output
        }
        return (x + (y - x) * mix).toFloat()
    }

    private companion object {
        /** How long the filter takes to blend in or out, about 1.3 ms at 48 kHz. A power of two, so [mix] ends on exactly 0 and 1. */
        const val BLEND_FRAMES = 64
    }
}

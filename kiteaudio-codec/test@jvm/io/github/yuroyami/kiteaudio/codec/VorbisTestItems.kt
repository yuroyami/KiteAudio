package io.github.yuroyami.kiteaudio.codec

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

/**
 * Five seconds each of the kinds of sound a Vorbis encoder meets, rendered
 * from simple models of how they are made, in stereo at 48 kHz.
 *
 * Single instruments are harder to tune for than a dense mix: a few partials
 * stand over quiet gaps that hide nothing, and notes start out of silence.
 */
internal object VorbisTestItems {
    const val RATE = 48_000
    private const val FRAMES = 5 * RATE

    val all: Map<String, () -> FloatArray> = linkedMapOf(
        "plucked" to ::plucked, "blown" to ::blown, "bowed" to ::bowed, "percussion" to ::percussion, "speech" to ::speech,
    )

    /** Karplus-Strong strings: a burst of noise that circles through an averaging delay line. */
    private fun plucked(): FloatArray {
        val out = FloatArray(FRAMES * 2)
        val random = Random(1)
        val notes = intArrayOf(40, 47, 52, 56, 59, 64, 45, 52, 57, 60, 64, 69, 43, 50, 55, 59)
        for ((index, note) in notes.withIndex()) {
            val period = (RATE / hertz(note)).toInt()
            val line = DoubleArray(period) { random.nextDouble(-1.0, 1.0) }
            val left = 0.35 + 0.3 * (index % 3) / 2
            for ((i, at) in (index * RATE * 3 / 10 until FRAMES).withIndex()) {
                val k = i % period
                line[k] = 0.4985 * (line[k] + line[(k + 1) % period])
                out[2 * at] += (0.3 * left * line[k]).toFloat()
                out[2 * at + 1] += (0.3 * (1 - left) * line[k]).toFloat()
            }
        }
        return out
    }

    /** A flute-like tone: few harmonics, slow vibrato, and breath noise under it. */
    private fun blown(): FloatArray = melody(intArrayOf(72, 74, 76, 79, 77, 74), attack = 0.05) { harmonic, _ ->
        doubleArrayOf(1.0, 0.35, 0.12, 0.05, 0.02).getOrElse(harmonic - 1) { 0.0 }
    }.also { out ->
        val random = Random(2)
        var state = 0.0
        for (i in 0 until FRAMES) {
            state += 0.3 * (random.nextDouble(-1.0, 1.0) - state)
            val breath = (0.012 * state).toFloat()
            out[2 * i] += breath
            out[2 * i + 1] += 0.8f * breath
        }
    }

    /** A bowed string: every harmonic of a sawtooth, through a body that rolls off above 3 kHz. */
    private fun bowed(): FloatArray = melody(intArrayOf(55, 62, 67, 70, 69, 62), attack = 0.12) { harmonic, hertz ->
        1.0 / harmonic / (1 + (harmonic * hertz / 3_000.0).pow(2))
    }

    /** A drum kit: a falling sine, a noisy snare and a short bright cymbal, two beats a second. */
    private fun percussion(): FloatArray {
        val out = FloatArray(FRAMES * 2)
        val random = Random(3)
        var previousWhite = 0.0
        for (i in 0 until FRAMES) {
            val step = i / (RATE / 8)
            val t = (i % (RATE / 8)).toDouble() / RATE
            val beat = (i % (RATE / 2)).toDouble() / RATE
            val kick = if (step / 4 % 2 == 0) 0.5 * exp(-beat * 12) * sin(2 * PI * (50 * beat + 8 * (1 - exp(-beat * 30)))) else 0.0
            val snare = if (step / 4 % 2 == 1) exp(-beat * 20) * (0.2 * random.nextDouble(-1.0, 1.0) + 0.15 * sin(2 * PI * 190 * beat)) else 0.0
            val white = random.nextDouble(-1.0, 1.0)
            val cymbal = 0.06 * exp(-t * 60) * (white - previousWhite)
            previousWhite = white
            out[2 * i] = (kick + snare + 0.7 * cymbal).toFloat()
            out[2 * i + 1] = (kick + 0.8 * snare + 1.2 * cymbal).toFloat()
        }
        return out
    }

    /** Pulses and hiss through formants, the same in both channels. */
    private fun speech(): FloatArray {
        val pcm = OpusTestSignals.speech(1, FRAMES.toDouble() / RATE)
        return FloatArray(FRAMES * 2) { val at = it / 2 * 2; ((pcm[at].toInt() and 0xFF) or (pcm[at + 1].toInt() shl 8)) / 65_536f }
    }

    /** One note after another, each the sum of the harmonics [level] gives, with vibrato. */
    private fun melody(notes: IntArray, attack: Double, level: (Int, Double) -> Double): FloatArray {
        val out = FloatArray(FRAMES * 2)
        val length = FRAMES / notes.size
        for ((index, note) in notes.withIndex()) {
            val hertz = hertz(note)
            val levels = (1..40).filter { it * hertz < 18_000 }.map { level(it, hertz) }
            for (i in 0 until length) {
                val t = i.toDouble() / RATE
                val phase = 2 * PI * hertz * t + 0.25 * sin(2 * PI * 5.5 * t)
                val envelope = min(1.0, t / attack) * min(1.0, (length - i) / (0.04 * RATE))
                var sum = 0.0
                for ((h, amplitude) in levels.withIndex()) if (amplitude > 0) sum += amplitude * sin((h + 1) * phase + h * h)
                val at = 2 * (index * length + i)
                out[at] = (0.25 * envelope * sum).toFloat()
                out[at + 1] = (0.2 * envelope * sum).toFloat()
            }
        }
        return out
    }

    private fun hertz(note: Int): Double = 440.0 * 2.0.pow((note - 69) / 12.0)
}

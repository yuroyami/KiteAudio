package io.github.yuroyami.kiteaudio.synth

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.roundToInt
import kotlin.math.sin

/** Fonts with one looped sine and nothing else, built in memory, and what a test measures on them. */
internal object ToneFont {

    const val RATE = 48_000

    /** A tenth of a second of [hertz] at half of full scale, looped over whole cycles. Key 60 plays it as it is. */
    fun sine(hertz: Int, frames: Int = 4_800): SampleHeader {
        val data = ShortArray(frames) { (16_384 * sin(2 * PI * hertz * it / RATE)).roundToInt().toShort() }
        return SampleHeader("sine", data, frames / 10, frames - frames / 10, RATE, 60, 0, 0, 1)
    }

    /** A constant, so the level of the voice shows in every frame. */
    fun flat(level: Int = 16_384, frames: Int = 4_800): SampleHeader =
        SampleHeader("flat", ShortArray(frames) { level.toShort() }, 0, frames, RATE, 60, 0, 0, 1)

    /** One preset over one zone that loops [sample], with [extras] and [modulators] on the instrument zone. */
    fun of(
        sample: SampleHeader,
        extras: Map<Int, Int> = emptyMap(),
        modulators: List<Modulator> = emptyList(),
        presetModulators: List<Modulator> = emptyList(),
    ): SoundFont {
        val zone = InstrumentZone(
            GeneratorSet(mapOf(Generator.SampleModes.id to 1, Generator.SampleId.id to 0) + extras), Span.Full, Span.Full, 0, modulators,
        )
        val top = PresetZone(GeneratorSet(mapOf(Generator.Instrument.id to 0)), Span.Full, Span.Full, 0, presetModulators)
        return SoundFont("tone", listOf(Preset("tone", 0, 0, listOf(top))), listOf(Instrument("tone", listOf(zone))), listOf(sample))
    }

    /** A synth over [font] with no reverb, so the output is the sum of the voices. */
    fun synth(font: SoundFont, maxVoices: Int = 16): Synth = Synth(font, RATE, maxVoices).apply {
        reverb.wet = 0.0
        reverb.dry = 1.0
        chorus.level = 0.0
    }

    /** The next [frames] frames, interleaved. */
    fun Synth.take(frames: Int): FloatArray = FloatArray(frames * 2).also { render(it, frames) }

    /** One channel of an interleaved buffer: 0 is left. */
    fun FloatArray.side(channel: Int): FloatArray = FloatArray(size / 2) { this[it * 2 + channel] }

    /** The largest step between two neighbors. */
    fun FloatArray.largestStep(): Float = (1 until size).maxOf { abs(this[it] - this[it - 1]) }

    /** The largest second difference: near zero for a clean low tone, and large at a jump. */
    fun FloatArray.largestBend(): Float = (2 until size).maxOf { abs(this[it] - 2 * this[it - 1] + this[it - 2]) }

    /** The frequency between the first and the last rising zero crossing. */
    fun FloatArray.hertz(): Double {
        val crossings = ArrayList<Double>()
        for (i in 1 until size) {
            val a = this[i - 1].toDouble()
            val b = this[i].toDouble()
            if (a < 0 && b >= 0) crossings += i - 1 + a / (a - b)
        }
        return if (crossings.size < 2) 0.0 else (crossings.size - 1) * RATE / (crossings.last() - crossings.first())
    }

    fun cents(hertz: Double, from: Double): Double = 1200.0 * log2(hertz / from)
}

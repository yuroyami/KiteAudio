package io.github.yuroyami.kiteaudio.synth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The order of the generators in a zone, and the records out of place (SoundFont 2.04, sections 7.5, 7.9 and 8.1.2). */
class ZoneOrderTest {

    private val key = Generator.KeyRange.id
    private val velocity = Generator.VelRange.id
    private val tune = Generator.CoarseTune.id
    private val sample = Generator.SampleId.id
    private val instrument = Generator.Instrument.id

    private fun span(low: Int, high: Int) = (high shl 8) or low

    /** The one instrument zone of a font whose zone holds exactly [records]. */
    private fun instrumentZone(vararg records: Pair<Int, Int>): InstrumentZone = KiteSynth.readFont(
        Sf2Builder().build(instrumentZones = listOf(Sf2Builder.ZoneSpec(sampleId = -1, extras = records.toList()))),
    ).instruments.single().zones.single()

    @Test
    fun nothingAfterTheSampleCounts() {
        val zone = instrumentZone(sample to 0, tune to 12, key to span(0, 10), sample to 5)
        assertEquals(0, zone.sampleId)
        assertFalse(Generator.CoarseTune in zone.generators)
        assertEquals(Span.Full, zone.keys)
    }

    @Test
    fun nothingAfterTheInstrumentCountsInAPreset() {
        // The builder writes the instrument record last, so the extra one here ends the zone early.
        val font = KiteSynth.readFont(Sf2Builder().build(presetZones = listOf(0 to listOf(instrument to 0, tune to 12))))
        val zone = font.presets.single().zones.single()
        assertEquals(0, zone.instrumentId)
        assertFalse(Generator.CoarseTune in zone.generators)
    }

    @Test
    fun aKeyRangeCountsOnlyAsTheFirstRecord() {
        assertEquals(Span(0, 10), instrumentZone(key to span(0, 10), tune to 0, sample to 0).keys)
        val late = instrumentZone(tune to 0, key to span(0, 10), sample to 0)
        assertEquals(Span.Full, late.keys)
        assertFalse(Generator.KeyRange in late.generators)
        assertEquals(Span.Full, instrumentZone(velocity to span(1, 9), key to span(0, 10), sample to 0).keys)
    }

    @Test
    fun aVelocityRangeCountsFirstOrRightAfterTheKeyRange() {
        assertEquals(Span(1, 9), instrumentZone(velocity to span(1, 9), sample to 0).velocities)
        val both = instrumentZone(key to span(0, 10), velocity to span(1, 9), sample to 0)
        assertEquals(Span(0, 10), both.keys)
        assertEquals(Span(1, 9), both.velocities)
        assertEquals(Span.Full, instrumentZone(tune to 0, velocity to span(1, 9), sample to 0).velocities)
        assertEquals(Span.Full, instrumentZone(key to span(0, 10), tune to 0, velocity to span(1, 9), sample to 0).velocities)
    }
}

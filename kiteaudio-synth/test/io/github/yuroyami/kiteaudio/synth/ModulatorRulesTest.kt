package io.github.yuroyami.kiteaudio.synth

import io.github.yuroyami.kiteaudio.synth.ToneFont.hertz
import io.github.yuroyami.kiteaudio.synth.ToneFont.side
import io.github.yuroyami.kiteaudio.synth.ToneFont.take
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** Which modulator records count, and how one replaces the default pitch wheel modulator (SoundFont 2.04, sections 8.2 to 8.4 and 9.5). */
class ModulatorRulesTest {

    private fun wheel(amount: Int, transform: Int = 0) = Modulator(0x020E, Generator.FineTune.id, amount, 0x0010, transform)

    private fun font(zone: List<Modulator> = emptyList(), preset: List<Modulator> = emptyList()) =
        ToneFont.of(ToneFont.sine(1_000), modulators = zone, presetModulators = preset)

    /** How far key 60 plays from 1000 Hz, in cents, with the wheel at [bend]. */
    private fun bent(font: SoundFont, bend: Int, whileHeld: Boolean = false, range: Int? = null): Double {
        val synth = ToneFont.synth(font)
        if (range != null) for ((controller, value) in listOf(101 to 0, 100 to 0, 6 to range)) synth.controlChange(0, controller, value)
        if (whileHeld) {
            synth.noteOn(0, 60, 127)
            synth.take(480)
        }
        synth.pitchBend(0, bend)
        if (!whileHeld) synth.noteOn(0, 60, 127)
        return ToneFont.cents(synth.take(9_600).side(0).hertz(), 1_000.0)
    }

    private fun assertBend(cents: Double, font: SoundFont, range: Int? = null) {
        for (held in listOf(false, true)) {
            assertEquals(cents, bent(font, 8_191, held, range), 0.5, "up, while held: $held")
            assertEquals(-cents, bent(font, -8_192, held, range), 0.5, "down, while held: $held")
        }
    }

    @Test
    fun aFontReplacesTheAmountOfThePitchWheel() {
        assertBend(200.0, font())
        assertBend(200.0, font(listOf(wheel(12_700))))
        assertBend(100.0, font(listOf(wheel(6_350))))
        assertBend(0.0, font(listOf(wheel(0))))
        assertBend(600.0, font(listOf(wheel(6_350))), range = 12)
    }

    @Test
    fun aPresetAddsToTheAmountOfThePitchWheel() {
        assertBend(300.0, font(preset = listOf(wheel(6_350))))
        assertBend(150.0, font(zone = listOf(wheel(6_350)), preset = listOf(wheel(3_175))))
        assertBend(0.0, font(preset = listOf(wheel(-12_700))))
    }

    @Test
    fun theDefaultWheelWrittenOutSoundsExactlyLikeNoRecord() {
        fun play(font: SoundFont): FloatArray {
            val synth = ToneFont.synth(font)
            synth.pitchBend(0, 3_000)
            synth.noteOn(0, 60, 100)
            return synth.take(2_400)
        }
        assertContentEquals(play(font()), play(font(listOf(wheel(12_700)))))
    }

    @Test
    fun theWheelRecordReadsAndWritesBackAndLeavesLinksInPlace() {
        // The wheel stands in front, and the link counts it: CC 1 feeds a link that adds an octave.
        val link = Modulator(0x007F, Generator.CoarseTune.id, 12, 0, 0)
        val feeder = Modulator(0x0082, 0x8001, 1, 0, 0)
        val font = KiteSynth.readFont(SoundFontWriter.write(font(listOf(wheel(0), link, feeder))))
        assertEquals(listOf(0x020E, 0x007F, 0x0082), font.instruments.single().zones.single().modulators.map { it.source })
        assertBend(0.0, font)
        val synth = ToneFont.synth(font)
        synth.controlChange(0, 2, 127)
        synth.noteOn(0, 60, 127)
        assertEquals(1_200.0, ToneFont.cents(synth.take(9_600).side(0).hertz(), 1_000.0), 0.5)
    }

    /** One note with every controller away from zero, so any modulator that runs shows. */
    private fun play(font: SoundFont): FloatArray {
        val synth = ToneFont.synth(font)
        for (controller in listOf(0, 2, 6, 32, 38, 98, 99, 100, 101)) synth.controlChange(0, controller, 100)
        synth.noteOn(0, 60, 127)
        return synth.take(1_000)
    }

    @Test
    fun aRecordThatTheFormatDoesNotDefineIsIgnored() {
        val tune = Generator.CoarseTune.id
        val plain = play(font())
        assertFalse(plain.contentEquals(play(font(listOf(Modulator(0x0082, tune, 12, 0, 0))))), "a legal modulator does nothing")
        val illegal = buildList {
            add(Modulator(0x1002, tune, 12, 0, 0))                        // curve 4
            add(Modulator(0x2002, tune, 12, 0, 0))                        // curve 8
            add(Modulator(0x1000, tune, 12, 0, 0))                        // curve 4 on no controller
            add(Modulator(0x0082, tune, 12, 0x1002, 0))                   // curve 4 on the amount source
            add(Modulator(0x0082, tune, 12, 0x007F, 0))                   // the amount source cannot be a link
            add(Modulator(0x0001, tune, 12, 0, 0))                        // no such general controller
            for (transform in listOf(1, 3, 0xFFFF)) add(Modulator(0x0082, tune, 12, 0, transform))
            for (controller in listOf(0, 6, 32, 38) + (98..101) + (120..127)) {
                // Falling, so a controller at zero gives a full source.
                add(Modulator(0x0180 or controller, tune, 12, 0, 0))
                add(Modulator(0x0082, tune, 12, 0x0180 or controller, 0))
            }
        }
        for (record in illegal) {
            assertContentEquals(plain, play(font(listOf(record))), "$record, amount source ${record.amountSource}, transform ${record.transform}")
            assertContentEquals(plain, play(font(preset = listOf(record))), "$record in the preset")
        }
        // Kept as data, so a font that is read and written back loses nothing.
        val back = KiteSynth.readFont(SoundFontWriter.write(font(illegal)))
        assertEquals(illegal.map { it.source to it.transform }, back.instruments.single().zones.single().modulators.map { it.source to it.transform })
    }

    @Test
    fun anIgnoredRecordAlsoCutsTheLinksThroughIt() {
        // The link target has transform 1, so what feeds it goes nowhere, and the legal chain still runs.
        val tune = Generator.CoarseTune.id
        val target = Modulator(0x007F, tune, 12, 0, 1)
        val feeder = Modulator(0x0082, 0x8000, 1, 0, 0)
        assertContentEquals(play(font()), play(font(listOf(target, feeder))))
        val legal = listOf(Modulator(0x007F, tune, 12, 0, 0), feeder)
        assertNotEquals(play(font()).toList(), play(font(legal)).toList())
        assertContentEquals(play(font(legal)), play(font(legal + Modulator(0x1002, tune, 12, 0, 0))))
    }

    @Test
    fun aCurveThatDoesNotExistGivesNothing() {
        assertEquals(0.0, sourceCurve(source = 0x1002, raw = 127))
        assertEquals(0.0, sourceCurve(source = 0x1202, raw = 127))
    }
}

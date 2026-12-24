package io.github.yuroyami.kiteaudio.synth

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A sample with bit 15 of its type set lies in the memory chip of a sound card (SoundFont 2.04, sections 5.5 and 7.10). */
class RomSampleTest {

    private val pool = ShortArray(9_600) { (((it % 48) - 24) * 500).toShort() }

    /** Key 60 plays a normal sample, and key 72 one of [type]. */
    private fun bytes(type: Int, sm24: ByteArray? = null) = Sf2Builder().build(
        sampleFrames = pool,
        samples = listOf(
            Sf2Builder.SampleSpec("ram", 0, 4_800, 0, 4_800, 48_000, 60),
            Sf2Builder.SampleSpec("rom", 4_800, 9_600, 4_800, 9_600, 44_100, 72, correction = 3, type = type, link = 0),
        ),
        instrumentZones = listOf(
            Sf2Builder.ZoneSpec(0, keyLow = 0, keyHigh = 60, extras = listOf(Generator.SampleModes.id to 1)),
            Sf2Builder.ZoneSpec(1, keyLow = 61, extras = listOf(Generator.SampleModes.id to 1)),
        ),
        sm24 = sm24,
    )

    private fun play(font: SoundFont, key: Int): FloatArray {
        val synth = Synth(font, 48_000)
        synth.noteOn(0, key, 127)
        return FloatArray(4_800).also { synth.render(it, 2_400) }
    }

    @Test
    fun aRomSampleIsSilentAndTheOthersPlay() {
        val plain = KiteSynth.readFont(bytes(1))
        val rom = KiteSynth.readFont(bytes(0x8001))
        assertTrue(play(plain, 72).any { it != 0f })
        assertTrue(play(rom, 72).all { it == 0f }, "the ROM sample played what lies at its address in the file")
        assertContentEquals(play(plain, 60), play(rom, 60))
    }

    @Test
    fun aRomSampleKeepsItsHeaderThroughAWrite() {
        val font = KiteSynth.readFont(bytes(0x8001, sm24 = ByteArray(9_600) { 1 }))
        for (sample in listOf(font.samples[1], KiteSynth.readFont(SoundFontWriter.write(font)).samples[1])) {
            assertEquals("rom", sample.name)
            assertEquals(0, sample.frameCount)
            assertEquals(0x8001, sample.type)
            assertEquals(44_100, sample.sampleRate)
            assertEquals(72, sample.originalKey)
            assertEquals(3, sample.correctionCents)
        }
    }

    @Test
    fun aRomSampleCostsNothingOfTheLoadBudget() {
        assertEquals(2, KiteSynth.readFont(bytes(0x8001), maxSampleBytes = 9_600).samples.size)
        assertFailsWith<SoundFontFormatException> { KiteSynth.readFont(bytes(1), maxSampleBytes = 9_600) }
    }
}

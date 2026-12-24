package io.github.yuroyami.kiteaudio.synth

import io.github.yuroyami.kiteaudio.synth.ToneFont.largestStep
import io.github.yuroyami.kiteaudio.synth.ToneFont.side
import io.github.yuroyami.kiteaudio.synth.ToneFont.take
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A voice that an exclusive class or a steal cuts fades out within a few milliseconds and does not stop in one sample. */
class CutFadeTest {

    private val exclusive = mapOf(Generator.ExclusiveClass.id to 1)
    private val sends = mapOf(Generator.ReverbEffectsSend.id to 500, Generator.ChorusEffectsSend.id to 500)

    /** Frame 4860 is a positive peak of a 200 Hz sine, so a cut there is as loud as it can be. */
    private val peak = 4_860

    /** The largest step of the uncut tone. */
    private val steady = 0.5f * 0.7072f * 0.02619f

    /** One loud note, cut at [peak] by one of velocity 1, rendered in blocks of [block] frames. */
    private fun cut(font: SoundFont, voices: Int, block: Int): FloatArray {
        val synth = ToneFont.synth(font, voices)
        synth.noteOn(0, 60, 127)
        synth.noteOn(0, 61, 1, atFrame = peak)
        val out = FloatArray(7_200)
        var done = 0
        while (done < out.size) {
            val frames = minOf(block, out.size - done)
            synth.take(frames).side(0).copyInto(out, done)
            done += frames
        }
        assertEquals(1, synth.activeVoices)
        assertEquals(listOf(61), synth.soundingKeys)
        return out
    }

    private fun assertFades(font: SoundFont, voices: Int) {
        for (block in listOf(7_200, 64, 37)) {
            val out = cut(font, voices, block)
            assertTrue(out[peak - 1] > 0.35f, "the cut is not at the peak")
            val step = out.largestStep()
            assertTrue(step < steady * 1.5f, "blocks of $block: a step of $step, and the tone itself has $steady")
            // Velocity 1 leaves next to nothing of the new note.
            val rest = out.copyOfRange(peak + 480, out.size).maxOf { abs(it) }
            assertTrue(rest < 0.001f, "blocks of $block: $rest is left 10 ms after the cut")
        }
    }

    @Test
    fun anExclusiveClassFadesTheOldNote() = assertFades(ToneFont.of(ToneFont.sine(200), exclusive), voices = 16)

    @Test
    fun aStolenVoiceFades() = assertFades(ToneFont.of(ToneFont.sine(200)), voices = 1)

    @Test
    fun theFadeIsTheSameWhateverTheBlockSize() {
        for (voices in listOf(1, 16)) {
            val font = ToneFont.of(ToneFont.sine(200), exclusive)
            assertContentEquals(cut(font, voices, 7_200), cut(font, voices, 37))
        }
    }

    @Test
    fun manyVoicesStolenAtOnceAllFade() {
        // Eight notes, all replaced on one frame by eight that rise over a quarter of a second.
        val synth = ToneFont.synth(ToneFont.of(ToneFont.flat(level = 4_000), mapOf(Generator.AttackVolEnv.id to -2_400)), 8)
        for (key in 40 until 48) synth.noteOn(0, key, 127)
        val level = synth.take(14_400).side(0).last()
        for (key in 60 until 68) synth.noteOn(0, key, 127)
        val after = synth.take(1_000).side(0)
        assertEquals((60 until 68).toList(), synth.soundingKeys.sorted())
        assertTrue(abs(after[0] - level) < level * 0.02f, "from $level to ${after[0]}")
        assertTrue(after.largestStep() < level * 0.02f, "a step of ${after.largestStep()}")
        // At the end of the fade only the rise of the new notes is left: 240 of 12000 frames.
        assertTrue(after[240] < level * 0.03f, "${after[240]} is left of $level")
    }

    @Test
    fun aVoiceCutBeforeItSoundedStaysSilent() {
        // Two notes of one exclusive class on one frame: only the second one ever plays.
        val font = ToneFont.of(ToneFont.flat(), exclusive)
        val alone = ToneFont.synth(font).apply { noteOn(0, 61, 100) }.take(1_000)
        val both = ToneFont.synth(font).apply { noteOn(0, 60, 100); noteOn(0, 61, 100) }.take(1_000)
        assertContentEquals(alone, both)
    }

    @Test
    fun theFadeAlsoReachesTheEffects() {
        val synth = Synth(ToneFont.of(ToneFont.flat(), exclusive + sends), ToneFont.RATE).apply { reverb.dry = 0.0 }
        synth.noteOn(0, 60, 127)
        synth.take(4_800)
        synth.noteOn(0, 61, 1)
        val out = synth.take(4_800).side(0)
        assertTrue(out.largestStep() < 0.01f, "a step of ${out.largestStep()} in the effects")
    }

    @Test
    fun allSoundOffStopsAFadeToo() {
        val synth = ToneFont.synth(ToneFont.of(ToneFont.flat(), exclusive))
        synth.noteOn(0, 60, 127)
        synth.take(480)
        synth.noteOn(0, 61, 1)
        synth.take(16)
        synth.allSoundOff()
        assertTrue(synth.take(480).all { it == 0f })
    }
}

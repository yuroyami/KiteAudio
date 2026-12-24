package io.github.yuroyami.kiteaudio.input

import io.github.yuroyami.kiteaudio.input.internal.FrameAssembler
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Checks that capture buffers of any size leave the assembler as whole frames, in order. */
class FrameAssemblerTest {

    /** Collects a copy of each frame, because the assembler reuses its array. */
    private class Frames {
        val list = ArrayList<FloatArray>()
        val counts = ArrayList<Int>()
        val sink: (FloatArray, Int) -> Unit = { pcm, frames ->
            counts += frames
            list += pcm.copyOf(frames)
        }
    }

    @Test
    fun unevenBuffersComeOutAsExactFrames() {
        val ramp = FloatArray(1920) { it * 1e-5f }
        val frames = Frames()
        val assembler = FrameAssembler(960, sink = frames.sink)
        assembler.push(ramp, 0, 500)
        assembler.push(ramp, 500, 500)
        assembler.push(ramp, 1000, 920)
        assertEquals(listOf(960, 960), frames.counts)
        assertContentEquals(ramp.copyOfRange(0, 960), frames.list[0])
        assertContentEquals(ramp.copyOfRange(960, 1920), frames.list[1])
    }

    @Test
    fun aPartialFrameWaits() {
        val frames = Frames()
        val assembler = FrameAssembler(960, sink = frames.sink)
        assembler.push(FloatArray(959), 0, 959)
        assertEquals(0, frames.counts.size)
        assembler.push(FloatArray(1), 0, 1)
        assertEquals(1, frames.counts.size)
    }

    @Test
    fun resetDropsThePartialFrame() {
        val frames = Frames()
        val assembler = FrameAssembler(960, sink = frames.sink)
        assembler.push(FloatArray(500) { 1f }, 0, 500)
        assembler.reset()
        val after = FloatArray(960) { 0.25f + it * 1e-5f }
        assembler.push(after, 0, 960)
        assertEquals(listOf(960), frames.counts)
        assertContentEquals(after, frames.list[0])
    }

    @Test
    fun pcm16IsScaledToFloat() {
        val frames = Frames()
        val assembler = FrameAssembler(120, sink = frames.sink)
        val samples = ShortArray(120)
        samples[0] = Short.MIN_VALUE
        samples[1] = 16384
        assembler.pushPcm16(samples, 0, 120)
        assertEquals(1, frames.counts.size)
        assertEquals(-1.0f, frames.list[0][0])
        assertEquals(0.5f, frames.list[0][1])
        assertEquals(0f, frames.list[0][2])
    }

    @Test
    fun aSinkThatEndsTheStreamGetsNoMoreFrames() {
        var active = true
        var calls = 0
        val assembler = FrameAssembler(120, { active }) { _, _ ->
            calls++
            active = false
        }
        assembler.push(FloatArray(960), 0, 960)
        assembler.pushPcm16(ShortArray(960), 0, 960)
        assertEquals(1, calls)
    }

    @Test
    fun aBadFrameSizeIsRefused() {
        assertFailsWith<IllegalArgumentException> { FrameAssembler(1000) { _, _ -> } }
    }
}

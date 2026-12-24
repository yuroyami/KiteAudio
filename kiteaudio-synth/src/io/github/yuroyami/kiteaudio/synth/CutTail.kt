package io.github.yuroyami.kiteaudio.synth

import kotlin.math.PI
import kotlin.math.cos

/**
 * The last few milliseconds of voices that were cut while they sounded.
 *
 * An exclusive class or a steal takes a voice away at once, and a stop within one sample is a click.
 * So the synth renders the next [FADE_MS] milliseconds of the voice ahead of time, fades them out,
 * and adds them here. The voice is free at once, and any number of voices can fade together,
 * because their tails share one buffer. Everything is allocated once.
 */
internal class CutTail(sampleRate: Int) {
    private val length = (sampleRate.toLong() * FADE_MS / 1000).toInt().coerceAtLeast(1)

    /** Half a turn of a cosine from 1 down to 0, so the fade starts and ends without a corner. */
    private val fade = FloatArray(length) { ((1.0 + cos(PI * (it + 1) / (length + 1))) / 2).toFloat() }

    // One voice on its own, then the rings of what is still to come: the output and the two sends.
    private val voiceOut = FloatArray(length * 2)
    private val voiceReverb = FloatArray(length * 2)
    private val voiceChorus = FloatArray(length * 2)
    private val out = FloatArray(length * 2)
    private val reverb = FloatArray(length * 2)
    private val chorus = FloatArray(length * 2)

    /** The frame of the rings that plays next, and how many frames from there hold something. */
    private var read = 0
    private var left = 0

    /** Fades [voice] out from the next frame on and stops it. The read settings are the synth's own. */
    fun add(voice: Voice, cubic: Boolean, wrapped: Boolean, kernel: SincKernel?) {
        // A voice cut on the frame it started has made no sound, so there is nothing to fade.
        if (voice.active && voice.sounded) {
            voiceOut.fill(0f)
            voiceReverb.fill(0f)
            voiceChorus.fill(0f)
            voice.renderInto(voiceOut, voiceReverb, voiceChorus, 0, 0, length, cubic = cubic, wrapped = wrapped, kernel = kernel)
            var at = read * 2
            for (frame in 0 until length) {
                val gain = fade[frame]
                for (value in frame * 2..frame * 2 + 1) {
                    out[at] += voiceOut[value] * gain
                    reverb[at] += voiceReverb[value] * gain
                    chorus[at] += voiceChorus[value] * gain
                    at++
                }
                if (at == out.size) at = 0
            }
            left = length
        }
        voice.kill()
    }

    /** Adds the next [frames] frames to the output from value [offset] and to the buses from value [busOffset]. */
    fun mixInto(output: FloatArray, reverbBus: FloatArray, chorusBus: FloatArray, offset: Int, busOffset: Int, frames: Int) {
        val run = minOf(frames, left)
        var at = read * 2
        for (value in 0 until run * 2) {
            output[offset + value] += out[at]
            reverbBus[busOffset + value] += reverb[at]
            chorusBus[busOffset + value] += chorus[at]
            out[at] = 0f
            reverb[at] = 0f
            chorus[at] = 0f
            at++
            if (at == out.size) at = 0
        }
        read = at / 2
        left -= run
    }

    fun clear() {
        out.fill(0f)
        reverb.fill(0f)
        chorus.fill(0f)
        left = 0
    }

    private companion object {
        /** Long enough that the fade of a low note is no louder than the note, and too short to hear as a tail. */
        const val FADE_MS = 5
    }
}

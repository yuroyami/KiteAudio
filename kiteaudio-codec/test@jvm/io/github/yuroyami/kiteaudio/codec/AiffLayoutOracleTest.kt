package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioChannel
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** ffmpeg writes the same audio as AIFF and WAV in each layout it knows, one level per channel. */
class AiffLayoutOracleTest {

    private val directory: File = File.createTempFile("aiff-layouts", "").apply { delete(); mkdirs() }

    @AfterTest
    fun clean() {
        directory.deleteRecursively()
    }

    @Test
    fun aiffGivesTheSpeakersThatWavGives() {
        val ffmpeg = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "ffmpeg") }
            .firstOrNull { it.canExecute() }?.path
        org.junit.Assume.assumeTrue("ffmpeg is required", ffmpeg != null)
        val layouts = run(ffmpeg!!, "-hide_banner", "-v", "error", "-layouts").substringAfter("DECOMPOSITION").lines()
            .filter { it.isNotBlank() }.map { it.trim().split(Regex("\\s+")) }
        assertTrue(layouts.size > 20, "ffmpeg lists ${layouts.size} layouts")
        var compared = 0
        val wrong = ArrayList<String>()
        for ((name, speakers) in layouts) {
            // Speakers past the eighteen of a WAV mask have no name here.
            if (speakers.split('+').any { it in setOf("DL", "DR", "WL", "WR", "LFE2", "TSL", "TSR", "BFC", "BFL", "BFR") }) continue
            val channels = speakers.split('+').size
            val levels = (1..channels).joinToString("|") { "${it * 0.05}" }
            val (wav, aiff) = listOf("wav", "aiff").map { extension ->
                val file = File(directory, "$name.$extension")
                run(
                    ffmpeg, "-hide_banner", "-v", "error", "-y", "-f", "lavfi", "-i", "aevalsrc=exprs=$levels:s=48000:d=0.01:c=$name",
                    "-c:a", if (extension == "wav") "pcm_s16le" else "pcm_s16be", file.path,
                )
                AudioKodec.decode(file.readBytes())
            }
            compared++
            if (name in notInApplesOrder) continue
            // A tag with one surround pair means the back pair here, also
            // where ffmpeg chose it for the side pair.
            val oneSidePair = AudioChannel.BACK_LEFT !in wav.format.channelLayout.channels
            val expected = levels(wav).mapKeys { (speaker, _) ->
                when {
                    oneSidePair && speaker == AudioChannel.SIDE_LEFT -> AudioChannel.BACK_LEFT
                    oneSidePair && speaker == AudioChannel.SIDE_RIGHT -> AudioChannel.BACK_RIGHT
                    else -> speaker
                }
            }
            val found = levels(aiff)
            if (wav.frames != aiff.frames || found != levels(wav) && found != expected) {
                wrong += "$name: AIFF gives $found, but WAV gives ${levels(wav)}"
            }
        }
        assertTrue(wrong.isEmpty(), wrong.joinToString("\n"))
        assertTrue(compared > 20, "$compared layouts compared")
    }

    /**
     * ffmpeg writes these under Apple's tags 128 and 126 with the last two
     * pairs the other way round from Apple's definition of the tag, so its
     * files say nothing about the reader. HandBuiltFileTest and
     * ContainerSizeTest cover both tags.
     */
    private val notInApplesOrder = setOf("7.1", "7.1(wide-side)")

    /** The level of each speaker in twentieths of full scale, as this test wrote them. */
    private fun levels(audio: DecodedAudio): Map<AudioChannel, Int> {
        val speakers = audio.format.channelLayout.channels
        return speakers.indices.associate { channel ->
            val samples = (channel until audio.samples.size step speakers.size).map { audio.samples[it] }
            val level = (samples.average() * 20).roundToInt()
            assertTrue(samples.all { abs(it - level / 20f) < 1e-3f }, "channel $channel is not at one level")
            speakers[channel] to level
        }
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).oracleStart()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
        return output
    }
}

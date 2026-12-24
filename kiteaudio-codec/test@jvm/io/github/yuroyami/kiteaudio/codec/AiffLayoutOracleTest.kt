package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.ChannelLayout
import java.io.File
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** ffmpeg writes the same audio as AIFF, WAV and MOV in each layout it knows, one level per channel. */
class AiffLayoutOracleTest {

    private val directory: File = File.createTempFile("aiff-layouts", "").apply { delete(); mkdirs() }

    @AfterTest
    fun clean() {
        directory.deleteRecursively()
    }

    @Test
    fun aiffGivesTheSpeakersThatWavOrMovGives() {
        val ffmpeg = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "ffmpeg") }
            .firstOrNull { it.canExecute() }?.path
        org.junit.Assume.assumeTrue("ffmpeg is required", ffmpeg != null)
        val layouts = run(ffmpeg!!, "-hide_banner", "-v", "error", "-layouts").substringAfter("DECOMPOSITION").lines()
            .filter { it.isNotBlank() }.map { it.trim().split(Regex("\\s+")) }
        assertTrue(layouts.size > 20, "ffmpeg lists ${layouts.size} layouts")
        var compared = 0
        for ((name, speakers) in layouts) {
            // Speakers past the eighteen of a WAV mask have no name here.
            if (speakers.split('+').any { it in setOf("DL", "DR", "WL", "WR", "LFE2", "TSL", "TSR", "BFC", "BFL", "BFR") }) continue
            val channels = speakers.split('+').size
            val levels = (1..channels).joinToString("|") { "${it * 0.05}" }
            val decoded = listOf("wav", "mov", "aiff").map { extension ->
                val file = File(directory, "$name.$extension")
                run(
                    ffmpeg, "-hide_banner", "-v", "error", "-y", "-f", "lavfi", "-i", "aevalsrc=exprs=$levels:s=48000:d=0.01:c=$name",
                    "-c:a", if (extension == "wav") "pcm_s16le" else "pcm_s16be", file.path,
                )
                AudioKodec.decode(file.readBytes())
            }
            val (wav, mov, aiff) = decoded
            // CHAN and chan name most layouts with a tag, and a tag has one
            // surround pair, which is the back pair here for both.
            val expected = if (name == "quad(side)") ChannelLayout.QUAD else wav.format.channelLayout
            assertTrue(
                aiff.format.channelLayout == expected || aiff.format == mov.format,
                "$name: ${aiff.format}, but WAV gives ${wav.format} and MOV ${mov.format}",
            )
            assertEquals(wav.frames, aiff.frames, name)
            for (i in wav.samples.indices) assertTrue(abs(wav.samples[i] - aiff.samples[i]) < 1e-3f, "$name, sample $i")
            compared++
        }
        assertTrue(compared > 20, "$compared layouts compared")
    }

    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectErrorStream(true).oracleStart()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(0, process.waitFor(), output)
        return output
    }
}

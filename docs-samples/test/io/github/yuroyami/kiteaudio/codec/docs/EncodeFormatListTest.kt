package io.github.yuroyami.kiteaudio.codec.docs

import io.github.yuroyami.kiteaudio.codec.AudioKodec
import io.github.yuroyami.kiteaudio.codec.EncodeTarget
import io.github.yuroyami.kiteaudio.core.AudioFormat
import java.io.File
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Keeps the lists of the formats that AudioKodec writes in step with [EncodeTarget]. */
class EncodeFormatListTest {
    private fun page(name: String): String =
        generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
            .map { File(it, "docs/$name") }.first { it.isFile }.readText().replace(Regex("\\s+"), " ")

    /** The name that the pages give the format of each factory of [EncodeTarget], such as `wavFloat`. */
    private val names = mapOf(
        "flac" to "FLAC", "wavPack" to "WavPack", "wav" to "WAV", "aiff" to "AIFF", "au" to "AU",
        "alac" to "Apple Lossless", "vorbis" to "Vorbis", "opus" to "Opus", "mp3" to "MP3",
    )

    private val written: Set<String> = EncodeTarget.Companion::class.java.methods
        .filter { it.returnType == EncodeTarget::class.java && !Modifier.isStatic(it.modifiers) }
        .map { method ->
            val prefix = names.keys.filter { method.name.startsWith(it) }.maxByOrNull { it.length }
            names[prefix] ?: error("EncodeTarget.${method.name} is new: name its format here and on the pages")
        }.toSet()

    @Test
    fun thePagesNameEveryFormatThatAudioKodecWrites() {
        assertEquals(names.values.toSet(), written)
        val index = page("index.md")
        val places = mapOf(
            "the first paragraph of index.md" to index.substringAfter("writes ").substringBefore("and edits tags"),
            "the encoding entry of index.md" to index.substringAfter("- [Encoding](encoding.md):").substringBefore(" - ["),
            "the first paragraph of encoding.md" to page("encoding.md").substringAfter("AudioKodec writes ").substringBefore(". An encoder"),
            // That page is about FLAC, and its last sentence names the others.
            "the end of encode-flac.md" to "FLAC, " + page("tasks/encode-flac.md").substringAfterLast("(../encoding.md) covers "),
        )
        for ((place, text) in places) {
            val missing = written.filter { !Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(text) }
            assertTrue(missing.isEmpty(), "$place does not name $missing: $text")
        }
    }

    @Test
    fun theSupportPageListsTheExactIntegerTargets() {
        val row = page("support.md").substringAfter("| Exact integer encoder input").substringAfter("| ").substringBefore(" |")
        assertEquals(
            "✅ integer WAV, AIFF, AU and WavPack at 8, 16, 24 and 32 bits, FLAC at 8, 16 and 24 bits, and ALAC at 16, 20, 24 and 32 bits",
            row,
        )
        fun depths(target: (Int) -> EncodeTarget): List<Int> = (1..32).filter { depth ->
            runCatching { AudioKodec.encode(intArrayOf(1, 0), AudioFormat(48_000, 1), bitDepth = depth, target = target(depth)) }.isSuccess
        }
        for (target in listOf<(Int) -> EncodeTarget>({ EncodeTarget.wav(it) }, { EncodeTarget.aiff(it) }, { EncodeTarget.au(it) }, { EncodeTarget.wavPack(it) })) {
            assertEquals(listOf(8, 16, 24, 32), depths(target))
        }
        assertEquals(listOf(8, 16, 24), depths { EncodeTarget.flac(it) })
        assertEquals(listOf(16, 20, 24, 32), depths { EncodeTarget.alac(it) })
    }
}

package io.github.yuroyami.kiteaudio.synth

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/**
 * Damaged fonts, built here and broken with a fixed seed. A font from a stranger may only end in
 * [SoundFontFormatException], and may not cost more than its size explains.
 */
class DamagedFontTest {

    /** A font with something in every table: global zones, layers, a stereo pair, linked modulators and 24-bit samples. */
    private fun rich(compressed: Boolean = false): ByteArray {
        val looped = listOf(Generator.SampleModes.id to 1)
        val tone = ShortArray(192) { (((it % 32) - 16) * 900).toShort() }
        return Sf2Builder().buildFont(
            sampleFrames = tone,
            samples = listOf(
                Sf2Builder.SampleSpec("left", 0, 64, 8, 56, 44_100, 60, type = if (compressed) 0x14 else 4, link = 1),
                Sf2Builder.SampleSpec("right", 64, 128, 72, 120, 48_000, 61, correction = -5, type = if (compressed) 0x12 else 2, link = 0),
                Sf2Builder.SampleSpec("mono", 128, 192, 136, 184, 22_050, 62, type = 1),
            ),
            instruments = listOf(
                Sf2Builder.InstrumentSpec(
                    "pair",
                    listOf(
                        Sf2Builder.ZoneSpec(0, extras = looped + (Generator.Pan.id to 0xFE0C)),
                        Sf2Builder.ZoneSpec(1, extras = looped + (Generator.Pan.id to 500), modulators = listOf(
                            Sf2Builder.ModSpec(0x0081, 0x8001, 100),
                            Sf2Builder.ModSpec(0x007F, Generator.ModLfoToPitch.id, 50),
                        )),
                    ),
                    global = listOf(Generator.ReleaseVolEnv.id to -2_400, Generator.InitialFilterFc.id to 9_000),
                    globalModulators = listOf(Sf2Builder.ModSpec(0x0102, Generator.InitialFilterFc.id, -1_200)),
                ),
                Sf2Builder.InstrumentSpec(
                    "layers",
                    listOf(
                        Sf2Builder.ZoneSpec(2, keyHigh = 60, velHigh = 100, extras = listOf(Generator.ModEnvToPitch.id to 300)),
                        Sf2Builder.ZoneSpec(2, keyLow = 50, extras = looped + listOf(
                            Generator.ExclusiveClass.id to 3, Generator.StartAddrsOffset.id to 4, Generator.EndLoopAddrsOffset.id to 2,
                        )),
                    ),
                ),
            ),
            presets = listOf(
                Sf2Builder.PresetDef(
                    "both", 0, 0,
                    listOf(
                        Sf2Builder.PresetZoneSpec(0, extras = listOf(Generator.CoarseTune.id to 2)),
                        Sf2Builder.PresetZoneSpec(1, keyLow = 40, keyHigh = 90, modulators = listOf(Sf2Builder.ModSpec(0x020E, Generator.FineTune.id, 6_350, 0x0010))),
                    ),
                    global = listOf(Generator.InitialAttenuation.id to 30),
                    globalModulators = listOf(Sf2Builder.ModSpec(0x000D, Generator.ModLfoToPitch.id, 20)),
                ),
                Sf2Builder.PresetDef("kit", 128, 0, listOf(Sf2Builder.PresetZoneSpec(1))),
            ),
            version = if (compressed) 3 else 2,
            minorVersion = if (compressed) 0 else 4,
            info = mapOf("isng" to "EMU8000", "ICMT" to "made by a test"),
            sm24 = if (compressed) null else ByteArray(192) { it.toByte() },
        )
    }

    /** One to four small changes. Most land in the pdta tables, because the frames cannot be wrong. */
    private fun damaged(original: ByteArray, tables: Int, random: Random): ByteArray {
        var bytes = original.copyOf()
        repeat(1 + random.nextInt(4)) {
            if (bytes.isEmpty()) return bytes
            val from = if (random.nextInt(4) == 0 || tables >= bytes.size) 0 else tables
            val at = from + random.nextInt(bytes.size - from)
            val run = minOf(1 + random.nextInt(8), bytes.size - at)
            when (random.nextInt(10)) {
                0 -> bytes = bytes.copyOfRange(0, at) + bytes.copyOfRange(at + run, bytes.size)
                1 -> bytes = bytes.copyOfRange(0, at + run) + bytes.copyOfRange(at, bytes.size)
                2 -> if (random.nextInt(4) == 0) bytes = bytes.copyOf(at)
                3, 4 -> bytes[at] = EDGES[random.nextInt(EDGES.size)].toByte()
                // A whole 16-bit field at once, as most of the tables hold.
                5 -> for (i in at and 1.inv() until minOf((at and 1.inv()) + 2, bytes.size)) bytes[i] = EDGES[random.nextInt(EDGES.size)].toByte()
                else -> bytes[at] = random.nextInt(256).toByte()
            }
        }
        return bytes
    }

    private fun read(bytes: ByteArray): SoundFont? = try {
        KiteSynth.readFont(bytes, keepCompressed = true, maxSampleBytes = 1_000_000)
    } catch (refused: SoundFontFormatException) {
        null
    }

    private val buffer = FloatArray(256 * 2)

    /** Plays a few notes of [font], bent and swept, and checks every sample that comes out. */
    private fun play(font: SoundFont) {
        // A compressed sample needs a decoder. This one gives a few frames whatever the stream holds.
        val plain = font.decoded { stream -> ShortArray(minOf(stream.size, 64)) { (it * 300).toShort() } }
        val synth = try {
            Synth(plain, 48_000, 4)
        } catch (refused: SoundFontFormatException) {
            return
        }
        for (interpolation in Interpolation.entries) {
            synth.interpolation = interpolation
            for (key in intArrayOf(0, 45, 60, 127)) synth.noteOn(0, key, 100)
            synth.noteOn(9, 60, 127)
            synth.controlChange(0, 1, 127, atFrame = 30)
            synth.pitchBend(0, 8_191, atFrame = 60)
            synth.noteOff(0, 60, atFrame = 90)
            synth.render(buffer, 256)
            assertTrue(buffer.all { it.isFinite() }, "$interpolation gives a value that is not finite")
        }
    }

    @Test
    fun aDamagedFontRaisesTheTypedFailureAndNothingElse() {
        val fonts = listOf(rich(), rich(compressed = true))
        for (font in fonts) play(KiteSynth.readFont(font, keepCompressed = true))
        val random = Random(20261224)
        var readable = 0
        val rounds = 6_000
        for (round in 0 until rounds) {
            val original = fonts[if (round % 5 == 0) 1 else 0]
            val bytes = damaged(original, tables = indexOf(original, "phdr"), random)
            try {
                val font = read(bytes) ?: continue
                readable++
                // Every font that reads also writes, and the copy reads. Playing costs more, so a part of them plays.
                KiteSynth.readFont(SoundFontWriter.write(font), keepCompressed = true)
                if (round % 6 == 0) play(font)
            } catch (wrong: Throwable) {
                throw AssertionError("round $round: ${wrong::class.simpleName}: ${wrong.message}", wrong)
            }
        }
        assertTrue(readable in rounds / 20..rounds * 19 / 20, "$readable of $rounds damaged fonts still read")
    }

    @Test
    fun everyTruncationRaisesTheTypedFailureOrReads() {
        val font = rich()
        // The last table is the sample headers, so a cut anywhere takes something that the font needs.
        for (size in 0 until font.size) assertFailsWith<SoundFontFormatException>("cut to $size bytes") { KiteSynth.readFont(font.copyOf(size)) }
    }

    @Test
    fun aSizeAtTheLimitsOfAnIntegerRaisesTheTypedFailureOrReads() {
        val font = rich()
        for (id in listOf("RIFF", "LIST", "INFO", "ifil", "INAM", "sdta", "smpl", "sm24", "pdta", "phdr", "pbag", "pmod", "pgen", "inst", "ibag", "imod", "igen", "shdr")) {
            for (size in listOf(0L, 1L, 0x7FFFFFF0L, 0x7FFFFFFEL, 0x7FFFFFFFL, 0x80000000L, 0xFFFFFFFFL)) {
                val bytes = font.copyOf()
                // The size of a list stands in front of its name, and the size of any other chunk behind it.
                val at = indexOf(bytes, id).let { if (id in listOf("INFO", "sdta", "pdta")) it - 4 else it + 4 }
                for (i in 0 until 4) bytes[at + i] = (size shr (8 * i)).toByte()
                try {
                    read(bytes)
                } catch (wrong: Throwable) {
                    throw AssertionError("$id with a size of $size: ${wrong::class.simpleName}: ${wrong.message}", wrong)
                }
            }
        }
    }

    @Test
    fun everyFieldOfTheTablesCanHoldAnyLimit() {
        val font = rich()
        for (at in indexOf(font, "phdr") until font.size - 1 step 2) {
            for (value in listOf(0, 0x7FFF, 0x8000, 0xFFFF)) {
                val bytes = font.copyOf()
                put16(bytes, at, value)
                try {
                    read(bytes)
                } catch (wrong: Throwable) {
                    throw AssertionError("$value at byte $at: ${wrong::class.simpleName}: ${wrong.message}", wrong)
                }
            }
        }
    }

    @Test
    fun aZoneThatEndsPastItsTablesStopsAtTheirEnd() {
        val tune = Generator.CoarseTune.id to 1
        val modulator = Modulator(2, 48, 1, 0, 0)
        // The last zone names no sample, so nothing but the end of the table stops it.
        for (end in listOf(5, 0x7FFF, 0xFFFF)) {
            val font = KiteSynth.readFont(raw(listOf(0 to 0, 1 to 1, end to end), listOf(sample, tune), listOf(modulator, modulator)))
            assertTrue(font.instruments.single().zones.size == 1, "a zone with no sample plays")
        }
    }

    // ------------------------------------------------------------------ what a small font may cost

    /**
     * A font of one instrument whose bags and records are given as they are, to build tables that
     * [Sf2Builder] never would. Every bag is a generator index and a modulator index.
     */
    private fun raw(bags: List<Pair<Int, Int>>, generators: List<Pair<Int, Int>>, modulators: List<Modulator> = emptyList()): ByteArray {
        // One zone from the builder, whose three instrument tables this replaces.
        val base = Sf2Builder().build()
        val pdta = indexOf(base, "pdta")
        val inst = indexOf(base, "inst")
        val shdr = indexOf(base, "shdr")
        val tables = table("ibag", bags.flatMap { listOf(it.first, it.second) }) +
            table("imod", modulators.flatMap { listOf(it.source, it.destinationId, it.amount, it.amountSource, it.transform) } + List(5) { 0 }) +
            table("igen", generators.flatMap { listOf(it.first, it.second) } + listOf(0, 0))
        val instruments = base.copyOfRange(inst, inst + 8 + 44)
        // The terminal instrument record names the last bag, which ends the zones.
        put16(instruments, 8 + 22 + 20, bags.size - 1)
        val body = base.copyOfRange(pdta, inst) + instruments + tables + base.copyOfRange(shdr, base.size)
        val font = base.copyOfRange(0, pdta) + body
        put32(font, pdta - 4, body.size)
        put32(font, 4, font.size - 8)
        return font
    }

    private fun table(id: String, values: List<Int>): ByteArray {
        val out = ByteArray(8 + values.size * 2)
        for (i in 0 until 4) out[i] = id[i].code.toByte()
        put32(out, 4, values.size * 2)
        values.forEachIndexed { index, value -> put16(out, 8 + index * 2, value) }
        return out
    }

    private fun put16(bytes: ByteArray, at: Int, value: Int) {
        bytes[at] = value.toByte()
        bytes[at + 1] = (value shr 8).toByte()
    }

    private fun put32(bytes: ByteArray, at: Int, value: Int) {
        put16(bytes, at, value)
        put16(bytes, at + 2, value shr 16)
    }

    private fun assertCheap(name: String, bytes: ByteArray) {
        val time = measureTime { read(bytes) }
        println("$name: ${bytes.size} bytes in $time")
        assertTrue(time < 10.seconds, "$name: ${bytes.size} bytes took $time")
    }

    private val sample = Generator.SampleId.id to 0

    @Test
    fun aPlainRawFontReads() {
        val font = KiteSynth.readFont(raw(listOf(0 to 0, 1 to 0), listOf(sample)))
        assertTrue(font.instruments.single().zones.single().sampleId == 0)
    }

    @Test
    fun theCostGrowsWithTheSizeOfTheFont() {
        val most = 60_000
        // Bags that jump back and forth, so every other zone covers the whole table.
        assertCheap(
            "zones that share all generators",
            raw(List(most) { (if (it % 2 == 0) 0 else most) to 0 } + (most to 0), List(most) { 1_000 + it to it }),
        )
        assertCheap(
            "zones that share all modulators",
            raw(List(most) { 0 to (if (it % 2 == 0) 0 else most) } + (1 to most), listOf(sample), List(most) { Modulator(2, it, 1, 0, 0) }),
        )
        // One zone with a long list, every modulator unlike the others.
        assertCheap("many modulators in one zone", raw(listOf(0 to 0, 1 to most), listOf(sample), List(most) { Modulator(2, it, 1, 0, 0) }))
        // A global zone with half of the records, laid under as many zones as the rest allows.
        val half = most / 2
        assertCheap(
            "a large global zone of generators",
            raw(listOf(0 to 0) + List(half) { half + it to 0 } + (most to 0), List(half) { 1_000 + it to it } + List(half) { sample }),
        )
        assertCheap(
            "a large global zone of modulators",
            raw(
                listOf(0 to 0) + List(half) { it to half + it } + (half to most), List(half) { sample },
                List(most) { Modulator(2, it, 1, 0, 0) },
            ),
        )
    }

    private fun indexOf(bytes: ByteArray, id: String): Int =
        (0..bytes.size - 4).first { at -> (0 until 4).all { bytes[at + it] == id[it].code.toByte() } }

    private companion object {
        /** The values that limits and sign bits sit on. */
        val EDGES = intArrayOf(0x00, 0x01, 0x7F, 0x80, 0xFE, 0xFF)
    }
}

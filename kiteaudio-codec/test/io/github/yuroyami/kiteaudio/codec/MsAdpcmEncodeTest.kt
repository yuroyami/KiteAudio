package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MsAdpcmEncodeTest {

    private fun snr(source: FloatArray, target: EncodeTarget): Double {
        val decoded = AudioKodec.decode(AudioKodec.encode(source, AudioFormat(44_100, 1), target)).samples
        assertEquals(source.size, decoded.size)
        var signal = 0.0
        var noise = 0.0
        for (i in source.indices) {
            signal += source[i].toDouble() * source[i]
            noise += (source[i].toDouble() - decoded[i]).let { it * it }
        }
        return 10 * log10(signal / noise)
    }

    private fun tone(frequency: Double) = FloatArray(44_100) { (0.5 * sin(2 * PI * frequency * it / 44_100)).toFloat() }

    /** A predictor that only repeats the last sample is about 1 dB behind IMA on every signal here. */
    @Test
    fun theEncoderBeatsImaOnTonesAndKeepsUpWithItOnNoise() {
        val random = Random(274)
        var low = 0.0
        val noise = FloatArray(44_100) {
            low = 0.9 * low + 0.1 * (random.nextDouble() * 2 - 1)
            low.toFloat()
        }
        // The signal, and by how many dB it has to come out ahead.
        for ((name, source, lead) in listOf(
            Triple("440 Hz", tone(440.0), 20.0),
            Triple("8 kHz", tone(8_000.0), 0.0),
            Triple("noise", noise, -0.1),
        )) {
            val ima = snr(source, EncodeTarget.wavImaAdpcm(1024))
            val microsoft = snr(source, EncodeTarget.wavMsAdpcm(1024))
            assertTrue(microsoft > ima + lead, "$name: $microsoft dB, IMA $ima dB")
        }
    }

    @Test
    fun eachChannelHasItsOwnCoefficientSet() {
        val silence = FloatArray(44_100)
        val planes = arrayOf(tone(440.0), silence, tone(9_000.0))
        val file = AudioKodec.encode(Pcm.interleave(planes, 44_100), AudioFormat(44_100, 3), EncodeTarget.wavMsAdpcm(1024))
        val data = AudioKodec.probe(file).dataOffset.toInt()
        assertContentEquals(byteArrayOf(1, 0, 2), file.copyOfRange(data, data + 3))
        val decoded = Pcm.deinterleave(AudioKodec.decode(file).samples, 3, 44_100)
        assertContentEquals(silence, decoded[1])
    }

    /** Decoders round the predictions of the other sets in different ways. */
    @Test
    fun onlySetsOfWholeNumbersAreWritten() {
        val random = Random(1)
        val source = tone(9_000.0) + FloatArray(44_100) { (sin(it * 0.0002 * it) * 0.6 + random.nextDouble() * 0.1).toFloat() }
        val file = AudioKodec.encode(source, AudioFormat(44_100, 1), EncodeTarget.wavMsAdpcm(256))
        val data = AudioKodec.probe(file).dataOffset.toInt()
        val sets = (data until file.size - 255 step 256).map { file[it].toInt() }.toSet()
        assertEquals(setOf(0, 1, 2), sets)
    }

    @Test
    fun blocksOfEverySizeKeepTheirLength() {
        for (channels in 1..3) {
            for (block in listOf(7 * channels + 1, 7 * channels + 8, 256).filter { it >= 15 }) {
                for (frames in listOf(1, 2, 3, 100)) {
                    val source = FloatArray(frames * channels) { 0.25f * sin(it * 0.3f) }
                    val decoded = AudioKodec.decode(AudioKodec.encode(source, AudioFormat(8_000, channels), EncodeTarget.wavMsAdpcm(block)))
                    assertEquals(frames, decoded.frames, "$channels channels, blocks of $block bytes, $frames frames")
                }
            }
        }
    }
}

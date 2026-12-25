package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.HostileFileTools.be
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlin.test.assertTrue

/** Files that once hung or crashed a reader or the FLAC encoder. */
class PastFailuresTest {
    /** Two neighboring pages of more than 64 KiB together, the longer one second, once made a seek loop forever. */
    @Test
    fun aSeekEndsAmongPagesNearTheLargestSize() {
        val pages = 60
        val head = "OpusHead".encodeToByteArray() + byteArrayOf(1, 1, 0, 0) + byteArrayOf(0x80.toByte(), 0xBB.toByte(), 0, 0, 0, 0, 0)
        for ((first, second) in listOf(100 to 200, 40 to 225, 210 to 212)) {
            val builder = OggBuilder().page(1, 0, 0, 2, listOf(head)).page(1, 1, 0, 0, listOf("OpusTags".encodeToByteArray() + ByteArray(8)))
            for (i in 0 until pages) {
                builder.page(1, i + 2, (i + 1) * 960L, if (i == pages - 1) 4 else 0, listOf(padded(if (i % 2 == 0) first else second)))
            }
            val file = builder.build()
            AudioKodec.open(file, DecodeOptions(allowSlowSeek = false)).use { decoder ->
                for (target in 0L until pages * 960L step 480) {
                    assertEquals(target, decoder.seek(target))
                    assertEquals(target, assertNotNull(decoder.nextFrame()).positionFrames)
                }
            }
        }
    }

    /** A 20 ms Opus packet of one silent frame and [units] times 254 bytes of padding, RFC 6716 section 3.2.5. */
    private fun padded(units: Int) = byteArrayOf(0xFB.toByte(), 0x41) + ByteArray(units) { -1 } + ByteArray(1) + ByteArray(units * 254)

    /** The residual of these samples passes 2^30 under a predictor with a large gain. */
    @Test
    fun loudStereoTonesInAntiphaseEncodeAtEveryEffort() {
        val full = 8_388_607
        val left = IntArray(4_096) { i ->
            if (i >= 4_089) full else {
                val t = i.toDouble()
                val s = 0.935 * sin(1.6298 * t + 3.974) + 0.553 * sin(2.0345 * t + 4.556) +
                    0.719 * sin(2.5613 * t + 0.226) + 0.841 * sin(3.428 * t + 4.729)
                (s / 3.04 * full).toInt()
            }
        }
        val pcm = IntArray(8_192) { if (it and 1 == 0) left[it / 2] else -left[it / 2] }
        for (effort in 0..8) {
            val bytes = AudioKodec.encode(pcm.asIntPcmSource(AudioFormat(44_100, 2), 24), EncodeTarget.flac(24, effort))
            assertTrue(bytes.size < pcm.size * 3 + 200, "effort $effort gave ${bytes.size} bytes")
            AudioKodec.open(bytes).use { decoder ->
                val access = assertIs<IntPcmAccess>(decoder)
                var at = 0
                while (true) {
                    val block = access.nextIntFrame() ?: break
                    assertContentEquals(pcm.copyOfRange(at, at + block.sampleCount), block.samples.copyOf(block.sampleCount))
                    at += block.sampleCount
                }
                assertEquals(pcm.size, at)
            }
        }
    }

    /** Free-format MPEG headers of 54 shapes, placed so that no shape occurs at three evenly spaced positions. */
    @Test
    fun theSearchForAFreeFormatFrameSizeIsBounded() {
        val file = ByteArray(512 * 1024) { 0x55 }
        val shapes = HashMap<Int, Int>()
        for (word in 0 until file.size / 8) {
            var rest = word
            var twos = 0
            var bit = 0
            while (rest > 0) {
                if (rest % 3 == 2) twos = twos or (1 shl bit)
                rest /= 3
                bit++
            }
            if (twos.countOneBits() > 2) continue
            val shape = shapes.getOrPut(twos) { shapes.size }
            if (shape >= 54) continue
            file[4 * word] = -1
            file[4 * word + 1] = (0xE1 or (intArrayOf(3, 2, 0)[shape % 3] shl 3) or ((shape / 3 % 3 + 1) shl 1)).toByte()
            file[4 * word + 2] = (shape / 9 % 3 shl 2).toByte()
            file[4 * word + 3] = if (shape < 27) 0 else 0xC0.toByte()
        }
        val source = MeteredSource(file)
        val time = measureTime { assertNotNull(HostileFileTools.failureOf("probe") { AudioKodec.probe(source) }) }
        assertTrue(time < 20.seconds, "took $time")
        HostileFileTools.assertReadAtMost(40.0, file.size, source, "probe")
    }

    /** A block of four bytes has no room for a long track number, nor for the frame count of lacing. */
    @Test
    fun aMatroskaBlockTooShortForItsHeadIsRefused() {
        fun element(id: Long, idBytes: Int, body: ByteArray) = be(id, idBytes) + byteArrayOf(1) + be(body.size.toLong(), 7) + body
        val sound = element(0xB5, 1, be(48_000.0.toRawBits(), 8)) + element(0x9F, 1, byteArrayOf(1)) + element(0x6264, 2, byteArrayOf(16))
        val track = element(0xD7, 1, byteArrayOf(1)) + element(0x83, 1, byteArrayOf(2)) +
            element(0x86, 1, "A_PCM/INT/LIT".encodeToByteArray()) + element(0xE1, 1, sound)
        for (block in listOf(byteArrayOf(0x81.toByte(), 0, 0, 4), byteArrayOf(0x40, 1, 0, 0), byteArrayOf(0x10, 0, 0, 1))) {
            val file = element(0x1A45DFA3, 4, element(0x4282, 2, "matroska".encodeToByteArray())) + element(
                0x18538067, 4,
                element(0x1654AE6B, 4, element(0xAE, 1, track)) +
                    element(0x1F43B675, 4, element(0xE7, 1, byteArrayOf(0)) + element(0xA3, 1, block)),
            )
            for (options in HostileFileTools.MODES) {
                assertFailsWith<CorruptStreamException> { AudioKodec.probe(file, options) }
                assertFailsWith<CorruptStreamException> { AudioKodec.open(file, options) }
            }
        }
    }
}

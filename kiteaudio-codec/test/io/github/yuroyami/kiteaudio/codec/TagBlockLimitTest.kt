package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.HostileFileTools.be
import io.github.yuroyami.kiteaudio.codec.HostileFileTools.le
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.core.AudioFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** A file can hold any number of tiny tags, so finding them costs time and reads in line with its size. */
class TagBlockLimitTest {
    private val emptyId3 = "ID3".encodeToByteArray() + byteArrayOf(4, 0, 0, 0, 0, 0, 0)

    @Test
    fun manyTagChunksInAWaveOrAiffFileAreAllReadInLinearTime() {
        val count = 100_000
        val samples = FloatArray(8)
        val wav = AudioKodec.encode(samples, AudioFormat(8_000, 1), EncodeTarget.wav(16))
        val wave = repeated(wav, "id3 ".encodeToByteArray() + le(10, 4) + emptyId3, count).also { le(it.size - 8L, 4).copyInto(it, 4) }
        val aiff = AudioKodec.encode(samples, AudioFormat(8_000, 1), EncodeTarget.aiff(16))
        val form = repeated(aiff, "ID3 ".encodeToByteArray() + be(10, 4) + emptyId3, count).also { be(it.size - 8L, 4).copyInto(it, 4) }
        for (file in listOf(wave, form)) {
            val time = measureTime { assertEquals(count, AudioKodec.readTags(file).raw.blocks.size) }
            assertTrue(time < 15.seconds, "took $time")
            assertFailsWith<AllocationGuardException> { AudioKodec.readTags(file, DecodeOptions(maxAllocationBytes = 1L shl 20)) }
        }
    }

    @Test
    fun aStackOfTagsAtTheEndIsReadOnce() {
        val id3WithFooter = "ID3".encodeToByteArray() + byteArrayOf(4, 0, 16, 0, 0, 0, 0) + "3DI".encodeToByteArray() + byteArrayOf(4, 0, 16, 0, 0, 0, 0)
        val id3v1 = "TAG".encodeToByteArray() + ByteArray(125)
        for (unit in listOf(id3WithFooter, id3v1)) {
            val file = repeated(ByteArray(1), unit, (1 shl 20) / unit.size)
            val source = MeteredSource(file)
            assertTrue(AudioKodec.readTags(source).raw.blocks.size in 1..100)
            HostileFileTools.assertReadAtMost(2.5, file.size, source, "a stack of ${unit.size}-byte tags")
        }
    }

    @Test
    fun theTagsOfAnOrdinaryStackAreAllFound() {
        val audio = TagBytes.mp3Audio
        val v1 = "TAG".encodeToByteArray() + "Oldest".encodeToByteArray().copyOf(30) + ByteArray(95)
        val ape = apeTag("ALBUM", "From APE")
        val tags = AudioKodec.readTags(audio + ape + v1)
        assertEquals(2, tags.raw.blocks.size)
        assertEquals("Oldest", tags[TagField.TITLE])
        assertEquals("From APE", tags[TagField.ALBUM])
    }

    private fun apeTag(key: String, value: String): ByteArray {
        val item = le(value.length.toLong(), 4) + ByteArray(4) + key.encodeToByteArray() + 0 + value.encodeToByteArray()
        return item + "APETAGEX".encodeToByteArray() + le(2_000, 4) + le(item.size + 32L, 4) + le(1, 4) + ByteArray(12)
    }

    private fun repeated(front: ByteArray, unit: ByteArray, count: Int): ByteArray {
        val file = front.copyOf(front.size + unit.size * count)
        for (i in 0 until count) unit.copyInto(file, front.size + i * unit.size)
        return file
    }
}

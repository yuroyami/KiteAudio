package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.core.AudioFormat
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertTrue

/** A tag edit copies a file with many small chunks without a buffer for each of them. */
class TagCopyAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    @Test
    fun taggingManyChunksAllocatesASmallMultipleOfTheFile() {
        val tags = TagBundle(mapOf(TagField.TITLE to listOf("T")))
        for (target in listOf(EncodeTarget.wav(16), EncodeTarget.aiff(16))) for (count in listOf(1_000, 10_000, 100_000)) {
            val base = AudioKodec.encode(FloatArray(1_000), AudioFormat(8_000, 1), target)
            val chunk = "junk".encodeToByteArray() + ByteArray(4)
            val file = base + ByteArray(chunk.size * count) { chunk[it % chunk.size] }
            val size = file.size - 8
            val big = base[0] == 'F'.code.toByte()
            for (index in 0..3) file[4 + index] = (size ushr (8 * if (big) 3 - index else index)).toByte()
            val thread = Thread.currentThread().threadId()
            val before = threads.getThreadAllocatedBytes(thread)
            val written = AudioKodec.writeTags(file, tags)
            val allocated = threads.getThreadAllocatedBytes(thread) - before
            assertTrue(written.size > file.size)
            println("tag-copy target=${target.container} chunks=$count file=${file.size} allocated=$allocated")
            // One shared copy buffer, the output and the list of chunks. The
            // defect this guards against took a 64 KiB buffer for each chunk.
            assertTrue(allocated < 4_000_000 + 24L * file.size, "$count chunks of a ${file.size} byte file allocated $allocated bytes")
        }
    }
}

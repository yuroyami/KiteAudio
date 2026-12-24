package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.internal.ogg.OggCrc
import io.github.yuroyami.kiteaudio.codec.internal.ogg.OggReader

/** Changes to the pages of a valid Ogg file that leave its packets alone. */
internal object OggPageTools {

    fun split(bytes: ByteArray): List<ByteArray> =
        OggDamageFixtures.pages(bytes).map { bytes.copyOfRange(it.first, it.last + 1) }

    fun join(pages: List<ByteArray>): ByteArray = ByteArrayAudioSink().also { sink ->
        for (page in pages) sink.write(page)
    }.toByteArray()

    /** Makes the checksum of one whole [page] right again. */
    fun fix(page: ByteArray): ByteArray {
        page.fill(0, 22, 26)
        val crc = OggCrc.of(page, 0, page.size)
        for (i in 0 until 4) page[22 + i] = (crc ushr (8 * i)).toByte()
        return page
    }

    /** Moves the end-of-stream flag from the last page to an empty page behind it, whose position is [granule]. */
    fun endOnAnEmptyPage(bytes: ByteArray, granule: Long = -1L): ByteArray {
        val pages = split(bytes).toMutableList()
        val last = pages.removeLast().copyOf()
        last[5] = (last[5].toInt() and 4.inv()).toByte()
        val empty = last.copyOf(27)
        empty[5] = 4
        empty[26] = 0
        for (i in 0 until 8) empty[6 + i] = (granule ushr (8 * i)).toByte()
        val sequence = (0 until 4).sumOf { (last[18 + it].toInt() and 0xFF) shl (8 * it) } + 1
        for (i in 0 until 4) empty[18 + i] = (sequence ushr (8 * i)).toByte()
        return join(pages + fix(last) + fix(empty))
    }

    /** The pages of both files in turn, with every beginning page before any other, as RFC 3533 asks. */
    fun interleave(first: ByteArray, second: ByteArray): ByteArray {
        val a = split(first).toMutableList()
        val b = split(second).toMutableList()
        val out = mutableListOf(a.removeFirst(), b.removeFirst(), a.removeFirst(), b.removeFirst())
        while (a.isNotEmpty() || b.isNotEmpty()) {
            if (b.isNotEmpty()) out += b.removeFirst()
            if (a.isNotEmpty()) out += a.removeFirst()
        }
        return join(out)
    }

    fun packets(bytes: ByteArray): List<ByteArray> {
        val options = DecodeOptions.DEFAULT
        val ogg = OggReader(SourceReader(bytes.asAudioSource(), options), options)
        val reader = ogg.packets(ogg.readStreamHeads().first().serialNumber, 0)
        return buildList { while (true) add((reader.next() ?: break).bytes) }
    }
}

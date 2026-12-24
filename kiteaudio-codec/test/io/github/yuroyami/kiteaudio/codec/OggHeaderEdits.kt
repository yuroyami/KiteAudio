package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.codec.internal.ogg.OggAnalyser
import io.github.yuroyami.kiteaudio.codec.internal.ogg.OggPageWriter
import io.github.yuroyami.kiteaudio.codec.internal.ogg.OggReader

/** Replaces header packets of a valid single-stream Ogg file, for tests that need odd ones. */
internal object OggHeaderEdits {
    fun packets(file: ByteArray): List<ByteArray> = OggAnalyser.parse(reader(file), DecodeOptions.DEFAULT).headerPackets.map { it.copyOf() }

    fun rebuild(file: ByteArray, edit: (List<ByteArray>) -> List<ByteArray>): ByteArray {
        val parsed = OggAnalyser.parse(reader(file), DecodeOptions.DEFAULT)
        val serial = parsed.audio!!.serialNumber
        val sink = ByteArrayAudioSink()
        val writer = OggPageWriter(sink, serial, pageTarget = OggPageWriter.MAX_PAYLOAD, openPageGranule = 0L)
        for (packet in edit(parsed.headerPackets.map { it.copyOf() })) writer.writePacket(packet, 0, flush = true)
        val ogg = OggReader(reader(file), DecodeOptions.DEFAULT)
        var at = parsed.audioStartOffset
        while (at < file.size) {
            val page = ogg.pageAt(at)!!
            writer.writePage(page.flags, page.granulePosition, page.segments, page.payload)
            at = page.offset + page.byteLength
        }
        return sink.toByteArray()
    }

    /** Replaces the comment packet, whose index is one in every mapping. */
    fun withComment(file: ByteArray, edit: (ByteArray) -> ByteArray): ByteArray =
        rebuild(file) { packets -> packets.mapIndexed { index, packet -> if (index == 1) edit(packet) else packet } }

    private fun reader(file: ByteArray) = SourceReader(file.asAudioSource(), DecodeOptions.DEFAULT)
}

package io.github.yuroyami.kiteaudio.codec.internal.mpeg

import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.internal.PacketCodec
import io.github.yuroyami.kiteaudio.codec.internal.PacketIndex
import io.github.yuroyami.kiteaudio.core.AudioFormat

/** One complete MPEG audio frame per indexed packet, retaining synthesis and reservoir state. */
internal class MpegPacketCodec(
    override val format: AudioFormat,
    private val first: MpegFrameHeader?,
    private val options: DecodeOptions,
) : PacketCodec {
    private var layer = 0
    override val storedBitDepth: Int? = null
    override val maxFramesPerPacket: Int = first?.samplesPerFrame ?: 1152
    override val preRollFrames: Long = MpegFrameCodec.SETTLING_FRAMES.toLong() * maxFramesPerPacket

    private var frames: MpegFrameCodec? = null

    /** Layer III needs earlier packets as well, until they hold all the main data that a packet can reach back for. */
    override fun runUpFrom(index: PacketIndex, coded: Long): Int {
        var packet = super.runUpFrom(index, coded)
        // Without a first header the packets may be of any layer, and a run-up that is too long only costs time.
        var needed = first?.reservoirReach ?: 511
        val fixed = 4 + 2 + (first?.sideInfoBytes ?: 32)
        while (packet > 0 && needed > 0) needed -= (index.sizes[--packet] - fixed).coerceAtLeast(0)
        return packet
    }

    override fun decode(packet: ByteArray, length: Int, out: FloatArray): Int {
        val header = headerOf(packet, length)
        if (header.sampleRate != format.sampleRate || header.channels != format.channels ||
            first != null && (!header.matches(first) || first.isFreeFormat && header.freeFormatFrameBytes != first.freeFormatFrameBytes)
        ) {
            throw CorruptStreamException("an MPEG packet changes the track's layer, version, sample rate or channels")
        }
        options.checkAllocation(1024L * Double.SIZE_BYTES, "decoding an MPEG synthesis history")
        val decoder = frames ?: MpegFrameCodec.of(header, options).also {
            frames = it
            layer = header.layer
        }
        if (header.layer != layer) throw CorruptStreamException("an MPEG packet changes the track's layer")
        return decoder.decode(packet, header, out, 0)
    }

    override fun reset() {
        frames?.reset()
    }

    override fun recover() {
        frames?.recover()
    }

    companion object {
        /** The samples of a packet of unknown size, of which [head] holds the first four bytes or more. */
        fun samplesOf(head: ByteArray): Int {
            val header = MpegFrameHeader.parse(head, 0)
                ?: (if (MpegFrameHeader.isFreeFormat(head, 0)) MpegFrameHeader.parse(head, 0, 4) else null)
                ?: throw CorruptStreamException("an MPEG packet has no valid frame header")
            return header.samplesPerFrame
        }

        fun headerOf(packet: ByteArray, length: Int): MpegFrameHeader {
            if (length < 4) throw CorruptStreamException("an MPEG packet is shorter than its frame header")
            val header = MpegFrameHeader.parse(packet, 0) ?: run {
                if (MpegFrameHeader.isFreeFormat(packet, 0)) {
                    val fields = MpegFrameHeader.parse(packet, 0, 4)!!
                    val base = length - fields.paddingBytes
                    val minimum = 4 + (if (fields.hasCrc) 2 else 0) + fields.sideInfoBytes
                    if (base < minimum || fields.layer == 1 && base % 4 != 0) {
                        throw CorruptStreamException("an MPEG packet has an invalid free-format frame size")
                    }
                    return MpegFrameHeader.parse(packet, 0, base)!!
                }
                throw CorruptStreamException("an MPEG packet has no valid frame header")
            }
            if (header.frameBytes != length) {
                throw CorruptStreamException("an MPEG packet holds $length bytes for a ${header.frameBytes}-byte frame")
            }
            return header
        }
    }
}

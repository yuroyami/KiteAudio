package io.github.yuroyami.kiteaudio.codec.internal.mpeg

import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.internal.bits.BitReaderMsb

/**
 * Decodes Layer III frames.
 *
 * A frame's audio is not inside that frame: the encoder writes it wherever
 * there was room, up to 511 bytes earlier, and each frame says how far back to
 * look. So decoding is two passes over the same bytes, one that collects main
 * data into a pool and one that reads granules out of it.
 *
 * A frame that points at data the pool does not hold cannot be decoded. Any
 * lossless cut makes such frames, and so does a lost frame. They take their
 * time in the recording all the same: what sounds is the end of the frame
 * before, and then silence.
 *
 * Written from ISO/IEC 11172-3 and 13818-3.
 */
internal class Mp3FrameDecoder(private val channels: Int, private val options: DecodeOptions) : MpegFrameCodec {
    /** One per channel, kept between granules so scalefactors can carry over. */
    private val granules = Array(channels) { Mp3Granule() }
    private val synthesis = Mp3Synthesis(channels)
    private val reservoir = Mp3Reservoir()
    private val timeDomain = Array(channels) { DoubleArray(576) }
    private val mainData = ByteArray(511 + 2048)

    override fun decode(bytes: ByteArray, header: MpegFrameHeader, output: FloatArray, offset: Long): Int {
        val sideInfoAt = 4 + if (header.hasCrc) 2 else 0
        val mainStart = sideInfoAt + header.sideInfoBytes
        val mainLength = header.mainDataBytes
        val sideInfo: Mp3SideInfo
        val assembled: Int?
        try {
            if (header.hasCrc) MpegCrc.verify(bytes, header.sideInfoBytes * 8, options, offset)
            sideInfo = Mp3SideInfo.parse(bytes, sideInfoAt, header)
            assembled = reservoir.assemble(sideInfo.mainDataBegin, bytes, mainStart, mainLength, mainData)
        } finally {
            // Later frames may reach into this one's main data even when this one is damaged.
            reservoir.append(bytes, mainStart, mainLength)
        }
        if (assembled == null) {
            for (g in sideInfo.granules.indices) for (ch in 0 until channels) {
                synthesis.finishOverlap(ch, timeDomain[ch])
                synthesis.synthesise(timeDomain[ch], ch, output, outOffset = g * 576 * channels + ch, stride = channels)
            }
            return header.samplesPerFrame
        }

        val bits = BitReaderMsb(mainData, 0, assembled)
        // Validate the whole frame before advancing either channel's overlap
        // or filterbank. An empty granule may start exactly at the end of the
        // main data; only a granule which actually needs missing bits is bad.
        val requiredBits = sideInfo.granules.sumOf { granule -> granule.sumOf { it.part2And3Length } }
        if (requiredBits > bits.bitLength) {
            throw CorruptStreamException(
                "the MPEG frame needs $requiredBits main data bits but only ${bits.bitLength} are available",
                offset,
            )
        }
        val granuleCount = sideInfo.granules.size
        val samplesPerFrame = header.samplesPerFrame

        for (g in 0 until granuleCount) {
            for (ch in 0 until channels) {
                val granule = granules[ch]
                val info = sideInfo.granules[g][ch]
                val start = bits.bitPosition

                if (header.version == 1) {
                    granule.readScalefactorsVersion1(bits, info, sideInfo.scfsi[ch], g)
                } else {
                    // The right channel of an intensity stereo pair codes
                    // positions rather than loudnesses, and packs them
                    // differently.
                    val intensityRight = ch == 1 &&
                        header.channelMode == MpegFrameHeader.MODE_JOINT &&
                        header.modeExtension and 0x1 != 0
                    granule.readScalefactorsVersion2(bits, info, header, intensityRight)
                }

                val used = bits.bitPosition - start
                val left = (info.part2And3Length - used).coerceAtLeast(0)
                granule.readSpectrum(bits, info, header, left)
            }

            if (channels == 2) {
                synthesis.applyStereo(granules[0], granules[1], header, sideInfo.granules[g][0])
            }

            for (ch in 0 until channels) {
                val granule = granules[ch]
                val info = sideInfo.granules[g][ch]
                synthesis.reorder(granule, info, header)
                synthesis.reduceAlias(granule, info)
                synthesis.inverseTransform(granule, info, ch, timeDomain[ch])
                synthesis.synthesise(
                    timeDomain[ch],
                    ch,
                    output,
                    outOffset = g * 576 * channels + ch,
                    stride = channels,
                )
            }
        }
        return samplesPerFrame
    }

    override fun reset() {
        reservoir.clear()
        synthesis.reset()
    }

    /** The pool stays, because the damaged frame's own main data is in it. */
    override fun recover() = synthesis.reset()

    /** The pool ends with the missing frame's main data, which is not there, so nothing in it is where a frame says. */
    override fun gap() = reservoir.clear()
}

package io.github.yuroyami.kiteaudio.codec.internal.container

import io.github.yuroyami.kiteaudio.codec.internal.codec.SampleCodec
import io.github.yuroyami.kiteaudio.core.ChannelLayout

/** What WAV, RF64 and Wave64 share: the speaker mask and how the size of the audio is read. */
internal object WaveForm {

    /** The speakers Microsoft has given a bit. The rest are reserved, and the top one means any speaker. */
    private const val SPEAKER_BITS = 0x0003_FFFF

    /** What sox states as the size of the audio in a stream it cannot patch. */
    const val WAVE_PIPE_BYTES = 0x7FFF_F000L
    const val AIFF_PIPE_BYTES = 0x7F00_0000L

    /**
     * The layout of [channels] channels under a `dwChannelMask`.
     *
     * A mask of 0 states nothing. One that names more speakers than there are
     * channels, or fewer, is read as Microsoft documents it: extra bits are
     * ignored, and channels past the last bit have no known speaker.
     */
    fun layoutOf(mask: Int, channels: Int): ChannelLayout {
        if (mask == 0) return ChannelLayout.canonical(channels)
        val named = mask and SPEAKER_BITS
        return if (named == 0) ChannelLayout.unknown(channels) else ChannelLayout.fromWaveMask(named, channels)
    }

    /**
     * The bytes of [dataBytes] that hold blocks of [codec], when the rest is
     * only alignment that the writer counted in: fewer than [alignment] bytes,
     * at a payload end where the form or the file ends too.
     */
    fun withoutAlignment(dataBytes: Long, codec: SampleCodec, alignment: Int, atEnd: Boolean): Long {
        if (dataBytes < 0 || !atEnd) return dataBytes
        val rest = (dataBytes % codec.blockBytes).toInt()
        return if (rest in 1 until alignment && codec.framesInShortBlock(rest) == 0) dataBytes - rest else dataBytes
    }

    /** True when [dataBytes] is [placeholder] less what does not fill a block of [blockBytes]. */
    fun isPipeSize(dataBytes: Long, placeholder: Long, blockBytes: Int): Boolean =
        dataBytes == placeholder - placeholder % blockBytes
}

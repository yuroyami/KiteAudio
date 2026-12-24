package io.github.yuroyami.kiteaudio.codec.internal.mpeg

import io.github.yuroyami.kiteaudio.codec.DecodeOptions

/** Decodes the frames of one MPEG layer, one after another, for bare streams and for packets in a container. */
internal interface MpegFrameCodec {
    /**
     * Decodes one frame, whose [bytes] sit at [offset] of the file, into
     * [output] and returns the sample frames it made, which is always the
     * frame's whole length.
     */
    fun decode(bytes: ByteArray, header: MpegFrameHeader, output: FloatArray, offset: Long): Int

    /** Forgets everything carried between frames, before decoding from somewhere new. */
    fun reset()

    /** Settles the state a frame that failed to decode left half changed, so that the next one can be decoded. */
    fun recover()

    /** Says that at least one frame is missing in front of the next one. */
    fun gap()

    companion object {
        /**
         * Frames in front of a wanted one that restore the transform overlap
         * and the synthesis history. The bit reservoir comes on top, see
         * [MpegFrameHeader.reservoirReach].
         */
        const val SETTLING_FRAMES: Int = 2

        fun of(header: MpegFrameHeader, options: DecodeOptions): MpegFrameCodec =
            if (header.layer == 3) Mp3FrameDecoder(header.channels, options) else Layer12FrameDecoder(header.channels, header.layer, options)
    }
}

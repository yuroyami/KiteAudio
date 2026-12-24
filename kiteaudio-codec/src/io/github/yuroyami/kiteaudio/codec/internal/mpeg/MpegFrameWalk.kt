package io.github.yuroyami.kiteaudio.codec.internal.mpeg

import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader

/**
 * Steps through the frames of an MPEG stream that share [shape], from [from] up to [to].
 *
 * Counting the frames, playing them and finding one to seek to all go through
 * here, so the three cannot disagree about what is a frame. Between two frames
 * there may be an ID3v2 tag, which is skipped by its size, zero padding, or a
 * short run of junk. A frame found after any of these has to be confirmed by
 * the frames behind it, because a frame-shaped word in junk or in the payload
 * of a frame whose header was damaged is common.
 *
 * [begun] says that a frame of the stream ends at [from].
 */
internal class MpegFrameWalk(
    private val reader: SourceReader,
    private val shape: MpegFrameHeader,
    private val from: Long,
    private val to: Long,
    private var begun: Boolean,
) {
    private val bytes = ByteArray(4)

    /** Where the frame that [next] returned last starts. */
    var frameAt: Long = from
        private set

    /** Just past the frame that [next] returned last, which is [from] before the first one. */
    var frameEnd: Long = from
        private set

    /** Bytes in front of the last frame that belong to no frame and no tag. */
    var skipped: Long = 0L
        private set

    /** Why [next] returned null, or null when the stream is simply over. */
    var failure: AudioKodecException? = null
        private set

    /** The next whole frame's header, or null at the end of the stream or at damage it does not cross. */
    fun next(): MpegFrameHeader? {
        failure = null
        skipped = 0
        var at = frameEnd
        var junk = 0
        var resynchronising = false
        while (at <= to && to - at >= 4) {
            reader.seek(at)
            // A partial header cannot identify another audio frame.
            if (reader.readSome(bytes, 0, bytes.size) < bytes.size || MpegStream.isTrailingTag(reader, at, bytes)) return null
            val tagEnd = try {
                MpegStream.embeddedTagEnd(reader, at, bytes, to)
            } catch (truncated: TruncatedStreamException) {
                return fail(truncated)
            }
            if (tagEnd != null) {
                at = tagEnd
                resynchronising = true
                continue
            }
            if (bytes.all { it == 0.toByte() }) {
                if (shape.isFreeFormat && begun && !MpegStream.zeroPaddingToEnd(reader, at, to)) return fail(spacing(at))
                // Padding can be longer than the damaged gap below may be.
                at += bytes.size
                skipped += bytes.size
                resynchronising = true
                continue
            }
            val header = MpegFrameHeader.parse(bytes, 0, shape.freeFormatFrameBytes)
            if (header == null || !header.matches(shape) || resynchronising && !MpegStream.confirms(reader, at, header, to)) {
                if (shape.isFreeFormat && begun && !resynchronising) return fail(spacing(at))
                // One follower settles it. A last frame needs none where the stream leads to it, but among junk it does.
                if (header != null && !header.matches(shape) && MpegStream.confirms(reader, at, header, to, followers = 1, alone = !resynchronising)) {
                    return fail(CorruptStreamException("the MPEG stream changes from ${shape.shapeName} to ${header.shapeName}", at))
                }
                at++
                junk++
                skipped++
                resynchronising = true
                if (junk > RESYNC_BYTES) return fail(CorruptStreamException("no MPEG audio frame was found in $RESYNC_BYTES bytes", at))
                continue
            }
            val length = header.frameBytes
            if (length.toLong() > to - at || !MpegStream.framePayloadExists(reader, at, length)) {
                return fail(TruncatedStreamException("the final MPEG frame declares $length bytes but the stream ends early", at))
            }
            begun = true
            frameAt = at
            frameEnd = at + length
            return header
        }
        return null
    }

    private fun spacing(at: Long) = CorruptStreamException("a free-format MPEG frame changes its measured spacing", at)

    private fun fail(why: AudioKodecException): MpegFrameHeader? {
        failure = why
        return null
    }

    private companion object {
        /** The longest damaged gap that is crossed. */
        const val RESYNC_BYTES = 64 * 1024
    }
}

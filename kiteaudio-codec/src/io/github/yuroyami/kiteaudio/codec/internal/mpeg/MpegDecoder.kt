package io.github.yuroyami.kiteaudio.codec.internal.mpeg

import io.github.yuroyami.kiteaudio.codec.AudioDecoder
import io.github.yuroyami.kiteaudio.codec.AudioFrame
import io.github.yuroyami.kiteaudio.codec.AudioInfo
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.CorruptStreamException
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.TruncatedStreamException
import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.core.AudioFormat
import io.github.yuroyami.kiteaudio.core.ChannelLayout

/**
 * Decodes a bare MPEG audio stream of any layer.
 *
 * Reading frames and counting time are the same for the three layers, and
 * live here; what is inside a frame belongs to [MpegFrameCodec].
 *
 * Landing on a frame and decoding it gives the wrong samples: the synthesis
 * history is missing, and in Layer III so are the transform's overlap and the
 * main data that earlier frames hold. A seek therefore decodes enough frames
 * before its target to restore all of them, and throws their output away.
 *
 * Written from ISO/IEC 11172-3 and 13818-3.
 */
internal class MpegDecoder(
    private val reader: SourceReader,
    private val stream: MpegStream,
    override val info: AudioInfo,
    private val options: DecodeOptions,
) : AudioDecoder {

    private val shape = stream.first
    private val channels = shape.channels

    override val format: AudioFormat = AudioFormat(shape.sampleRate, ChannelLayout.canonical(channels))

    override val durationFrames: Long? = stream.durationFrames

    override var positionFrames: Long = 0L
        private set

    private val frames = MpegFrameCodec.of(shape, options)

    private val frameBytes = ByteArray(maxOf(MAX_FRAME_BYTES, shape.frameBytes + shape.paddingSlot).also {
        options.checkAllocation(it.toLong(), "buffering an MPEG frame")
    })
    private val output = FloatArray(shape.samplesPerFrame * channels)

    /** The frames from where playback is. */
    private var walk = walkFrom(stream.audioOffset)

    /** Which frame [walk] reads next, counted from the first one. */
    private var frameNumber: Long = 0L

    /**
     * Where every so many frames begins, filled in as frames are read.
     *
     * A constant bitrate file does not have constant frame lengths. When the
     * bitrate does not divide the sample rate the encoder pads about one frame
     * in three by a single byte, so multiplying a frame number by a length
     * drifts, and by a minute in it is out by hundreds of bytes. Frames have to
     * be counted, and this is what stops every seek counting them again.
     */
    private val index = ArrayList<Long>().apply { add(stream.audioOffset) }
    private val xingSeek = MpegXingSeek(reader, stream)

    /** Samples still to be dropped from the front of what comes out. */
    private var pendingTrim: Int = stream.startTrim

    /** True once the file, or the stated length, has run out. */
    private var finished = false

    /** Frames to decode and throw away before output is trusted again, after a seek. */
    private var priming = 0
    private var decodedAny = false
    private var closed = false

    override fun nextFrame(): AudioFrame? {
        checkOpen()
        while (true) {
            if (finished || durationFrames?.let { positionFrames >= it } == true) return finish()
            val header = readFrame() ?: return finish()
            val produced = try {
                frames.decode(frameBytes, header, output, walk.frameAt)
            } catch (failure: AudioKodecException) {
                if (failure !is CorruptStreamException && failure !is TruncatedStreamException || !options.tolerant) throw failure
                if (priming > 0) {
                    // Nobody hears this frame, and the wanted one may be sound.
                    frames.recover()
                    priming--
                    continue
                }
                if (!decodedAny) throw failure
                return finish()
            }
            if (priming > 0) {
                priming--
                continue
            }

            val first = minOf(pendingTrim, produced)
            pendingTrim -= first
            var count = produced - first
            // The stated length is the encoder's, and the last frame usually
            // runs past it. What is past it is padding, not audio.
            durationFrames?.let { if (it - positionFrames < count) count = (it - positionFrames).toInt() }
            if (count <= 0) continue

            val position = positionFrames
            positionFrames += count
            decodedAny = true
            val samples = count * channels
            val start = first * channels
            val emitted = when {
                start != 0 -> output.copyOfRange(start, start + samples)
                options.reuseBuffers -> output
                else -> output.copyOf(samples)
            }
            return AudioFrame(format, emitted, count, position)
        }
    }

    private fun finish(): AudioFrame? {
        finished = true
        return null
    }

    /** Reads the next frame's bytes into [frameBytes], or returns null at the end of what can be played. */
    private fun readFrame(): MpegFrameHeader? {
        val lenient = options.tolerant && decodedAny
        val header = walk.next() ?: run {
            walk.failure?.let { if (!lenient) throw it }
            return null
        }
        val at = walk.frameAt
        val length = header.frameBytes
        if (length < 4 || length > frameBytes.size) {
            throw CorruptStreamException("an MPEG frame declares an invalid $length-byte size", at)
        }
        reader.seek(at)
        val got = reader.readSome(frameBytes, 0, length)
        if (got < length) {
            if (!lenient) throw TruncatedStreamException("the final MPEG frame ends after $got of $length bytes", at)
            return null
        }
        // Fewer bytes than a frame's fixed fields are junk between two frames. More may have been a frame.
        if (walk.skipped >= 4 + shape.sideInfoBytes) frames.gap()
        remember(frameNumber, at)
        frameNumber++
        return header
    }

    override fun seek(frameIndex: Long): Long {
        checkOpen()
        require(frameIndex >= 0) { "frameIndex must not be negative, was $frameIndex" }
        val total = durationFrames
        val target = if (total != null && frameIndex > total) total else frameIndex

        // A caller counts from the first sample that survives trimming, and the
        // stream counts from the first sample a frame decodes to.
        val absolute = target + stream.startTrim
        val wanted = absolute / shape.samplesPerFrame
        val within = (absolute % shape.samplesPerFrame).toInt()

        val settled = (wanted - MpegFrameCodec.SETTLING_FRAMES).coerceAtLeast(0L)
        val earliest = (settled - shape.reservoirFrames).coerceAtLeast(0L)
        // Frames are found by counting from the nearest one already seen. A
        // landing inside the part of the stream already indexed costs a few
        // headers; one beyond it means walking the stream, which the caller
        // may have ruled out.
        if (!options.allowSlowSeek && earliest / INDEX_STRIDE >= index.size && !xingSeek.usable) {
            throw UnsupportedFeatureException(
                "seeking an MPEG stream past what has been indexed",
                "this stream has no seek table reaching frame $wanted, and slow seeking is off",
            )
        }

        var landing = earliest
        var landingOffset = frameOffsetOf(earliest)
        if (settled > earliest) {
            // How many frames fill the reservoir depends on how large they are.
            val ahead = walkFrom(landingOffset)
            val count = (settled - earliest).toInt()
            val offsets = LongArray(count)
            val mainData = IntArray(count)
            var found = 0
            while (found < count) {
                mainData[found] = (ahead.next() ?: break).mainDataBytes
                offsets[found++] = ahead.frameAt
            }
            var needed = shape.reservoirReach
            while (found > 0 && needed > 0) needed -= mainData[--found]
            if (found > 0) {
                landing += found
                landingOffset = offsets[found]
            }
        }

        frames.reset()
        walk = walkFrom(landingOffset)
        frameNumber = landing
        finished = false
        priming = (wanted - landing).toInt()
        pendingTrim = within
        positionFrames = target
        return target
    }

    private fun walkFrom(offset: Long) = MpegFrameWalk(reader, shape, offset, stream.audioEnd, begun = true)

    /** Records where a frame began, for every [INDEX_STRIDE]th one. */
    private fun remember(number: Long, offset: Long) {
        if (number % INDEX_STRIDE == 0L && (number / INDEX_STRIDE).toInt() == index.size) index.add(offset)
    }

    /**
     * Where to look for a frame, counted in whole frames from the first one:
     * just past the frame before it, or, when the stream does not reach that
     * far, past the last frame it does reach.
     *
     * Frames are counted rather than multiplied, because their lengths vary in
     * every file: a variable bitrate stream by design, and a constant one by a
     * byte whenever the encoder pads. The counting starts from the nearest
     * frame already seen, so a second seek into a part of the file that has
     * been played is nearly free.
     */
    private fun frameOffsetOf(target: Long): Long {
        if (target <= 0L) return stream.audioOffset
        val slot = ((target / INDEX_STRIDE).toInt()).coerceAtMost(index.size - 1)
        var counted = slot.toLong() * INDEX_STRIDE

        // A verified TOC suffix is cheaper for a distant target. Retain the
        // walked prefix for nearer targets and already indexed positions.
        val suffixDistance = minOf(stream.frameCount - target, xingSeek.cachedDistance(target) ?: Long.MAX_VALUE)
        if (xingSeek.usable && target - counted > suffixDistance) {
            xingSeek.find(target)?.let { return it.offset }
            if (!options.allowSlowSeek) {
                throw UnsupportedFeatureException("an unusable Xing seek table",
                    "the Xing hint could not be refined into a complete frame sequence")
            }
        }

        val frames = walkFrom(index[slot])
        while (counted < target && frames.next() != null) remember(counted++, frames.frameAt)
        return frames.frameEnd
    }

    override fun close() {
        if (closed) return
        closed = true
        reader.source.close()
    }

    private fun checkOpen() {
        check(!closed) { "this decoder is closed" }
    }

    private companion object {
        /** The largest a frame can be, which is Layer II at 384 kbps and 32 kHz. */
        const val MAX_FRAME_BYTES = 2048

        /** How often a frame's position is worth remembering. */
        const val INDEX_STRIDE = 32L
    }
}

package io.github.yuroyami.kiteaudio.codec.internal

import io.github.yuroyami.kiteaudio.codec.AudioCodec
import io.github.yuroyami.kiteaudio.codec.AudioContainer
import io.github.yuroyami.kiteaudio.codec.AudioInfo
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.internal.codec.SampleCodec
import io.github.yuroyami.kiteaudio.codec.internal.io.SourceReader
import io.github.yuroyami.kiteaudio.core.AudioFormat

/**
 * What a container parser found: where the audio is, how it is coded, and
 * everything a caller can learn without decoding.
 *
 * Probing and decoding share this, which is what keeps
 * [io.github.yuroyami.kiteaudio.codec.AudioKodec.probe] honest. Anything `probe`
 * reports came out of the same parse that `open` would run.
 */
internal class ParsedStream(
    val container: AudioContainer,
    val codec: AudioCodec,
    val sampleCodec: SampleCodec,
    val format: AudioFormat,
    /** First byte of the audio payload. */
    val dataOffset: Long,
    /** Length of the audio payload in bytes, or -1 when it runs to end of input. */
    val dataBytes: Long,
    /** Frames the container states, or null when it does not state one. */
    val declaredFrames: Long?,
    /** Stored bits per sample, or null for codings where the idea does not apply. */
    val bitDepth: Int?,
    /** Decoded frames at the start that are codec priming rather than audio. */
    val trimStartFrames: Long = 0L,
) {
    /** Bytes of audio that are there: what the container states, but no more than the source has. */
    private fun presentBytes(reader: SourceReader): Long {
        val size = reader.size
        if (size < 0) return dataBytes
        val left = (size - dataOffset).coerceAtLeast(0L)
        return if (dataBytes >= 0) minOf(dataBytes, left) else left
    }

    /** Frames that can be played, or null when the payload runs to an end nobody knows. */
    fun frameCount(reader: SourceReader): Long? {
        val bytes = presentBytes(reader)
        if (bytes < 0) return declaredFrames
        val coded = sampleCodec.framesIn(bytes) ?: return declaredFrames
        val held = (coded - trimStartFrames).coerceAtLeast(0L)
        return declaredFrames?.coerceIn(0L, held) ?: held
    }

    fun toInfo(reader: SourceReader): AudioInfo {
        val frames = frameCount(reader)
        val bytes = presentBytes(reader)
        val bitrate = if (frames != null && frames > 0 && bytes > 0) {
            val seconds = frames.toDouble() / format.sampleRate
            if (seconds > 0) {
                (bytes.toDouble() * 8.0 / seconds)
                    .coerceIn(0.0, Int.MAX_VALUE.toDouble())
                    .toInt()
            } else {
                null
            }
        } else {
            null
        }
        return AudioInfo(
            container = container,
            codec = codec,
            format = format,
            durationFrames = frames,
            bitDepth = bitDepth,
            bitrate = bitrate,
            // Every coding in this build has a fixed block size, so the rate
            // never varies. Formats where it does arrive with their codecs.
            isVariableBitrate = false,
            dataOffset = reader.absoluteOffset(dataOffset),
            dataSize = bytes,
        )
    }

    fun toDecoder(reader: SourceReader, options: DecodeOptions): BlockStreamDecoder {
        val info = toInfo(reader)
        return if (sampleCodec.storedBitDepth != null) {
            IntBlockStreamDecoder(
                reader = reader,
                codec = sampleCodec,
                format = format,
                info = info,
                dataOffset = dataOffset,
                dataBytes = dataBytes,
                declaredFrames = declaredFrames,
                trimStartFrames = trimStartFrames,
                options = options,
            )
        } else {
            BlockStreamDecoder(
                reader = reader,
                codec = sampleCodec,
                format = format,
                info = info,
                dataOffset = dataOffset,
                dataBytes = dataBytes,
                declaredFrames = declaredFrames,
                trimStartFrames = trimStartFrames,
                options = options,
            )
        }
    }
}

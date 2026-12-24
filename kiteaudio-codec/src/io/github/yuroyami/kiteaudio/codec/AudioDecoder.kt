package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat

/**
 * A decoder that hands back one block of PCM at a time.
 *
 * The model is pull, not push: call [nextFrame] until it returns null. Nothing
 * here is suspending, so the decoder works the same on a thread, inside a
 * coroutine, or on a platform that has neither. To read it as a `Flow`, wrap
 * it:
 *
 * ```kotlin
 * fun AudioDecoder.frames(): Flow<AudioFrame> = flow {
 *     use { while (true) emit(it.nextFrame() ?: break) }
 * }
 * ```
 *
 * A decoder holds the source open. Close it when you are done, or use
 * `use { }`.
 */
public interface AudioDecoder : AutoCloseable {

    /** Sample rate and channel layout of the audio this decoder produces. */
    public val format: AudioFormat

    /**
     * Length in frames, or null when the stream does not say and finding out
     * would mean decoding all of it.
     */
    public val durationFrames: Long?

    /**
     * Information about the opened stream. CAF ALAC durations include a check
     * of the final packet and can be shorter than [AudioKodec.probe] reports.
     */
    public val info: AudioInfo

    /** Position of the next frame [nextFrame] will return, counted in frames. */
    public val positionFrames: Long

    /**
     * Decodes the next block, or returns null at end of stream.
     *
     * The block size is the codec's own, so it varies between formats and can
     * vary within one file. Do not assume a fixed size.
     */
    @Throws(AudioKodecException::class)
    public fun nextFrame(): AudioFrame?

    /**
     * Moves to [frameIndex], counted in frames from the start of the stream.
     *
     * The seek is sample accurate. Internally AudioKodec seeks the container to
     * a point at or before the target and discards decoded samples up to it,
     * so the next [nextFrame] starts exactly at the frame you asked for.
     *
     * Returns the position used by the next read. When [durationFrames] is
     * known, a request past that duration is clamped to it. When the duration
     * is unknown, the requested position is retained without a separate scan
     * solely to measure the end; [nextFrame] returns null if that position is
     * past the available audio.
     *
     * Throws [IllegalArgumentException] for a negative target, before changing
     * playback state or reading the source.
     *
     * Throws [UnsupportedFeatureException] when the stream has no seek table
     * and [DecodeOptions.allowSlowSeek] is off.
     */
    @Throws(AudioKodecException::class, IllegalArgumentException::class)
    public fun seek(frameIndex: Long): Long

    /**
     * Releases the decoder and closes its source.
     *
     * A source that fails to close throws what it throws, and Swift cannot
     * catch that: the compiler allows no other exceptions here than
     * [AutoCloseable] declares, which is none.
     */
    override fun close()
}

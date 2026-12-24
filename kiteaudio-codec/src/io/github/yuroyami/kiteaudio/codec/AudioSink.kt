package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.PcmSource
import kotlin.jvm.JvmOverloads

/**
 * A sink for bytes an encoder or a tag writer produces.
 *
 * Encoders write forwards only, but some containers need to correct a length
 * field once the payload is known: RIFF stores the size of a chunk before its
 * contents, and an encoder does not know that size until it has finished.
 * [patchAt] exists for exactly that, and a sink that cannot seek backwards can
 * report so with [canPatch].
 *
 * When [canPatch] is false, encoding needs a [PcmSource.frameCount] known in
 * advance so every length can be written correctly the first time. An
 * in-memory or seekable file sink should return true.
 */
public interface AudioSink : AutoCloseable {

    /** True when [patchAt] may be called. */
    public val canPatch: Boolean

    /** Bytes written so far. */
    public val position: Long

    /** Appends [count] bytes from [bytes] starting at [offset]. */
    public fun write(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset)

    /**
     * Overwrites bytes already written, at absolute [position].
     *
     * Only valid when [canPatch] is true, and only for a region that has
     * already been written. It never extends the output.
     */
    public fun patchAt(position: Long, bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset)

    override fun close()
}

/**
 * An [AudioSink] that collects everything in memory.
 *
 * Call [toByteArray] once encoding is finished. The sink grows geometrically,
 * so writing a large file costs one copy per doubling. It holds up to about
 * 2 GiB, the most one array can.
 */
public class ByteArrayAudioSink @Throws(IllegalArgumentException::class) @JvmOverloads public constructor(initialCapacity: Int = 8 * 1024) : AudioSink {

    init {
        require(initialCapacity >= 0) {
            "initialCapacity must not be negative, was $initialCapacity"
        }
    }

    private var buffer = ByteArray(if (initialCapacity < 16) 16 else initialCapacity)
    private var length = 0

    override val canPatch: Boolean get() = true

    override val position: Long get() = length.toLong()

    override fun write(bytes: ByteArray, offset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count) {
            "offset=$offset count=$count is out of bounds for a ${bytes.size}-byte array"
        }
        if (count > MAX_ARRAY_BYTES - length) {
            throw IllegalStateException("a ByteArrayAudioSink cannot exceed $MAX_ARRAY_BYTES bytes")
        }
        ensure(length + count)
        bytes.copyInto(buffer, length, offset, offset + count)
        length += count
    }

    override fun patchAt(position: Long, bytes: ByteArray, offset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count) {
            "offset=$offset count=$count is out of bounds for a ${bytes.size}-byte array"
        }
        require(position >= 0 && position <= length.toLong() - count) {
            "patch at $position..${position + count} is outside the $length bytes written"
        }
        bytes.copyInto(buffer, position.toInt(), offset, offset + count)
    }

    /** The bytes written so far, as a fresh array. */
    public fun toByteArray(): ByteArray = buffer.copyOf(length)

    override fun close() {
        // Nothing to release.
    }

    private fun ensure(needed: Int) {
        if (needed > buffer.size) buffer = buffer.copyOf(grownArraySize(buffer.size, needed))
    }
}

/** The largest array every platform hands out. Some virtual machines refuse the last few sizes. */
internal const val MAX_ARRAY_BYTES: Int = Int.MAX_VALUE - 8

/**
 * The size for an array of [current] bytes that has to hold [needed]: twice as
 * much until that passes the largest array, and half as much again from there.
 */
internal fun grownArraySize(current: Int, needed: Int): Int {
    var next = maxOf(current, 1).toLong()
    while (next < needed) next = minOf(if (next * 2 <= MAX_ARRAY_BYTES) next * 2 else next + next / 2, MAX_ARRAY_BYTES.toLong())
    return next.toInt()
}

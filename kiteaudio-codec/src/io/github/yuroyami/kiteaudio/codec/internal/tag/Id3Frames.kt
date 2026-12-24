package io.github.yuroyami.kiteaudio.codec.internal.tag

import io.github.yuroyami.kiteaudio.codec.DecodeOptions

/**
 * One frame of an ID3v2 tag exactly as it was stored, shared by the raw
 * entries that were read from it.
 *
 * A text frame can hold several values and every one of them becomes a raw
 * entry. While all of those entries are still in a bundle, [bytes] is their
 * exact stored form, so an edit that leaves them alone writes them back byte
 * for byte instead of encoding their text again.
 *
 * The payload is a range of the tag body rather than a copy, so keeping it
 * costs one small object and not a second cover image.
 */
internal class Id3StoredFrame(
    val major: Int,
    /** The identifier as stored, which is not always four letters or digits. */
    private val id: ByteArray,
    val flags: Int,
    private val body: ByteArray,
    private val from: Int,
    private val to: Int,
) {
    /** How many raw entries this frame became. */
    var entryCount: Int = 0

    /** True when part of the frame could not be read, so its entries are not all of it. */
    var damaged: Boolean = false

    fun payload(): ByteArray = body.copyOfRange(from, to)

    /** The complete frame, with its header, for a tag of the same version. */
    fun bytes(): ByteArray = Id3v2Writer.storedFrame(id, body, from, to, major, flags)
}

/**
 * Decodes the strings of one frame.
 *
 * All strings of a frame share one byte order, and many writers put the mark
 * on the first only. The first mark found is therefore the answer for later
 * strings without one. A string that has its own mark follows that mark.
 */
internal class Id3FrameText(private val body: ByteArray, val encoding: Int, private val options: DecodeOptions) {
    private var bigEndian: Boolean? = null

    /** The string between [start] and [end], or null when it is malformed. */
    fun decode(start: Int, end: Int): String? {
        var length = end - start
        if (encoding == TagText.UTF8) return TagText.decodeUtf8OrNull(body, start, length, options)
        if (encoding == TagText.LATIN1) return TagText.decodeLatin1(body, start, length, options)
        if (length % 2 != 0) {
            // Text closed by half a terminator is complete without it.
            if (body[end - 1].toInt() != 0) return null
            length--
        }
        if (encoding == TagText.UTF16_BE) return TagText.decode(body, start, length, encoding, options)
        if (bigEndian == null && length >= 2) {
            val first = body[start].toInt() and 0xFF
            val second = body[start + 1].toInt() and 0xFF
            if (first == 0xFF && second == 0xFE) bigEndian = false
            if (first == 0xFE && second == 0xFF) bigEndian = true
        }
        return TagText.decodeUtf16(body, start, length, defaultBigEndian = bigEndian ?: true, options = options)
    }

    /** The string that starts at [start] and ends at its terminator or at [end]. */
    fun decodeTerminated(start: Int, end: Int): String? = decode(start, TagText.findTerminator(body, start, end, encoding))
}

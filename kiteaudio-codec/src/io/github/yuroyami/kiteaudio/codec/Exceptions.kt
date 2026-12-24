package io.github.yuroyami.kiteaudio.codec

import kotlin.jvm.JvmOverloads

/**
 * Base class for every failure AudioKodec reports.
 *
 * Malformed encoded input is reported through this hierarchy. Invalid API
 * arguments still use the standard argument/state exceptions, and failures
 * thrown by caller-supplied sources or sinks are not disguised as file
 * corruption.
 */
public open class AudioKodecException @JvmOverloads public constructor(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Reading from the [AudioSource] failed, which says nothing about its format.
 *
 * A disk or network error reported by a source with an [AudioKodecException]
 * reaches the caller as this type, with the original as its [cause]. No
 * operation takes it for a sign that the file is damaged or has no tags.
 * An exception of any other type a source throws is passed on as it is.
 */
public class AudioSourceException @JvmOverloads public constructor(
    message: String,
    cause: Throwable? = null,
) : AudioKodecException(message, cause)

/**
 * Rethrows a failure that does not describe the file: the source could not be
 * read, or a limit the caller set was reached. Best-effort readers call this
 * before they treat a failure as "there is nothing to read here".
 */
internal fun AudioKodecException.rethrowUnlessAboutTheFile() {
    if (this is AudioSourceException || this is AllocationGuardException) throw this
}

/**
 * The bytes were recognised, but AudioKodec has no decoder for that format.
 *
 * The message always names the format, so a caller can route the file to a
 * platform decoder instead of guessing. Sniffing is not decoding: AudioKodec
 * names more formats than it can read.
 */
public class UnsupportedFormatException(
    /** The format as named by the sniffer, or `null` when nothing matched. */
    public val format: AudioContainer?,
    message: String,
) : AudioKodecException(message)

/**
 * The format is supported, but this file uses a corner of it that is not
 * implemented.
 *
 * [feature] names the corner. AudioKodec throws this rather than returning
 * approximate audio: a partially decoded stream that sounds wrong is worse
 * than an error a caller can handle.
 */
public class UnsupportedFeatureException @JvmOverloads public constructor(
    public val feature: String,
    message: String = "Unsupported feature: $feature",
) : AudioKodecException(message)

/**
 * The stream violates its own format: a bad magic number, an impossible field
 * value, a chunk that overruns its parent, a checksum that does not match.
 *
 * [offset] is the byte position in the source where the problem was detected,
 * or -1 when the position is not meaningful.
 */
public class CorruptStreamException internal constructor(
    message: String,
    public val offset: Long,
    cause: Throwable?,
) : AudioKodecException(if (offset >= 0) "$message (at byte $offset)" else message, cause) {

    @JvmOverloads
    public constructor(message: String, offset: Long = -1L) : this(message, offset, null)

    /** The message without the position that the constructor appends. */
    internal val description: String
        get() = message.orEmpty().removeSuffix(" (at byte $offset)")

    /**
     * This failure at another [position], with this one as its cause.
     *
     * A codec knows a position inside one packet, and its container knows where
     * the packet lies in the file. [context], if any, goes before the text.
     */
    internal fun movedTo(position: Long, context: String = ""): CorruptStreamException =
        CorruptStreamException(context + description, position, this)
}

/**
 * The stream ended in the middle of something AudioKodec still needed.
 *
 * With [DecodeOptions.tolerant] set, a decoder emits every complete frame it
 * managed to read and only throws this when nothing at all could be decoded.
 */
public class TruncatedStreamException @JvmOverloads public constructor(
    message: String,
    public val offset: Long = -1L,
) : AudioKodecException(if (offset >= 0) "$message (at byte $offset)" else message)

/**
 * A header asked for more memory than [DecodeOptions.maxAllocationBytes]
 * allows.
 *
 * A 40-byte header can claim four billion channels at 768 kHz. This is the
 * guard that stops that claim from becoming an allocation, and it fires before
 * any buffer is created.
 */
public class AllocationGuardException(
    message: String,
    /** Bytes the stream asked for. */
    public val requested: Long,
    /** Bytes the current [DecodeOptions] allow. */
    public val limit: Long,
) : AudioKodecException("$message (asked for $requested bytes, limit is $limit)")

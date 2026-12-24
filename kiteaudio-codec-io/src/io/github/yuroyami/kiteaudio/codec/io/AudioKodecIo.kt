package io.github.yuroyami.kiteaudio.codec.io

import io.github.yuroyami.kiteaudio.codec.AudioSink
import io.github.yuroyami.kiteaudio.codec.AudioSource
import io.github.yuroyami.kiteaudio.codec.AudioKodecException
import io.github.yuroyami.kiteaudio.codec.asAudioSource
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.RawSink
import kotlinx.io.RawSource
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlin.jvm.JvmOverloads

/**
 * Bridges AudioKodec to kotlinx-io.
 *
 * [readAudioSource] buffers a sequential source or a whole file.
 * [openAudioSource] opens a seekable file handle and keeps reads bounded
 * regardless of file size. Writing goes through [AudioSink]: forwards only into
 * a [RawSink], and with a header that can be corrected into a [Path].
 */

/**
 * Reads the whole of [this] into memory and returns it as an [AudioSource].
 *
 * The entire file is held in memory, so [maxBytes] is there to stop an
 * unexpectedly large file from becoming an unexpectedly large allocation. The
 * source is closed once it has been read.
 */
@Throws(AudioKodecException::class, IOException::class, IllegalArgumentException::class)
@JvmOverloads
public fun RawSource.readAudioSource(maxBytes: Long = 512L * 1024 * 1024): AudioSource {
    require(maxBytes >= 0) { "maxBytes must not be negative, was $maxBytes" }
    val bytes = buffered().use { source ->
        val buffer = Buffer()
        var total = 0L
        while (true) {
            val read = source.readAtMostTo(buffer, 64 * 1024)
            if (read < 0L) break
            if (read == 0L) {
                throw AudioKodecException(
                    "the source returned zero bytes for a non-empty read request",
                )
            }
            if (read > maxBytes - total) {
                throw AudioKodecException(
                    "this source holds more than $maxBytes bytes. Raise maxBytes, or " +
                        "use Path.openAudioSource for file input without whole-file buffering.",
                )
            }
            if (read > Int.MAX_VALUE.toLong() - total) {
                throw AudioKodecException(
                    "this source is too large to hold in one Kotlin ByteArray. " +
                        "Use Path.openAudioSource for seekable file input instead.",
                )
            }
            total += read
        }
        buffer.readByteArray()
    }
    return bytes.asAudioSource()
}

/**
 * Reads the file at [this] into memory and returns it as an [AudioSource].
 *
 * The default ceiling is 512 MiB. Use [openAudioSource] for a seekable file
 * handle whose memory use is independent of file size.
 */
@Throws(AudioKodecException::class, IOException::class, IllegalArgumentException::class)
@JvmOverloads
public fun Path.readAudioSource(maxBytes: Long = 512L * 1024 * 1024): AudioSource =
    SystemFileSystem.source(this).readAudioSource(maxBytes)

/**
 * Writes an encoder's output into [this].
 *
 * The returned sink cannot be patched, because a kotlinx-io sink only moves
 * forwards. Encoding to it therefore needs a
 * [io.github.yuroyami.kiteaudio.core.PcmSource] whose frame count is known in
 * advance, so that the header can be written correctly the first time, and
 * ALAC cannot be written at all. A file written through [Path.asAudioSink]
 * has neither limit. Closing the returned sink closes [this].
 */
public fun RawSink.asAudioSink(): AudioSink = RawSinkAudioSink(this)

/**
 * Writes an encoder's output to the file at [this].
 *
 * The first valid, non-empty write opens the file and replaces its contents.
 * Creating or closing an unused sink leaves the file untouched.
 *
 * A regular file can be patched, so every
 * [io.github.yuroyami.kiteaudio.codec.EncodeTarget] works, with or without a
 * known frame count, and gives the bytes it gives in memory. Patching opens a
 * second handle to the same path, so do not rename the file before the sink is
 * closed. Anything else a path can name, such as a pipe, only moves forwards
 * and has [AudioSink.canPatch] false. Failures
 * after writing begins may leave partial output; use [writeAudioAtomically]
 * when an existing file must survive a failed encode.
 */
public fun Path.asAudioSink(): AudioSink = RawSinkAudioSink(null, this)

/** Like [asAudioSink], but creates or empties the file at once. */
internal fun Path.openAudioSink(): AudioSink = RawSinkAudioSink(SystemFileSystem.sink(this), this)

private class RawSinkAudioSink(
    private var sink: RawSink?,
    /** The file behind [sink], which can be opened again to go back, or null for a sink that is not a file. */
    private val path: Path? = null,
) : AudioSink {

    private val buffer = Buffer()
    private var written = 0L
    private var closed = false

    private var patches: FilePatchHandle? = null

    override val canPatch: Boolean by lazy(LazyThreadSafetyMode.NONE) {
        path != null && try {
            SystemFileSystem.metadataOrNull(path)?.isRegularFile != false
        } catch (_: Throwable) {
            // No file system, or no access to this path. The first write names the reason.
            true
        }
    }

    override val position: Long get() = written

    override fun write(bytes: ByteArray, offset: Int, count: Int) {
        check(!closed) { "this sink is closed" }
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count) {
            "offset=$offset count=$count is out of bounds for a ${bytes.size}-byte array"
        }
        check(count.toLong() <= Long.MAX_VALUE - written) {
            "the sink position would overflow 64 bits"
        }
        if (count == 0) return
        val destination = sink ?: SystemFileSystem.sink(checkNotNull(path)).also { sink = it }
        buffer.write(bytes, offset, offset + count)
        written += count
        if (buffer.size >= 64 * 1024) destination.write(buffer, buffer.size)
    }

    override fun patchAt(position: Long, bytes: ByteArray, offset: Int, count: Int) {
        check(!closed) { "this sink is closed" }
        if (path == null || !canPatch) {
            throw UnsupportedOperationException("this sink only moves forwards, so it cannot be patched")
        }
        require(offset >= 0 && count >= 0 && offset <= bytes.size - count) {
            "offset=$offset count=$count is out of bounds for a ${bytes.size}-byte array"
        }
        require(position >= 0 && position <= written - count) {
            "patch at $position..${position + count} is outside the $written bytes written"
        }
        if (count == 0) return
        // The bytes to correct may not have reached the file yet.
        sink?.let {
            if (buffer.size > 0) it.write(buffer, buffer.size)
            it.flush()
        }
        val handle = patches ?: openFilePatchHandle(path).also { patches = it }
        var done = 0
        while (done < count) {
            val wrote = handle.writeAt(position + done, bytes, offset + done, minOf(count - done, 64 * 1024))
            if (wrote <= 0) throw IOException("patching the audio file at byte ${position + done} failed: $path")
            done += wrote
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        val destination = sink ?: return
        destination.use {
            patches.use {
                if (buffer.size > 0) destination.write(buffer, buffer.size)
                destination.flush()
            }
        }
    }
}

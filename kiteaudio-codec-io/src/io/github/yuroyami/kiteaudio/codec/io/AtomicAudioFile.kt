package io.github.yuroyami.kiteaudio.codec.io

import io.github.yuroyami.kiteaudio.codec.AudioKodec
import io.github.yuroyami.kiteaudio.codec.AudioSink
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.EncodeTarget
import io.github.yuroyami.kiteaudio.codec.IntPcmSource
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagWriteOptions
import io.github.yuroyami.kiteaudio.core.PcmSource
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.jvm.JvmOverloads
import kotlin.random.Random

/**
 * Writes [block]'s audio output into a temporary file, closes it, and replaces
 * the file at [this] only when the write and close both succeed.
 *
 * The destination's parent directory must exist. A staging directory is
 * reserved beside it, so the replacement stays on the same filesystem and
 * cannot overwrite an existing temporary file. The sink can be patched, so
 * every [io.github.yuroyami.kiteaudio.codec.EncodeTarget] works, with or
 * without a known frame count. [block] may also write tags.
 *
 * Replacement uses kotlinx-io's `FileSystem.atomicMove`, without a copy and
 * delete fallback. Atomicity follows the platform filesystem's guarantees;
 * WASI cannot verify whether the underlying filesystem supports atomic moves.
 * A write, close or replacement failure preserves the previous destination.
 * Cleanup errors are suppressed onto that failure. If cleanup fails after a
 * successful replacement, it is reported without reverting the new file.
 */
@Throws(Exception::class)
public fun Path.writeAudioAtomically(block: (AudioSink) -> Unit) {
    val directory = parent ?: Path(".")
    if (SystemFileSystem.metadataOrNull(directory)?.isDirectory != true) {
        throw IOException("the destination's parent directory does not exist: $directory")
    }
    val unique = Random.nextLong().toULong().toString(16) + "-" + Random.nextLong().toULong().toString(16)
    val staging = Path(directory, ".kiteaudio-codec-$unique")
    // Exclusive directory creation reserves this name before a file is opened.
    SystemFileSystem.createDirectories(staging, mustCreate = true)
    val temporary = Path(staging, "audio")
    var failure: Throwable? = null
    try {
        temporary.openAudioSink().use(block)
        SystemFileSystem.atomicMove(temporary, this)
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        var cleanupFailure = failure
        for (path in listOf(temporary, staging)) {
            try {
                SystemFileSystem.delete(path, mustExist = false)
            } catch (error: Throwable) {
                if (cleanupFailure == null) cleanupFailure = error
                else cleanupFailure.addSuppressed(error)
            }
        }
        if (failure == null && cleanupFailure != null) {
            throw IOException("the audio file was replaced, but staging cleanup failed", cleanupFailure)
        }
    }
}

/**
 * Encodes [pcm] into the file at [this] through [writeAudioAtomically], as
 * [AudioKodec.encode] does into a sink.
 *
 * Everything that can fail happens inside this call, also the write of the
 * last bytes when the file is closed. That is the way to write a file from
 * Swift, where neither a closure nor `close` can pass an error on.
 */
@Throws(Exception::class)
@JvmOverloads
public fun Path.encodeAudioAtomically(pcm: PcmSource, target: EncodeTarget, tags: TagBundle? = null) {
    writeAudioAtomically { sink -> AudioKodec.encode(pcm, target, sink, tags) }
}

/** Encodes exact signed integer [pcm] into the file at [this], and otherwise works as the overload for [PcmSource]. */
@Throws(Exception::class)
@JvmOverloads
public fun Path.encodeAudioAtomically(pcm: IntPcmSource, target: EncodeTarget, tags: TagBundle? = null) {
    writeAudioAtomically { sink -> AudioKodec.encode(pcm, target, sink, tags) }
}

/**
 * Replaces the tags of the file at [this] through [writeAudioAtomically], as
 * [AudioKodec.writeTags] does into a sink. The audio is copied byte for byte.
 *
 * It needs [openAudioSource], and so does not work in a browser.
 */
@Throws(Exception::class)
@JvmOverloads
public fun Path.writeTagsAtomically(
    tags: TagBundle,
    options: TagWriteOptions = TagWriteOptions.DEFAULT,
    decodeOptions: DecodeOptions = DecodeOptions.DEFAULT,
) {
    writeAudioAtomically { sink ->
        openAudioSource().use { source -> AudioKodec.writeTags(source, tags, sink, options, decodeOptions) }
    }
}

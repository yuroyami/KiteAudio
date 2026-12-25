package io.github.yuroyami.kiteaudio.codec

import kotlin.test.assertTrue

/** A source that counts the bytes it hands out, to hold a reader to a cost in line with the file's size. */
internal class MeteredSource(bytes: ByteArray, knownSize: Boolean = true) : AudioSource {
    private val delegate = bytes.asAudioSource()
    override val size: Long = if (knownSize) bytes.size.toLong() else -1L
    var transferred = 0L
        private set

    override fun readAt(position: Long, into: ByteArray, offset: Int, count: Int): Int =
        delegate.readAt(position, into, offset, count).also { if (it > 0) transferred += it }

    override fun close() = Unit
}

/** Pieces of hand-built hostile files. */
internal object HostileFileTools {
    val MODES = listOf(DecodeOptions.DEFAULT, DecodeOptions(tolerant = true))

    /** [value] in [count] bytes, lowest first. */
    fun le(value: Long, count: Int) = ByteArray(count) { (value shr (8 * it)).toByte() }

    /** [value] in [count] bytes, highest first. */
    fun be(value: Long, count: Int) = le(value, count).reversedArray()

    fun crc32(bytes: ByteArray): Int {
        var crc = -1
        for (byte in bytes) {
            crc = crc xor (byte.toInt() and 0xFF)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1 }
        }
        return crc.inv()
    }

    /** Runs [block], which may fail only as the library fails. Returns that failure, or null. */
    fun failureOf(what: String, block: () -> Unit): AudioKodecException? = try {
        block()
        null
    } catch (failure: AudioKodecException) {
        failure
    } catch (e: Throwable) {
        throw AssertionError("$what threw ${e::class.simpleName}: ${e.message}", e)
    }

    /** Fails when reading a file of [size] bytes took more than [times] its size. */
    fun assertReadAtMost(times: Double, size: Int, source: MeteredSource, what: String) {
        assertTrue(source.transferred <= times * size, "$what read ${source.transferred} bytes of a $size-byte file")
    }
}

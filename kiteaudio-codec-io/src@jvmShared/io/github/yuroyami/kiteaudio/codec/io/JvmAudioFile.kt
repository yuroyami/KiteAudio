package io.github.yuroyami.kiteaudio.codec.io

import java.io.File
import java.io.RandomAccessFile
import kotlinx.io.IOException
import kotlinx.io.files.Path

internal actual fun openFileReadHandle(path: Path): FileReadHandle {
    val file = File(path.toString())
    if (!file.isFile) throw IOException("not a regular audio file: $path")
    val handle = RandomAccessFile(file, "r")
    return try {
        val length = handle.length()
        object : FileReadHandle {
            override val size: Long = length
            override fun readAt(position: Long, into: ByteArray, offset: Int, count: Int): Int {
                handle.seek(position)
                return handle.read(into, offset, count)
            }
            override fun close() { handle.close() }
        }
    } catch (failure: Throwable) {
        try { handle.close() } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
        throw failure
    }
}

internal actual fun openFilePatchHandle(path: Path): FilePatchHandle {
    val file = File(path.toString())
    // The mode "rw" would create a file that is not there.
    if (!file.isFile) throw IOException("not a regular audio file: $path")
    val handle = RandomAccessFile(file, "rw")
    return object : FilePatchHandle {
        override fun writeAt(position: Long, bytes: ByteArray, offset: Int, count: Int): Int {
            handle.seek(position)
            handle.write(bytes, offset, count)
            return count
        }
        override fun close() { handle.close() }
    }
}

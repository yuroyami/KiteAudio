// UnsafeNumber: the size_t and ssize_t of pread64 are 32 bits wide on two Android ABIs and 64 on the other two.
@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlinx.cinterop.UnsafeNumber::class)

package io.github.yuroyami.kiteaudio.codec.io

import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import platform.posix.EINTR
import platform.posix.O_CLOEXEC
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.close
import platform.posix.errno
import platform.posix.fstat64
import platform.posix.open64
import platform.posix.pread64
import platform.posix.pwrite64
import platform.posix.stat64

internal actual fun openNativeReadOnly(path: String): Int = open64(path, O_RDONLY or O_NONBLOCK or O_CLOEXEC)
internal actual fun nativeFileSize(descriptor: Int): Long = memScoped {
    val metadata = alloc<stat64>()
    if (fstat64(descriptor, metadata.ptr) != 0 || metadata.st_mode.toInt() and S_IFMT != S_IFREG) -1L
    else metadata.st_size.toLong()
}
internal actual fun closeNativeFile(descriptor: Int): Int = close(descriptor)
internal actual fun readNativeFile(descriptor: Int, position: Long, into: ByteArray, offset: Int, count: Int): Int =
    into.usePinned { pinned ->
        var got: Long
        do { got = pread64(descriptor, pinned.addressOf(offset), count.convert(), position).convert() } while (got < 0 && errno == EINTR)
        got.toInt()
    }

internal actual fun openNativeWriteOnly(path: String): Int = open64(path, O_WRONLY or O_NONBLOCK or O_CLOEXEC)
internal actual fun writeNativeFile(descriptor: Int, position: Long, bytes: ByteArray, offset: Int, count: Int): Int =
    bytes.usePinned { pinned ->
        var wrote: Long
        do { wrote = pwrite64(descriptor, pinned.addressOf(offset), count.convert(), position).convert() } while (wrote < 0 && errno == EINTR)
        wrote.toInt()
    }

@file:OptIn(ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteaudio.codec.io

import io.github.yuroyami.kiteaudio.codec.UnsupportedFeatureException
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny

@JsFun("() => typeof process !== 'undefined' && typeof process.getBuiltinModule === 'function' ? process.getBuiltinModule('fs') : null")
private external fun nodeFileSystem(): JsAny?
@JsFun("(fs, path) => fs.openSync(path, fs.constants.O_RDONLY | fs.constants.O_NONBLOCK)")
private external fun nodeOpen(fs: JsAny, path: String): Int
@JsFun("(fs, fd) => fs.fstatSync(fd).isFile()")
private external fun nodeIsFile(fs: JsAny, fd: Int): Boolean
@JsFun("(fs, fd) => fs.fstatSync(fd, { bigint: true }).size.toString()")
private external fun nodeSize(fs: JsAny, fd: Int): String
@JsFun("(fs, fd) => { fs.closeSync(fd); }")
private external fun nodeClose(fs: JsAny, fd: Int)
@JsFun("(fs, fd, position, count) => { const bytes = new Uint8Array(count); const n = fs.readSync(fd, bytes, 0, count, BigInt(position)); let text = ''; for (let i = 0; i < n; i += 4096) text += String.fromCharCode(...bytes.subarray(i, Math.min(i + 4096, n))); return text; }")
private external fun nodeRead(fs: JsAny, fd: Int, position: String, count: Int): String

internal actual fun openFileReadHandle(path: Path): FileReadHandle {
    val fs = nodeFileSystem() ?: throw UnsupportedFeatureException(
        "seekable files in this WebAssembly JavaScript host", "use Node.js 20.16 or later, or buffer browser input with readAudioSource")
    val descriptor = try {
        nodeOpen(fs, path.toString())
    } catch (failure: Throwable) {
        throw IOException("could not open the audio file: $path", failure)
    }
    return try {
        if (!nodeIsFile(fs, descriptor)) throw IOException("not a regular audio file: $path")
        val length = nodeSize(fs, descriptor).toLongOrNull() ?: -1L
        object : FileReadHandle {
            override val size: Long = length
            override fun readAt(position: Long, into: ByteArray, offset: Int, count: Int): Int {
                val data = nodeRead(fs, descriptor, position.toString(), count)
                for (index in data.indices) into[offset + index] = data[index].code.toByte()
                return data.length
            }
            override fun close() { nodeClose(fs, descriptor) }
        }
    } catch (failure: Throwable) {
        try { nodeClose(fs, descriptor) } catch (closeFailure: Throwable) { failure.addSuppressed(closeFailure) }
        throw IOException("could not inspect the audio file: $path", failure)
    }
}

@JsFun("(fs, path) => fs.openSync(path, fs.constants.O_WRONLY)")
private external fun nodeOpenForWriting(fs: JsAny, path: String): Int
@JsFun("(fs, fd, position, text) => { const bytes = new Uint8Array(text.length); for (let i = 0; i < bytes.length; i++) bytes[i] = text.charCodeAt(i); return fs.writeSync(fd, bytes, 0, bytes.length, position); }")
private external fun nodeWrite(fs: JsAny, fd: Int, position: Double, text: String): Int

internal actual fun openFilePatchHandle(path: Path): FilePatchHandle {
    val fs = nodeFileSystem() ?: throw UnsupportedFeatureException(
        "patching files in this WebAssembly JavaScript host", "use Node.js 20.16 or later, or encode to a byte array")
    val descriptor = try {
        nodeOpenForWriting(fs, path.toString())
    } catch (failure: Throwable) {
        throw IOException("could not open the audio file for patching: $path", failure)
    }
    return object : FilePatchHandle {
        override fun writeAt(position: Long, bytes: ByteArray, offset: Int, count: Int): Int {
            val text = CharArray(count) { (bytes[offset + it].toInt() and 0xFF).toChar() }.concatToString()
            return nodeWrite(fs, descriptor, position.toDouble(), text)
        }
        override fun close() { nodeClose(fs, descriptor) }
    }
}

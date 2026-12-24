package io.github.yuroyami.kiteaudio.codec

import io.github.yuroyami.kiteaudio.core.AudioFormat

/** Builds the bytes of tags by hand, so a test does not rely on the writer it checks. */
internal object TagBytes {
    /** Four MPEG-1 Layer III frames at 128 kbit/s and 44.1 kHz. */
    val mp3Audio: ByteArray = (0 until 4).fold(ByteArray(0)) { out, _ -> out + byteArrayOf(-1, -5, -112, 0) + ByteArray(413) }

    fun latin1(text: String): ByteArray = ByteArray(text.length) { text[it].code.toByte() }

    fun utf16(text: String, bigEndian: Boolean = false): ByteArray = ByteArray(text.length * 2) {
        val code = text[it / 2].code
        (if ((it % 2 == 0) == bigEndian) code ushr 8 else code).toByte()
    }

    fun mark(bigEndian: Boolean = false): ByteArray = if (bigEndian) byteArrayOf(-2, -1) else byteArrayOf(-1, -2)

    fun be32(value: Int): ByteArray = ByteArray(4) { (value ushr (8 * (3 - it))).toByte() }

    fun le32(value: Int): ByteArray = ByteArray(4) { (value ushr (8 * it)).toByte() }

    fun syncsafe(value: Int): ByteArray = ByteArray(4) { ((value ushr (7 * (3 - it))) and 127).toByte() }

    /** One v2.3 or v2.4 frame. Its size is syncsafe unless [plain] asks for 32 bits. */
    fun frame(id: String, body: ByteArray, plain: Boolean = false, flags: Int = 0): ByteArray =
        latin1(id) + (if (plain) be32(body.size) else syncsafe(body.size)) +
            byteArrayOf((flags ushr 8).toByte(), flags.toByte()) + body

    fun frame22(id: String, body: ByteArray): ByteArray = latin1(id) + be32(body.size).copyOfRange(1, 4) + body

    /** A frame with the size field [major] defines. */
    fun frameFor(major: Int, id: String, body: ByteArray, flags: Int = 0): ByteArray = frame(id, body, plain = major == 3, flags = flags)

    fun text(value: String, encoding: Int = 0): ByteArray =
        byteArrayOf(encoding.toByte()) + if (encoding == 3) value.encodeToByteArray() else latin1(value)

    fun id3(major: Int, vararg frames: ByteArray, flags: Int = 0): ByteArray {
        val body = frames.fold(ByteArray(0)) { out, frame -> out + frame }
        return latin1("ID3") + byteArrayOf(major.toByte(), 0, flags.toByte()) + syncsafe(body.size) + body
    }

    class Frame(val id: String, val flags: Int, val body: ByteArray)

    /** The frames of the tag at [at], read without the production parser. */
    fun frames(file: ByteArray, at: Int = 0): List<Frame> {
        val major = file[at + 3].toInt()
        val end = at + 10 + size(file, at + 6, 7)
        val out = ArrayList<Frame>()
        var position = at + 10
        while (position + 10 <= end && file[position].toInt() != 0) {
            val size = size(file, position + 4, if (major == 4) 7 else 8)
            val flags = ((file[position + 8].toInt() and 255) shl 8) or (file[position + 9].toInt() and 255)
            out += Frame(
                CharArray(4) { (file[position + it].toInt() and 255).toChar() }.concatToString(),
                flags, file.copyOfRange(position + 10, position + 10 + size),
            )
            position += 10 + size
        }
        return out
    }

    private fun size(bytes: ByteArray, at: Int, bits: Int): Int =
        (0..3).fold(0) { value, index -> (value shl bits) or (bytes[at + index].toInt() and 255) }

    fun comments(vararg items: String): ByteArray = commentBytes(items.map { it.encodeToByteArray() })

    fun commentBytes(items: List<ByteArray>, vendor: String = "v"): ByteArray =
        items.fold(le32(vendor.length) + latin1(vendor) + le32(items.size)) { out, item -> out + le32(item.size) + item }

    /** A FLAC file with more metadata blocks behind its stream information. */
    fun flac(vararg blocks: Pair<Int, ByteArray>): ByteArray {
        val file = AudioKodec.encode(FloatArray(4608), AudioFormat(44100, 1), EncodeTarget.flac(16))
        val added = blocks.fold(ByteArray(0)) { out, (type, body) ->
            out + byteArrayOf(type.toByte()) + be32(body.size).copyOfRange(1, 4) + body
        }
        return file.copyOf(42) + added + file.copyOfRange(42, file.size)
    }

    class Block(val type: Int, val body: ByteArray)

    /** The metadata blocks of a FLAC file, and the offset of its audio. */
    fun flacBlocks(file: ByteArray): Pair<List<Block>, Int> {
        val out = ArrayList<Block>()
        var at = 4
        while (true) {
            val size = size(byteArrayOf(0) + file.copyOfRange(at + 1, at + 4), 0, 8)
            out += Block(file[at].toInt() and 127, file.copyOfRange(at + 4, at + 4 + size))
            val last = file[at] < 0
            at += 4 + size
            if (last) return out to at
        }
    }

    /** The comments of a comment body, each as its stored bytes. */
    fun commentsOf(body: ByteArray): List<ByteArray> {
        fun u32(at: Int) = (3 downTo 0).fold(0) { value, index -> (value shl 8) or (body[at + index].toInt() and 255) }
        var at = 4 + u32(0)
        val count = u32(at)
        at += 4
        return List(count) {
            val size = u32(at)
            at += 4 + size
            body.copyOfRange(at - size, at)
        }
    }

    fun chunk(id: String, body: ByteArray, bigEndian: Boolean = false): ByteArray =
        latin1(id) + (if (bigEndian) be32(body.size) else le32(body.size)) + body + ByteArray(body.size % 2)

    /** Adds chunks at the end of a RIFF or AIFF file and corrects its size. */
    fun withChunks(file: ByteArray, vararg chunks: ByteArray): ByteArray {
        val big = file[0].toInt() == 'F'.code
        val out = chunks.fold(file) { all, chunk -> all + chunk }
        (if (big) be32(out.size - 8) else le32(out.size - 8)).copyInto(out, 4)
        return out
    }
}

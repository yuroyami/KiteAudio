package io.github.yuroyami.kiteaudio.midi.internal

/** The largest value a variable-length quantity can hold: four bytes of seven bits each. */
internal const val MAX_VAR_LEN: Int = 0x0FFFFFFF

/** A growing big-endian byte writer over one array. */
internal class ByteSink(capacity: Int) {

    private var bytes = ByteArray(maxOf(capacity, 16))

    /** How many bytes were written so far. */
    var size: Int = 0
        private set

    private fun reserve(count: Int) {
        val needed = size + count
        if (needed < 0) throw IllegalArgumentException("the output does not fit in one array")
        if (needed <= bytes.size) return
        val doubled = if (bytes.size > Int.MAX_VALUE / 2) Int.MAX_VALUE - 8 else bytes.size * 2
        bytes = bytes.copyOf(maxOf(doubled, needed))
    }

    fun writeByte(value: Int) {
        reserve(1)
        bytes[size++] = value.toByte()
    }

    fun writeBytes(value: ByteArray) {
        reserve(value.size)
        value.copyInto(bytes, size)
        size += value.size
    }

    fun writeAscii(text: String) {
        for (c in text) writeByte(c.code)
    }

    fun writeUShortBe(value: Int) {
        writeByte(value shr 8)
        writeByte(value)
    }

    fun writeUIntBe(value: Int) {
        writeUShortBe(value shr 16)
        writeUShortBe(value)
    }

    /** Overwrites the four bytes at [position] with [value], for a length known only afterwards. */
    fun setUIntBe(position: Int, value: Int) {
        for (index in 0 until 4) bytes[position + index] = (value shr (24 - 8 * index)).toByte()
    }

    /**
     * Appends [value] as a variable-length quantity: seven bits per byte, most significant first,
     * with the top bit set on every byte except the last.
     */
    fun writeVarLen(value: Int) {
        require(value >= 0) { "a variable-length quantity cannot be negative, got $value" }
        require(value <= MAX_VAR_LEN) { "a variable-length quantity tops out at $MAX_VAR_LEN, got $value" }
        for (shift in 21 downTo 7 step 7) {
            if (value ushr shift != 0) writeByte((value ushr shift) or 0x80)
        }
        writeByte(value and 0x7F)
    }

    fun toByteArray(): ByteArray = if (size == bytes.size) bytes else bytes.copyOf(size)
}

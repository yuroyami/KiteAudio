package io.github.yuroyami.kiteaudio.codec.internal

import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.MAX_ARRAY_BYTES

/**
 * Collects the packets of a file whose packets are found by walking it.
 *
 * Their number is only known at the end, so every growth of the table is
 * checked against [DecodeOptions.maxAllocationBytes]. [what] names the work in
 * the error.
 */
internal class PacketTable(private val options: DecodeOptions, private val what: String) {
    private var offsets = LongArray(FIRST_CAPACITY)
    private var sizes = IntArray(FIRST_CAPACITY)
    private var starts = LongArray(FIRST_CAPACITY + 1)

    var count = 0
        private set

    /** Frames that the packets so far decode to. */
    val totalFrames: Long get() = starts[count]

    /** Where the first packet starts. The table must not be empty. */
    val firstOffset: Long get() = offsets[0]

    /** Where the last packet ends. The table must not be empty. */
    val endOffset: Long get() = offsets[count - 1] + sizes[count - 1]

    fun add(offset: Long, size: Int, frames: Long) {
        if (count == sizes.size) grow()
        offsets[count] = offset
        sizes[count] = size
        starts[count + 1] = starts[count] + frames
        count++
    }

    private fun grow() {
        val most = minOf(options.maxAllocationBytes / PACKET_BYTES, MAX_ARRAY_BYTES.toLong())
        val capacity = minOf(count * 2L, most).toInt()
        if (capacity <= count) options.checkAllocation((count + 1L) * PACKET_BYTES, what)
        val room = maxOf(capacity, count + 1)
        offsets = offsets.copyOf(room)
        sizes = sizes.copyOf(room)
        starts = starts.copyOf(room + 1)
    }

    fun toIndex(): PacketIndex = PacketIndex(offsets.copyOf(count), sizes.copyOf(count), starts.copyOf(count + 1))

    private companion object {
        const val FIRST_CAPACITY = 256

        /** An offset, a size and a start. */
        const val PACKET_BYTES = 20L
    }
}

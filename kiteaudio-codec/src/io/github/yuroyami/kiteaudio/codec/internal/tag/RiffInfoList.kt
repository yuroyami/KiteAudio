package io.github.yuroyami.kiteaudio.codec.internal.tag

/**
 * Finds the entries of a RIFF `INFO` list.
 *
 * Old writers forget the pad byte behind an odd entry or state a size that is
 * a little too large, and either mistake would hide everything that follows.
 * Both leave the next header in a place where it can be recognized.
 */
internal object RiffInfoList {

    /** One entry, whose value lies at `[from, to)` of the list. */
    class Span(val key: String, val from: Int, val to: Int)

    /** The entries of [list], which starts behind the `INFO` word. */
    fun entriesOf(list: ByteArray): List<Span> {
        val spans = ArrayList<Span>()
        var position = 0
        while (list.size - position >= HEADER) {
            if (!isKey(list, position)) break
            val key = CharArray(4) { (list[position + it].toInt() and 0xFF).toChar() }.concatToString()
            val from = position + HEADER
            val size = sizeAt(list, position)
            if (size > list.size - from) {
                // The value ends at its terminator when another entry follows
                // it there, and otherwise with the list.
                val next = entryBehindText(list, from)
                spans.add(Span(key, from, next ?: list.size))
                position = next ?: break
                continue
            }
            val to = from + size.toInt()
            spans.add(Span(key, from, to))
            position = when {
                size % 2 == 0L -> to
                to + 1 >= list.size || isEntry(list, to + 1) -> to + 1
                isEntry(list, to) -> to
                else -> to + 1
            }
        }
        return spans
    }

    private fun entryBehindText(list: ByteArray, from: Int): Int? {
        var end = from
        while (end < list.size && list[end].toInt() != 0) end++
        while (end < list.size && list[end].toInt() == 0) end++
        return end.takeIf { it > from && isEntry(list, it) }
    }

    /** True when a printable key and a size that fits stand at [at]. */
    private fun isEntry(list: ByteArray, at: Int): Boolean =
        list.size - at >= HEADER && isKey(list, at) && sizeAt(list, at) <= list.size - at - HEADER

    private fun isKey(list: ByteArray, at: Int): Boolean = (0 until 4).all { list[at + it].toInt() in 0x20..0x7E }

    private fun sizeAt(list: ByteArray, at: Int): Long {
        var size = 0L
        for (index in 3 downTo 0) size = (size shl 8) or (list[at + 4 + index].toLong() and 0xFF)
        return size
    }

    private const val HEADER = 8
}

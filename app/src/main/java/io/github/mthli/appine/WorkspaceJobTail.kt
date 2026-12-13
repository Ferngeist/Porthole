package io.github.mthli.appine

/** A contiguous retained tail. Offsets count original bytes, including dropped bytes. */
internal class WorkspaceJobTail(
    private val capacity: Int,
) {
    private var ring: ByteArray? = null
    private var first = 0L
    var end = 0L
        private set

    fun append(
        offset: Long,
        bytes: ByteArray,
        size: Int = bytes.size,
    ) {
        require(offset >= end && size in 0..bytes.size)
        if (offset > end) first = offset
        end = offset + size
        first = maxOf(first, end - capacity)
        if (size == 0) return
        val data = ring ?: ByteArray(capacity).also { ring = it }
        val skip = maxOf(0, size - capacity)
        val start = ((offset + skip) % capacity).toInt()
        val count = minOf(size - skip, capacity - start)
        bytes.copyInto(data, start, skip, skip + count)
        bytes.copyInto(data, 0, skip + count, size)
    }

    fun read(
        offset: Long,
        limit: Int,
    ): Slice {
        require(offset >= 0 && limit > 0)
        val start = maxOf(offset, first)
        val size = minOf(limit.toLong(), maxOf(0L, end - start)).toInt()
        val bytes = ByteArray(size)
        if (size > 0) {
            val data = checkNotNull(ring)
            val index = (start % capacity).toInt()
            val count = minOf(size, capacity - index)
            data.copyInto(bytes, 0, index, index + count)
            data.copyInto(bytes, count, 0, size - count)
        }
        return Slice(start, bytes, start != offset)
    }

    class Slice(
        val offset: Long,
        val bytes: ByteArray,
        val gap: Boolean,
    ) {
        val nextOffset get() = offset + bytes.size
    }
}

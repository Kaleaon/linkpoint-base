package app.linkpoint.core.net

/**
 * Single growable byte buffer for streaming HTTP response bodies up to
 * [maxResponseBytes] without an intermediate chunk list.
 *
 * Callers read directly into [backingArray] starting at [size] for up to
 * `backingArray.size - size` bytes, then call [commitWritten]. When a valid
 * `Content-Length` header is known, [applyContentLength] either rejects
 * oversized responses early or pre-sizes [backingArray] once so the final
 * [toByteArray] returns it directly without an extra copy.
 */
internal class HttpResponseBuffer(
    val maxResponseBytes: Int,
    initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
) {
    init {
        require(maxResponseBytes > 0) {
            "maxResponseBytes must be positive, was $maxResponseBytes"
        }
        require(initialCapacity > 0) {
            "initialCapacity must be positive, was $initialCapacity"
        }
    }

    var backingArray: ByteArray = ByteArray(minOf(initialCapacity, maxResponseBytes))
        private set

    var size: Int = 0
        private set

    var expectedLength: Int? = null
        private set

    /** Number of backing buffer allocations performed (for allocation tests). */
    internal var allocationCount: Int = 1
        private set

    /**
     * Applies a parsed non-negative `Content-Length` header value.
     *
     * Returns `false` if [contentLength] exceeds [maxResponseBytes] so the
     * caller can abort early before reading the rest of the body. Otherwise
     * records [expectedLength] and pre-sizes [backingArray] once when larger
     * than the current capacity.
     */
    fun applyContentLength(contentLength: Long): Boolean {
        val accepted =
            when {
                contentLength < 0L -> true
                contentLength > maxResponseBytes.toLong() -> false
                else -> {
                    val expected = contentLength.toInt()
                    expectedLength = expected
                    if (expected > backingArray.size) {
                        backingArray = backingArray.copyOf(expected)
                        allocationCount++
                    }
                    true
                }
            }
        return accepted
    }

    /**
     * Returns `true` when the caller should probe 1 byte for EOF rather than
     * growing [backingArray] speculatively: either the buffer has reached
     * [maxResponseBytes], or it has reached an exact `Content-Length` match
     * where EOF is expected next.
     */
    fun shouldProbeEof(): Boolean =
        size == maxResponseBytes ||
            (expectedLength != null && size == expectedLength && size == backingArray.size)

    /**
     * Ensures [backingArray] has at least one writable byte at [size] when
     * `size < maxResponseBytes`, growing geometrically up to [maxResponseBytes].
     */
    fun ensureWritableSpace(): Int {
        val available = backingArray.size - size
        return when {
            available > 0 -> available
            size >= maxResponseBytes -> 0
            else -> {
                var nextCapacity = backingArray.size.toLong().coerceAtLeast(1L) * 2L
                if (nextCapacity <= size.toLong()) {
                    nextCapacity = size.toLong() + 1L
                }
                val capped = minOf(nextCapacity, maxResponseBytes.toLong()).toInt()
                backingArray = backingArray.copyOf(capped)
                allocationCount++
                backingArray.size - size
            }
        }
    }

    /** Advances [size] after [count] bytes were written directly into [backingArray]. */
    fun commitWritten(count: Int) {
        require(count >= 0 && size + count <= backingArray.size) {
            "Invalid write count $count at size=$size, capacity=${backingArray.size}"
        }
        size += count
    }

    /**
     * Appends a single byte read during an EOF probe. Returns `false` if
     * appending would exceed [maxResponseBytes].
     */
    fun appendByte(byte: Byte): Boolean {
        if (size >= maxResponseBytes) return false
        ensureWritableSpace()
        backingArray[size] = byte
        size++
        return true
    }

    /**
     * Returns the accumulated bytes. Avoids an extra copy when [size] matches
     * [backingArray] length exactly.
     */
    fun toByteArray(): ByteArray =
        when {
            size == 0 -> ByteArray(0)
            size == backingArray.size -> backingArray
            else -> backingArray.copyOf(size)
        }

    companion object {
        const val DEFAULT_INITIAL_CAPACITY = 16 * 1024

        /**
         * Parses a strictly non-negative decimal `Content-Length` header value,
         * returning `null` when absent, empty, malformed, negative, or overflowing [Long].
         */
        fun parseContentLength(headerValue: String?): Long? {
            val trimmed = headerValue?.trim()
            return if (trimmed.isNullOrEmpty() || !trimmed.all { it in '0'..'9' }) {
                null
            } else {
                trimmed.toLongOrNull()
            }
        }
    }
}

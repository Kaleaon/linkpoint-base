package app.linkpoint.core.io

/**
 * The common replacement for the codec's `java.nio.ByteBuffer` read
 * cursors (seam #6, docs/BYTEBUFFER-SEAM-DESIGN.md): a positioned,
 * read-only field cursor over a [ByteArray], hand-rolled — no
 * expect/actual, no library — so every target assembles the same
 * bytes from one source.
 *
 * Endianness is per-method, never a flag: the three call sites are
 * fixed-order (little-endian for the wire codec and `.anim` files,
 * big-endian for binary LLSD), and each method name states its order
 * at every call. There is no host order anywhere in this class.
 *
 * Truncation contract: every read is guarded and throws
 * [IllegalArgumentException] carrying [truncatedMessage] — the exact
 * type and message the `ByteBuffer` code produced at each call site
 * (`WireReader` passes "Truncated message", `LlsdBinary` passes
 * "Truncated LLSD"). The JVM exception the old code wrapped
 * (`BufferUnderflowException`) is not part of the contract.
 *
 * Every byte-to-word load masks with `and 0xFF` (Kotlin `Byte` is
 * signed); a missed mask reads high-bit bytes as negative and the
 * contract tests' `0xFF` vectors catch it. Multi-byte reads are
 * atomic like `ByteBuffer`'s: the full width is guarded before any
 * byte is consumed, so a truncated read leaves [pos] untouched.
 */
class ByteCursor(
    val data: ByteArray,
    var pos: Int = 0,
    val limit: Int = data.size,
    private val truncatedMessage: String = "Truncated",
) {
    val remaining: Int get() = limit - pos

    private fun guard(n: Int) {
        if (n < 0 || remaining < n) throw IllegalArgumentException(truncatedMessage)
    }

    /** Masked byte at [pos] + [off]; call only after a guard covering it. */
    private fun b(off: Int): Int = data[pos + off].toInt() and 0xFF

    /** One byte, masked (0..255). */
    fun u8(): Int {
        guard(1)
        return data[pos++].toInt() and 0xFF
    }

    /** One byte, signed (-128..127) — matches the old `ByteBuffer.get().toInt()` semantics. */
    fun s8(): Int {
        guard(1)
        return data[pos++].toInt()
    }

    fun u16LE(): Int {
        guard(2)
        val v = b(0) or (b(1) shl 8)
        pos += 2
        return v
    }

    fun u16BE(): Int {
        guard(2)
        val v = (b(0) shl 8) or b(1)
        pos += 2
        return v
    }

    fun s16LE(): Int = u16LE().toShort().toInt()
    fun s16BE(): Int = u16BE().toShort().toInt()

    fun u32LE(): Long {
        guard(4)
        val v = b(0).toLong() or (b(1).toLong() shl 8) or (b(2).toLong() shl 16) or (b(3).toLong() shl 24)
        pos += 4
        return v
    }

    fun u32BE(): Long {
        guard(4)
        val v = (b(0).toLong() shl 24) or (b(1).toLong() shl 16) or (b(2).toLong() shl 8) or b(3).toLong()
        pos += 4
        return v
    }

    fun s32LE(): Int = u32LE().toInt()
    fun s32BE(): Int = u32BE().toInt()

    /** The 64-bit read: signed and unsigned share the bit pattern, so one method per order. */
    fun u64LE(): Long {
        guard(8)
        var v = 0L
        for (i in 7 downTo 0) v = (v shl 8) or b(i).toLong()
        pos += 8
        return v
    }

    fun u64BE(): Long {
        guard(8)
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or b(i).toLong()
        pos += 8
        return v
    }

    fun f32LE(): Float = Float.fromBits(u32LE().toInt())
    fun f32BE(): Float = Float.fromBits(u32BE().toInt())
    fun f64LE(): Double = Double.fromBits(u64LE())
    fun f64BE(): Double = Double.fromBits(u64BE())

    /** A copy of the next [n] bytes, advancing the cursor. */
    fun bytes(n: Int): ByteArray {
        guard(n)
        val out = data.copyOfRange(pos, pos + n)
        pos += n
        return out
    }

    /** Advances the cursor by [n] bytes without copying. */
    fun skip(n: Int) {
        guard(n)
        pos += n
    }

    /** Guards [n] bytes, advances the cursor by [n], and returns the starting offset of the slice in [data]. */
    fun sliceStart(n: Int): Int {
        guard(n)
        val start = pos
        pos += n
        return start
    }

    /** Absolute masked read at [index] (bounded by [limit]); does not move the cursor. */
    fun peekByteAt(index: Int): Int {
        if (index < 0 || index >= limit) throw IllegalArgumentException(truncatedMessage)
        return data[index].toInt() and 0xFF
    }

    /** A second cursor over the same array and limit with its own position (replaces `ByteBuffer.duplicate()`). */
    fun copy(): ByteCursor = ByteCursor(data, pos, limit, truncatedMessage)
}

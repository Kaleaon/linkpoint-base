package app.linkpoint.core.io

/**
 * The common replacement for `java.io.ByteArrayOutputStream` (seam #9,
 * docs/STREAMS-SEAM-DESIGN.md §2 9a): a growable byte buffer with the
 * three operations the core's encoders use. No expect/actual, no library.
 *
 * Contract notes, matched to the JDK class it replaces:
 *  - [writeByte] keeps only the low 8 bits of its argument;
 *  - the capacity hint is a hint only — growth is transparent;
 *  - [toByteArray] always returns a fresh copy, never the live buffer,
 *    so later writes cannot mutate an array already handed out.
 */
class ByteArrayBuilder(capacityHint: Int = 32) {
    private var buf = ByteArray(maxOf(capacityHint, 1))

    /** Bytes written so far. */
    var size: Int = 0
        private set

    fun writeByte(v: Int) {
        ensure(size + 1)
        buf[size++] = v.toByte()
    }

    fun writeBytes(b: ByteArray) = writeBytes(b, 0, b.size)

    fun writeBytes(b: ByteArray, off: Int, len: Int) {
        ensure(size + len)
        b.copyInto(buf, size, off, off + len)
        size += len
    }

    /** A copy of the bytes written so far (empty when nothing was written). */
    fun toByteArray(): ByteArray = buf.copyOf(size)

    private fun ensure(needed: Int) {
        if (needed > buf.size) buf = buf.copyOf(maxOf(needed, buf.size * 2))
    }
}

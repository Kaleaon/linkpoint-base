package app.linkpoint.core.terrain

/**
 * The bit order of Second Life's LayerData: bits are taken most significant first from each byte,
 * and a value wider than 8 bits is assembled from bytes least significant byte first (so the
 * first 8 stream bits are the low byte). A partial final chunk is the high part of the value.
 */
class BitReader(
    private val data: ByteArray,
    bytePos: Int = 0,
) {
    private var nextByte = bytePos
    private var bitBuf = 0L
    private var bitsInBuffer = 0

    val position: Int get() = nextByte - ((bitsInBuffer + BYTE_ROUND_UP) ushr BYTE_SHIFT)

    private fun refill() {
        while (bitsInBuffer <= REFILL_WORD_THRESHOLD && nextByte + WORD_BYTES <= data.size) {
            val b0 = data[nextByte].toLong() and BYTE_MASK
            val b1 = data[nextByte + 1].toLong() and BYTE_MASK
            val b2 = data[nextByte + 2].toLong() and BYTE_MASK
            val b3 = data[nextByte + BYTE_3].toLong() and BYTE_MASK
            val word = (b0 shl SHIFT_24) or (b1 shl SHIFT_16) or (b2 shl SHIFT_8) or b3
            bitBuf = bitBuf or (word shl (WORD_BITS - bitsInBuffer))
            bitsInBuffer += WORD_BITS
            nextByte += WORD_BYTES
        }
        while (bitsInBuffer <= REFILL_BYTE_THRESHOLD && nextByte < data.size) {
            val b = data[nextByte++].toLong() and BYTE_MASK
            bitBuf = bitBuf or (b shl (REFILL_BYTE_THRESHOLD - bitsInBuffer))
            bitsInBuffer += BYTE_BITS
        }
    }

    /** Fast single-bit read for RLE decoding; returns 0 or 1. */
    internal fun readBit(): Int {
        if (bitsInBuffer == 0) {
            refill()
            require(bitsInBuffer >= 1) { "Ran out of terrain data" }
        }
        val b = (bitBuf ushr TOP_BIT_SHIFT).toInt()
        bitBuf = bitBuf shl 1
        bitsInBuffer--
        return b
    }

    /**
     * Decodes up to 256 LayerData RLE coefficients directly from the 64-bit bit buffer, dequantizing
     * and scattering non-zero values directly into [block] (which must be zeroed on entry).
     * Updates [outMasks] with `[lastNonZero, colMask, rowMask]`.
     */
    internal fun decodeRleBlock(
        block: FloatArray,
        unzigzag: IntArray,
        dequantZigzag: FloatArray,
        wordBits: Int,
        outMasks: IntArray,
    ) {
        var buf = bitBuf
        var avail = bitsInBuffer
        var pos = nextByte
        val needed = RLE_PREFIX_BITS + wordBits
        val shift = LONG_BITS - wordBits
        var lastNonZero = -1
        var colMask = 0
        var rowMask = 0
        var n = 0

        while (n < PATCH_SAMPLES) {
            if (avail < needed && pos < data.size) {
                while (avail <= REFILL_WORD_THRESHOLD && pos + WORD_BYTES <= data.size) {
                    buf = buf or (readWordBe(data, pos) shl (WORD_BITS - avail))
                    avail += WORD_BITS
                    pos += WORD_BYTES
                }
                while (avail <= REFILL_BYTE_THRESHOLD && pos < data.size) {
                    buf = buf or ((data[pos++].toLong() and BYTE_MASK) shl (REFILL_BYTE_THRESHOLD - avail))
                    avail += BYTE_BITS
                }
            }
            require(avail >= 1) { "Ran out of terrain data" }
            if (buf >= 0L) {
                buf = buf shl 1
                avail--
                n++
            } else {
                require(avail >= 2) { "Ran out of terrain data" }
                if ((buf shl 1) >= 0L) {
                    buf = buf shl 2
                    avail -= 2
                    break
                }
                require(avail >= needed) { "Ran out of terrain data" }
                val signMask = ((buf shl 2) shr TOP_BIT_SHIFT).toInt()
                buf = buf shl RLE_PREFIX_BITS
                val raw = buf ushr shift
                buf = buf shl wordBits
                avail -= needed
                val signed = (unpackWord(raw, wordBits) xor signMask) - signMask
                if (signed != 0) {
                    val idx = unzigzag[n]
                    block[idx] = signed * dequantZigzag[n]
                    colMask = colMask or (1 shl (idx and NIBBLE_MASK))
                    rowMask = rowMask or (1 shl (idx ushr NIBBLE_SHIFT))
                    lastNonZero = n
                }
                n++
            }
        }

        bitBuf = buf
        bitsInBuffer = avail
        nextByte = pos
        outMasks[0] = lastNonZero
        outMasks[1] = colMask
        outMasks[2] = rowMask
    }

    private fun readWordBe(
        src: ByteArray,
        pos: Int,
    ): Long {
        val b0 = src[pos].toLong() and BYTE_MASK
        val b1 = src[pos + 1].toLong() and BYTE_MASK
        val b2 = src[pos + 2].toLong() and BYTE_MASK
        val b3 = src[pos + BYTE_3].toLong() and BYTE_MASK
        return (b0 shl SHIFT_24) or (b1 shl SHIFT_16) or (b2 shl SHIFT_8) or b3
    }

    private fun unpackWord(
        raw: Long,
        wordBits: Int,
    ): Int =
        when {
            wordBits <= SHIFT_8 -> raw.toInt()
            wordBits <= SHIFT_16 -> {
                val r = wordBits - SHIFT_8
                val b0 = (raw ushr r) and BYTE_MASK
                val b1 = raw and ((1L shl r) - 1L)
                (b0 or (b1 shl SHIFT_8)).toInt()
            }
            else -> {
                val r = wordBits - SHIFT_16
                val b0 = (raw ushr (r + SHIFT_8)) and BYTE_MASK
                val b1 = (raw ushr r) and BYTE_MASK
                val b2 = raw and ((1L shl r) - 1L)
                (b0 or (b1 shl SHIFT_8) or (b2 shl SHIFT_16)).toInt()
            }
        }

    /** Read [count] (1..32) bits; the result is an unsigned value in a Long. */
    fun bits(count: Int): Long {
        require(count in 1..MAX_READ_BITS)
        if (bitsInBuffer < count) {
            refill()
            require(bitsInBuffer >= count) { "Ran out of terrain data" }
        }
        val raw = bitBuf ushr (LONG_BITS - count)
        bitBuf = bitBuf shl count
        bitsInBuffer -= count
        return when {
            count <= SHIFT_8 -> raw
            count <= SHIFT_16 -> {
                val r = count - SHIFT_8
                val b0 = (raw ushr r) and BYTE_MASK
                val b1 = raw and ((1L shl r) - 1L)
                b0 or (b1 shl SHIFT_8)
            }
            count <= SHIFT_24 -> {
                val r = count - SHIFT_16
                val b0 = (raw ushr (r + SHIFT_8)) and BYTE_MASK
                val b1 = (raw ushr r) and BYTE_MASK
                val b2 = raw and ((1L shl r) - 1L)
                b0 or (b1 shl SHIFT_8) or (b2 shl SHIFT_16)
            }
            else -> {
                val r = count - SHIFT_24
                val b0 = (raw ushr (r + SHIFT_16)) and BYTE_MASK
                val b1 = (raw ushr (r + SHIFT_8)) and BYTE_MASK
                val b2 = (raw ushr r) and BYTE_MASK
                val b3 = raw and ((1L shl r) - 1L)
                b0 or (b1 shl SHIFT_8) or (b2 shl SHIFT_16) or (b3 shl SHIFT_24)
            }
        }
    }

    fun int(count: Int): Int = bits(count).toInt()

    fun float(): Float = Float.fromBits(bits(MAX_READ_BITS).toInt())

    private companion object {
        private const val LONG_BITS = 64
        private const val TOP_BIT_SHIFT = 63
        private const val REFILL_BYTE_THRESHOLD = 56
        private const val REFILL_WORD_THRESHOLD = 32
        private const val WORD_BITS = 32
        private const val MAX_READ_BITS = 32
        private const val WORD_BYTES = 4
        private const val BYTE_BITS = 8
        private const val BYTE_SHIFT = 3
        private const val BYTE_ROUND_UP = 7
        private const val SHIFT_8 = 8
        private const val SHIFT_16 = 16
        private const val SHIFT_24 = 24
        private const val BYTE_MASK = 0xFFL
        private const val RLE_PREFIX_BITS = 3
        private const val PATCH_SAMPLES = 256
        private const val NIBBLE_MASK = 0x0F
        private const val NIBBLE_SHIFT = 4
        private const val BYTE_3 = 3
    }
}

/** Inverse of [BitReader]; used by tests to build LayerData fixtures with the same bit order. */
class BitWriter(
    capacity: Int = 4096,
) {
    private var data = ByteArray(capacity)
    private var bytePos = 0
    private var bitPos = 0

    private fun ensure() {
        if (bytePos >= data.size) data = data.copyOf(data.size * 2)
    }

    fun bits(
        value: Long,
        count: Int,
    ) {
        var left = count
        var byteIndex = 0
        while (left > 0) {
            val take = minOf(8, left)
            val chunk = ((value ushr (8 * byteIndex)) and 0xFF).toInt()
            for (i in take - 1 downTo 0) {
                ensure()
                val bit = (chunk shr i) and 1
                val mask = 0x80 shr bitPos
                data[bytePos] =
                    if (bit != 0) {
                        (data[bytePos].toInt() or mask).toByte()
                    } else {
                        (data[bytePos].toInt() and mask.inv()).toByte()
                    }
                if (++bitPos >= 8) {
                    bitPos = 0
                    bytePos++
                }
            }
            byteIndex++
            left -= take
        }
    }

    fun bits(
        value: Int,
        count: Int,
    ) = bits(value.toLong() and 0xFFFFFFFFL, count)

    fun float(f: Float) = bits(f.toBits().toLong() and 0xFFFFFFFFL, 32)

    fun toByteArray(): ByteArray = data.copyOf(bytePos + if (bitPos > 0) 1 else 0)
}

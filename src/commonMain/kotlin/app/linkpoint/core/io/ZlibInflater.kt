package app.linkpoint.core.io

/**
 * Pure-Kotlin zlib (RFC 1950) / DEFLATE (RFC 1951) decompression — the
 * common replacement for `java.util.zip.Inflater` (seam #9,
 * docs/STREAMS-SEAM-DESIGN.md §2 9b). One call site (mesh-block
 * inflate) and zero native dependencies on any target are why this is
 * hand-rolled rather than an expect/actual over platform zlib.
 *
 * The surface mirrors the part of the JDK class the core uses: one
 * [setInput], then [inflate] into caller buffers until [finished].
 * Behaviour matched to the JDK class:
 *  - output is produced incrementally; when the input runs out
 *    mid-stream, [inflate] returns what it has (possibly 0) with
 *    [needsInput] true — a truncated stream yields its partial
 *    output, never an error and never a hang;
 *  - a preset-dictionary stream (the header's FDICT bit) produces
 *    nothing and reports [needsDictionary];
 *  - corrupt data throws [IllegalArgumentException] (the JDK throws
 *    DataFormatException; every core call site catches [Exception]);
 *  - the Adler-32 trailer is verified when the stream ends, like
 *    the JDK, and a mismatch throws.
 *
 * One deliberate simplification over the JDK: an incomplete Huffman
 * table is not rejected at build time (an oversubscribed one is);
 * decoding a code the table does not define throws, and the Adler
 * check backstops the rest. Real compressors only ever emit complete
 * tables plus the one-code distance table, which decodes here.
 *
 * There is no native resource, so there is no `end()` to call.
 */
class ZlibInflater {
    private var input = ByteArray(0)
    private var inPos = 0
    private var inEnd = 0

    /** 64-bit LSB-first bit accumulator and number of valid bits currently buffered in [bitBuf]. */
    private var bitBuf = 0L
    private var bitCount = 0

    private enum class Phase { HEADER, BLOCK_HEAD, STORED_HEAD, STORED_COPY, DYNAMIC_HEAD, SYMBOLS, TRAILER, DONE }

    private var phase = Phase.HEADER
    private var lastBlock = false
    private var storedLeft = 0
    private var finishedFlag = false
    private var dictionaryFlag = false
    private var stalled = false

    private var litTable = Huffman.EMPTY
    private var distTable = Huffman.EMPTY

    // The last 32 KiB of output (distance references reach back into
    // bytes already handed to the caller) plus the not-yet-drained queue.
    private val history = ByteArray(32768)
    private var historyPos = 0
    private var produced = 0L
    private var pending = ByteArray(8192)
    private var pendingFrom = 0
    private var pendingTo = 0

    private var adlerA = 1
    private var adlerB = 0

    /** The compressed data (replaces any unconsumed input, as in the JDK). */
    fun setInput(data: ByteArray, off: Int = 0, len: Int = data.size - off) {
        require(off >= 0 && len >= 0 && off + len <= data.size) { "Bad input slice" }
        input = data
        inPos = off
        inEnd = off + len
        bitBuf = 0L
        bitCount = 0
        stalled = false
    }

    fun finished(): Boolean = finishedFlag

    /** True when the decoder cannot proceed without more input. */
    fun needsInput(): Boolean = stalled && !finishedFlag

    /** True when the stream asks for a preset dictionary (none is ever set here). */
    fun needsDictionary(): Boolean = dictionaryFlag

    /**
     * Decompress into [out]; returns the byte count written (0 when the
     * stream is finished, needs a dictionary, or stalls for input with
     * nothing left to hand out).
     */
    fun inflate(out: ByteArray): Int {
        if (out.isEmpty()) return 0
        if (pendingFrom == pendingTo && !finishedFlag && !dictionaryFlag) {
            stalled = false
            try {
                pump()
            } catch (_: NeedInput) {
                stalled = true
            }
        }
        val n = minOf(out.size, pendingTo - pendingFrom)
        if (n > 0) {
            pending.copyInto(out, 0, pendingFrom, pendingFrom + n)
            pendingFrom += n
            if (pendingFrom == pendingTo) {
                pendingFrom = 0
                pendingTo = 0
            }
        }
        return n
    }

    /** Run the state machine until the pending queue has a chunk or progress stops. */
    private fun pump() {
        while (pendingTo - pendingFrom < 8192) {
            when (phase) {
                Phase.HEADER -> header()
                Phase.BLOCK_HEAD -> blockHead()
                Phase.STORED_HEAD -> storedHead()
                Phase.STORED_COPY -> storedCopy()
                Phase.DYNAMIC_HEAD -> dynamicHead()
                Phase.SYMBOLS -> if (!symbol()) return
                Phase.TRAILER -> trailer()
                Phase.DONE -> return
            }
        }
    }

    private fun header() {
        alignAndRewind()
        if (inEnd - inPos < 2) throw NeedInput
        val cmf = input[inPos].toInt() and 0xFF
        val flg = input[inPos + 1].toInt() and 0xFF
        if (cmf and 0x0F != 8) throw IllegalArgumentException("Unknown compression method: $cmf")
        if (cmf ushr 4 > 7) throw IllegalArgumentException("Invalid window size: ${cmf ushr 4}")
        if ((cmf * 256 + flg) % 31 != 0) throw IllegalArgumentException("Incorrect zlib check")
        inPos += 2
        if (flg and 0x20 != 0) {
            dictionaryFlag = true
            phase = Phase.DONE
        } else {
            phase = Phase.BLOCK_HEAD
        }
    }

    private fun blockHead() {
        val savePos = inPos
        val saveBuf = bitBuf
        val saveCount = bitCount
        try {
            lastBlock = bits(1) != 0
            when (val type = bits(2)) {
                0 -> phase = Phase.STORED_HEAD
                1 -> {
                    litTable = FIXED_LIT
                    distTable = FIXED_DIST
                    phase = Phase.SYMBOLS
                }
                2 -> phase = Phase.DYNAMIC_HEAD
                else -> throw IllegalArgumentException("Invalid block type: $type")
            }
        } catch (e: NeedInput) {
            inPos = savePos
            bitBuf = saveBuf
            bitCount = saveCount
            throw e
        }
    }

    private fun storedHead() {
        // Skip to a byte boundary, then LEN/NLEN (little-endian u16s).
        alignAndRewind()
        if (inEnd - inPos < 4) throw NeedInput
        val len = (input[inPos].toInt() and 0xFF) or ((input[inPos + 1].toInt() and 0xFF) shl 8)
        val nlen = (input[inPos + 2].toInt() and 0xFF) or ((input[inPos + 3].toInt() and 0xFF) shl 8)
        if (len xor nlen != 0xFFFF) throw IllegalArgumentException("Invalid stored block lengths")
        inPos += 4
        storedLeft = len
        phase = Phase.STORED_COPY
    }

    /** Copy stored bytes; [storedLeft]/[inPos] carry the resume point across calls. */
    private fun storedCopy() {
        while (storedLeft > 0) {
            if (inPos >= inEnd) throw NeedInput
            emit(input[inPos++].toInt() and 0xFF)
            storedLeft--
        }
        phase = if (lastBlock) Phase.TRAILER else Phase.BLOCK_HEAD
    }

    private fun dynamicHead() {
        val savePos = inPos
        val saveBuf = bitBuf
        val saveCount = bitCount
        try {
            val hlit = bits(5) + 257
            val hdist = bits(5) + 1
            val hclen = bits(4) + 4
            val clLengths = IntArray(19)
            for (i in 0 until hclen) clLengths[CL_ORDER[i]] = bits(3)
            val clTable = Huffman.build(clLengths, 19)
            val lengths = IntArray(hlit + hdist)
            var i = 0
            while (i < lengths.size) {
                val sym = clTable.decode(this)
                when {
                    sym < 16 -> lengths[i++] = sym
                    sym == 16 -> {
                        if (i == 0) throw IllegalArgumentException("Repeat with no previous length")
                        val prev = lengths[i - 1]
                        var rep = 3 + bits(2)
                        if (i + rep > lengths.size) throw IllegalArgumentException("Length repeat overrun")
                        while (rep-- > 0) lengths[i++] = prev
                    }
                    sym == 17 -> {
                        var rep = 3 + bits(3)
                        if (i + rep > lengths.size) throw IllegalArgumentException("Length repeat overrun")
                        i += rep
                    }
                    else -> { // 18
                        var rep = 11 + bits(7)
                        if (i + rep > lengths.size) throw IllegalArgumentException("Length repeat overrun")
                        i += rep
                    }
                }
            }
            if (lengths[256] == 0) throw IllegalArgumentException("Missing end-of-block code")
            litTable = Huffman.build(lengths.copyOfRange(0, hlit), hlit)
            distTable = Huffman.build(lengths.copyOfRange(hlit, lengths.size), hdist)
            phase = Phase.SYMBOLS
        } catch (e: NeedInput) {
            inPos = savePos
            bitBuf = saveBuf
            bitCount = saveCount
            throw e
        }
    }

    /**
     * Decode and emit one symbol; returns false when the block ended or
     * the input ran out (the partial symbol is rolled back, so the next
     * call resumes exactly at its first bit).
     */
    private fun symbol(): Boolean {
        val savePos = inPos
        val saveBuf = bitBuf
        val saveCount = bitCount
        try {
            val sym = litTable.decode(this)
            when {
                sym < 256 -> emit(sym)
                sym == 256 -> {
                    phase = if (lastBlock) Phase.TRAILER else Phase.BLOCK_HEAD
                    return false
                }
                else -> {
                    val li = sym - 257
                    if (li >= LEN_BASE.size) throw IllegalArgumentException("Invalid literal/length code: $sym")
                    val len = LEN_BASE[li] + bits(LEN_EXTRA[li])
                    val dsym = distTable.decode(this)
                    if (dsym >= DIST_BASE.size) throw IllegalArgumentException("Invalid distance code: $dsym")
                    val dist = DIST_BASE[dsym] + bits(DIST_EXTRA[dsym])
                    if (dist > produced) throw IllegalArgumentException("Distance too far back: $dist")
                    val from = historyPos - dist
                    for (k in 0 until len) {
                        emit(history[(from + k) and 32767].toInt() and 0xFF)
                    }
                }
            }
            return true
        } catch (e: NeedInput) {
            inPos = savePos
            bitBuf = saveBuf
            bitCount = saveCount
            throw e
        }
    }

    private fun trailer() {
        alignAndRewind()
        if (inEnd - inPos < 4) throw NeedInput
        var expected = 0L
        for (k in 0 until 4) {
            expected = (expected shl 8) or (input[inPos + k].toLong() and 0xFFL)
        }
        inPos += 4
        val actual = ((adlerB.toLong() shl 16) or adlerA.toLong()) and 0xFFFFFFFFL
        if (expected != actual) throw IllegalArgumentException("Adler-32 mismatch")
        finishedFlag = true
        phase = Phase.DONE
    }

    private fun emit(b: Int) {
        history[historyPos] = b.toByte()
        historyPos = (historyPos + 1) and 32767
        produced++
        adlerA += b
        if (adlerA >= 65521) adlerA -= 65521
        adlerB += adlerA
        if (adlerB >= 65521) adlerB -= 65521
        if (pendingTo == pending.size) {
            if (pendingFrom > 0) {
                pending.copyInto(pending, 0, pendingFrom, pendingTo)
                pendingTo -= pendingFrom
                pendingFrom = 0
            } else {
                pending = pending.copyOf(pending.size * 2)
            }
        }
        pending[pendingTo++] = b.toByte()
    }

    /** Discard sub-byte padding bits and return any buffered whole bytes to [inPos]. */
    private fun alignAndRewind() {
        val skip = bitCount and 7
        bitBuf = bitBuf ushr skip
        bitCount -= skip
        inPos -= bitCount ushr 3
        bitBuf = 0L
        bitCount = 0
    }

    /** Refill [bitBuf] up to 56..64 bits when fewer than [needed] bits are buffered. */
    private fun refill(needed: Int) {
        if (bitCount >= needed) return
        while (bitCount <= 56 && inPos < inEnd) {
            bitBuf = bitBuf or ((input[inPos++].toLong() and 0xFFL) shl bitCount)
            bitCount += 8
        }
    }

    /** Read [n] bits (n ≤ 16), LSB-first; throws [NeedInput] when they are not all present. */
    private fun bits(n: Int): Int {
        if (n == 0) return 0
        if (bitCount < n) {
            refill(n)
            if (bitCount < n) throw NeedInput
        }
        val v = peekBits(n)
        dropBits(n)
        return v
    }

    private fun peekBits(n: Int): Int = (bitBuf and ((1L shl n) - 1L)).toInt()

    private fun dropBits(n: Int) {
        bitBuf = bitBuf ushr n
        bitCount -= n
    }

    /**
     * Control-flow signal: the decoder needs more input to proceed. Never escapes the class.
     * (The JVM spelling overrode `fillInStackTrace()` to skip filling the trace for this
     * internal signal; Throwable has no such method on Kotlin/Native, so the override is gone —
     * the object is caught inside the class either way, so no trace is ever printed.)
     */
    private object NeedInput : Exception()

    /** A canonical Huffman table: 9-bit fast lookup table + canonical fallback (puff's shape). */
    private class Huffman private constructor(
        private val counts: IntArray,
        private val symbols: IntArray,
        private val fast: IntArray,
    ) {
        fun decode(inf: ZlibInflater): Int {
            if (inf.bitCount < FAST_BITS) inf.refill(FAST_BITS)
            val avail = inf.bitCount
            if (avail >= FAST_BITS) {
                val entry = fast[inf.bitBuf.toInt() and FAST_MASK]
                val len = entry and 0xF
                if (len != 0) {
                    inf.dropBits(len)
                    return entry ushr 4
                }
            } else if (avail > 0) {
                val entry = fast[inf.bitBuf.toInt() and ((1 shl avail) - 1)]
                val len = entry and 0xF
                if (len in 1..avail) {
                    inf.dropBits(len)
                    return entry ushr 4
                }
            }
            return decodeSlow(inf)
        }

        private fun decodeSlow(inf: ZlibInflater): Int {
            if (inf.bitCount < 15) inf.refill(15)
            var buf = inf.bitBuf
            val avail = inf.bitCount
            var code = 0
            var first = 0
            var index = 0
            for (len in 1..15) {
                if (len > avail) throw NeedInput
                code = code or (buf.toInt() and 1)
                buf = buf ushr 1
                val count = counts[len]
                if (code - first < count) {
                    inf.dropBits(len)
                    return symbols[index + (code - first)]
                }
                index += count
                first = (first + count) shl 1
                code = code shl 1
            }
            throw IllegalArgumentException("Invalid Huffman code")
        }

        companion object {
            private const val FAST_BITS = 9
            private const val FAST_SIZE = 1 shl FAST_BITS
            private const val FAST_MASK = FAST_SIZE - 1

            val EMPTY = Huffman(IntArray(16), IntArray(0), IntArray(FAST_SIZE))

            /**
             * Build a table from code lengths (0 = unused). Throws on an
             * oversubscribed set; an incomplete set is accepted (decoding
             * a missing code throws in [decode]).
             */
            fun build(lengths: IntArray, n: Int): Huffman {
                val counts = IntArray(16)
                for (i in 0 until n) {
                    require(lengths[i] in 0..15) { "Bad code length: ${lengths[i]}" }
                    counts[lengths[i]]++
                }
                if (counts[0] == n) return EMPTY
                var left = 1
                for (len in 1..15) {
                    left = left shl 1
                    left -= counts[len]
                    if (left < 0) throw IllegalArgumentException("Oversubscribed code lengths")
                }
                val offsets = IntArray(16)
                for (len in 1 until 15) offsets[len + 1] = offsets[len] + counts[len]
                val symbols = IntArray(n - counts[0])
                for (i in 0 until n) {
                    if (lengths[i] != 0) symbols[offsets[lengths[i]]++] = i
                }
                val fast = IntArray(FAST_SIZE)
                var code = 0
                var index = 0
                for (len in 1..FAST_BITS) {
                    val count = counts[len]
                    for (k in 0 until count) {
                        val sym = symbols[index + k]
                        var rev = 0
                        var c = code
                        for (b in 0 until len) {
                            rev = (rev shl 1) or (c and 1)
                            c = c ushr 1
                        }
                        val entry = (sym shl 4) or len
                        val step = 1 shl len
                        var slot = rev
                        while (slot < FAST_SIZE) {
                            fast[slot] = entry
                            slot += step
                        }
                        code++
                    }
                    index += count
                    code = code shl 1
                }
                return Huffman(counts, symbols, fast)
            }
        }
    }

    companion object {
        private val CL_ORDER = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15, 19)
        private val LEN_BASE = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
        private val LEN_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
        private val DIST_BASE = intArrayOf(1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577)
        private val DIST_EXTRA = intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)

        private val FIXED_LIT: Huffman = Huffman.build(
            IntArray(288).also { a ->
                for (i in 0..143) a[i] = 8
                for (i in 144..255) a[i] = 9
                for (i in 256..279) a[i] = 7
                for (i in 280..287) a[i] = 8
            },
            288,
        )
        private val FIXED_DIST: Huffman = Huffman.build(IntArray(30) { 5 }, 30)
    }
}

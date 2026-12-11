package app.linkpoint.core.io

import app.linkpoint.core.llsd.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Seam #9 §6 V2 (a)–(d): pinned zlib streams (generated with system
 * zlib at the seam's landing; the differential fuzz against the JDK
 * inflater is the jvmTest companion). The decode loop is LlMesh's own
 * shape: 8192-byte chunks, break on needsInput/needsDictionary.
 */
class ZlibInflaterTest {

    private fun inflateAll(data: ByteArray, off: Int = 0, len: Int = data.size - off): Pair<ByteArray, ZlibInflater> {
        val inf = ZlibInflater()
        inf.setInput(data, off, len)
        val out = ByteArrayBuilder()
        val buf = ByteArray(8192)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.writeBytes(buf, 0, n)
        }
        return out.toByteArray() to inf
    }

    @Test fun pinnedStreamDecodesToTheKnownPayload() {
        val (decoded, inf) = inflateAll(Base64.decode(STREAM_A))
        assertTrue(inf.finished())
        assertContentEquals(Base64.decode(PAYLOAD_A), decoded)
    }

    @Test fun pinnedStreamDecodesFromASlicedInput() {
        val padded = byteArrayOf(9, 9, 9) + Base64.decode(STREAM_A) + byteArrayOf(7, 7)
        val (decoded, inf) = inflateAll(padded, 3, padded.size - 5)
        assertTrue(inf.finished())
        assertContentEquals(Base64.decode(PAYLOAD_A), decoded)
    }

    @Test fun storedBlockStreamDecodes() {
        val (decoded, inf) = inflateAll(Base64.decode(STREAM_S))
        assertTrue(inf.finished())
        assertEquals("stored-block payload 12345", decoded.decodeToString())
    }

    @Test fun fixedHuffmanStreamDecodes() {
        val (decoded, inf) = inflateAll(Base64.decode(STREAM_F))
        assertTrue(inf.finished())
        assertEquals("a".repeat(64), decoded.decodeToString())
    }

    @Test fun emptyInputYieldsEmptyOutputAndNeedsInput() {
        val (decoded, inf) = inflateAll(ByteArray(0))
        assertEquals(0, decoded.size)
        assertTrue(inf.needsInput())
        assertFalse(inf.finished())
    }

    @Test fun truncatedStreamYieldsPartialOutputWithoutError() {
        val (decoded, inf) = inflateAll(Base64.decode(STREAM_A_TRUNC))
        assertFalse(inf.finished())
        assertTrue(inf.needsInput())
        // Exactly the prefix system zlib produces from the same truncation.
        assertContentEquals(Base64.decode(PARTIAL_A), decoded)
    }

    @Test fun dictionaryStreamProducesNothingAndAsksForADictionary() {
        val (decoded, inf) = inflateAll(Base64.decode(STREAM_DICT))
        assertEquals(0, decoded.size)
        assertTrue(inf.needsDictionary())
        assertFalse(inf.finished())
    }

    @Test fun corruptHeaderThrows() {
        val bad = Base64.decode(STREAM_A)
        bad[0] = 0x79 // break the zlib check bits / method
        assertFailsWith<IllegalArgumentException> { inflateAll(bad) }
    }

    @Test fun corruptTrailerThrows() {
        val bad = Base64.decode(STREAM_A)
        bad[bad.size - 1] = (bad[bad.size - 1] + 1).toByte() // Adler-32 mismatch
        assertFailsWith<IllegalArgumentException> { inflateAll(bad) }
    }

    @Test fun tenToFifteenBitHuffmanCodesDecodeCorrectly() {
        // Build a complete canonical Huffman tree with code lengths 1..15:
        // symbols 0..13 have lengths 1..14, symbols 14 and 256 (EOB) have length 15.
        // Sum of 2^-L = 1/2 + 1/4 + ... + 1/2^14 + 2/2^15 = 1 (complete, valid RFC 1951).
        val litLengths = IntArray(257)
        for (i in 0..13) litLengths[i] = i + 1
        litLengths[14] = 15
        litLengths[256] = 15

        val expected = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 14, 13, 10, 9, 0)
        val stream = buildDynamicZlibStream(litLengths, expected.map { it.toInt() and 0xFF } + 256)

        val (decoded, inf) = inflateAll(stream)
        assertTrue(inf.finished())
        assertContentEquals(expected, decoded)

        // Truncating at every byte offset must yield a valid prefix and never throw or hang.
        for (cut in 0 until stream.size) {
            val (partial, pInf) = inflateAll(stream.copyOf(cut))
            assertFalse(pInf.finished(), "cut=$cut should not finish")
            assertTrue(pInf.needsInput(), "cut=$cut should need input")
            assertTrue(partial.size <= expected.size, "cut=$cut produced too many bytes")
            assertContentEquals(expected.copyOf(partial.size), partial)
        }
    }

    @Test fun incompleteHuffmanTableDecodesValidAndRejectsUndefinedCode() {
        // Incomplete table: 'A' (65) has length 1 (code 0), EOB (256) has length 2 (code 10).
        // Code prefix 11... is undefined.
        val litLengths = IntArray(257)
        litLengths['A'.code] = 1
        litLengths[256] = 2

        val validStream = buildDynamicZlibStream(litLengths, listOf('A'.code, 'A'.code, 'A'.code, 256))
        val (decoded, inf) = inflateAll(validStream)
        assertTrue(inf.finished())
        assertEquals("AAA", decoded.decodeToString())

        // Emit undefined bits (16 ones) after 'A' so decodeSlow exhausts lengths 1..15 and throws.
        val invalidStream = buildDynamicZlibStream(litLengths, listOf('A'.code), trailingRawBits = 0xFFFF to 16)
        assertFailsWith<IllegalArgumentException> { inflateAll(invalidStream) }
    }

    @Test fun multiBlockStreamRewindsBufferedBytesBeforeStoredBlock() {
        // Block 1 (not final, fixed Huffman): emits "hi" (ends mid-byte so bitBuf holds buffered bytes).
        // Block 2 (not final, stored): emits "STORED" (requires exact align + rewind).
        // Block 3 (final, fixed Huffman): emits "!" followed by Adler-32 trailer.
        val bw = BitWriter()
        // zlib header: CMF=0x78, FLG=0x9C
        bw.writeBits(0x78, 8)
        bw.writeBits(0x9C, 8)

        // Block 1: BFINAL=0, BTYPE=01 (fixed)
        bw.writeBits(0, 1)
        bw.writeBits(1, 2)
        bw.writeFixedLiteral('h'.code)
        bw.writeFixedLiteral('i'.code)
        bw.writeFixedLiteral(256) // EOB

        // Block 2: BFINAL=0, BTYPE=00 (stored)
        bw.writeBits(0, 1)
        bw.writeBits(0, 2)
        bw.alignToByte()
        val stored = "STORED".encodeToByteArray()
        bw.writeBits(stored.size, 16)
        bw.writeBits(stored.size xor 0xFFFF, 16)
        for (b in stored) bw.writeBits(b.toInt() and 0xFF, 8)

        // Block 3: BFINAL=1, BTYPE=01 (fixed)
        bw.writeBits(1, 1)
        bw.writeBits(1, 2)
        bw.writeFixedLiteral('!'.code)
        bw.writeFixedLiteral(256) // EOB
        bw.alignToByte()

        val expected = "hiSTORED!".encodeToByteArray()
        val adler = adler32(expected)
        bw.writeBits((adler ushr 24) and 0xFF, 8)
        bw.writeBits((adler ushr 16) and 0xFF, 8)
        bw.writeBits((adler ushr 8) and 0xFF, 8)
        bw.writeBits(adler and 0xFF, 8)

        val stream = bw.toByteArray()
        val (decoded, inf) = inflateAll(stream)
        assertTrue(inf.finished())
        assertContentEquals(expected, decoded)
    }

    @Test fun byteByByteTruncationAcrossPinnedStreamsYieldsValidPrefixes() {
        val cases = listOf(
            Base64.decode(STREAM_A) to Base64.decode(PAYLOAD_A),
            Base64.decode(STREAM_S) to "stored-block payload 12345".encodeToByteArray(),
            Base64.decode(STREAM_F) to "a".repeat(64).encodeToByteArray(),
        )
        for ((stream, expected) in cases) {
            for (cut in 0 until stream.size) {
                val (partial, inf) = inflateAll(stream.copyOf(cut))
                assertFalse(inf.finished(), "cut=$cut should not finish")
                assertTrue(inf.needsInput(), "cut=$cut should need input")
                assertTrue(partial.size <= expected.size)
                assertContentEquals(expected.copyOf(partial.size), partial)
            }
        }
    }

    private class BitWriter {
        private val out = ByteArrayBuilder()
        private var buf = 0L
        private var count = 0

        fun writeBits(value: Int, n: Int) {
            buf = buf or ((value.toLong() and ((1L shl n) - 1L)) shl count)
            count += n
            while (count >= 8) {
                out.writeByte((buf and 0xFFL).toInt())
                buf = buf ushr 8
                count -= 8
            }
        }

        fun writeMsbBits(value: Int, n: Int) {
            for (i in n - 1 downTo 0) writeBits((value ushr i) and 1, 1)
        }

        fun writeFixedLiteral(sym: Int) {
            when (sym) {
                in 0..143 -> writeMsbBits(0x30 + sym, 8)
                in 144..255 -> writeMsbBits(0x190 + (sym - 144), 9)
                in 256..279 -> writeMsbBits(sym - 256, 7)
                in 280..287 -> writeMsbBits(0xC0 + (sym - 280), 8)
                else -> error("Invalid fixed literal $sym")
            }
        }

        fun alignToByte() {
            if (count > 0) {
                out.writeByte((buf and 0xFFL).toInt())
                buf = 0L
                count = 0
            }
        }

        fun toByteArray(): ByteArray {
            alignToByte()
            return out.toByteArray()
        }
    }

    /** Build a valid single-block dynamic-Huffman zlib stream with exact literal code lengths. */
    private fun buildDynamicZlibStream(
        litLengths: IntArray,
        symbols: List<Int>,
        trailingRawBits: Pair<Int, Int>? = null,
    ): ByteArray {
        val bw = BitWriter()
        bw.writeBits(0x78, 8)
        bw.writeBits(0x9C, 8)
        // BFINAL=1, BTYPE=10 (dynamic)
        bw.writeBits(1, 1)
        bw.writeBits(2, 2)

        val hlit = litLengths.size
        val hdist = 1
        // Code-length alphabet: assign fixed 4-bit codes to code-length symbols 0..15 (order covers 0..18).
        val clOrder = intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)
        val clLengths = IntArray(19) { if (it <= 15) 4 else 0 }
        val clCodes = canonicalCodes(clLengths)

        bw.writeBits(hlit - 257, 5)
        bw.writeBits(hdist - 1, 5)
        bw.writeBits(19 - 4, 4) // HCLEN = 19
        for (i in 0 until 19) bw.writeBits(clLengths[clOrder[i]], 3)
        for (l in litLengths) bw.writeMsbBits(clCodes[l], clLengths[l])
        // 1 unused distance symbol (length 0)
        bw.writeMsbBits(clCodes[0], clLengths[0])

        val litCodes = canonicalCodes(litLengths)
        val payload = ByteArrayBuilder()
        for (sym in symbols) {
            bw.writeMsbBits(litCodes[sym], litLengths[sym])
            if (sym < 256) payload.writeByte(sym)
        }
        if (trailingRawBits != null) {
            bw.writeBits(trailingRawBits.first, trailingRawBits.second)
        }
        bw.alignToByte()

        val adler = adler32(payload.toByteArray())
        bw.writeBits((adler ushr 24) and 0xFF, 8)
        bw.writeBits((adler ushr 16) and 0xFF, 8)
        bw.writeBits((adler ushr 8) and 0xFF, 8)
        bw.writeBits(adler and 0xFF, 8)
        return bw.toByteArray()
    }

    private fun canonicalCodes(lengths: IntArray): IntArray {
        val counts = IntArray(16)
        for (l in lengths) counts[l]++
        val nextCode = IntArray(16)
        var code = 0
        for (len in 1..15) {
            code = (code + counts[len - 1]) shl 1
            nextCode[len] = code
        }
        val codes = IntArray(lengths.size)
        for (i in lengths.indices) {
            val l = lengths[i]
            if (l != 0) codes[i] = nextCode[l]++
        }
        return codes
    }

    private fun adler32(data: ByteArray): Int {
        var a = 1
        var b = 0
        for (byte in data) {
            a = (a + (byte.toInt() and 0xFF)) % 65521
            b = (b + a) % 65521
        }
        return (b shl 16) or a
    }

    private companion object {
        // "The quick brown fox…" ×8 + bytes 0..255 + "mesh" ×100 (1016 bytes), zlib level 6.
        const val PAYLOAD_A = "VGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gAAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0+P0BBQkNERUZHSElKS0xNTk9QUVJTVFVWV1hZWltcXV5fYGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn+AgYKDhIWGh4iJiouMjY6PkJGSk5SVlpeYmZqbnJ2en6ChoqOkpaanqKmqq6ytrq+wsbKztLW2t7i5uru8vb6/wMHCw8TFxsfIycrLzM3Oz9DR0tPU1dbX2Nna29zd3t/g4eLj5OXm5+jp6uvs7e7v8PHy8/T19vf4+fr7/P3+/21lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2htZXNobWVzaG1lc2g="
        const val STREAM_A = "eJwLyUhVKCzNTM5WSCrKL89TSMuvUMgqzS0oVsgvSy1SKAFK5yRWVSqk5KfrKYSMKiZXMQMjEzMLKxs7BycXNw8vH7+AoJCwiKiYuISklLSMrJy8gqKSsoqqmrqGppa2jq6evoGhkbGJqZm5haWVtY2tnb2Do5Ozi6ubu4enl7ePr59/QGBQcEhoWHhEZFR0TGxcfEJiUnJKalp6RmZWdk5uXn5BYVFxSWlZeUVlVXVNbV19Q2NTc0trW3tHZ1d3T29f/4SJkyZPmTpt+oyZs2bPmTtv/oKFixYvWbps+YqVq1avWbtu/YaNmzZv2bpt+46du3bv2btv/4GDhw4fOXrs+ImTp06fOXvu/IWLly5fuXrt+o2bt27fuXvv/oOHjx4/efrs+YuXr16/efvu/YePnz5/+frt+4+fv37/+fvvf25qccYoHjwYANKdqFw="
        // STREAM_A minus its last 8 bytes, and the 620-byte prefix it decodes to.
        const val STREAM_A_TRUNC = "eJwLyUhVKCzNTM5WSCrKL89TSMuvUMgqzS0oVsgvSy1SKAFK5yRWVSqk5KfrKYSMKiZXMQMjEzMLKxs7BycXNw8vH7+AoJCwiKiYuISklLSMrJy8gqKSsoqqmrqGppa2jq6evoGhkbGJqZm5haWVtY2tnb2Do5Ozi6ubu4enl7ePr59/QGBQcEhoWHhEZFR0TGxcfEJiUnJKalp6RmZWdk5uXn5BYVFxSWlZeUVlVXVNbV19Q2NTc0trW3tHZ1d3T29f/4SJkyZPmTpt+oyZs2bPmTtv/oKFixYvWbps+YqVq1avWbtu/YaNmzZv2bpt+46du3bv2btv/4GDhw4fOXrs+ImTp06fOXvu/IWLly5fuXrt+o2bt27fuXvv/oOHjx4/efrs+YuXr16/efvu/YePnz5/+frt+4+fv37/+fvvf25qccYo"
        const val PARTIAL_A = "VGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gVGhlIHF1aWNrIGJyb3duIGZveCBqdW1wcyBvdmVyIHRoZSBsYXp5IGRvZy4gAAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8gISIjJCUmJygpKissLS4vMDEyMzQ1Njc4OTo7PD0+P0BBQkNERUZHSElKS0xNTk9QUVJTVFVWV1hZWltcXV5fYGFiY2RlZmdoaWprbG1ub3BxcnN0dXZ3eHl6e3x9fn+AgYKDhIWGh4iJiouMjY6PkJGSk5SVlpeYmZqbnJ2en6ChoqOkpaanqKmqq6ytrq+wsbKztLW2t7i5uru8vb6/wMHCw8TFxsfIycrLzM3Oz9DR0tPU1dbX2Nna29zd3t/g4eLj5OXm5+jp6uvs7e7v8PHy8/T19vf4+fr7/P3+/21lc2g="
        // "hello hello hello" compressed with the preset dictionary "hello " (FDICT set).
        const val STREAM_DICT = "eLsIYQI1y0AnATouBn0="
        // Level 0 (stored blocks): "stored-block payload 12345".
        const val STREAM_S = "eAEBGgDl/3N0b3JlZC1ibG9jayBwYXlsb2FkIDEyMzQ1hZ8I8w=="
        // 64 × 'a' at level 9.
        const val STREAM_F = "eNpLTKQMAAAUjRhB"
    }
}

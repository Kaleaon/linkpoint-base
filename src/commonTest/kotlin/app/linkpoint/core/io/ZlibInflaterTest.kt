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

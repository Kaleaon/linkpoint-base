package app.linkpoint.core.net

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class HttpResponseBufferTest {
    @Test
    fun parseContentLengthAcceptsNonNegativeDecimalAndRejectsInvalidValues() {
        assertEquals(0L, HttpResponseBuffer.parseContentLength("0"))
        assertEquals(42L, HttpResponseBuffer.parseContentLength("42"))
        assertEquals(16_777_216L, HttpResponseBuffer.parseContentLength("  16777216 \t "))
        assertNull(HttpResponseBuffer.parseContentLength(null))
        assertNull(HttpResponseBuffer.parseContentLength(""))
        assertNull(HttpResponseBuffer.parseContentLength("   "))
        assertNull(HttpResponseBuffer.parseContentLength("-1"))
        assertNull(HttpResponseBuffer.parseContentLength("+10"))
        assertNull(HttpResponseBuffer.parseContentLength("12, 12"))
        assertNull(HttpResponseBuffer.parseContentLength("12abc"))
        assertNull(HttpResponseBuffer.parseContentLength("99999999999999999999999999"))
    }

    @Test
    fun rejectsNonPositiveLimits() {
        assertFailsWith<IllegalArgumentException> { HttpResponseBuffer(0) }
        assertFailsWith<IllegalArgumentException> { HttpResponseBuffer(-1) }
        assertFailsWith<IllegalArgumentException> { HttpResponseBuffer(1024, initialCapacity = 0) }
    }

    @Test
    fun emptyResponseReturnsEmptyByteArray() {
        val accumulator = HttpResponseBuffer(maxResponseBytes = 1024, initialCapacity = 64)
        assertEquals(0, accumulator.size)
        assertContentEquals(ByteArray(0), accumulator.toByteArray())
    }

    @Test
    fun contentLengthPreSizesOnceAndAvoidsFinalCopy() {
        val totalBytes = 96 * 1024
        val payload = ByteArray(totalBytes) { (it and 0xFF).toByte() }
        val accumulator = HttpResponseBuffer(maxResponseBytes = 256 * 1024, initialCapacity = 16 * 1024)

        // Simulate first read of 16 KiB before response headers are inspected.
        val firstSpace = accumulator.ensureWritableSpace()
        assertEquals(16 * 1024, firstSpace)
        payload.copyInto(accumulator.backingArray, destinationOffset = 0, startIndex = 0, endIndex = firstSpace)
        accumulator.commitWritten(firstSpace)

        // Content-Length pre-sizes the single buffer once to exact payload length.
        assertTrue(accumulator.applyContentLength(totalBytes.toLong()))
        assertEquals(2, accumulator.allocationCount)
        assertEquals(totalBytes, accumulator.backingArray.size)

        // Stream remaining bytes directly into the pre-sized backing array.
        var offset = firstSpace
        while (offset < totalBytes) {
            assertFalse(accumulator.shouldProbeEof())
            val space = accumulator.ensureWritableSpace()
            val chunk = minOf(12 * 1024, space, totalBytes - offset)
            payload.copyInto(
                accumulator.backingArray,
                destinationOffset = accumulator.size,
                startIndex = offset,
                endIndex = offset + chunk,
            )
            accumulator.commitWritten(chunk)
            offset += chunk
        }

        // At exact Content-Length match, the caller probes for EOF without reallocating.
        assertTrue(accumulator.shouldProbeEof())
        assertEquals(2, accumulator.allocationCount)

        val result = accumulator.toByteArray()
        assertSame(accumulator.backingArray, result, "Exact-fit buffer should be returned without a final copy")
        assertContentEquals(payload, result)
    }

    @Test
    fun contentLengthExceedingMaxResponseBytesRejectsEarly() {
        val accumulator = HttpResponseBuffer(maxResponseBytes = 1024, initialCapacity = 512)
        assertFalse(accumulator.applyContentLength(1025L))
        assertEquals(1, accumulator.allocationCount)
        assertEquals(512, accumulator.backingArray.size)
    }

    @Test
    fun unknownContentLengthGrowsGeometricallyInSingleBuffer() {
        val totalBytes = 100 * 1024
        val payload = ByteArray(totalBytes) { ((it * 31) and 0xFF).toByte() }
        val accumulator = HttpResponseBuffer(maxResponseBytes = 256 * 1024, initialCapacity = 16 * 1024)

        var offset = 0
        while (offset < totalBytes) {
            val space = accumulator.ensureWritableSpace()
            val chunk = minOf(7_000, space, totalBytes - offset)
            payload.copyInto(
                accumulator.backingArray,
                destinationOffset = accumulator.size,
                startIndex = offset,
                endIndex = offset + chunk,
            )
            accumulator.commitWritten(chunk)
            offset += chunk
        }

        // Capacities: 16 KiB -> 32 KiB -> 64 KiB -> 128 KiB (4 allocations total, no chunk list).
        assertEquals(4, accumulator.allocationCount)
        assertEquals(128 * 1024, accumulator.backingArray.size)
        assertContentEquals(payload, accumulator.toByteArray())
    }

    @Test
    fun enforcesExactMaxResponseBytesBoundaryDuringStreaming() {
        val maxBytes = 100
        val payload = ByteArray(maxBytes) { (it + 1).toByte() }
        val accumulator = HttpResponseBuffer(maxResponseBytes = maxBytes, initialCapacity = 32)

        var offset = 0
        while (offset < maxBytes) {
            val space = accumulator.ensureWritableSpace()
            val chunk = minOf(40, space, maxBytes - offset)
            payload.copyInto(
                accumulator.backingArray,
                destinationOffset = accumulator.size,
                startIndex = offset,
                endIndex = offset + chunk,
            )
            accumulator.commitWritten(chunk)
            offset += chunk
        }

        assertEquals(maxBytes, accumulator.size)
        assertTrue(accumulator.shouldProbeEof())
        assertFalse(accumulator.appendByte(0x7F))
        assertEquals(maxBytes, accumulator.size)
        assertSame(accumulator.backingArray, accumulator.toByteArray())
        assertContentEquals(payload, accumulator.toByteArray())
    }
}

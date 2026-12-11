package app.linkpoint.core.io

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Seam #6 §7: the ByteCursor contract — the design's golden vectors
 * (computed with python3 struct on literal byte strings), the
 * truncation contract, and duplicate()/absolute-read equivalence
 * with the ByteBuffer cursors this class replaces.
 */
class ByteCursorTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun goldenVectorsLittleEndian() {
        assertEquals(0x04030201, ByteCursor(bytes(0x01, 0x02, 0x03, 0x04)).u32LE().toInt())
        assertEquals(65535, ByteCursor(bytes(0xFF, 0xFF)).u16LE()) // unsigned — a missed and 0xFF reads -1
        val f = ByteCursor(bytes(0x00, 0x00, 0xC8, 0x42)).f32LE()
        assertEquals(100.0f, f)
        assertEquals(0x42C80000, f.toBits())
        val negZero = ByteCursor(bytes(0x00, 0x00, 0x00, 0x80)).f32LE()
        assertEquals(0x80000000.toInt(), negZero.toBits()) // the sign bit survives toBits/fromBits
    }

    @Test fun goldenVectorsBigEndian() {
        assertEquals(0x01020304, ByteCursor(bytes(0x01, 0x02, 0x03, 0x04)).s32BE())
        val d = ByteCursor(bytes(0x3F, 0xF0, 0, 0, 0, 0, 0, 0)).f64BE()
        assertEquals(1.0, d)
        assertEquals(0x3FF0000000000000L, d.toBits())
        assertEquals(0x0001020304050607L, ByteCursor(bytes(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07)).u64BE())
        assertEquals(0x0706050403020100L, ByteCursor(bytes(0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07)).u64LE())
    }

    @Test fun signedReadsSignExtend() {
        assertEquals(-1, ByteCursor(bytes(0xFF)).s8())
        assertEquals(255, ByteCursor(bytes(0xFF)).u8())
        assertEquals(-1, ByteCursor(bytes(0xFF, 0xFF)).s16LE())
        assertEquals(-1, ByteCursor(bytes(0xFF, 0xFF)).s16BE())
        assertEquals(-1, ByteCursor(bytes(0xFF, 0xFF, 0xFF, 0xFF)).s32LE())
        assertEquals(-1, ByteCursor(bytes(0xFF, 0xFF, 0xFF, 0xFF)).s32BE())
        assertEquals(0xFFFFFFFFL, ByteCursor(bytes(0xFF, 0xFF, 0xFF, 0xFF)).u32BE())
    }

    @Test fun roundTripSweepBothOrders() {
        val rnd = Random(0x5EED)
        repeat(200) {
            val v32 = rnd.nextInt()
            val le = ByteArray(4) { i -> (v32 ushr (8 * i)).toByte() }
            val be = ByteArray(4) { i -> (v32 ushr (8 * (3 - i))).toByte() }
            assertEquals(v32, ByteCursor(le).s32LE())
            assertEquals(v32, ByteCursor(be).s32BE())
            val v64 = rnd.nextLong()
            val le8 = ByteArray(8) { i -> (v64 ushr (8 * i)).toByte() }
            val be8 = ByteArray(8) { i -> (v64 ushr (8 * (7 - i))).toByte() }
            assertEquals(v64, ByteCursor(le8).u64LE())
            assertEquals(v64, ByteCursor(be8).u64BE())
            val f = Float.fromBits(v32)
            assertEquals(f.toBits(), ByteCursor(le).f32LE().toBits())
            assertEquals(f.toBits(), ByteCursor(be).f32BE().toBits())
            val d = Double.fromBits(v64)
            assertEquals(d.toBits(), ByteCursor(le8).f64LE().toBits())
            assertEquals(d.toBits(), ByteCursor(be8).f64BE().toBits())
        }
    }

    @Test fun truncationThrowsIllegalArgumentWithTheCallSitesMessage() {
        val wire = ByteCursor(bytes(1, 2, 3), truncatedMessage = "Truncated message")
        val e1 = assertFailsWith<IllegalArgumentException> { wire.u32LE() }
        assertEquals("Truncated message", e1.message)
        val llsd = ByteCursor(ByteArray(0), truncatedMessage = "Truncated LLSD")
        val e2 = assertFailsWith<IllegalArgumentException> { llsd.u8() }
        assertEquals("Truncated LLSD", e2.message)
        val e3 = assertFailsWith<IllegalArgumentException> { ByteCursor(bytes(1, 2)).bytes(3) }
        assertEquals("Truncated", e3.message) // the default
        assertFailsWith<IllegalArgumentException> { ByteCursor(bytes(1, 2)).bytes(-1) }
    }

    @Test fun limitBoundsEveryRead() {
        val c = ByteCursor(bytes(1, 2, 3, 4), limit = 2)
        assertEquals(2, c.remaining)
        assertFailsWith<IllegalArgumentException> { c.u32LE() }
        assertEquals(2, c.remaining) // a truncated read consumes nothing (ByteBuffer's atomicity)
        assertEquals(0x0201, c.u16LE())
        assertEquals(0, c.remaining)
        assertFailsWith<IllegalArgumentException> { c.peekByteAt(2) }
    }

    @Test fun peekByteAtIsAbsoluteAndDoesNotMove() {
        val c = ByteCursor(bytes(10, 20, 30))
        assertEquals(30, c.peekByteAt(2))
        assertEquals(10, c.peekByteAt(0))
        assertEquals(0, c.pos)
        assertEquals(10, c.u8())
        assertEquals(20, c.peekByteAt(1))
    }

    @Test fun copySharesTheArrayButNotThePosition() {
        val c = ByteCursor(bytes(1, 2, 3, 4))
        assertEquals(1, c.u8())
        val dup = c.copy()
        assertEquals(1, dup.pos)
        assertEquals(2, dup.u8())
        assertEquals(1, c.pos) // the original did not move with its copy
        assertEquals(2, c.u8())
        assertTrue(dup.data === c.data)
    }

    @Test fun bytesCopiesAndAdvances() {
        val c = ByteCursor(bytes(9, 8, 7, 6))
        val out = c.bytes(3)
        assertEquals(listOf(9, 8, 7), out.map { it.toInt() })
        assertEquals(3, c.pos)
        out[0] = 0
        assertEquals(9, c.data[0].toInt()) // the copy is independent of the source array
        assertEquals(6, c.u8())
    }

    @Test fun skipAndSliceStartAdvanceAndGuard() {
        val c = ByteCursor(bytes(10, 20, 30, 40, 50), truncatedMessage = "Truncated message")
        c.skip(2)
        assertEquals(2, c.pos)
        assertEquals(3, c.remaining)
        val start = c.sliceStart(2)
        assertEquals(2, start)
        assertEquals(4, c.pos)
        assertEquals(30, c.data[start].toInt() and 0xFF)
        assertEquals(40, c.data[start + 1].toInt() and 0xFF)
        val e1 = assertFailsWith<IllegalArgumentException> { c.skip(2) }
        assertEquals("Truncated message", e1.message)
        assertEquals(4, c.pos) // atomicity preserved on error
        assertFailsWith<IllegalArgumentException> { c.skip(-1) }
        assertFailsWith<IllegalArgumentException> { c.sliceStart(2) }
        assertFailsWith<IllegalArgumentException> { c.sliceStart(-1) }
        assertEquals(4, c.pos)
    }
}

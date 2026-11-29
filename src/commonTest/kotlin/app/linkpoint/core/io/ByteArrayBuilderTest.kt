package app.linkpoint.core.io

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotSame

/** Seam #9 §6 V1: the ByteArrayBuilder contract. */
class ByteArrayBuilderTest {

    @Test fun emptyBuilderProducesAnEmptyArray() {
        val b = ByteArrayBuilder()
        assertEquals(0, b.size)
        assertEquals(0, b.toByteArray().size)
    }

    @Test fun writesTrackSizeExactlyAndKeepOnlyTheLowByte() {
        val b = ByteArrayBuilder()
        b.writeByte(0x1FF) // low 8 bits only, like ByteArrayOutputStream.write
        b.writeBytes(byteArrayOf(1, 2, 3))
        b.writeBytes(byteArrayOf(9, 8, 7, 6), 1, 2)
        assertEquals(6, b.size)
        assertContentEquals(byteArrayOf(-1, 1, 2, 3, 8, 7), b.toByteArray())
    }

    @Test fun growthPastTheInitialCapacityIsTransparent() {
        val b = ByteArrayBuilder(4)
        val data = ByteArray(300) { (it * 7).toByte() }
        b.writeBytes(data)
        assertEquals(300, b.size)
        assertContentEquals(data, b.toByteArray())
    }

    @Test fun toByteArrayReturnsIndependentCopies() {
        val b = ByteArrayBuilder()
        b.writeBytes(byteArrayOf(1, 2, 3))
        val first = b.toByteArray()
        val second = b.toByteArray()
        assertNotSame(first, second)
        assertContentEquals(first, second)
        first[0] = 99
        assertEquals(1, b.toByteArray()[0]) // mutating a copy does not reach the builder
        b.writeByte(4)
        assertEquals(3, second.size) // nor do later writes reach an earlier copy
    }
}

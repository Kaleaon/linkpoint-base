package app.linkpoint.core.llsd

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Seam #6: LlsdBinary in commonMain. Pins the value-model change of
 * its seam-#1 ride-along — binary and notation 'u' values are the
 * common [Uuid], matching the XML [Llsd] model — and the truncation
 * contract ("Truncated LLSD" / "Truncated LLSD data", thrown
 * directly now that no BufferUnderflowException is wrapped).
 */
class LlsdBinaryCommonTest {

    private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private val uuidBytes = byteArrayOf(
        0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(),
        0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xAB.toByte(), 0xCD.toByte(), 0xEF.toByte(),
    )
    private val uuid = Uuid.fromString("01234567-89ab-cdef-0123-456789abcdef")

    @Test fun binaryUuidYieldsTheCommonUuid() {
        val p = LlsdBinary.parse(byteArrayOf('u'.code.toByte()) + uuidBytes)
        assertEquals(uuid, p.value)
        assertTrue(p.value is Uuid)
        assertEquals(17, p.end)
    }

    @Test fun notationUuidYieldsTheCommonUuid() {
        val text = "{'id':u01234567-89ab-cdef-0123-456789abcdef}"
        val p = LlsdBinary.parse(text.toByteArray(Charsets.US_ASCII))
        val m = p.value as Map<*, *>
        assertEquals(uuid, m["id"])
        assertEquals(text.length, p.end)
    }

    @Test fun binaryScalarsAndContainers() {
        val i = LlsdBinary.parse(byteArrayOf('i'.code.toByte()) + be32(0x01020304))
        assertEquals(0x01020304, i.value)
        val r = LlsdBinary.parse(byteArrayOf('r'.code.toByte()) + byteArrayOf(0x3F, 0xF0.toByte(), 0, 0, 0, 0, 0, 0))
        assertEquals(1.0, r.value)
        val arr = LlsdBinary.parse(
            byteArrayOf('['.code.toByte()) + be32(2) +
                byteArrayOf('1'.code.toByte()) +
                byteArrayOf('s'.code.toByte()) + be32(2) + "hi".toByteArray(Charsets.US_ASCII) +
                byteArrayOf(']'.code.toByte()),
        )
        assertEquals(listOf(true, "hi"), arr.value)
    }

    @Test fun sentinelHeaderIsSkipped() {
        val data = "<? llsd/binary ?>\n".toByteArray(Charsets.US_ASCII) + byteArrayOf('1'.code.toByte())
        assertEquals(true, LlsdBinary.parse(data).value)
    }

    @Test fun truncationMessagesAreExact() {
        val e1 = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(byteArrayOf('i'.code.toByte(), 0, 1)) }
        assertEquals("Truncated LLSD", e1.message)
        val e2 = assertFailsWith<IllegalArgumentException> {
            LlsdBinary.parse(byteArrayOf('b'.code.toByte()) + be32(10) + byteArrayOf(1, 2))
        }
        assertEquals("Truncated LLSD data", e2.message)
        val e3 = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(byteArrayOf('u'.code.toByte(), 1, 2, 3)) }
        assertEquals("Truncated LLSD", e3.message)
    }
}

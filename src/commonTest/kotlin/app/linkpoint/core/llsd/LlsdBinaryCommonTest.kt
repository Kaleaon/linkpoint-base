package app.linkpoint.core.llsd

import app.linkpoint.base.Uuid
import app.linkpoint.core.scene.LlMesh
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
        val p = LlsdBinary.parse(text.encodeToByteArray())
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
                byteArrayOf('s'.code.toByte()) + be32(2) + "hi".encodeToByteArray() +
                byteArrayOf(']'.code.toByte()),
        )
        assertEquals(listOf(true, "hi"), arr.value)
    }

    @Test fun sentinelHeaderIsSkipped() {
        val data = "<? llsd/binary ?>\n".encodeToByteArray() + byteArrayOf('1'.code.toByte())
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

    private fun nestedBinaryArrays(depth: Int): ByteArray {
        val out = ByteArray(depth * 6 + 1)
        for (i in 0 until depth) {
            val o = i * 5
            out[o] = '['.code.toByte()
            out[o + 4] = 1
        }
        out[depth * 5] = '!'.code.toByte()
        for (i in 0 until depth) {
            out[depth * 5 + 1 + i] = ']'.code.toByte()
        }
        return out
    }

    private fun nestedBinaryMaps(depth: Int): ByteArray {
        val open = byteArrayOf('{'.code.toByte()) + be32(1) + byteArrayOf('k'.code.toByte()) + be32(1) + byteArrayOf('a'.code.toByte())
        val out = ByteArray(depth * open.size + 1 + depth)
        for (i in 0 until depth) {
            open.copyInto(out, i * open.size)
        }
        out[depth * open.size] = '!'.code.toByte()
        for (i in 0 until depth) {
            out[depth * open.size + 1 + i] = '}'.code.toByte()
        }
        return out
    }

    private fun nestedBinaryMixed(depth: Int): ByteArray {
        val openArr = byteArrayOf('['.code.toByte()) + be32(1)
        val openMap = byteArrayOf('{'.code.toByte()) + be32(1) + byteArrayOf('k'.code.toByte()) + be32(1) + byteArrayOf('a'.code.toByte())
        val parts = ArrayList<ByteArray>(depth * 2 + 1)
        for (i in 0 until depth) parts += if (i % 2 == 0) openMap else openArr
        parts += byteArrayOf('!'.code.toByte())
        for (i in depth - 1 downTo 0) parts += byteArrayOf((if (i % 2 == 0) '}' else ']').code.toByte())
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            p.copyInto(out, pos)
            pos += p.size
        }
        return out
    }

    @Test fun binaryNestingDepthLimitEnforced() {
        val eArr = assertFailsWith<IllegalArgumentException> {
            LlsdBinary.parse(nestedBinaryArrays(LlsdBinary.MAX_NESTING_DEPTH + 1))
        }
        assertEquals("LLSD nesting depth exceeded", eArr.message)

        val eMap = assertFailsWith<IllegalArgumentException> {
            LlsdBinary.parse(nestedBinaryMaps(LlsdBinary.MAX_NESTING_DEPTH + 1))
        }
        assertEquals("LLSD nesting depth exceeded", eMap.message)

        val eMixed = assertFailsWith<IllegalArgumentException> {
            LlsdBinary.parse(nestedBinaryMixed(LlsdBinary.MAX_NESTING_DEPTH + 1))
        }
        assertEquals("LLSD nesting depth exceeded", eMixed.message)
    }

    @Test fun notationNestingDepthLimitEnforced() {
        val deepMap = ("{'a':".repeat(LlsdBinary.MAX_NESTING_DEPTH + 1) + "!" + "}".repeat(LlsdBinary.MAX_NESTING_DEPTH + 1)).encodeToByteArray()
        val eMap = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(deepMap) }
        assertEquals("LLSD nesting depth exceeded", eMap.message)

        val deepArrInMap = ("{'a':" + "[".repeat(LlsdBinary.MAX_NESTING_DEPTH) + "!" + "]".repeat(LlsdBinary.MAX_NESTING_DEPTH) + "}").encodeToByteArray()
        val eArrInMap = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(deepArrInMap) }
        assertEquals("LLSD nesting depth exceeded", eArrInMap.message)

        val deepArr = ("[".repeat(LlsdBinary.MAX_NESTING_DEPTH + 1) + "!" + "]".repeat(LlsdBinary.MAX_NESTING_DEPTH + 1)).encodeToByteArray()
        val eArr = assertFailsWith<IllegalArgumentException> { LlsdNotation(deepArr, 0).parseTop() }
        assertEquals("LLSD nesting depth exceeded", eArr.message)

        val mixedOpen = buildString {
            for (i in 0 until LlsdBinary.MAX_NESTING_DEPTH + 1) append(if (i % 2 == 0) "{'a':" else "[")
            append("!")
            for (i in LlsdBinary.MAX_NESTING_DEPTH downTo 0) append(if (i % 2 == 0) "}" else "]")
        }.encodeToByteArray()
        val eMixed = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(mixedOpen) }
        assertEquals("LLSD nesting depth exceeded", eMixed.message)
    }

    @Test fun validNestingWithinLimitParsesCleanly() {
        val maxDepth = LlsdBinary.MAX_NESTING_DEPTH
        val binArr = LlsdBinary.parse(nestedBinaryArrays(maxDepth))
        assertTrue(binArr.value is List<*>)

        val binMap = LlsdBinary.parse(nestedBinaryMaps(maxDepth))
        assertTrue(binMap.value is Map<*, *>)

        val binMixed = LlsdBinary.parse(nestedBinaryMixed(maxDepth))
        assertTrue(binMixed.value is Map<*, *>)

        val notationMap = ("{'a':".repeat(maxDepth) + "!" + "}".repeat(maxDepth)).encodeToByteArray()
        assertTrue(LlsdBinary.parse(notationMap).value is Map<*, *>)

        val notationArr = ("{'a':" + "[".repeat(maxDepth - 1) + "!" + "]".repeat(maxDepth - 1) + "}").encodeToByteArray()
        assertTrue(LlsdBinary.parse(notationArr).value is Map<*, *>)
    }

    @Test fun craftedDeepPayloadsDoNotOverflowStack() {
        // Binary LLSD: 10,000 nested 1-element arrays (50,001 bytes)
        val bin = ByteArray(10_000 * 5 + 1).apply {
            for (i in 0 until 10_000) {
                this[i * 5] = '['.code.toByte()
                this[i * 5 + 4] = 1
            }
            this[10_000 * 5] = '!'.code.toByte()
        }
        // Notation LLSD: 10,000 nested maps (50,001 bytes)
        val notation = ("{'a':".repeat(10_000) + "!").encodeToByteArray()

        assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(bin) }
        assertFailsWith<IllegalArgumentException> { LlMesh.decode(bin) }
        assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(notation) }
        assertFailsWith<IllegalArgumentException> { LlMesh.decode(notation) }
    }
}

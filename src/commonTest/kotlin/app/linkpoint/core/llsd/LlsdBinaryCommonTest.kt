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

    private val uuidBytes =
        byteArrayOf(
            0x01,
            0x23,
            0x45,
            0x67,
            0x89.toByte(),
            0xAB.toByte(),
            0xCD.toByte(),
            0xEF.toByte(),
            0x01,
            0x23,
            0x45,
            0x67,
            0x89.toByte(),
            0xAB.toByte(),
            0xCD.toByte(),
            0xEF.toByte(),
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
        val arr =
            LlsdBinary.parse(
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
        val e2 =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(byteArrayOf('b'.code.toByte()) + be32(10) + byteArrayOf(1, 2))
            }
        assertEquals("Truncated LLSD data", e2.message)
        val e3 = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(byteArrayOf('u'.code.toByte(), 1, 2, 3)) }
        assertEquals("Truncated LLSD", e3.message)
    }

    @Test fun binaryHighBytesPreserveSignedCharWrapSemantics() {
        val e80 = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(byteArrayOf(0x80.toByte())) }
        assertEquals("Unknown LLSD type '\uFF80'", e80.message)

        val eFF = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(byteArrayOf(0xFF.toByte())) }
        assertEquals("Unknown LLSD type '\uFFFF'", eFF.message)

        // High byte in container terminator positions should produce the container error, not a Char range error.
        val badArrayClose =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(byteArrayOf('['.code.toByte()) + be32(0) + byteArrayOf(0x80.toByte()))
            }
        assertEquals("Missing ]", badArrayClose.message)

        val badMapKey =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(byteArrayOf('{'.code.toByte()) + be32(1) + byteArrayOf(0xFF.toByte()))
            }
        assertEquals("Expected map key", badMapKey.message)

        val badMapClose =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(byteArrayOf('{'.code.toByte()) + be32(0) + byteArrayOf(0x80.toByte()))
            }
        assertEquals("Missing }", badMapClose.message)
    }

    @Test fun notationHighBytesPreserveSignedCharWrapSemantics() {
        // '{' followed by 0x80 is not notation; it falls through to binary map parsing (and fails with truncation).
        val nonNotation =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(byteArrayOf('{'.code.toByte(), 0x80.toByte()))
            }
        assertEquals("Truncated LLSD", nonNotation.message)

        // High byte encountered where a notation value is expected should format the wrapped Char.
        val unexpected80 =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(
                    byteArrayOf(
                        '{'.code.toByte(),
                        '\''.code.toByte(),
                        'a'.code.toByte(),
                        '\''.code.toByte(),
                        ':'.code.toByte(),
                        0x80.toByte(),
                        '}'.code.toByte(),
                    ),
                )
            }
        assertEquals("Unexpected '\uFF80' in LLSD notation", unexpected80.message)

        val unexpectedFF =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(
                    byteArrayOf(
                        '{'.code.toByte(),
                        '\''.code.toByte(),
                        'a'.code.toByte(),
                        '\''.code.toByte(),
                        ':'.code.toByte(),
                        0xFF.toByte(),
                        '}'.code.toByte(),
                    ),
                )
            }
        assertEquals("Unexpected '\uFFFF' in LLSD notation", unexpectedFF.message)

        // High byte in word(): 0xFF ('\uFFFF', non-letter) stops word(), while 0x80 ('\uFF80', Unicode Lo) is consumed just like Int.toChar().
        val wordFollowedByFF =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(
                    "{'b':[true".encodeToByteArray() + byteArrayOf(0xFF.toByte(), ']'.code.toByte(), '}'.code.toByte()),
                )
            }
        assertEquals("Unexpected '\uFFFF' in LLSD notation", wordFollowedByFF.message)

        val wordFollowedBy80 =
            LlsdBinary.parse(
                "{'b':[true".encodeToByteArray() + byteArrayOf(0x80.toByte(), ']'.code.toByte(), '}'.code.toByte()),
            )
        assertEquals(mapOf("b" to listOf(true)), wordFollowedBy80.value)

        // High byte terminating a notation number stops scanning cleanly and formats the wrapped Char.
        val numberFollowedByHighByte =
            assertFailsWith<IllegalArgumentException> {
                LlsdBinary.parse(
                    "{'n':[i42".encodeToByteArray() + byteArrayOf(0x80.toByte(), ']'.code.toByte(), '}'.code.toByte()),
                )
            }
        assertEquals("Unexpected '\uFF80' in LLSD notation", numberFollowedByHighByte.message)
    }

    private fun nestedBinaryArrays(
        depth: Int,
        closed: Boolean = true,
    ): ByteArray {
        val headerSize = depth * 5
        val tailSize = if (closed) 1 + depth else 1
        return ByteArray(headerSize + tailSize).apply {
            for (i in 0 until depth) {
                this[i * 5] = '['.code.toByte()
                this[i * 5 + 4] = 1
            }
            this[headerSize] = '!'.code.toByte()
            if (closed) {
                for (i in 0 until depth) {
                    this[headerSize + 1 + i] = ']'.code.toByte()
                }
            }
        }
    }

    private fun nestedBinaryMaps(
        depth: Int,
        closed: Boolean = true,
    ): ByteArray {
        // Each map entry: '{' + be32(1) + 'k' + be32(1) + 'a' = 11 bytes
        val entrySize = 11
        val headerSize = depth * entrySize
        val tailSize = if (closed) 1 + depth else 1
        return ByteArray(headerSize + tailSize).apply {
            for (i in 0 until depth) {
                val base = i * entrySize
                this[base] = '{'.code.toByte()
                this[base + 4] = 1
                this[base + 5] = 'k'.code.toByte()
                this[base + 9] = 1
                this[base + 10] = 'a'.code.toByte()
            }
            this[headerSize] = '!'.code.toByte()
            if (closed) {
                for (i in 0 until depth) {
                    this[headerSize + 1 + i] = '}'.code.toByte()
                }
            }
        }
    }

    private fun nestedBinaryMixed(depth: Int): ByteArray {
        val out = ArrayList<Byte>(depth * 11 + depth + 1)
        val closers = ArrayList<Byte>(depth)
        for (i in 0 until depth) {
            if (i % 2 == 0) {
                out.add('{'.code.toByte())
                be32(1).forEach { out.add(it) }
                out.add('k'.code.toByte())
                be32(1).forEach { out.add(it) }
                out.add('a'.code.toByte())
                closers.add('}'.code.toByte())
            } else {
                out.add('['.code.toByte())
                be32(1).forEach { out.add(it) }
                closers.add(']'.code.toByte())
            }
        }
        out.add('!'.code.toByte())
        for (i in closers.lastIndex downTo 0) {
            out.add(closers[i])
        }
        return out.toByteArray()
    }

    @Test fun deeplyNestedBinaryArraysThrowIllegalArgumentException() {
        // 10,000 nested 1-element arrays (50,001 bytes)
        val bin = nestedBinaryArrays(10_000, closed = false)
        val e1 = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(bin) }
        assertEquals("LLSD nesting depth exceeded", e1.message)
        val e2 = assertFailsWith<IllegalArgumentException> { LlMesh.decode(bin) }
        assertEquals("LLSD nesting depth exceeded", e2.message)
    }

    @Test fun deeplyNestedBinaryMapsThrowIllegalArgumentException() {
        val bin = nestedBinaryMaps(10_000, closed = false)
        val e = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(bin) }
        assertEquals("LLSD nesting depth exceeded", e.message)
    }

    @Test fun deeplyNestedBinaryMixedContainersThrowIllegalArgumentException() {
        val bin = nestedBinaryMixed(LlsdBinary.MAX_NESTING_DEPTH + 1)
        val e = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(bin) }
        assertEquals("LLSD nesting depth exceeded", e.message)
    }

    @Test fun deeplyNestedNotationMapsThrowIllegalArgumentException() {
        // 10,000 nested notation maps (50,001 bytes)
        val notation = ("{'a':".repeat(10_000) + "!").encodeToByteArray()
        val e1 = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(notation) }
        assertEquals("LLSD nesting depth exceeded", e1.message)
        val e2 = assertFailsWith<IllegalArgumentException> { LlMesh.decode(notation) }
        assertEquals("LLSD nesting depth exceeded", e2.message)
    }

    @Test fun deeplyNestedNotationArraysThrowIllegalArgumentException() {
        val notation = ("{'a':" + "[".repeat(10_000) + "!").encodeToByteArray()
        val e = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(notation) }
        assertEquals("LLSD nesting depth exceeded", e.message)
    }

    @Test fun deeplyNestedNotationMixedContainersThrowIllegalArgumentException() {
        val sb = StringBuilder()
        val closers = StringBuilder()
        for (i in 0..LlsdBinary.MAX_NESTING_DEPTH) {
            if (i % 2 == 0) {
                sb.append("{'a':")
                closers.append('}')
            } else {
                sb.append('[')
                closers.append(']')
            }
        }
        sb.append('!')
        sb.append(closers.reverse())
        val e = assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(sb.toString().encodeToByteArray()) }
        assertEquals("LLSD nesting depth exceeded", e.message)
    }

    @Test fun validShallowAndBoundaryNestedPayloadsParseCleanly() {
        val shallowBin = nestedBinaryMixed(8)
        val parsedShallowBin = LlsdBinary.parse(shallowBin)
        assertTrue(parsedShallowBin.value is Map<*, *>)

        val atLimitBinArray = nestedBinaryArrays(LlsdBinary.MAX_NESTING_DEPTH, closed = true)
        assertTrue(LlsdBinary.parse(atLimitBinArray).value is List<*>)
        assertFailsWith<IllegalArgumentException> {
            LlsdBinary.parse(nestedBinaryArrays(LlsdBinary.MAX_NESTING_DEPTH + 1, closed = true))
        }

        val atLimitBinMap = nestedBinaryMaps(LlsdBinary.MAX_NESTING_DEPTH, closed = true)
        assertTrue(LlsdBinary.parse(atLimitBinMap).value is Map<*, *>)
        assertFailsWith<IllegalArgumentException> {
            LlsdBinary.parse(nestedBinaryMaps(LlsdBinary.MAX_NESTING_DEPTH + 1, closed = true))
        }

        val atLimitNotation =
            (
                "{'a':".repeat(LlsdBinary.MAX_NESTING_DEPTH) + "!" + "}".repeat(LlsdBinary.MAX_NESTING_DEPTH)
            ).encodeToByteArray()
        assertTrue(LlsdBinary.parse(atLimitNotation).value is Map<*, *>)
        val overLimitNotation =
            (
                "{'a':".repeat(LlsdBinary.MAX_NESTING_DEPTH + 1) + "!" + "}".repeat(LlsdBinary.MAX_NESTING_DEPTH + 1)
            ).encodeToByteArray()
        assertFailsWith<IllegalArgumentException> { LlsdBinary.parse(overLimitNotation) }
    }
}

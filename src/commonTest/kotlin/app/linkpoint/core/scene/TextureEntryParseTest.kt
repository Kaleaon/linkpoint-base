package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.WireWriter
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TextureEntryParseTest {
    private val defaultTex = Uuid(0x1122334455667788L, 0x0102030405060708L)
    private val altTex = Uuid(0x2233445566778899L, 0x1020304050607080L)

    private fun writeFaceBitfield(
        writer: WireWriter,
        faces: Collection<Int>,
    ) {
        if (faces.isEmpty()) {
            writer.u8(0)
            return
        }
        val maxFace = faces.max()
        val byteCount = (maxFace / 7) + 1
        val groups = IntArray(byteCount)
        for (face in faces) {
            groups[face / 7] = groups[face / 7] or (1 shl (face % 7))
        }
        for (i in byteCount - 1 downTo 0) {
            val cont = if (i > 0) 0x80 else 0
            writer.u8(cont or groups[i])
        }
    }

    private fun defaultOnlyPayload(includeGlow: Boolean = true): ByteArray {
        val w = WireWriter()
        w.uuid(defaultTex).u8(0)
        // Inverted RGBA: (255 - 255, 255 - 128, 255 - 64, 255 - 255) -> (1.0, ~0.502, ~0.251, 1.0)
        w.bytes(byteArrayOf(0, 127, 191.toByte(), 0)).u8(0)
        w.f32(2f).u8(0)
        w.f32(3f).u8(0)
        w.u16(16384).u8(0) // offsetU ~ 0.5
        w.u16(0).u8(0) // offsetV = 0
        w.u16(8192).u8(0) // rotation = PI / 2
        w.u8(0x20 or 0x05 or (2 shl 6)).u8(0) // fullbright=true, bump=5, shiny=2
        w.u8(0x01 or (1 shl 1)).u8(0) // hasMedia=true, texGen=1
        if (includeGlow) {
            w.u8(51).u8(0) // glow = 0.2
        }
        return w.toByteArray()
    }

    @Test
    fun defaultOnlyFastPathUsesEmptyMapAndPreservesValues() {
        val te = assertNotNull(TextureEntry.parse(defaultOnlyPayload()))
        assertTrue(te.explicitFaces.isEmpty())
        assertSame(emptyMap<Int, FaceAppearance>().keys, te.explicitFaces)
        assertSame(te.default, te.face(0))
        assertSame(te.default, te.face(42))

        val d = te.default
        assertEquals(defaultTex, d.textureId)
        assertClose(1f, d.color[0])
        assertClose(128f / 255f, d.color[1])
        assertClose(64f / 255f, d.color[2])
        assertClose(1f, d.color[3])
        assertClose(2f, d.repeatU)
        assertClose(3f, d.repeatV)
        assertClose(16384f / 32767f, d.offsetU)
        assertClose(0f, d.offsetV)
        assertClose((PI / 2.0).toFloat(), d.rotation, 1e-3f)
        assertTrue(d.fullbright)
        assertEquals(5, d.bump)
        assertEquals(2, d.shiny)
        assertTrue(d.hasMedia)
        assertEquals(1, d.texGen)
        assertClose(51f / 255f, d.glow)
    }

    @Test
    fun sparseSingleSectionOverridesOnlyAllocateAffectedFaces() {
        val w = WireWriter()
        // Textures: override faces 0 and 2 together
        w.uuid(defaultTex)
        writeFaceBitfield(w, listOf(0, 2))
        w.uuid(altTex)
        w.u8(0)
        // Colors: default only
        w.bytes(byteArrayOf(0, 0, 0, 0)).u8(0)
        // Repeats U/V: default only
        w
            .f32(1f)
            .u8(0)
            .f32(1f)
            .u8(0)
        // Offsets U/V, rotation: default only
        w
            .u16(0)
            .u8(0)
            .u16(0)
            .u8(0)
            .u16(0)
            .u8(0)
        // Material: override face 5 only (fullbright + bump=3 + shiny=1)
        w.u8(0)
        writeFaceBitfield(w, listOf(5))
        w.u8(0x20 or 3 or (1 shl 6))
        w.u8(0)
        // Media: default only
        w.u8(0).u8(0)
        // Glow: override face 2 only
        w.u8(0)
        writeFaceBitfield(w, listOf(2))
        w.u8(255)
        w.u8(0)

        val te = assertNotNull(TextureEntry.parse(w.toByteArray()))
        assertEquals(listOf(0, 2, 5), te.explicitFaces.toList())
        assertEquals(altTex, te.face(0).textureId)
        assertClose(0f, te.face(0).glow)
        assertEquals(altTex, te.face(2).textureId)
        assertClose(1f, te.face(2).glow)
        assertEquals(defaultTex, te.face(5).textureId)
        assertTrue(te.face(5).fullbright)
        assertEquals(3, te.face(5).bump)
        assertEquals(1, te.face(5).shiny)
        assertFalse(te.face(1).fullbright)
        assertSame(te.default, te.face(1))
    }

    @Test
    fun multiByteAndHighFaceBitfieldsAbove63AreSupported() {
        val w = WireWriter()
        // Textures: override faces 9 (2-byte), 62 (9-byte), 63 (10-byte, bit 63), 64 and 70 (high fallback)
        w.uuid(defaultTex)
        writeFaceBitfield(w, listOf(9, 62))
        w.uuid(altTex)
        writeFaceBitfield(w, listOf(63, 64, 70))
        w.uuid(altTex)
        w.u8(0)
        // Colors: override face 64 with red (inverted: 0, 255, 255, 0)
        w.bytes(byteArrayOf(0, 0, 0, 0))
        writeFaceBitfield(w, listOf(64))
        w.bytes(byteArrayOf(0, 255.toByte(), 255.toByte(), 0))
        w.u8(0)
        // Repeats U/V
        w
            .f32(1f)
            .u8(0)
            .f32(1f)
            .u8(0)
        // Offsets U/V, rotation
        w
            .u16(0)
            .u8(0)
            .u16(0)
            .u8(0)
            .u16(0)
            .u8(0)
        // Material
        w.u8(0).u8(0)
        // Media: override face 70 with media+texGen=2
        w.u8(0)
        writeFaceBitfield(w, listOf(70))
        w.u8(0x01 or (2 shl 1))
        w.u8(0)
        // Glow: multi-byte zero terminator (10 bytes of 0x80 x9 + 0x00) should end section cleanly
        w.u8(0)
        repeat(9) { w.u8(0x80) }
        w.u8(0x00)

        val te = assertNotNull(TextureEntry.parse(w.toByteArray()))
        assertEquals(listOf(9, 62, 63, 64, 70), te.explicitFaces.toList())
        assertEquals(altTex, te.face(9).textureId)
        assertEquals(altTex, te.face(62).textureId)
        assertEquals(altTex, te.face(63).textureId)
        assertEquals(altTex, te.face(64).textureId)
        assertEquals(altTex, te.face(70).textureId)
        assertClose(1f, te.face(64).color[0])
        assertClose(0f, te.face(64).color[1])
        assertClose(0f, te.face(64).color[2])
        assertTrue(te.face(70).hasMedia)
        assertEquals(2, te.face(70).texGen)
        assertFalse(te.face(63).hasMedia)
    }

    @Test
    fun missingOptionalGlowSectionDefaultsGlowToZero() {
        val te = assertNotNull(TextureEntry.parse(defaultOnlyPayload(includeGlow = false)))
        assertTrue(te.explicitFaces.isEmpty())
        assertSame(emptyMap<Int, FaceAppearance>().keys, te.explicitFaces)
        assertClose(0f, te.default.glow)
    }

    @Test
    fun shortAndTruncatedPayloadsPreserveNullAndExceptionContracts() {
        assertNull(TextureEntry.parse(ByteArray(0)))
        assertNull(TextureEntry.parse(ByteArray(15)))

        // Truncated default value (16-byte texture + 0x00 + only 2 bytes of 4-byte color)
        val truncatedDefault =
            WireWriter()
                .uuid(defaultTex)
                .u8(0)
                .u8(1)
                .u8(2)
                .toByteArray()
        assertFailsWith<IllegalArgumentException> { TextureEntry.parse(truncatedDefault) }

        // Truncated override value after 1-byte non-zero bitfield
        val truncatedOverride =
            WireWriter()
                .uuid(defaultTex)
                .u8(0x01)
                .bytes(ByteArray(8))
                .toByteArray()
        assertFailsWith<IllegalArgumentException> { TextureEntry.parse(truncatedOverride) }

        // Truncated override value after wide (>9 byte) non-zero bitfield
        val w = WireWriter().uuid(defaultTex)
        writeFaceBitfield(w, listOf(64))
        w.bytes(ByteArray(4))
        assertFailsWith<IllegalArgumentException> { TextureEntry.parse(w.toByteArray()) }
    }

    @Test
    fun parsesFromNonZeroSliceOffsets() {
        val payload = defaultOnlyPayload()
        val wrapped = ByteArray(7 + payload.size + 5) { 0x7F.toByte() }
        payload.copyInto(wrapped, destinationOffset = 7)

        val te = assertNotNull(TextureEntry.parse(wrapped, start = 7, length = payload.size))
        assertEquals(defaultTex, te.default.textureId)
        assertTrue(te.explicitFaces.isEmpty())
        assertSame(emptyMap<Int, FaceAppearance>().keys, te.explicitFaces)
    }

    private fun assertClose(
        expected: Float,
        actual: Float,
        tolerance: Float = 1e-4f,
    ) {
        assertTrue(abs(expected - actual) <= tolerance, "Expected $expected ± $tolerance but was $actual")
    }
}

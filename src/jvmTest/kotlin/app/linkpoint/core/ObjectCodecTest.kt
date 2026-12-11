package app.linkpoint.core

import app.linkpoint.core.mock.*
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.toJava
import app.linkpoint.core.scene.*
import app.linkpoint.base.Uuid
import org.junit.Assert.*
import org.junit.Test

/** Encode an object with the fixture encoders, decode it with the viewer's decoders, compare. */
class ObjectCodecTest {
    private val params = PrimParams(
        pathCurve = 0x20, profileCurve = 0x11, pathBegin = 0.1f, pathEnd = 0.9f, pathScaleX = 0.75f, pathScaleY = 0.5f,
        shearX = 0.1f, shearY = -0.2f, twist = 0.3f, twistBegin = -0.1f, radiusOffset = 0.2f, taperX = 0.25f, taperY = -0.5f,
        revolutions = 2.5f, skew = 0.15f, profileBegin = 0.2f, profileEnd = 0.8f, profileHollow = 0.4f,
    )

    private fun check(o: SimObject, spec: ObjectSpec) {
        assertEquals(spec.localId, o.localId); assertEquals(spec.fullId, o.fullId); assertEquals(spec.pcode, o.pcode)
        assertEquals(spec.position.x, o.position.x, 1e-4f); assertEquals(spec.scale.z, o.scale.z, 1e-4f)
        val p = o.params; val e = spec.params
        assertEquals(e.pathCurve, p.pathCurve); assertEquals(e.profileCurve, p.profileCurve)
        for ((a, b) in listOf(e.pathBegin to p.pathBegin, e.pathEnd to p.pathEnd, e.pathScaleX to p.pathScaleX, e.pathScaleY to p.pathScaleY,
            e.shearX to p.shearX, e.shearY to p.shearY, e.twist to p.twist, e.twistBegin to p.twistBegin, e.radiusOffset to p.radiusOffset,
            e.taperX to p.taperX, e.taperY to p.taperY, e.revolutions to p.revolutions, e.skew to p.skew,
            e.profileBegin to p.profileBegin, e.profileEnd to p.profileEnd, e.profileHollow to p.profileHollow)) assertEquals(a, b, 0.011f)
    }

    private fun spec(extra: ObjectSpec.() -> Unit = {}) = ObjectSpec(
        77, fullId = Uuid(5L, 77L), position = Vec3(10f, 20f, 30f), rotation = Quat.aroundZ(0.8f), scale = Vec3(1f, 2f, 3f), params = params,
        textureEntry = Wire.textureEntry(FaceSpec(Uuid(1L, 2L), floatArrayOf(0.2f, 0.4f, 0.6f, 1f), repeatU = 2f), mapOf(2 to FaceSpec(color = floatArrayOf(1f, 0f, 0f, 0.5f), fullbright = true, glow = 0.5f))),
        sculpt = Uuid(8L, 8L) to 5, text = "label", particles = Wire.particleBlock(textureId = Uuid(9L, 9L)),
    ).also(extra)

    @Test fun fullAndCompressedUpdatesAgree() {
        val s = spec()
        for ((id, body) in listOf(Msg.ObjectUpdate to ObjectPackets.full(s), Msg.ObjectUpdateCompressed to ObjectPackets.compressed(s))) {
            val o = (ObjectDecoder.decode(id, body).single() as ObjectChange.Full).obj
            check(o, s)
            assertEquals("label", o.text)
            assertEquals(Uuid(8L, 8L), o.sculpt!!.assetId); assertEquals(SculptKind.MESH, o.sculpt!!.kind)
            assertEquals(Uuid(9L, 9L), o.particles!!.textureId)
            val te = o.textures!!
            assertEquals(Uuid(1L, 2L), te.face(0).textureId); assertEquals(2f, te.face(0).repeatU, 1e-4f)
            assertEquals(0.5f, te.face(2).color[3], 0.01f); assertTrue(te.face(2).fullbright); assertFalse(te.face(0).fullbright)
            assertEquals(0.5f, te.face(2).glow, 0.01f)
            // Rotation about Z by 0.8 rad survives the packed-quaternion encoding.
            assertEquals(0.8, 2 * Math.asin(o.rotation.z.toDouble()), 1e-3)
        }
    }

    @Test fun parentedObjectsAndAvatars() {
        val child = (ObjectDecoder.decode(Msg.ObjectUpdateCompressed, ObjectPackets.compressed(spec { })).single() as ObjectChange.Full).obj
        assertEquals(0L, child.parentId)
        val linked = ObjectSpec(5, parent = 3, position = Vec3(1f, 0f, 2f))
        assertEquals(3L, (ObjectDecoder.decode(Msg.ObjectUpdateCompressed, ObjectPackets.compressed(linked)).single() as ObjectChange.Full).obj.parentId)
        assertEquals(3L, (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(linked)).single() as ObjectChange.Full).obj.parentId)
        val av = ObjectSpec(9, pcode = PCode.AVATAR, position = Vec3(4f, 5f, 6f))
        val o = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(av)).single() as ObjectChange.Full).obj
        assertTrue(o.isAvatar); assertEquals(5f, o.position.y, 1e-4f)
    }

    @Test fun textureEntryFaceBitfieldsSpanBytes() {
        // Faces beyond 7 need a two-byte bitfield.
        val te = TextureEntry.parse(Wire.textureEntry(FaceSpec(), mapOf(9 to FaceSpec(color = floatArrayOf(0f, 1f, 0f, 1f)), 3 to FaceSpec(color = floatArrayOf(0f, 1f, 0f, 1f)))))!!
        assertEquals(1f, te.face(9).color[1], 0.01f); assertEquals(1f, te.face(3).color[1], 0.01f); assertEquals(1f, te.face(4).color[0], 0.01f)
    }

    @Test fun terseObjectAndAvatarUpdatesDecodeFromSlices() {
        val objBody = ObjectPackets.terse(localId = 42, pos = Vec3(10f, 20f, 30f), rot = Quat.aroundZ(0.5f), avatar = false)
        val objMotion = ObjectDecoder.decode(Msg.ImprovedTerseObjectUpdate, objBody).single() as ObjectChange.Motion
        assertEquals(42L, objMotion.localId)
        assertFalse(objMotion.isAvatar)
        assertEquals(10f, objMotion.position.x, 1e-4f)
        assertEquals(20f, objMotion.position.y, 1e-4f)
        assertEquals(30f, objMotion.position.z, 1e-4f)
        assertNull(objMotion.textures)

        val avBody = ObjectPackets.terse(localId = 99, pos = Vec3(1f, 2f, 3f), rot = Quat.IDENTITY, avatar = true)
        val avMotion = ObjectDecoder.decode(Msg.ImprovedTerseObjectUpdate, avBody).single() as ObjectChange.Motion
        assertEquals(99L, avMotion.localId)
        assertTrue(avMotion.isAvatar)
        assertEquals(2f, avMotion.position.y, 1e-4f)

        // Terse packet with a texture entry payload (4-byte prefix + TextureEntry) and multiple objects.
        val teBytes = Wire.textureEntry(FaceSpec(Uuid(3L, 4L), floatArrayOf(1f, 1f, 1f, 1f)))
        val prefixedTe = ByteArray(4 + teBytes.size)
        teBytes.copyInto(prefixedTe, 4)
        val data1 = app.linkpoint.core.net.WireWriter().u32(101).u8(0).u8(0).vec3(4f, 5f, 6f).bytes(ByteArray(6))
            .u16(32768).u16(32768).u16(32768).u16(65535).toByteArray()
        val data2 = app.linkpoint.core.net.WireWriter().u32(102).u8(0).u8(1).bytes(ByteArray(16)).vec3(7f, 8f, 9f).bytes(ByteArray(6))
            .u16(32768).u16(32768).u16(32768).u16(65535).toByteArray()
        val multiTerse = app.linkpoint.core.net.WireWriter().u64(0).u16(0).u8(2)
            .bin1(data1).bin2(prefixedTe)
            .bin1(data2).bin2(ByteArray(0))
            .toByteArray()
        val changes = ObjectDecoder.decode(Msg.ImprovedTerseObjectUpdate, multiTerse)
        assertEquals(2, changes.size)
        val m1 = changes[0] as ObjectChange.Motion
        val m2 = changes[1] as ObjectChange.Motion
        assertEquals(101L, m1.localId)
        assertEquals(Uuid(3L, 4L), m1.textures!!.face(0).textureId)
        assertEquals(102L, m2.localId)
        assertTrue(m2.isAvatar)
        assertEquals(9f, m2.position.z, 1e-4f)
        assertNull(m2.textures)
    }

    @Test fun multiObjectFullAndCompressedUseNonZeroSliceOffsets() {
        val s1 = spec { }
        val s2 = ObjectSpec(
            88, fullId = Uuid(6L, 88L), position = Vec3(40f, 50f, 60f), rotation = Quat.aroundZ(0.4f), scale = Vec3(2f, 3f, 4f),
            params = params, text = "second", sculpt = Uuid(7L, 7L) to 5,
        )
        val full1 = ObjectPackets.full(s1)
        val full2 = ObjectPackets.full(s2)
        val fullMulti = full1.copyOfRange(0, 10) + byteArrayOf(2) + full1.copyOfRange(11, full1.size) + full2.copyOfRange(11, full2.size)
        val fullDecoded = ObjectDecoder.decode(Msg.ObjectUpdate, fullMulti)
        assertEquals(2, fullDecoded.size)
        assertEquals(77L, (fullDecoded[0] as ObjectChange.Full).obj.localId)
        assertEquals("second", (fullDecoded[1] as ObjectChange.Full).obj.text)
        assertEquals(88L, (fullDecoded[1] as ObjectChange.Full).obj.localId)

        val comp1 = ObjectPackets.compressed(s1)
        val comp2 = ObjectPackets.compressed(s2)
        val compMulti = comp1.copyOfRange(0, 10) + byteArrayOf(2) + comp1.copyOfRange(11, comp1.size) + comp2.copyOfRange(11, comp2.size)
        val compDecoded = ObjectDecoder.decode(Msg.ObjectUpdateCompressed, compMulti)
        assertEquals(2, compDecoded.size)
        assertEquals(77L, (compDecoded[0] as ObjectChange.Full).obj.localId)
        assertEquals("second", (compDecoded[1] as ObjectChange.Full).obj.text)
        assertEquals(88L, (compDecoded[1] as ObjectChange.Full).obj.localId)
    }

    @Test fun malformedObjectSliceBoundsAreDroppedSafely() {
        // Oversized bin2 length in compressed update.
        val truncatedCompressed = app.linkpoint.core.net.WireWriter().u64(0).u16(0).u8(1).u32(0).u16(500).bytes(ByteArray(8)).toByteArray()
        assertTrue(ObjectDecoder.decode(Msg.ObjectUpdateCompressed, truncatedCompressed).isEmpty())

        // Oversized bin1 length in terse update.
        val truncatedTerse = app.linkpoint.core.net.WireWriter().u64(0).u16(0).u8(1).u8(200).bytes(ByteArray(4)).toByteArray()
        assertTrue(ObjectDecoder.decode(Msg.ImprovedTerseObjectUpdate, truncatedTerse).isEmpty())
    }
}

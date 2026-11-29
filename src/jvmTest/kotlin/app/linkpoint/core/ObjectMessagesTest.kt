package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.scene.PARAMS_RENDER_MATERIAL
import app.linkpoint.core.scene.parseRenderMaterialParams
import app.linkpoint.core.scene.renderMaterialPayload
import org.junit.Assert.*
import org.junit.Test

/**
 * Byte-exact encoding of the object-edit builders (message_template.msg:
 * ObjectAdd Medium 1, ObjectExtraParams Low 99, ObjectDelete Low 89 — all
 * Zerocoded). These builders are what the live 0x80 probe drives; the layout
 * is pinned here so a field-order slip fails in the unit suite, not on the grid.
 */
class ObjectMessagesTest {
    private val agent = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val session = Uuid.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa")
    private val nullUuid = Uuid(0, 0)

    @Test fun agentUpdateBodyIsTemplateShape() {
        // F269.1: AgentUpdate High 4 is 114 bytes — AgentData 32 + two packed LLQuaternions 24 + State 1 +
        // CameraCentre 12 + three camera axes 36 + Far 4 + ControlFlags 4 + Flags 1. Camera centre at 57,
        // ControlFlags at 109, Flags at 113. A template LLQuaternion is 12 bytes on the wire (packed x/y/z,
        // w implied); F268.1's 122-byte "correction" was a regression, reverted here.
        val out = Messages.agentUpdate(agent, session, cameraX = 100f, cameraY = 128f, cameraZ = 25f, controlFlags = 0x02L)
        assertEquals(Msg.AgentUpdate, out.id)
        assertFalse(out.reliable)
        assertEquals(114, out.body.size)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f) // BodyRotation packed (0,0,0), w implied 1
        assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f) // HeadRotation packed identity
        assertEquals(0, r.u8()) // State
        assertEquals(100f, r.f32(), 0f); assertEquals(128f, r.f32(), 0f); assertEquals(25f, r.f32(), 0f) // CameraCentre at 57
        assertEquals(1f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f) // CameraAtAxis
        assertEquals(0f, r.f32(), 0f); assertEquals(1f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f) // CameraLeftAxis
        assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(1f, r.f32(), 0f) // CameraUpAxis
        assertEquals(128f, r.f32(), 0f) // Far
        assertEquals(0x02L, r.u32()) // ControlFlags at 109
        assertEquals(0, r.u8()) // Flags at 113
        assertEquals(0, r.remaining)
    }

    @Test fun agentUpdateBodyYawIsPacked() {
        // A 90-degree yaw packs as (0, 0, sin 45°) — w = cos 45° is implied, never written.
        val out = Messages.agentUpdate(agent, session, bodyYaw = (Math.PI / 2).toFloat())
        val r = WireReader(out.body)
        r.uuid(); r.uuid()
        assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f)
        assertEquals(0.70710678f, r.f32(), 1e-6f)
    }

    @Test fun objectAddDefaultsAreTheBuildFloatersBox() {
        val out = Messages.objectAdd(agent, session, rayEndX = 130f, rayEndY = 128f, rayEndZ = 25f)
        assertEquals(Msg.ObjectAdd, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(nullUuid, r.uuid()) // GroupID
        assertEquals(9, r.u8()) // PCode: prim
        assertEquals(3, r.u8()) // Material: wood
        assertEquals(0L, r.u32()) // AddFlags
        assertEquals(16, r.u8()) // PathCurve: straight
        assertEquals(0, r.u8()) // ProfileCurve: square
        assertEquals(0, r.u16()) // PathBegin
        assertEquals(100, r.u16()) // PathEnd: full
        assertEquals(100, r.u8()) // PathScaleX
        assertEquals(100, r.u8()) // PathScaleY
        assertEquals(0, r.u8()) // PathShearX
        assertEquals(0, r.u8()) // PathShearY
        assertEquals(0, r.u8()) // PathTwist
        assertEquals(0, r.u8()) // PathTwistBegin
        assertEquals(0, r.u8()) // PathRadiusOffset
        assertEquals(0, r.u8()) // PathTaperX
        assertEquals(0, r.u8()) // PathTaperY
        assertEquals(67, r.u8()) // PathRevolutions: ~1.0 in 0.015 quanta
        assertEquals(0, r.u8()) // PathSkew
        assertEquals(0, r.u16()) // ProfileBegin
        assertEquals(100, r.u16()) // ProfileEnd: full
        assertEquals(0, r.u16()) // ProfileHollow
        assertEquals(1, r.u8()) // BypassRaycast
        assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f) // RayStart
        assertEquals(130f, r.f32(), 0f); assertEquals(128f, r.f32(), 0f); assertEquals(25f, r.f32(), 0f) // RayEnd
        assertEquals(nullUuid, r.uuid()) // RayTargetID
        assertEquals(0, r.u8()) // RayEndIsIntersection
        assertEquals(0.5f, r.f32(), 0f); assertEquals(0.5f, r.f32(), 0f); assertEquals(0.5f, r.f32(), 0f) // Scale
        assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f); assertEquals(0f, r.f32(), 0f) // Rotation: a template LLQuaternion is 12 bytes, packed (F269.2)
        assertEquals(0, r.u8()) // State
        assertEquals(0, r.remaining)
    }

    @Test fun objectExtraParamsCarriesTheRenderMaterialPayload() {
        val material = Uuid.fromString("12345678-1234-4123-8123-123456789abc")
        val payload = renderMaterialPayload(mapOf(0 to material, 3 to material))
        assertEquals(mapOf(0 to material, 3 to material), parseRenderMaterialParams(payload)) // encoder/decoder round-trip
        val out = Messages.objectExtraParams(agent, session, 42L, PARAMS_RENDER_MATERIAL, true, payload)
        assertEquals(Msg.ObjectExtraParams, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(1, r.u8()) // one ObjectData block
        assertEquals(42L, r.u32()) // ObjectLocalID
        assertEquals(0x80, r.u16()) // ParamType: PARAMS_RENDER_MATERIAL
        assertTrue(r.bool()) // ParamInUse
        assertEquals(payload.size.toLong(), r.u32()) // ParamSize
        assertEquals(payload.size, r.u8()) // ParamData Variable 1 length
        assertArrayEquals(payload, r.bytes(payload.size))
        assertEquals(0, r.remaining)
    }

    @Test fun objectDeleteListsLocalIds() {
        val out = Messages.objectDelete(agent, session, listOf(7L, 8L))
        assertEquals(Msg.ObjectDelete, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertFalse(r.bool()) // Force
        assertEquals(2, r.u8())
        assertEquals(7L, r.u32())
        assertEquals(8L, r.u32())
        assertEquals(0, r.remaining)
    }
}

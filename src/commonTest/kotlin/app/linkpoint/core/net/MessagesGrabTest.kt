package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * U-60 golden-byte tests for the text-shell verbs: the ObjectGrab /
 * ObjectGrabUpdate / ObjectDeGrab trio, the landmark CreateInventoryItem
 * and TeleportLandmarkRequest. Every byte is decoded back with WireReader
 * against the message template's block order — nothing is asserted from
 * the writer's own shape alone.
 */
class MessagesGrabTest {

    private val agent = Uuid(11L, 22L)
    private val session = Uuid(33L, 44L)
    private val objectId = Uuid(55L, 66L)

    private fun surface() = Messages.GrabSurfaceInfo(
        uvCoord = floatArrayOf(0.25f, 0.5f, 0f),
        stCoord = floatArrayOf(0.1f, 0.2f, 0f),
        faceIndex = 3,
        position = floatArrayOf(128f, 128f, 30f),
        normal = floatArrayOf(0f, 0f, 1f),
        binormal = floatArrayOf(1f, 0f, 0f),
    )

    private fun assertSurface(r: WireReader, expected: Messages.GrabSurfaceInfo) {
        assertContentEquals(expected.uvCoord, r.vec3())
        assertContentEquals(expected.stCoord, r.vec3())
        assertEquals(expected.faceIndex, r.s32())
        assertContentEquals(expected.position, r.vec3())
        assertContentEquals(expected.normal, r.vec3())
        assertContentEquals(expected.binormal, r.vec3())
    }

    @Test fun objectGrabDefaultHasNoSurfaceEntries() {
        val out = Messages.objectGrab(agent, session, 500L)
        assertEquals(Msg.ObjectGrab, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(500L, r.u32())
        assertContentEquals(floatArrayOf(0f, 0f, 0f), r.vec3())
        assertEquals(0, r.u8())
        assertEquals(0, r.remaining)
    }

    @Test fun objectGrabRoundTripsOneSurfaceEntry() {
        val s = surface()
        val out = Messages.objectGrab(agent, session, 501L, grabOffset = floatArrayOf(1f, 2f, 3f), surface = s)
        assertEquals(Msg.ObjectGrab, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(501L, r.u32())
        assertContentEquals(floatArrayOf(1f, 2f, 3f), r.vec3())
        assertEquals(1, r.u8())
        assertSurface(r, s)
        assertEquals(0, r.remaining)
    }

    @Test fun objectGrabUpdateCarriesFullIdAndTime() {
        val s = surface()
        val out = Messages.objectGrabUpdate(
            agent, session, objectId,
            grabOffsetInitial = floatArrayOf(0f, 0f, 0f),
            grabPosition = floatArrayOf(129f, 128f, 30f),
            timeSinceLastMs = 42L, surface = s,
        )
        assertEquals(Msg.ObjectGrabUpdate, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(objectId, r.uuid())
        assertContentEquals(floatArrayOf(0f, 0f, 0f), r.vec3())
        assertContentEquals(floatArrayOf(129f, 128f, 30f), r.vec3())
        assertEquals(42L, r.u32())
        assertEquals(1, r.u8())
        assertSurface(r, s)
        assertEquals(0, r.remaining)
    }

    @Test fun objectDeGrabMirrorsTheGrabShape() {
        val s = surface()
        val out = Messages.objectDeGrab(agent, session, 502L, s)
        assertEquals(Msg.ObjectDeGrab, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(502L, r.u32())
        assertEquals(1, r.u8())
        assertSurface(r, s)
        assertEquals(0, r.remaining)
    }

    @Test fun grabSurfaceInfoZeroIsOneZeroedEntry() {
        val out = Messages.objectGrab(agent, session, 503L, surface = Messages.GrabSurfaceInfo.ZERO)
        val r = WireReader(out.body)
        r.uuid(); r.uuid(); r.u32(); r.vec3()
        assertEquals(1, r.u8())
        assertSurface(r, Messages.GrabSurfaceInfo.ZERO)
        assertEquals(0, r.remaining)
    }

    @Test fun teleportLandmarkRequestCarriesTheItemId() {
        val landmark = Uuid(77L, 88L)
        val out = Messages.teleportLandmark(agent, session, landmark)
        assertEquals(Msg.TeleportLandmarkRequest, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(landmark, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun createLandmarkItemShape() {
        val folder = Uuid(99L, 100L)
        val out = Messages.createInventoryItem(
            agent, session, folder, Uuid.ZERO, 0x7FFFFFFF, 3, 3, 0, "Home Base", "my spot",
        )
        assertEquals(Msg.CreateInventoryItem, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(0L, r.u32()) // CallbackID
        assertEquals(folder, r.uuid())
        assertEquals(Uuid.ZERO, r.uuid())
        assertEquals(0x7FFFFFFFL, r.u32())
        assertEquals(3, r.u8()) // Type = AT_LANDMARK
        assertEquals(3, r.u8()) // InvType = IT_LANDMARK
        assertEquals(0, r.u8()) // WearableType
        assertEquals("Home Base", r.str1())
        assertEquals("my spot", r.str1())
        assertEquals(0, r.remaining)
    }
}

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Received
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.MaterialOverride
import app.linkpoint.core.scene.ObjectSound
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.ParticleParams
import app.linkpoint.core.scene.SceneStore
import app.linkpoint.core.scene.SoundFlags
import app.linkpoint.core.scene.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneStoreIndexTest {

    private fun particleBlock(targetId: Uuid = Uuid.ZERO): ByteArray {
        val w = WireWriter()
        w.u32(1).u32(1).u8(ParticleParams.PATTERN_EXPLODE)
        w.u16(0).u16(0).u8(0).u8(0)
        w.u16(128).u16(0).u16(256).u16(512).u8(3)
        repeat(3) { w.u16(256 * 128) }
        repeat(3) { w.u16(256 * 128) }
        w.uuid(Uuid(3L, 4L)).uuid(targetId)
        w.u32(0x103).u16(256 * 2)
        w.bytes(byteArrayOf(-1, 0, 0, -1)).bytes(byteArrayOf(0, 0, -1, 0))
        w.u8(32).u8(32).u8(64).u8(64)
        return w.toByteArray()
    }

    private fun sendFull(store: SceneStore, spec: ObjectSpec) {
        store.applyAndReport(Received(Msg.ObjectUpdate, ObjectPackets.full(spec)))
    }

    private fun sendTerse(store: SceneStore, localId: Long, pos: Vec3, avatar: Boolean = false) {
        store.applyAndReport(Received(Msg.ImprovedTerseObjectUpdate, ObjectPackets.terse(localId, pos, avatar = avatar)))
    }

    private fun sendKill(store: SceneStore, vararg ids: Long) {
        store.applyAndReport(Received(Msg.KillObject, ObjectPackets.kill(ids.toList())))
    }

    @Test
    fun fullInsertsPopulateAllSecondaryIndexes() {
        val store = SceneStore()
        val avatarId = Uuid(1L, 10L)
        val attId = Uuid(1L, 11L)
        val soundObjId = Uuid(1L, 12L)
        val particleObjId = Uuid(1L, 13L)
        val grassObjId = Uuid(1L, 14L)

        sendFull(store, ObjectSpec(localId = 10, fullId = avatarId, pcode = PCode.AVATAR, position = Vec3(10f, 10f, 20f)))
        sendFull(store, ObjectSpec(localId = 11, fullId = attId, parent = 10, pcode = PCode.PRIM, position = Vec3(0f, 0f, 0f)))
        sendFull(
            store,
            ObjectSpec(
                localId = 12,
                fullId = soundObjId,
                position = Vec3(20f, 10f, 20f),
                sound = ObjectSound(Uuid(9L, 1L), 0.7f, SoundFlags.LOOP, 15f),
            ),
        )
        sendFull(
            store,
            ObjectSpec(
                localId = 13,
                fullId = particleObjId,
                position = Vec3(30f, 10f, 20f),
                particles = particleBlock(avatarId),
            ),
        )
        sendFull(store, ObjectSpec(localId = 14, fullId = grassObjId, pcode = PCode.GRASS, position = Vec3(40f, 10f, 20f)))

        assertEquals(5, store.size)
        assertEquals(10L, store.findByFullId(avatarId)?.localId)
        assertEquals(11L, store.findByFullId(attId)?.localId)
        assertEquals(12L, store.findByFullId(soundObjId)?.localId)
        assertEquals(13L, store.findByFullId(particleObjId)?.localId)
        assertEquals(14L, store.findByFullId(grassObjId)?.localId)
        assertNull(store.findByFullId(Uuid(99L, 99L)))

        assertEquals(listOf(12L), store.withSound().map { it.localId })
        assertEquals(listOf(13L), store.withParticles().map { it.localId })
        assertEquals(listOf(14L), store.withGrass().map { it.localId })
        assertEquals(listOf(11L), store.withAttachments().map { it.localId })
        assertTrue(store.isAttachment(store.get(11L)!!))
        assertFalse(store.isAttachment(store.get(12L)!!))
    }

    @Test
    fun inPlaceFullReplacementsRemoveStaleIndexEntries() {
        val store = SceneStore()
        val av1 = Uuid(1L, 1L)
        val av2 = Uuid(1L, 2L)
        val oldFull = Uuid(2L, 100L)
        val newFull = Uuid(2L, 200L)

        sendFull(store, ObjectSpec(localId = 1, fullId = av1, pcode = PCode.AVATAR, position = Vec3(1f, 1f, 1f)))
        sendFull(store, ObjectSpec(localId = 2, fullId = av2, pcode = PCode.AVATAR, position = Vec3(2f, 2f, 2f)))

        // Start as a grass object attached to av1, carrying both sound and particles.
        sendFull(
            store,
            ObjectSpec(
                localId = 50,
                fullId = oldFull,
                parent = 1,
                pcode = PCode.GRASS,
                position = Vec3(0f, 0f, 0f),
                sound = ObjectSound(Uuid(9L, 50L), 0.5f, SoundFlags.LOOP, 10f),
                particles = particleBlock(),
            ),
        )
        assertEquals(50L, store.findByFullId(oldFull)?.localId)
        assertEquals(listOf(50L), store.withSound().map { it.localId })
        assertEquals(listOf(50L), store.withParticles().map { it.localId })
        assertEquals(listOf(50L), store.withGrass().map { it.localId })
        assertEquals(listOf(50L), store.withAttachments().map { it.localId })

        // Replace in place: new fullId, reparented to av2, plain prim, no sound, no particles.
        sendFull(
            store,
            ObjectSpec(
                localId = 50,
                fullId = newFull,
                parent = 2,
                pcode = PCode.PRIM,
                position = Vec3(0f, 0f, 0f),
            ),
        )
        assertNull(store.findByFullId(oldFull))
        assertEquals(50L, store.findByFullId(newFull)?.localId)
        assertTrue(store.withSound().isEmpty())
        assertTrue(store.withParticles().isEmpty())
        assertTrue(store.withGrass().isEmpty())
        assertEquals(listOf(50L), store.withAttachments().map { it.localId })

        // Unparent object 50 (parent = 0): no longer an attachment.
        sendFull(store, ObjectSpec(localId = 50, fullId = newFull, parent = 0, pcode = PCode.PRIM, position = Vec3(5f, 5f, 5f)))
        assertTrue(store.withAttachments().isEmpty())
        assertFalse(store.isAttachment(store.get(50L)!!))
    }

    @Test
    fun motionUpdatesPreserveSecondaryIndexesAndUpdatePosition() {
        val store = SceneStore()
        val objFullId = Uuid(3L, 30L)
        sendFull(
            store,
            ObjectSpec(
                localId = 30,
                fullId = objFullId,
                position = Vec3(1f, 2f, 3f),
                sound = ObjectSound(Uuid(9L, 30L), 0.9f, SoundFlags.LOOP, 25f),
                particles = particleBlock(),
            ),
        )

        sendTerse(store, localId = 30, pos = Vec3(50f, 60f, 70f))

        val moved = store.findByFullId(objFullId)
        assertNotNull(moved)
        assertEquals(50f, moved!!.position.x, 1e-3f)
        assertEquals(60f, moved.position.y, 1e-3f)
        assertEquals(70f, moved.position.z, 1e-3f)
        assertEquals(50f, store.withSound().single().position.x, 1e-3f)
        assertEquals(50f, store.withParticles().single().position.x, 1e-3f)
    }

    @Test
    fun outOfOrderParentAndChildArrivalAndKillStayConsistent() {
        val store = SceneStore()
        val avatarUuid = Uuid(4L, 100L)
        val childUuid = Uuid(4L, 101L)

        // Child attachment arrives BEFORE parent avatar.
        sendFull(store, ObjectSpec(localId = 101, fullId = childUuid, parent = 100, position = Vec3(0f, 0f, 0f)))
        assertTrue(store.withAttachments().isEmpty())
        assertFalse(store.isAttachment(store.get(101L)!!))

        // Parent avatar arrives: child immediately appears in withAttachments().
        sendFull(store, ObjectSpec(localId = 100, fullId = avatarUuid, pcode = PCode.AVATAR, position = Vec3(10f, 10f, 20f)))
        assertEquals(listOf(101L), store.withAttachments().map { it.localId })
        assertTrue(store.isAttachment(store.get(101L)!!))

        // Parent avatar is killed BEFORE child: child disappears from withAttachments().
        sendKill(store, 100L)
        assertNull(store.findByFullId(avatarUuid))
        assertTrue(store.withAttachments().isEmpty())
        assertFalse(store.isAttachment(store.get(101L)!!))

        // Parent avatar re-arrives: child appears again.
        sendFull(store, ObjectSpec(localId = 100, fullId = avatarUuid, pcode = PCode.AVATAR, position = Vec3(12f, 12f, 20f)))
        assertEquals(listOf(101L), store.withAttachments().map { it.localId })

        // Child is killed: attachments empty again.
        sendKill(store, 101L)
        assertNull(store.findByFullId(childUuid))
        assertTrue(store.withAttachments().isEmpty())
    }

    @Test
    fun pendingMaterialOverridesResolveOnArrivalAndClearOnKill() {
        val store = SceneStore()
        val override = MaterialOverride(metallicFactor = 0.5f)

        // Override arrives before object.
        store.applyOverride(77L, listOf(0 to override))
        assertTrue(store.withMaterials().isEmpty())
        assertEquals(override, store.overridesFor(77L)?.get(0))

        // Object arrives: now returned by withMaterials().
        sendFull(store, ObjectSpec(localId = 77L, fullId = Uuid(7L, 77L), position = Vec3(1f, 2f, 3f)))
        assertEquals(listOf(77L), store.withMaterials().map { it.localId })

        // Object killed: override and index entry removed.
        sendKill(store, 77L)
        assertTrue(store.withMaterials().isEmpty())
        assertNull(store.overridesFor(77L))
    }

    @Test
    fun clearResetsAllIndexesAndOverrides() {
        val store = SceneStore()
        val avId = Uuid(8L, 1L)
        sendFull(store, ObjectSpec(localId = 1, fullId = avId, pcode = PCode.AVATAR, position = Vec3(1f, 1f, 1f)))
        sendFull(
            store,
            ObjectSpec(
                localId = 2,
                fullId = Uuid(8L, 2L),
                parent = 1,
                pcode = PCode.GRASS,
                position = Vec3(0f, 0f, 0f),
                sound = ObjectSound(Uuid(9L, 2L), 0.5f, SoundFlags.LOOP, 10f),
                particles = particleBlock(),
            ),
        )
        store.applyOverride(2L, listOf(0 to MaterialOverride(metallicFactor = 0.5f)))

        store.clear()

        assertEquals(0, store.size)
        assertNull(store.findByFullId(avId))
        assertTrue(store.withSound().isEmpty())
        assertTrue(store.withParticles().isEmpty())
        assertTrue(store.withGrass().isEmpty())
        assertTrue(store.withMaterials().isEmpty())
        assertTrue(store.withAttachments().isEmpty())
        assertNull(store.overridesFor(2L))
    }
}

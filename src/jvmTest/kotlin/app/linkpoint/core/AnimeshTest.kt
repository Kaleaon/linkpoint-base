package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Received
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.render.AvatarComplexityGatherer
import app.linkpoint.core.render.ComplexityProviders
import app.linkpoint.core.render.MeshCostData
import app.linkpoint.core.scene.AnimeshStore
import app.linkpoint.core.scene.AttachmentStore
import app.linkpoint.core.scene.AvatarAppearanceStore
import app.linkpoint.core.scene.ObjectChange
import app.linkpoint.core.scene.ObjectDecoder
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.SceneStore
import app.linkpoint.core.scene.Vec3
import org.junit.Assert.*
import org.junit.Test

/**
 * Animesh wire + store + ARC (U-58): the 0x70 extended-mesh block
 * decodes on both update paths, the store resolves children through
 * the linkset root, and attached animesh roots cost as control
 * avatars — never as plain attachments.
 *
 * Wire form (pinned official viewer cf586871, llprimitive.cpp:2273–
 * 2285 + lldatapacker.cpp:446–469): a single little-endian U32 of
 * flags; bit 0 is the animesh flag. A short or lying payload drops
 * the block, not the object.
 */
class AnimeshTest {

    private val agent = Uuid(100L, 1L)
    private val rootId = Uuid(5L, 77L)
    private val childId = Uuid(5L, 78L)
    private val meshId = Uuid(9L, 9L)

    private fun rootSpec(flags: Long, parent: Long = 0, state: Int = 0, extraParams: ByteArray? = null) = ObjectSpec(
        77, fullId = rootId, parent = parent, state = state,
        position = Vec3(0f, 0f, 1f), sculpt = meshId to 5, extendedMeshFlags = flags,
        extraParams = extraParams,
    )

    private fun childSpec() = ObjectSpec(
        78, fullId = childId, parent = 77, position = Vec3(0f, 0f, 0.5f),
    )

    private fun avatarSpec() = ObjectSpec(
        1, fullId = agent, pcode = PCode.AVATAR, position = Vec3(128f, 128f, 30f),
    )

    private fun providers() = ComplexityProviders(
        meshCosts = { MeshCostData(floatArrayOf(100f, 100f, 100f, 100f)) },
        textureSizes = { null },
    )

    private fun populatedScene(rootFlags: Long, withChild: Boolean, attached: Boolean): SceneStore {
        val scene = SceneStore()
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(avatarSpec())))
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(rootSpec(rootFlags, parent = if (attached) 1 else 0, state = 6))))
        if (withChild) scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(childSpec())))
        return scene
    }

    // ---- wire ----

    @Test fun fullAndCompressedUpdatesCarryExtendedMeshFlags() {
        for ((id, body) in listOf(
            Msg.ObjectUpdate to ObjectPackets.full(rootSpec(1L)),
            Msg.ObjectUpdateCompressed to ObjectPackets.compressed(rootSpec(1L)),
        )) {
            val o = (ObjectDecoder.decode(id, body).single() as ObjectChange.Full).obj
            assertEquals(1L, o.extendedMeshFlags)
            assertTrue(o.isAnimeshRoot)
        }
    }

    @Test fun objectsWithoutTheBlockHaveNoFlags() {
        val o = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(rootSpec(0L))).single() as ObjectChange.Full).obj
        assertEquals(0L, o.extendedMeshFlags)
        assertFalse(o.isAnimeshRoot)
    }

    @Test fun shortAndLyingPayloadsDropTheBlockNotTheObject() {
        // Declared length 2 < 4: the flag must not land.
        val short = WireWriter().u8(1).u16(0x70).u32(2).bytes(byteArrayOf(1, 0)).toByteArray()
        val o1 = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(rootSpec(0L, extraParams = short))).single() as ObjectChange.Full).obj
        assertEquals(0L, o1.extendedMeshFlags)
        // Declared length 8 but only 4 bytes present: runs past the buffer.
        val lying = WireWriter().u8(1).u16(0x70).u32(8).u32(1L).toByteArray()
        val o2 = (ObjectDecoder.decode(Msg.ObjectUpdate, ObjectPackets.full(rootSpec(0L, extraParams = lying))).single() as ObjectChange.Full).obj
        assertEquals(0L, o2.extendedMeshFlags)
    }

    // ---- store: child resolution through the linkset root ----

    @Test fun childArrivingBeforeRootCreatesNoRecordUntilRootArrives() {
        val scene = SceneStore()
        val store = AnimeshStore()
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(childSpec())))
        // The child alone cannot resolve a root: no record yet.
        assertFalse(store.noteObject(scene.get(78)!!, scene))
        assertFalse(store.isAnimesh(rootId))
        // The flagged root arrives: the record appears, and the child
        // is now a part of it.
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(rootSpec(1L))))
        assertTrue(store.noteObject(scene.get(77)!!, scene))
        assertTrue(store.isAnimesh(rootId))
        assertTrue(store.isAnimeshPart(scene.get(78)!!, scene))
    }

    @Test fun flagClearingOnRootRemovesTheRecord() {
        val scene = populatedScene(1L, withChild = true, attached = false)
        val store = AnimeshStore()
        store.noteObject(scene.get(77)!!, scene)
        assertTrue(store.isAnimesh(rootId))
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(rootSpec(0L))))
        assertTrue(store.noteObject(scene.get(77)!!, scene))
        assertFalse(store.isAnimesh(rootId))
        assertFalse(store.isAnimeshPart(scene.get(78)!!, scene))
    }

    @Test fun killRemovesTheRecord() {
        val scene = populatedScene(1L, withChild = true, attached = false)
        val store = AnimeshStore()
        store.noteObject(scene.get(77)!!, scene)
        assertTrue(store.isAnimesh(rootId))
        scene.process(Received(Msg.KillObject, ObjectPackets.kill(listOf(77L))))
        assertTrue(store.removeObject(77L))
        assertFalse(store.isAnimesh(rootId))
    }

    // ---- ARC: attached animesh roots are control avatars ----

    private fun gatherer(scene: SceneStore) = AvatarComplexityGatherer(
        scene, AvatarAppearanceStore({ null }), AttachmentStore({ null }),
    )

    @Test fun attachedAnimeshRootCostsAsControlAvatar() {
        // Flat 100-tri mesh at scale 1: volume 5*100 = 500, PLUS the
        // animesh base term for an animated root, (15.0/0.06)*5 = 1250
        // (AvatarComplexity.kt:334-336 — gated on isAnimatedObject &&
        // isAnimatedObjectRoot, not on rigged) → 1750; the animated-object
        // surcharge is +1000 → 2750; the plain child prim adds 20.
        // (F328.4: the first draft of this test omitted the +1250.)
        val scene = populatedScene(1L, withChild = true, attached = true)
        val breakdown = gatherer(scene).gather(agent, providers())
        assertEquals(1, breakdown.controlAvatars.size)
        assertEquals(rootId, breakdown.controlAvatars[0].objectId)
        assertEquals(2770, breakdown.controlAvatars[0].cost.cost)
        assertTrue(breakdown.attachments.isEmpty())
        // The control cost joins the owner's total (body parts are 0
        // with no appearance record).
        assertEquals(breakdown.bodyPartsCost + 2770L, breakdown.total)
        // The same root on its own — controlAvatarCost uses the same
        // descendants + attachmentCost as gather, so it must agree.
        assertEquals(2770, gatherer(scene).controlAvatarCost(scene.get(77)!!, providers()))
    }

    @Test fun attachedRootWithoutFlagCostsAsPlainAttachment() {
        val scene = populatedScene(0L, withChild = true, attached = true)
        val breakdown = gatherer(scene).gather(agent, providers())
        assertTrue(breakdown.controlAvatars.isEmpty())
        assertEquals(1, breakdown.attachments.size)
        assertEquals(520, breakdown.attachments[0].cost.cost)
    }

    @Test fun inWorldAnimeshHasNoAvatarTotalButHasItsOwnCost() {
        val scene = populatedScene(1L, withChild = true, attached = false)
        val breakdown = gatherer(scene).gather(agent, providers())
        assertTrue(breakdown.controlAvatars.isEmpty())
        assertTrue(breakdown.attachments.isEmpty())
        assertEquals(breakdown.bodyPartsCost.toLong(), breakdown.total)
        // Its own control-avatar cost is still computable for its own
        // render decision (1750 volume incl. the +1250 base term, +1000
        // surcharge, + 20 child).
        assertEquals(2770, gatherer(scene).controlAvatarCost(scene.get(77)!!, providers()))
    }
}

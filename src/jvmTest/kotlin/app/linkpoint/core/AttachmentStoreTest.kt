package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.scene.AttachmentPoint
import app.linkpoint.core.scene.AttachmentStore
import app.linkpoint.core.scene.AvatarSkeleton
import app.linkpoint.core.scene.LlMesh
import app.linkpoint.core.scene.RigBinding
import app.linkpoint.core.scene.SculptInfo
import app.linkpoint.core.scene.SimObject
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Attachment state at the store level (U-30): the two simulator sources that must
 * agree — AvatarAppearance's worn list (wholesale) and ObjectUpdate for the object
 * itself (parent + State byte) — plus the rig resolution against the AV-2 skeleton.
 */
class AttachmentStoreTest {
    private val agent = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val friend = Uuid.fromString("22222222-3333-4444-5555-666666666666")
    private val objA = Uuid.fromString("33333333-4444-5555-6666-777777777777")
    private val objB = Uuid.fromString("44444444-5555-6666-7777-888888888888")
    private val meshId = Uuid.fromString("55555555-6666-7777-8888-999999999999")
    private val itemId = Uuid.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa")

    private fun store(self: Uuid? = agent) = AttachmentStore { self }

    @Test fun appearanceAppliesWholesaleAndDropsUnknownPoints() {
        val s = store()
        assertTrue(s.applyAppearance(agent, listOf(objA to 6, objB to 32, Uuid(9, 9) to 99)))
        val worn = s.attachmentsFor(agent)
        assertEquals(2, worn.size)
        assertEquals(AttachmentPoint.RightHand, worn[6]!!.point)
        assertEquals(objA, worn[6]!!.objectId)
        assertEquals(0L, worn[6]!!.objectLocalId) // no ObjectUpdate yet
        assertEquals(AttachmentPoint.HudTopRight, worn[32]!!.point)
        // A second appearance replaces the set wholesale: objB is no longer worn.
        s.applyAppearance(agent, listOf(objA to 6))
        assertEquals(1, s.attachmentsFor(agent).size)
        assertTrue(s.applyAppearance(agent, emptyList()))
        assertTrue(s.attachmentsFor(agent).isEmpty())
    }

    @Test fun appearancePreservesLocalIdItemIdAndRigAcrossReapply() {
        val s = store()
        val rig = RigBinding(listOf("mPelvis"), intArrayOf(0), listOf(FloatArray(16)), null, FloatArray(16), null)
        s.applyAppearance(agent, listOf(objA to 6))
        s.applyObject(
            SimObject(localId = 7, fullId = objA, parentId = 1, state = 6, sculpt = SculptInfo(meshId, 5)),
            agent,
        )
        s.setRig(objA, rig)
        // Our own rez's item id arrives via noteRezzed before the echo.
        s.noteRezzed(2, itemId)
        s.applyAppearance(agent, listOf(objA to 6, objB to 2))
        val kept = s.attachment(agent, AttachmentPoint.RightHand)!!
        assertEquals(7L, kept.objectLocalId)
        assertTrue(kept.isRigged)
        assertEquals(meshId, kept.meshAssetId)
        assertSame(rig, kept.rig)
        val skull = s.attachment(agent, AttachmentPoint.Skull)!!
        assertEquals(itemId, skull.itemId) // pending rez matched by point, then forgotten
        assertNull(skull.rig)
        // The pending id is spent: a *new* object on the same point gets none.
        // (objB keeps its item id when re-applied — records survive a re-apply.)
        val objC = Uuid.fromString("77777777-8888-9999-aaaa-bbbbbbbbbbbb")
        s.applyAppearance(agent, listOf(objC to 2))
        assertNull(s.attachment(agent, AttachmentPoint.Skull)!!.itemId)
    }

    @Test fun pendingRezOnlyAppliesToSelf() {
        val s = store()
        s.noteRezzed(6, itemId)
        s.applyAppearance(friend, listOf(objA to 6))
        assertNull(s.attachment(friend, AttachmentPoint.RightHand)!!.itemId)
        s.applyAppearance(agent, listOf(objA to 6))
        assertEquals(itemId, s.attachment(agent, AttachmentPoint.RightHand)!!.itemId)
    }

    @Test fun objectUpdateMergesAndKnowsRiggedMesh() {
        val s = store()
        assertTrue(
            s.applyObject(
                SimObject(localId = 7, fullId = objA, parentId = 1, state = 6, sculpt = SculptInfo(meshId, 5)),
                agent,
            ),
        )
        val a = s.attachment(agent, AttachmentPoint.RightHand)!!
        assertEquals(7L, a.objectLocalId)
        assertEquals(objA, a.objectId)
        assertTrue(a.isRigged)
        assertEquals(meshId, a.meshAssetId)
        // A non-mesh sculpt is an attachment but not a rigged one.
        s.applyObject(
            SimObject(localId = 8, fullId = objB, parentId = 1, state = 2, sculpt = SculptInfo(meshId, 1)),
            agent,
        )
        val skull = s.attachment(agent, AttachmentPoint.Skull)!!
        assertFalse(skull.isRigged)
        assertNull(skull.meshAssetId)
        // A new mesh id voids the old rig; the same mesh id keeps it.
        val rig = RigBinding(listOf("mPelvis"), intArrayOf(0), listOf(FloatArray(16)), null, FloatArray(16), null)
        s.setRig(objA, rig)
        val otherMesh = Uuid.fromString("77777777-8888-9999-aaaa-bbbbbbbbbbbb")
        s.applyObject(
            SimObject(localId = 7, fullId = objA, parentId = 1, state = 6, sculpt = SculptInfo(otherMesh, 5)),
            agent,
        )
        assertNull(s.attachment(agent, AttachmentPoint.RightHand)!!.rig)
        s.setRig(objA, rig)
        s.applyObject(
            SimObject(localId = 7, fullId = objA, parentId = 1, state = 6, sculpt = SculptInfo(otherMesh, 5)),
            agent,
        )
        assertSame(rig, s.attachment(agent, AttachmentPoint.RightHand)!!.rig)
    }

    @Test fun objectUpdateIgnoresNonAttachmentsAndBadState() {
        val s = store()
        assertFalse(s.applyObject(SimObject(localId = 7, fullId = objA, parentId = 1, state = 6), null))
        assertTrue(s.attachmentsFor(agent).isEmpty())
        assertFalse(s.applyObject(SimObject(localId = 7, fullId = objA, parentId = 1, state = 99), agent))
        assertTrue(s.attachmentsFor(agent).isEmpty())
        assertFalse(s.applyObject(SimObject(localId = 7, fullId = null, parentId = 1, state = 6), agent))
        assertTrue(s.attachmentsFor(agent).isEmpty())
    }

    @Test fun removeObjectRemoveAgentAndClear() {
        val s = store()
        s.applyAppearance(agent, listOf(objA to 6, objB to 32))
        s.applyObject(SimObject(localId = 7, fullId = objA, parentId = 1, state = 6), agent)
        s.applyObject(SimObject(localId = 8, fullId = objB, parentId = 1, state = 32), agent)
        assertEquals(objA, s.attachmentByLocalId(7)!!.objectId)
        s.removeObject(7)
        assertNull(s.attachmentByLocalId(7))
        assertEquals(1, s.attachmentsFor(agent).size)
        s.removeAgent(agent)
        assertTrue(s.attachmentsFor(agent).isEmpty())
        s.applyAppearance(agent, listOf(objA to 6))
        s.clear()
        assertTrue(s.attachmentsFor(agent).isEmpty())
    }

    @Test fun hudAndWorldPartition() {
        val s = store()
        s.applyAppearance(agent, listOf(objA to 6, objB to 35))
        assertEquals(listOf(objA), s.worldAttachments(agent).map { it.objectId })
        assertEquals(listOf(objB), s.hudAttachments(agent).map { it.objectId })
        assertTrue(s.hudAttachments(friend).isEmpty()) // friend wears nothing
    }

    @Test fun setRigOnlyLandsOnKnownObjects() {
        val s = store()
        val rig = RigBinding(listOf("mPelvis"), intArrayOf(0), listOf(FloatArray(16)), null, FloatArray(16), null)
        assertFalse(s.setRig(objA, rig))
        s.applyAppearance(agent, listOf(objA to 6))
        assertTrue(s.setRig(objA, rig))
        assertSame(rig, s.attachment(agent, AttachmentPoint.RightHand)!!.rig)
    }

    @Test fun rigResolvedSettlesWithOrWithoutABinding() {
        val s = store()
        val rig = RigBinding(listOf("mPelvis"), intArrayOf(0), listOf(FloatArray(16)), null, FloatArray(16), null)
        assertFalse(s.markRigResolved(objA)) // nothing held yet
        s.applyAppearance(agent, listOf(objA to 6, objB to 2))
        assertFalse(s.attachment(agent, AttachmentPoint.RightHand)!!.rigResolved)
        assertTrue(s.setRig(objA, rig))
        assertTrue(s.attachment(agent, AttachmentPoint.RightHand)!!.rigResolved) // a binding settles
        assertTrue(s.markRigResolved(objB))
        val skull = s.attachment(agent, AttachmentPoint.Skull)!!
        assertNull(skull.rig)
        assertTrue(skull.rigResolved) // skinless/failed settles without a binding
        assertSame(objB, s.attachmentByObjectId(objB)!!.objectId)
    }

    @Test fun rigResolvedSurvivesReapplyAndVoidsOnNewMesh() {
        val s = store()
        s.applyAppearance(agent, listOf(objA to 6))
        // The mesh is known first (object update), then the fetch settles it —
        // the real order: markRigResolved only ever runs for a record that
        // already carries the mesh id (see requestAttachmentRig).
        s.applyObject(
            SimObject(localId = 7, fullId = objA, parentId = 1, state = 6, sculpt = SculptInfo(meshId, 5)),
            agent,
        )
        s.markRigResolved(objA)
        s.applyAppearance(agent, listOf(objA to 6)) // wholesale re-apply keeps the settled flag
        assertTrue(s.attachment(agent, AttachmentPoint.RightHand)!!.rigResolved)
        // Same mesh id keeps the flag through an object update.
        s.applyObject(
            SimObject(localId = 7, fullId = objA, parentId = 1, state = 6, sculpt = SculptInfo(meshId, 5)),
            agent,
        )
        assertTrue(s.attachment(agent, AttachmentPoint.RightHand)!!.rigResolved)
        // A new mesh id voids both the binding and the settled flag.
        val otherMesh = Uuid.fromString("77777777-8888-9999-aaaa-bbbbbbbbbbbb")
        s.applyObject(
            SimObject(localId = 7, fullId = objA, parentId = 1, state = 6, sculpt = SculptInfo(otherMesh, 5)),
            agent,
        )
        val a = s.attachment(agent, AttachmentPoint.RightHand)!!
        assertNull(a.rig)
        assertFalse(a.rigResolved)
    }

    @Test fun rigBindingResolvesJointsAndAliases() {
        val skin =
            LlMesh.MeshSkin(
                jointNames = listOf("mPelvis", "hip", "mNotARealJoint"),
                bindShape = FloatArray(16),
                inverseBind = listOf(FloatArray(16), FloatArray(16), FloatArray(16)),
                altInverseBind = null,
                pelvisOffset = 0.1f,
            )
        val rig = RigBinding.resolve(skin)!!
        assertEquals(0, rig.boneIndices[0]) // mPelvis is the first skeleton bone
        assertEquals(0, rig.boneIndices[1]) // "hip" is mPelvis's alias
        assertEquals(-1, rig.boneIndices[2])
        assertEquals(listOf("mNotARealJoint"), rig.unknownJoints)
        assertFalse(rig.fullyBound)
        assertEquals(0.1f, rig.pelvisOffset!!, 0f)
        assertNull(RigBinding.resolve(null))
        // A skin of known joints only is fully bound.
        val clean =
            LlMesh.MeshSkin(
                jointNames = listOf("mPelvis", "mTorso"),
                bindShape = FloatArray(16),
                inverseBind = listOf(FloatArray(16), FloatArray(16)),
                altInverseBind = listOf(FloatArray(16), FloatArray(16)),
                pelvisOffset = null,
            )
        val cleanRig = RigBinding.resolve(clean)!!
        assertTrue(cleanRig.fullyBound)
        assertEquals(AvatarSkeleton.BONE_TABLE.indexOfFirst { it.name == "mTorso" }, cleanRig.boneIndices[1])
    }

    @Test fun applyPacketBatchPublishesOnceForMultipleUpdatesAndKills() =
        runBlocking {
            val s = store()
            val objC = Uuid.fromString("77777777-8888-9999-aaaa-bbbbbbbbbbbb")
            val objD = Uuid.fromString("88888888-9999-aaaa-bbbb-cccccccccccc")
            // Seed one existing attachment that will be killed in the batch.
            s.applyObject(SimObject(localId = 50, fullId = objC, parentId = 2, state = 2), friend)

            val emissions = AtomicInteger(0)
            val collector =
                launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    s.attachments.collect { emissions.incrementAndGet() }
                }
            try {
                assertEquals(1, emissions.get()) // initial StateFlow replay

                val changed =
                    s.applyPacketBatch(
                        updates =
                            listOf(
                                SimObject(
                                    localId = 7,
                                    fullId = objA,
                                    parentId = 1,
                                    state = 6,
                                    sculpt = SculptInfo(meshId, 5),
                                ) to agent,
                                SimObject(localId = 8, fullId = objB, parentId = 1, state = 32) to agent,
                                SimObject(localId = 9, fullId = objD, parentId = 2, state = 1) to friend,
                            ),
                        killedLocalIds = listOf(50L, 9999L),
                    )
                assertTrue(changed)
                assertEquals("batch should emit exactly one StateFlow snapshot", 2, emissions.get())

                assertEquals(objA, s.attachmentByLocalId(7)?.objectId)
                assertEquals(objA, s.attachmentByObjectId(objA)?.objectId)
                assertEquals(objB, s.attachmentByLocalId(8)?.objectId)
                assertEquals(objB, s.attachmentByObjectId(objB)?.objectId)
                assertEquals(objD, s.attachmentByLocalId(9)?.objectId)
                assertEquals(objD, s.attachmentByObjectId(objD)?.objectId)
                assertNull(s.attachmentByLocalId(50))
                assertNull(s.attachmentByObjectId(objC))
                assertEquals(2, s.attachmentsFor(agent).size)
                assertEquals(1, s.attachmentsFor(friend).size)
            } finally {
                collector.cancel()
            }
        }

    @Test fun applyPacketBatchSkipsEmissionWhenNoAttachmentChanges() =
        runBlocking {
            val s = store()
            s.applyObject(SimObject(localId = 7, fullId = objA, parentId = 1, state = 6), agent)
            val snapshotBefore = s.attachments.value

            val emissions = AtomicInteger(0)
            val collector =
                launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    s.attachments.collect { emissions.incrementAndGet() }
                }
            try {
                assertEquals(1, emissions.get())

                // Empty batch, invalid updates, and non-attachment kills must all be no-ops.
                assertFalse(s.applyPacketBatch())
                assertFalse(
                    s.applyPacketBatch(
                        updates =
                            listOf(
                                SimObject(localId = 10, fullId = objB, parentId = 1, state = 6) to null,
                                SimObject(localId = 11, fullId = objB, parentId = 1, state = 99) to agent,
                                SimObject(localId = 12, fullId = null, parentId = 1, state = 6) to agent,
                            ),
                        killedLocalIds = listOf(0L, 5000L, 5001L),
                    ),
                )

                assertEquals("no-op batches must not emit StateFlow updates", 1, emissions.get())
                assertSame(
                    "no-op batches must preserve _attachments.value reference identity",
                    snapshotBefore,
                    s.attachments.value,
                )
                assertEquals(objA, s.attachmentByLocalId(7)?.objectId)
                assertEquals(objA, s.attachmentByObjectId(objA)?.objectId)
            } finally {
                collector.cancel()
            }
        }

    @Test fun removeObjectOnNonAttachmentPreservesSnapshotIdentity() {
        val s = store()
        s.applyObject(SimObject(localId = 7, fullId = objA, parentId = 1, state = 6), agent)
        val snapshotBefore = s.attachments.value
        s.removeObject(0L)
        s.removeObject(999L)
        assertSame(snapshotBefore, s.attachments.value)
        assertEquals(objA, s.attachmentByLocalId(7)?.objectId)
    }
}

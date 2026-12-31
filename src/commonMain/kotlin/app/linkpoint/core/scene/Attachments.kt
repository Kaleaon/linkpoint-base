package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Avatar attachment points (design §14 U-30). The table is the official viewer's own
 * `avatar_lad.xml` (@ cc3888cf, avatar-kit capture) — id, name, the skeleton joint the point
 * hangs from, and the LAD grouping number — cross-checked field-for-field against
 * libopenmetaverse's `AttachmentPoint` enum (`LibreMetaverse.Types/EnumsPrimitive.cs:338`),
 * which numbers the points identically. Point 0 is the "default" sentinel (no LAD entry):
 * libomv documents it as "right hand if object was not previously attached", and a rez
 * naming point 0 takes the item's last point, or the right hand when it has none.
 *
 * HUD points are 31–38: their joint is `mScreen`, the screen-space anchor the viewer draws
 * them from. Design §5/§8's Pass-2 rule: HUD attachments render in the orthographic Pass 2
 * inside `HudSafeRect` and are hit-tested before camera drag; the core only classifies them
 * ([isHud], [AttachmentStore.hudAttachments]) — the draw and the hit test are shell-side.
 * The `group` number groups points in the viewer's attach menus and plays no wire role.
 */
enum class AttachmentPoint(
    val id: Int,
    val ladName: String,
    val joint: String?,
    val group: Int,
) {
    Default(0, "Default", null, -1),
    Chest(1, "Chest", "mChest", 6),
    Skull(2, "Skull", "mHead", 2),
    LeftShoulder(3, "Left Shoulder", "mCollarLeft", 3),
    RightShoulder(4, "Right Shoulder", "mCollarRight", 1),
    LeftHand(5, "Left Hand", "mWristLeft", 4),
    RightHand(6, "Right Hand", "mWristRight", 0),
    LeftFoot(7, "Left Foot", "mFootLeft", 5),
    RightFoot(8, "Right Foot", "mFootRight", 7),
    Spine(9, "Spine", "mChest", 6),
    Pelvis(10, "Pelvis", "mPelvis", 6),
    Mouth(11, "Mouth", "mHead", 2),
    Chin(12, "Chin", "mHead", 2),
    LeftEar(13, "Left Ear", "mHead", 2),
    RightEar(14, "Right Ear", "mHead", 2),
    LeftEyeball(15, "Left Eyeball", "mEyeLeft", 2),
    RightEyeball(16, "Right Eyeball", "mEyeRight", 2),
    Nose(17, "Nose", "mHead", 2),
    RightUpperArm(18, "R Upper Arm", "mShoulderRight", 1),
    RightForearm(19, "R Forearm", "mElbowRight", 1),
    LeftUpperArm(20, "L Upper Arm", "mShoulderLeft", 3),
    LeftForearm(21, "L Forearm", "mElbowLeft", 3),
    RightHip(22, "Right Hip", "mHipRight", 7),
    RightUpperLeg(23, "R Upper Leg", "mHipRight", 7),
    RightLowerLeg(24, "R Lower Leg", "mKneeRight", 7),
    LeftHip(25, "Left Hip", "mHipLeft", 5),
    LeftUpperLeg(26, "L Upper Leg", "mHipLeft", 5),
    LeftLowerLeg(27, "L Lower Leg", "mKneeLeft", 5),
    Stomach(28, "Stomach", "mPelvis", 6),
    LeftPec(29, "Left Pec", "mTorso", 6),
    RightPec(30, "Right Pec", "mTorso", 6),
    HudCenter2(31, "Center 2", "mScreen", 9),
    HudTopRight(32, "Top Right", "mScreen", 9),
    HudTop(33, "Top", "mScreen", 9),
    HudTopLeft(34, "Top Left", "mScreen", 9),
    HudCenter(35, "Center", "mScreen", 9),
    HudBottomLeft(36, "Bottom Left", "mScreen", 9),
    HudBottom(37, "Bottom", "mScreen", 9),
    HudBottomRight(38, "Bottom Right", "mScreen", 9),
    Neck(39, "Neck", "mNeck", 6),
    AvatarCenter(40, "Avatar Center", "mRoot", 6),
    LeftRingFinger(41, "Left Ring Finger", "mHandRing1Left", 8),
    RightRingFinger(42, "Right Ring Finger", "mHandRing1Right", 8),
    TailBase(43, "Tail Base", "mTail1", 8),
    TailTip(44, "Tail Tip", "mTail6", 8),
    LeftWing(45, "Left Wing", "mWing4Left", 8),
    RightWing(46, "Right Wing", "mWing4Right", 8),
    Jaw(47, "Jaw", "mFaceJaw", 8),
    AltLeftEar(48, "Alt Left Ear", "mFaceEar1Left", 8),
    AltRightEar(49, "Alt Right Ear", "mFaceEar1Right", 8),
    AltLeftEye(50, "Alt Left Eye", "mFaceEyeAltLeft", 8),
    AltRightEye(51, "Alt Right Eye", "mFaceEyeAltRight", 8),
    Tongue(52, "Tongue", "mFaceTongueTip", 8),
    Groin(53, "Groin", "mGroin", 8),
    LeftHindFoot(54, "Left Hind Foot", "mHindLimb4Left", 8),
    RightHindFoot(55, "Right Hind Foot", "mHindLimb4Right", 8),
    ;

    /** HUD points (31–38) render in Pass 2; every other point is a world attachment. */
    val isHud: Boolean get() = id in HUD_FIRST..HUD_LAST

    companion object {
        const val HUD_FIRST = 31
        const val HUD_LAST = 38
        const val MAX_ID = 55

        /** Null when the wire value is not a known point — the sender is malformed, never a new point. */
        fun fromId(id: Int): AttachmentPoint? = entries.firstOrNull { it.id == id }
    }
}

/**
 * One worn attachment: which agent wears it, on which point, and which object it is.
 * The inventory item id is known only for our own avatar, and only when we rezed the
 * attachment ourselves (the simulator never sends it — AvatarAppearance carries object
 * ids, not item ids; see [AttachmentStore.noteRezzed]). [objectLocalId] is 0 until the
 * object's ObjectUpdate arrives. [isRigged]/[meshAssetId]/[rig] describe the rigged half:
 * a mesh-sculpt object whose mesh asset carries a skin ([LlMesh.MeshSkin]).
 * [rigResolved] is the settled/never signal (O277.1): false while the rig
 * has never been fetched, true once the fetch has settled — either a
 * [RigBinding] landed in [rig], or the mesh turned out skinless, or the
 * fetch failed. The shell calls [ViewerSession.requestAttachmentRig] only
 * while [rigResolved] is false; once true it draws skinned when [rig] is
 * non-null and unrigged otherwise, and never asks again for this mesh.
 */
data class AvatarAttachment(
    val agentId: Uuid,
    val point: AttachmentPoint,
    val objectId: Uuid,
    val objectLocalId: Long = 0,
    val itemId: Uuid? = null,
    val isRigged: Boolean = false,
    val meshAssetId: Uuid? = null,
    val rig: RigBinding? = null,
    val rigResolved: Boolean = false,
)

/**
 * A decoded mesh's rig, resolved against the avatar skeleton (AV-2, 133 bones): one
 * skeleton bone index per rig joint, or −1 where the skeleton has no such joint
 * (custom or Bento bones the viewer does not know — the mesh's own
 * [LlMesh.MeshSkin.unknownJoints] lists them by name). The shell skins per frame
 * from the animation poses ([AnimationPlayer]) and these matrices; vertices whose
 * influences name an unknown joint were already dropped and renormalised by
 * [LlMesh] decode, so a −1 index is never read. The bind-shape matrix and the
 * alternate inverse-bind matrices are carried verbatim from the mesh asset.
 */
class RigBinding(
    val jointNames: List<String>,
    /** Skeleton bone index per rig joint, in [jointNames] order; −1 when unknown. */
    val boneIndices: IntArray,
    val inverseBind: List<FloatArray>,
    val altInverseBind: List<FloatArray>?,
    val bindShape: FloatArray,
    val pelvisOffset: Float?,
) {
    /** Rig joints the avatar skeleton does not know, by name. */
    val unknownJoints: List<String>
        get() = jointNames.filterIndexed { i, _ -> boneIndices.getOrNull(i) == -1 }

    /** True when every rig joint maps to a skeleton bone. */
    val fullyBound: Boolean get() = unknownJoints.isEmpty()

    companion object {
        /** Null when the mesh has no skin. Joints are resolved through the skeleton's aliases. */
        fun resolve(skin: LlMesh.MeshSkin?): RigBinding? {
            skin ?: return null
            val indices =
                IntArray(skin.jointNames.size) { i ->
                    val bone = AvatarSkeleton.boneResolvingAlias(skin.jointNames[i])
                    if (bone == null) -1 else AvatarSkeleton.BONE_TABLE.indexOf(bone)
                }
            return RigBinding(
                skin.jointNames,
                indices,
                skin.inverseBind,
                skin.altInverseBind,
                skin.bindShape,
                skin.pelvisOffset,
            )
        }
    }
}

/**
 * Per-agent worn attachments, fed by two simulator sources that must agree:
 *
 *  - AvatarAppearance's AttachmentBlock (object id + point), the worn list the
 *    viewer trusts for "what is worn" — applied wholesale per message, as the
 *    viewer rebuilds its attachment points from it;
 *  - ObjectUpdate for the attachment object itself: its parent is the avatar's
 *    local id and its State byte is the attachment point (libomv's
 *    `Primitive.AttachmentPoint` reads exactly that byte; the in-tree
 *    [SimObject.state] KDoc says the same). The update supplies the local id
 *    and the rigged flag (a mesh sculpt), which the appearance message cannot.
 *
 * Records survive a re-apply of either source (object-local id, item id and
 * rig are kept when the object id matches). State is cleared per login, like
 * the particle and grass scenes. HUD attachments (points 31–38) are exposed
 * separately for the shell's Pass-2 draw; nothing here draws.
 */
class AttachmentStore(
    private val selfId: () -> Uuid?,
) {
    private val lock = SynchronizedObject()
    private val _attachments = MutableStateFlow<Map<Uuid, Map<Int, AvatarAttachment>>>(emptyMap())
    val attachments: StateFlow<Map<Uuid, Map<Int, AvatarAttachment>>> = _attachments
    private val byObjectId = HashMap<Uuid, AvatarAttachment>()
    private val byLocalId = HashMap<Long, AvatarAttachment>()

    /** Our own rez requests awaiting their appearance echo: point id → inventory item id. */
    private val pendingSelfRez = SynchronizedMap<Int, Uuid>()

    fun attachmentsFor(agentId: Uuid): Map<Int, AvatarAttachment> = _attachments.value[agentId] ?: emptyMap()

    fun attachment(
        agentId: Uuid,
        point: AttachmentPoint,
    ): AvatarAttachment? = attachmentsFor(agentId)[point.id]

    fun attachmentByLocalId(localId: Long): AvatarAttachment? =
        if (localId == 0L) {
            _attachments.value.values
                .asSequence()
                .flatMap { it.values }
                .firstOrNull { it.objectLocalId == 0L }
        } else {
            synchronized(lock) { byLocalId[localId] }
        }

    /** Find the record for an object id, whatever agent wears it. */
    fun attachmentByObjectId(objectId: Uuid): AvatarAttachment? = synchronized(lock) { byObjectId[objectId] }

    /** Worn attachments on HUD points (31–38), for the shell's Pass-2 draw. */
    fun hudAttachments(agentId: Uuid): List<AvatarAttachment> = attachmentsFor(agentId).values.filter { it.point.isHud }

    /** Worn attachments on world points, for the shell's Pass-1 draw. */
    fun worldAttachments(agentId: Uuid): List<AvatarAttachment> =
        attachmentsFor(agentId).values.filter { !it.point.isHud }

    /**
     * Apply one AvatarAppearance's worn list: the agent's set is replaced wholesale.
     * Points outside 0–55 are malformed and dropped. A record already held for the
     * same object id keeps its local id, item id and rig; our own rez's pending
     * item id is attached to the object that appears on that point, then forgotten.
     */
    fun applyAppearance(
        agentId: Uuid,
        worn: List<Pair<Uuid, Int>>,
    ): Boolean =
        synchronized(lock) {
            val current = _attachments.value
            val previous = current[agentId] ?: emptyMap()
            val byObject = previous.values.associateBy { it.objectId }
            val isSelf = agentId == selfId()
            val next = LinkedHashMap<Int, AvatarAttachment>()
            for ((objectId, pointId) in worn) {
                val point = AttachmentPoint.fromId(pointId) ?: continue
                val old = byObject[objectId]
                val itemId = old?.itemId ?: if (isSelf) pendingSelfRez.remove(pointId) else null
                next[point.id] =
                    AvatarAttachment(
                        agentId = agentId,
                        point = point,
                        objectId = objectId,
                        objectLocalId = old?.objectLocalId ?: 0,
                        itemId = itemId,
                        isRigged = old?.isRigged ?: false,
                        meshAssetId = old?.meshAssetId,
                        rig = old?.rig,
                        rigResolved = old?.rigResolved ?: false,
                    )
            }
            updateIndexesForAgentLocked(agentId, previous, next.values)
            _attachments.value = current + (agentId to next)
            true
        }

    /**
     * Apply one object update for an object parented to an avatar: the parent's
     * agent id is resolved by the caller (the store cannot see the scene). A
     * null [parentAgentId] means "not an attachment" and changes nothing. The
     * point comes from the object's State byte; a state outside 0–55 is
     * malformed and dropped. Merges with the appearance record for the same
     * object id when one exists.
     */
    fun applyObject(
        obj: SimObject,
        parentAgentId: Uuid?,
    ): Boolean {
        val point = if (parentAgentId != null) AttachmentPoint.fromId(obj.state) else null
        val fullId = obj.fullId
        if (parentAgentId == null || point == null || fullId == null) return false
        synchronized(lock) {
            val current = _attachments.value
            val agent = current[parentAgentId] ?: emptyMap()
            val merged =
                applyObjectToIndexLocked(
                    obj = obj,
                    parentAgentId = parentAgentId,
                    point = point,
                    fullId = fullId,
                    oldAtPoint = agent[point.id],
                )
            _attachments.value = current + (parentAgentId to (agent + (point.id to merged)))
        }
        return true
    }

    /**
     * Apply all attachment object updates and killed local IDs from a single UDP
     * packet under one lock acquisition, publishing [_attachments] at most once.
     * Returns true if any attachment state changed.
     */
    fun applyPacketBatch(
        updates: List<Pair<SimObject, Uuid?>> = emptyList(),
        killedLocalIds: List<Long> = emptyList(),
    ): Boolean {
        if (updates.isEmpty() && killedLocalIds.isEmpty()) return false
        return synchronized(lock) {
            val current = _attachments.value
            val dirtyAgents = HashMap<Uuid, MutableMap<Int, AvatarAttachment>>()
            var changed = false

            for ((obj, parentAgentId) in updates) {
                if (applyBatchUpdateLocked(obj, parentAgentId, current, dirtyAgents)) {
                    changed = true
                }
            }
            for (localId in killedLocalIds) {
                if (applyBatchKillLocked(localId, current, dirtyAgents)) {
                    changed = true
                }
            }

            if (changed) {
                val nextState = HashMap(current)
                for ((agentId, agentMap) in dirtyAgents) {
                    if (agentMap.isEmpty()) nextState.remove(agentId) else nextState[agentId] = agentMap
                }
                _attachments.value = nextState
            }
            changed
        }
    }

    private fun applyBatchUpdateLocked(
        obj: SimObject,
        parentAgentId: Uuid?,
        current: Map<Uuid, Map<Int, AvatarAttachment>>,
        dirtyAgents: MutableMap<Uuid, MutableMap<Int, AvatarAttachment>>,
    ): Boolean {
        val point = if (parentAgentId != null) AttachmentPoint.fromId(obj.state) else null
        val fullId = obj.fullId
        if (parentAgentId == null || point == null || fullId == null) return false
        val agentMap = dirtyAgents.getOrPut(parentAgentId) { LinkedHashMap(current[parentAgentId] ?: emptyMap()) }
        agentMap[point.id] =
            applyObjectToIndexLocked(
                obj = obj,
                parentAgentId = parentAgentId,
                point = point,
                fullId = fullId,
                oldAtPoint = agentMap[point.id],
            )
        return true
    }

    private fun applyBatchKillLocked(
        localId: Long,
        current: Map<Uuid, Map<Int, AvatarAttachment>>,
        dirtyAgents: MutableMap<Uuid, MutableMap<Int, AvatarAttachment>>,
    ): Boolean {
        val existing = if (localId != 0L) byLocalId[localId] else null
        val agentId = existing?.agentId
        val hasAgent = agentId != null && (dirtyAgents.containsKey(agentId) || current.containsKey(agentId))
        if (existing == null || agentId == null || !hasAgent) return false
        val agentMap = dirtyAgents.getOrPut(agentId) { LinkedHashMap(current[agentId] ?: emptyMap()) }
        removeObjectFromAgentLocked(localId, existing, agentMap)
        return true
    }

    /** Attach a resolved rig to the record for [objectId] (from a fetched mesh asset). */
    fun setRig(
        objectId: Uuid,
        rig: RigBinding,
    ): Boolean = updateRigRecord(objectId) { it.copy(rig = rig, rigResolved = true) }

    /**
     * Mark the rig fetch for [objectId] settled without a binding: the mesh
     * asset has no skin, or the fetch failed (see [ViewerSession.requestAttachmentRig]).
     * The record keeps `rig = null` and `rigResolved = true`, so the shell stops asking.
     */
    fun markRigResolved(objectId: Uuid): Boolean = updateRigRecord(objectId) { it.copy(rigResolved = true) }

    private fun updateRigRecord(
        objectId: Uuid,
        transform: (AvatarAttachment) -> AvatarAttachment,
    ): Boolean =
        synchronized(lock) {
            val existing = byObjectId[objectId] ?: return false
            val current = _attachments.value
            val agent = current[existing.agentId] ?: return false
            val updated = transform(existing)
            val nextAgent = agent + (existing.point.id to updated)
            byObjectId[objectId] = updated
            if (updated.objectLocalId != 0L) {
                byLocalId[updated.objectLocalId] = updated
            }
            _attachments.value = current + (existing.agentId to nextAgent)
            true
        }

    /** Remember our own rez so the appearance echo can carry the item id to the object id. */
    fun noteRezzed(
        pointId: Int,
        itemId: Uuid,
    ) {
        pendingSelfRez[pointId] = itemId
    }

    /** Forget our own rez's pending item id (e.g. we detached before the echo arrived). */
    fun forgetRezzed(pointId: Int) {
        pendingSelfRez.remove(pointId)
    }

    /** Drop the record for a killed object, by local id. */
    fun removeObject(localId: Long) {
        if (localId == 0L) return
        synchronized(lock) {
            val existing = byLocalId[localId] ?: return
            val current = _attachments.value
            val agent = current[existing.agentId] ?: return
            val nextAgent = agent.filterValues { it.objectLocalId != localId }
            val nextState =
                if (nextAgent.isEmpty()) current - existing.agentId else current + (existing.agentId to nextAgent)
            removeObjectFromIndexesLocked(localId, existing)
            _attachments.value = nextState
        }
    }

    /** Drop one agent's whole worn set (e.g. they left the region). */
    fun removeAgent(agentId: Uuid) {
        synchronized(lock) {
            val current = _attachments.value
            val previous = current[agentId] ?: return
            updateIndexesForAgentLocked(agentId, previous)
            _attachments.value = current - agentId
        }
    }

    private fun applyObjectToIndexLocked(
        obj: SimObject,
        parentAgentId: Uuid,
        point: AttachmentPoint,
        fullId: Uuid,
        oldAtPoint: AvatarAttachment?,
    ): AvatarAttachment {
        val isRigged = obj.sculpt?.kind == SculptKind.MESH
        val meshAssetId = if (isRigged) obj.sculpt.assetId else null
        val old =
            byObjectId[fullId]?.takeIf { it.agentId == parentAgentId }
                ?: oldAtPoint?.takeIf { it.objectId == fullId }
        val sameMesh = old != null && old.meshAssetId == meshAssetId
        val merged =
            AvatarAttachment(
                agentId = parentAgentId,
                point = point,
                objectId = fullId,
                objectLocalId = obj.localId,
                itemId = old?.itemId,
                isRigged = isRigged,
                meshAssetId = meshAssetId,
                // A rig belongs to the mesh asset: a new mesh id voids the old binding
                // and its settled flag; the same mesh keeps both.
                rig = if (sameMesh) old.rig else null,
                rigResolved = if (sameMesh) old.rigResolved else false,
            )
        evictStaleIndexEntriesLocked(oldAtPoint, old, fullId, obj.localId)
        byObjectId[fullId] = merged
        if (obj.localId != 0L) byLocalId[obj.localId] = merged
        return merged
    }

    private fun evictStaleIndexEntriesLocked(
        oldAtPoint: AvatarAttachment?,
        old: AvatarAttachment?,
        fullId: Uuid,
        localId: Long,
    ) {
        if (oldAtPoint != null && oldAtPoint.objectId != fullId) {
            if (byObjectId[oldAtPoint.objectId] == oldAtPoint) byObjectId.remove(oldAtPoint.objectId)
            if (oldAtPoint.objectLocalId != 0L && byLocalId[oldAtPoint.objectLocalId] == oldAtPoint) {
                byLocalId.remove(oldAtPoint.objectLocalId)
            }
        }
        if (old != null && old.objectLocalId != 0L && old.objectLocalId != localId) {
            if (byLocalId[old.objectLocalId] == old) byLocalId.remove(old.objectLocalId)
        }
    }

    private fun removeObjectFromAgentLocked(
        localId: Long,
        existing: AvatarAttachment,
        agentMap: MutableMap<Int, AvatarAttachment>,
    ) {
        val iterator = agentMap.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.objectLocalId == localId) {
                iterator.remove()
            }
        }
        removeObjectFromIndexesLocked(localId, existing)
    }

    private fun removeObjectFromIndexesLocked(
        localId: Long,
        existing: AvatarAttachment,
    ) {
        byLocalId.remove(localId)
        if (byObjectId[existing.objectId]?.objectLocalId == localId) {
            byObjectId.remove(existing.objectId)
        }
    }

    private fun updateIndexesForAgentLocked(
        agentId: Uuid,
        previous: Map<Int, AvatarAttachment>,
        additions: Collection<AvatarAttachment> = emptyList(),
    ) {
        for (old in previous.values) {
            if (byObjectId[old.objectId]?.agentId == agentId) byObjectId.remove(old.objectId)
            if (old.objectLocalId != 0L && byLocalId[old.objectLocalId]?.agentId == agentId) {
                byLocalId.remove(old.objectLocalId)
            }
        }
        for (a in additions) {
            byObjectId[a.objectId] = a
            if (a.objectLocalId != 0L) byLocalId[a.objectLocalId] = a
        }
    }

    fun clear() =
        synchronized(lock) {
            byObjectId.clear()
            byLocalId.clear()
            _attachments.value = emptyMap()
            pendingSelfRez.clear()
        }
}

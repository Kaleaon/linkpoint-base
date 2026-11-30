package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * The extended-mesh params block (ExtraParams type 0x70, U-58):
 * `LLExtendedMeshParams` (official viewer, `llprimitive.h:351-371`) holds
 * exactly one member, `U32 mFlags`, packed/unpacked as a single U32
 * (`llprimitive.cpp @ cf586871:2273-2285`, `LLDataPacker::packU32`),
 * little-endian on the wire (`htolememcpy`, `lldatapacker.cpp:446-469`).
 * Bit 0 is the animesh flag.
 */
object ExtendedMeshParams {
    /** ExtraParams type for `LLExtendedMeshParams` (`LLNetworkData::PARAMS_EXTENDED_MESH`). */
    const val PARAM_TYPE: Int = 0x70
    /** `LLExtendedMeshParams::ANIMATED_MESH_ENABLED_FLAG` — bit 0 of the flags U32. */
    const val ANIMATED_MESH_ENABLED_FLAG: Long = 0x1L
}

/**
 * The official animesh settings (U-58): `AnimatedObjectsAllowLeftClick`
 * (default 0), `AnimatedObjectsMaxLegalOffset` (3.0 — "Max visual offset
 * between object position and rendered position"),
 * `AnimatedObjectsMaxLegalSize` (64.0 — "Max bounding box size for
 * animated object's rendered position"), `DebugAnimatedObjects`. The core
 * owns the shape and the defaults; the shell persists them (the D57.9
 * pattern) and enforces them (click-through, offset/size clamps — F58.3).
 */
data class AnimeshSettings(
    val allowLeftClick: Boolean = false,
    val maxLegalOffset: Float = 3.0f,
    val maxLegalSize: Float = 64.0f,
    val debug: Boolean = false,
) {
    companion object {
        val DEFAULT = AnimeshSettings()
    }
}

/**
 * One animesh root's control-avatar record (U-58): the object the viewer
 * treats as a control avatar — an independently animated object attached
 * to (or standing in) the world, rigged to the avatar skeleton (AV-2)
 * and posed by the same [AnimationPlayer] as avatars, keyed by its own
 * full id. [rigResolved] is the settled/never signal (O277.1): false
 * while the rig has never been fetched, true once the fetch has settled
 * — either a [RigBinding] landed in [rig], or the mesh turned out
 * skinless, or the fetch failed. The shell calls
 * [ViewerSession.requestAnimeshRig] only while [rigResolved] is false.
 */
data class AnimeshObject(
    val objectId: Uuid,
    val rootLocalId: Long,
    val rig: RigBinding? = null,
    val rigResolved: Boolean = false,
)

/**
 * The animeshes of the current region, fed by ObjectUpdate: detection is
 * the ROOT volume's extended-mesh flag (`LLVOVolume::isAnimatedObject`,
 * `llvovolume-release.cpp:3777-3780` — the root's 0x70 flags, bit 0), and
 * it is dynamic — a remote 0x70 change flips the flag through
 * `parameterChanged` → `onSetExtendedMeshFlags`, creating/removing the
 * control avatar (`llvovolume-release.cpp:4413-4431`). So the store
 * applies the root's flag on every Full object and creates/removes the
 * record on a flip only; an ObjectAnimation naming an object is only the
 * pose feed, never the detector. State is cleared per login, like the
 * particle and grass scenes. Nothing here draws.
 */
class AnimeshStore {
    private val _objects = MutableStateFlow<Map<Uuid, AnimeshObject>>(emptyMap())
    val objects: StateFlow<Map<Uuid, AnimeshObject>> = _objects

    fun objectFor(id: Uuid): AnimeshObject? = _objects.value[id]
    /** True when [id] is a known animesh root's full id — the control avatar's identity (U-57's `isControlAvatar`). */
    fun isAnimesh(id: Uuid): Boolean = _objects.value.containsKey(id)
    fun snapshot(): List<AnimeshObject> = _objects.value.values.toList()

    /**
     * True when this object is part of an animesh: its LINKSET root
     * carries the flag (avatar parenting is not a linkset link, so an
     * attached animesh root resolves to itself — see
     * [SceneStore.linkRoot]).
     */
    fun isAnimeshPart(obj: SimObject, scene: SceneStore): Boolean =
        scene.linkRoot(obj)?.isAnimeshRoot == true

    /**
     * Apply one Full object's linkset root to the store: resolves the
     * linkset root through the scene (the object itself when it is the
     * root or attached) and applies its flag. Returns true iff the set
     * changed (a flip). The caller runs this for every Full object, so
     * whichever of root/child arrives last fixes the record — no
     * arrival-order dependence.
     */
    fun noteObject(obj: SimObject, scene: SceneStore): Boolean {
        val root = scene.linkRoot(obj) ?: return false
        return applyRoot(root)
    }

    /**
     * Apply one root's flag state: create the record on flag-on, remove
     * it on flag-off, no-op otherwise. Returns true iff the set changed.
     */
    fun applyRoot(root: SimObject): Boolean {
        val fullId = root.fullId ?: return false
        val enabled = root.isAnimeshRoot
        var changed = false
        _objects.update { current ->
            val has = current.containsKey(fullId)
            if (enabled == has) return@update current
            changed = true
            if (enabled) current + (fullId to AnimeshObject(fullId, root.localId))
            else current - fullId
        }
        return changed
    }

    /** Drop the record for a killed root (by local id); a non-root kill is a no-op. */
    fun removeObject(localId: Long): Boolean {
        var changed = false
        _objects.update { current ->
            val key = current.values.firstOrNull { it.rootLocalId == localId }?.objectId ?: return@update current
            changed = true
            current - key
        }
        return changed
    }

    /** Attach a resolved rig to the record for [objectId] (from a fetched mesh asset). */
    fun setRig(objectId: Uuid, rig: RigBinding): Boolean {
        var changed = false
        _objects.update { current ->
            val old = current[objectId] ?: return@update current
            // Settled is final: a rig cannot land after the fetch
            // settled (with or without a binding).
            if (old.rigResolved) return@update current
            changed = true
            current + (objectId to old.copy(rig = rig, rigResolved = true))
        }
        return changed
    }

    /**
     * Mark the rig fetch for [objectId] settled without a binding: the mesh
     * asset has no skin, or the fetch failed (see
     * [ViewerSession.requestAnimeshRig]). The record keeps `rig = null`
     * and `rigResolved = true`, so the shell stops asking.
     */
    fun markRigResolved(objectId: Uuid): Boolean {
        var changed = false
        _objects.update { current ->
            val old = current[objectId] ?: return@update current
            // Settling twice is a no-op, not a second settle.
            if (old.rigResolved) return@update current
            changed = true
            current + (objectId to old.copy(rigResolved = true))
        }
        return changed
    }

    fun clear() {
        _objects.value = emptyMap()
    }
}

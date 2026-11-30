package app.linkpoint.core.scene
import kotlin.concurrent.Volatile

import app.linkpoint.core.net.Received
import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap

/** What one simulator object message carried, beyond the request list [SceneStore.process] returns. */
data class ObjectProcessResult(
    val need: List<Long> = emptyList(),
    val full: List<SimObject> = emptyList(),
    val killed: List<Long> = emptyList(),
)

/**
 * The objects of the current region as the simulator described them. Pure state: it neither
 * draws nor talks to the network. [version] changes whenever the set or any object changes.
 */
class SceneStore {
    private val objects = SynchronizedMap<Long, SimObject>()
    /** Per-face material overrides (GenericStreamingMessage 0x4175), keyed by object local id then face. */
    private val pendingOverrides = SynchronizedMap<Long, Map<Int, MaterialOverride>>()
    @Volatile var version: Long = 0; private set

    val size: Int get() = objects.size
    fun get(localId: Long): SimObject? = objects[localId]
    fun snapshot(): List<SimObject> = objects.valuesSnapshot()
    /** Objects that currently have a sound, without copying the whole scene (called several times a second). */
    fun withSound(): List<SimObject> = objects.valuesSnapshot().filter { it.sound != null }
    /** Objects that currently carry a particle system, without copying the whole scene (called per frame by [ParticleScene]). */
    fun withParticles(): List<SimObject> = objects.valuesSnapshot().filter { it.particles != null }
    /** Grass clumps of the region, without copying the whole scene (called by [GrassScene] when a shell rebuilds its grass). */
    fun withGrass(): List<SimObject> = objects.valuesSnapshot().filter { it.isGrass }
    /** Objects that currently carry per-face material overrides, without copying the whole scene. */
    fun withMaterials(): List<SimObject> = objects.valuesSnapshot().filter { pendingOverrides.containsKey(it.localId) }
    /** The per-face material overrides of one object (GenericStreamingMessage 0x4175), if any arrived. */
    fun overridesFor(localId: Long): Map<Int, MaterialOverride>? = pendingOverrides[localId]

    /**
     * Apply a 0x4175 override message (design §6, step 3a): the listed
     * faces' overrides replace the object's overrides wholesale —
     * unlisted faces' overrides are nulled, as the viewer does. An
     * override is cached even when the object itself is unknown; it
     * resolves once the object arrives.
     */
    fun applyOverride(localId: Long, faces: List<Pair<Int, MaterialOverride>>) {
        pendingOverrides[localId] = faces.toMap()
        version++
    }

    /** The object with this full id (e.g. our own avatar), without copying the whole scene. */
    fun findByFullId(id: Uuid): SimObject? = objects.valuesSnapshot().firstOrNull { it.fullId == id }

    /** Objects currently attached to an avatar: parented to an avatar object. */
    fun withAttachments(): List<SimObject> =
        objects.valuesSnapshot().filter { it.parentId != 0L && objects[it.parentId]?.isAvatar == true }

    /** True when this object is attached to an avatar (its parent is an avatar object). */
    fun isAttachment(obj: SimObject): Boolean = obj.parentId != 0L && objects[obj.parentId]?.isAvatar == true

    /** Apply a raw simulator message. Returns local ids the viewer should request in full. */
    fun process(rx: Received): List<Long> = applyAndReport(rx).need

    /** Like [process], also reporting the full objects and killed ids the message carried. */
    fun applyAndReport(rx: Received): ObjectProcessResult {
        if (rx.id !in ObjectDecoder.MESSAGE_IDS) return ObjectProcessResult()
        val need = ArrayList<Long>()
        val full = ArrayList<SimObject>()
        val killed = ArrayList<Long>()
        for (c in ObjectDecoder.decode(rx.id, rx.body)) {
            when (c) {
                is ObjectChange.Full -> { objects[c.obj.localId] = c.obj; full += c.obj }
                is ObjectChange.Motion -> objects.computeIfPresent(c.localId) { _, o ->
                    o.copy(position = c.position, rotation = c.rotation, textures = c.textures ?: o.textures)
                } ?: need.add(c.localId) // motion for an object we never heard of: ask for it
                is ObjectChange.Killed -> { objects.remove(c.localId); pendingOverrides.remove(c.localId); killed += c.localId }
                is ObjectChange.NeedsFull -> need.addAll(c.localIds.filter { !objects.containsKey(it) })
            }
        }
        version++
        return ObjectProcessResult(need, full, killed)
    }

    fun clear() { objects.clear(); pendingOverrides.clear(); version++ }

    /** Region-space position and rotation of an object, composing a linkset's parents. Null if a parent is unknown. */
    fun worldTransform(o: SimObject): Pair<Vec3, Quat>? {
        var pos = o.position
        var rot = o.rotation
        var cur = o
        var depth = 0
        while (cur.parentId != 0L) {
            val p = objects[cur.parentId] ?: return null
            pos = p.position + p.rotation.rotate(pos)
            rot = p.rotation * rot
            cur = p
            if (++depth > 8) return null
        }
        return pos to rot
    }

    /** The root of the linkset an object belongs to (itself if unlinked), or null if the chain is broken. */
    fun root(o: SimObject): SimObject? {
        var cur = o
        var depth = 0
        while (cur.parentId != 0L) { cur = objects[cur.parentId] ?: return null; if (++depth > 8) return null }
        return cur
    }

    /**
     * The root of the LINKSET an object belongs to (U-58): itself when
     * unlinked, or when attached to an avatar — avatar parenting is not a
     * linkset link (the viewer's `getRootEdit` stops there), so an
     * attached animesh root resolves to itself, never to the avatar.
     * Null if the chain is broken.
     */
    fun linkRoot(o: SimObject): SimObject? {
        var cur = o
        var depth = 0
        while (cur.parentId != 0L) {
            val p = objects[cur.parentId] ?: return null
            if (p.isAvatar) return cur
            cur = p
            if (++depth > 8) return null
        }
        return cur
    }
}

package app.linkpoint.core.scene
import kotlin.concurrent.Volatile

import app.linkpoint.core.net.Received
import app.linkpoint.base.Uuid
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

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
    private val lock = SynchronizedObject()
    private val objects = HashMap<Long, SimObject>()
    /** Per-face material overrides (GenericStreamingMessage 0x4175), keyed by object local id then face. */
    private val pendingOverrides = HashMap<Long, Map<Int, MaterialOverride>>()
    // Secondary indexes kept in sync with [objects] under [lock] so hot queries avoid copying the whole scene.
    private val byFullId = HashMap<Uuid, Long>()
    private val soundIds = HashSet<Long>()
    private val particleIds = HashSet<Long>()
    private val grassIds = HashSet<Long>()
    private val avatarIds = HashSet<Long>()
    private val childrenByParent = HashMap<Long, HashSet<Long>>()
    @Volatile var version: Long = 0; private set

    private fun index(obj: SimObject) {
        val id = obj.localId
        obj.fullId?.let { byFullId[it] = id }
        if (obj.sound != null) soundIds.add(id)
        if (obj.particles != null) particleIds.add(id)
        if (obj.isGrass) grassIds.add(id)
        if (obj.isAvatar) avatarIds.add(id)
        if (obj.parentId != 0L) {
            childrenByParent.getOrPut(obj.parentId) { HashSet() }.add(id)
        }
    }

    private fun unindex(obj: SimObject) {
        val id = obj.localId
        obj.fullId?.let { if (byFullId[it] == id) byFullId.remove(it) }
        if (obj.sound != null) soundIds.remove(id)
        if (obj.particles != null) particleIds.remove(id)
        if (obj.isGrass) grassIds.remove(id)
        if (obj.isAvatar) avatarIds.remove(id)
        if (obj.parentId != 0L) {
            val children = childrenByParent[obj.parentId]
            if (children != null) {
                children.remove(id)
                if (children.isEmpty()) childrenByParent.remove(obj.parentId)
            }
        }
    }

    val size: Int get() = synchronized(lock) { objects.size }
    fun get(localId: Long): SimObject? = synchronized(lock) { objects[localId] }
    fun snapshot(): List<SimObject> = synchronized(lock) { objects.values.toList() }
    /** Objects that currently have a sound, without copying the whole scene (called several times a second). */
    fun withSound(): List<SimObject> = synchronized(lock) {
        if (soundIds.isEmpty()) emptyList()
        else soundIds.mapNotNullTo(ArrayList(soundIds.size)) { objects[it] }
    }
    /** Objects that currently carry a particle system, without copying the whole scene (called per frame by [ParticleScene]). */
    fun withParticles(): List<SimObject> = synchronized(lock) {
        if (particleIds.isEmpty()) emptyList()
        else particleIds.mapNotNullTo(ArrayList(particleIds.size)) { objects[it] }
    }
    /** Grass clumps of the region, without copying the whole scene (called by [GrassScene] when a shell rebuilds its grass). */
    fun withGrass(): List<SimObject> = synchronized(lock) {
        if (grassIds.isEmpty()) emptyList()
        else grassIds.mapNotNullTo(ArrayList(grassIds.size)) { objects[it] }
    }
    /** Objects that currently carry per-face material overrides, without copying the whole scene. */
    fun withMaterials(): List<SimObject> = synchronized(lock) {
        if (pendingOverrides.isEmpty()) emptyList()
        else pendingOverrides.keys.mapNotNullTo(ArrayList(pendingOverrides.size)) { objects[it] }
    }
    /** The per-face material overrides of one object (GenericStreamingMessage 0x4175), if any arrived. */
    fun overridesFor(localId: Long): Map<Int, MaterialOverride>? = synchronized(lock) { pendingOverrides[localId] }

    /**
     * Apply a 0x4175 override message (design §6, step 3a): the listed
     * faces' overrides replace the object's overrides wholesale —
     * unlisted faces' overrides are nulled, as the viewer does. An
     * override is cached even when the object itself is unknown; it
     * resolves once the object arrives.
     */
    fun applyOverride(localId: Long, faces: List<Pair<Int, MaterialOverride>>) {
        val mapped = faces.toMap()
        synchronized(lock) {
            pendingOverrides[localId] = mapped
            version++
        }
    }

    /** The object with this full id (e.g. our own avatar), without copying the whole scene. */
    fun findByFullId(id: Uuid): SimObject? = synchronized(lock) {
        byFullId[id]?.let { objects[it] }
    }

    /** Objects currently attached to an avatar: parented to an avatar object. */
    fun withAttachments(): List<SimObject> = synchronized(lock) {
        if (avatarIds.isEmpty()) return@synchronized emptyList()
        val out = ArrayList<SimObject>()
        for (avatarId in avatarIds) {
            val children = childrenByParent[avatarId] ?: continue
            for (childId in children) {
                objects[childId]?.let { out.add(it) }
            }
        }
        out
    }

    /** True when this object is attached to an avatar (its parent is an avatar object). */
    fun isAttachment(obj: SimObject): Boolean = obj.parentId != 0L && synchronized(lock) {
        objects[obj.parentId]?.isAvatar == true
    }

    /** Apply a raw simulator message. Returns local ids the viewer should request in full. */
    fun process(rx: Received): List<Long> = applyAndReport(rx).need

    /** Like [process], also reporting the full objects and killed ids the message carried. */
    fun applyAndReport(rx: Received): ObjectProcessResult {
        if (rx.id !in ObjectDecoder.MESSAGE_IDS) return ObjectProcessResult()
        val changes = ObjectDecoder.decode(rx.id, rx.body)
        val need = ArrayList<Long>()
        val full = ArrayList<SimObject>()
        val killed = ArrayList<Long>()
        synchronized(lock) {
            for (c in changes) {
                when (c) {
                    is ObjectChange.Full -> {
                        objects.put(c.obj.localId, c.obj)?.let { unindex(it) }
                        index(c.obj)
                        full += c.obj
                    }
                    is ObjectChange.Motion -> {
                        val cur = objects[c.localId]
                        if (cur != null) {
                            objects[c.localId] = cur.copy(
                                position = c.position,
                                rotation = c.rotation,
                                textures = c.textures ?: cur.textures,
                            )
                        } else {
                            need.add(c.localId) // motion for an object we never heard of: ask for it
                        }
                    }
                    is ObjectChange.Killed -> {
                        objects.remove(c.localId)?.let { unindex(it) }
                        pendingOverrides.remove(c.localId)
                        killed += c.localId
                    }
                    is ObjectChange.NeedsFull -> {
                        for (id in c.localIds) {
                            if (!objects.containsKey(id)) need.add(id)
                        }
                    }
                }
            }
            version++
        }
        return ObjectProcessResult(need, full, killed)
    }

    fun clear() = synchronized(lock) {
        objects.clear()
        pendingOverrides.clear()
        byFullId.clear()
        soundIds.clear()
        particleIds.clear()
        grassIds.clear()
        avatarIds.clear()
        childrenByParent.clear()
        version++
    }

    /** Region-space position and rotation of an object, composing a linkset's parents. Null if a parent is unknown. */
    fun worldTransform(o: SimObject): Pair<Vec3, Quat>? {
        if (o.parentId == 0L) return o.position to o.rotation
        return synchronized(lock) {
            var pos = o.position
            var rot = o.rotation
            var cur = o
            var depth = 0
            while (cur.parentId != 0L) {
                val p = objects[cur.parentId] ?: return@synchronized null
                pos = p.position + p.rotation.rotate(pos)
                rot = p.rotation * rot
                cur = p
                if (++depth > 8) return@synchronized null
            }
            pos to rot
        }
    }

    /** The root of the linkset an object belongs to (itself if unlinked), or null if the chain is broken. */
    fun root(o: SimObject): SimObject? {
        if (o.parentId == 0L) return o
        return synchronized(lock) {
            var cur = o
            var depth = 0
            while (cur.parentId != 0L) {
                cur = objects[cur.parentId] ?: return@synchronized null
                if (++depth > 8) return@synchronized null
            }
            cur
        }
    }

    /**
     * The root of the LINKSET an object belongs to (U-58): itself when
     * unlinked, or when attached to an avatar — avatar parenting is not a
     * linkset link (the viewer's `getRootEdit` stops there), so an
     * attached animesh root resolves to itself, never to the avatar.
     * Null if the chain is broken.
     */
    fun linkRoot(o: SimObject): SimObject? {
        if (o.parentId == 0L) return o
        return synchronized(lock) {
            var cur = o
            var depth = 0
            while (cur.parentId != 0L) {
                val p = objects[cur.parentId] ?: return@synchronized null
                if (p.isAvatar) return@synchronized cur
                cur = p
                if (++depth > 8) return@synchronized null
            }
            cur
        }
    }
}

package app.linkpoint.core.scene

import app.linkpoint.base.Uuid

/** Shape parameters of a prim, already scaled to their natural units. */
data class PrimParams(
    /** 0x10 line, 0x20 circle, 0x30 circle2 (sphere-like), other values are treated as a line. */
    val pathCurve: Int = 0x10,
    /** Low nibble: 0 circle, 1 square, 2 isosceles triangle, 3 equilateral, 4 right triangle, 5 half circle. High nibble: hole shape. */
    val profileCurve: Int = 1,
    val pathBegin: Float = 0f, val pathEnd: Float = 1f,
    val pathScaleX: Float = 1f, val pathScaleY: Float = 1f,
    val shearX: Float = 0f, val shearY: Float = 0f,
    val twist: Float = 0f, val twistBegin: Float = 0f,
    val radiusOffset: Float = 0f,
    val taperX: Float = 0f, val taperY: Float = 0f,
    val revolutions: Float = 1f, val skew: Float = 0f,
    val profileBegin: Float = 0f, val profileEnd: Float = 1f, val profileHollow: Float = 0f,
)

enum class SculptKind { NONE, SCULPT, MESH }

data class SculptInfo(val assetId: Uuid, val type: Int) {
    /** Sculpt type 5 marks a mesh asset; 1-4 are sculpt maps. */
    val kind: SculptKind get() = if ((type and 7) == 5) SculptKind.MESH else SculptKind.SCULPT
}

object PCode {
    const val PRIM = 9
    const val AVATAR = 47
    const val GRASS = 95
    const val NEW_TREE = 111
    const val PARTICLE_SYSTEM = 143
    const val TREE = 255
}

/** Bits of the sound flags the simulator sends with an object's sound. */
object SoundFlags {
    const val LOOP = 0x01
    const val SYNC_MASTER = 0x02
    const val SYNC_SLAVE = 0x04
    const val SYNC_PENDING = 0x08
    const val QUEUE = 0x10
    const val STOP = 0x20
}

/** The sound an object plays ([radius] is the half-width of the cube, in metres, outside which it is silent; 0 means no limit). */
data class ObjectSound(val soundId: Uuid, val gain: Float, val flags: Int, val radius: Float, val ownerId: Uuid? = null) {
    val loops get() = flags and SoundFlags.LOOP != 0
    val stopped get() = flags and SoundFlags.STOP != 0
}

/** An object in the region as last described by the simulator. Fields the grid has not sent stay null. */
data class SimObject(
    val localId: Long,
    val fullId: Uuid? = null,
    val parentId: Long = 0,
    val pcode: Int = PCode.PRIM,
    /** The update's State byte: an attachment point for attachments, the species for grass and trees. */
    val state: Int = 0,
    val scale: Vec3 = Vec3(0.5f, 0.5f, 0.5f),
    /** Relative to the parent when [parentId] is non-zero, otherwise region-relative. */
    val position: Vec3 = Vec3.ZERO,
    val rotation: Quat = Quat.IDENTITY,
    val params: PrimParams = PrimParams(),
    val textures: TextureEntry? = null,
    /** Per-face base material ids from ExtraParams type 0x80, sparse: face index → material asset id; a face with no entry has no material. */
    val materialIds: Map<Int, Uuid> = emptyMap(),
    /** Per-face media texture ids (media overrides the base-colour texture when playing). */
    val mediaTextureIds: List<Uuid> = emptyList(),
    val sculpt: SculptInfo? = null,
    val hasFlexible: Boolean = false,
    /** The object carries a light extra param (ExtraParamType.Light, 0x20); the light adds 500 to its render cost. */
    val hasLight: Boolean = false,
    /**
     * The object's extended-mesh flags (ExtraParams type 0x70,
     * `LLExtendedMeshParams`, a single little-endian U32 — U-58): bit 0
     * (`ANIMATED_MESH_ENABLED_FLAG`) marks an animesh root. 0 when the
     * simulator sent no 0x70 block.
     */
    val extendedMeshFlags: Long = 0,
    val text: String? = null,
    val particles: ParticleParams? = null,
    val updateFlags: Long = 0,
    val sound: ObjectSound? = null,
) {
    val isAvatar get() = pcode == PCode.AVATAR
    /**
     * This object itself carries the animesh flag (U-58): the official
     * viewer's `LLVOVolume::isAnimatedObject` reads the ROOT volume's
     * extended-mesh flags, so a child prim is an animesh part iff its
     * linkset root has this set — resolve that through
     * [SceneStore.linkRoot] (avatar parenting is not a linkset link),
     * not through this flag alone.
     */
    val isAnimeshRoot get() = extendedMeshFlags and ExtendedMeshParams.ANIMATED_MESH_ENABLED_FLAG != 0L
    /** Linden grass: a clump whose species is [state] and whose blades [GrassScene] generates. */
    val isGrass get() = pcode == PCode.GRASS
}

/** A change reported by a decoded update message. */
sealed class ObjectChange {
    data class Full(val obj: SimObject) : ObjectChange()
    /** Motion only (terse update); [textures] is set when the update carried a new texture entry. */
    data class Motion(val localId: Long, val position: Vec3, val rotation: Quat, val isAvatar: Boolean, val textures: TextureEntry?) : ObjectChange()
    data class Killed(val localId: Long) : ObjectChange()
    /** Objects the simulator says exist but expects the viewer to request: we keep no cache. */
    data class NeedsFull(val localIds: List<Long>) : ObjectChange()
}

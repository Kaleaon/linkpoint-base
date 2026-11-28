package app.linkpoint.core.scene

/**
 * AV-7 morph data model: the types the visual-param apply path works on.
 *
 * Grounded in the official viewer sources at the avatar-kit pin (cc3888cf), read for this
 * item after the kit flagged them as listed-but-unread: llpolymorph.{h,cpp} (morph target
 * data + apply), lldriverparam.{h,cpp} (driver/driven), llvisualparam.{h,cpp} +
 * llviewervisualparam.{h,cpp} (param info, weight clamping, chaining),
 * llpolymesh.{h,cpp} (the .llm layout + morph sections), and
 * llpolyskeletaldistortion.{h,cpp} (skeleton params + the physics morph clones).
 * Semantics are reimplemented in the core's idioms; the viewer is the spec.
 */

/** Avatar/param sex as a bit field, exactly the viewer's ESex (llvisualparam.h). */
enum class AvatarSex(val bits: Int) {
    FEMALE(0x01),
    MALE(0x02),
    BOTH(0x03);

    /** The viewer's apply() test: `(paramSex & avatarSex) != 0`. */
    fun matches(paramSex: AvatarSex): Boolean = (paramSex.bits and bits) != 0
}

data class Vec2(val x: Float, val y: Float) {
    operator fun plus(o: Vec2) = Vec2(x + o.x, y + o.y)
    operator fun minus(o: Vec2) = Vec2(x - o.x, y - o.y)
    operator fun times(s: Float) = Vec2(x * s, y * s)

    companion object {
        val ZERO = Vec2(0f, 0f)
    }
}

/** A collision-volume adjustment carried by a morph param (LLPolyVolumeMorphInfo). */
data class VolumeMorph(val volume: String, val scale: Vec3, val pos: Vec3)

/**
 * One mesh-section morph param (an LLPolyMorphTargetInfo): the param's own per-mesh
 * range/default/sex — copies of one param ID in different meshes clamp independently
 * (the viewer's mNext chain passes one weight down, each link clamps to its own info).
 * [name] is the morph lookup name: the LAD name attribute verbatim (mixed case), NOT
 * the viewer's lowercased param name.
 */
data class MorphParam(
    val id: Int,
    val name: String,
    val group: Int,
    val minWeight: Float,
    val maxWeight: Float,
    val defaultWeight: Float,
    val sex: AvatarSex,
    val clothingMorph: Boolean,
    val shared: Boolean,
    val volumeMorphs: List<VolumeMorph>,
)

/** One bone entry of a skeleton param (LLPolySkeletalBoneInfo); [offset] null = no position deformation. */
data class BoneDeform(val bone: String, val scale: Vec3, val offset: Vec3?)

/** A skeleton-section param (an LLPolySkeletalDistortionInfo). */
data class SkeletonParam(
    val id: Int,
    val name: String,
    val group: Int,
    val minWeight: Float,
    val maxWeight: Float,
    val defaultWeight: Float,
    val sex: AvatarSex,
    val bones: List<BoneDeform>,
)

/**
 * One driven entry of a driver param (LLDrivenEntryInfo): the trapezoid corners in
 * driver-weight space. Defaults per LLDriverParamInfo::parseXml: min1 = driver min,
 * max1 = driver max, max2 = max1, min2 = max1.
 */
data class DrivenEntry(
    val drivenId: Int,
    val min1: Float,
    val max1: Float,
    val max2: Float,
    val min2: Float,
)

/** A driver param (an LLDriverParamInfo) from the LAD driver_parameters section. */
data class DriverParam(
    val id: Int,
    val name: String,
    val minWeight: Float,
    val maxWeight: Float,
    val defaultWeight: Float,
    val driven: List<DrivenEntry>,
)

/**
 * One morph target's sparse vertex deltas (LLPolyMorphData): for each entry i,
 * mesh vertex [vertexIndices][i] is displaced by [coords][i] at weight 1, with
 * [normals]/[binormals]/[texCoords] the matching per-vertex deltas. The distortion
 * stats are the viewer's: total = sum of |coord|, max = largest |coord|,
 * avg = component-wise mean of |coord| normalised (zero when the target is empty).
 */
class MorphTargetData(
    val name: String,
    val vertexIndices: IntArray,
    val coords: Array<Vec3>,
    val normals: Array<Vec3>,
    val binormals: Array<Vec3>,
    val texCoords: Array<Vec2>,
    statsOverride: Triple<Float, Vec3, Float>? = null,
) {
    val numIndices: Int get() = vertexIndices.size

    val totalDistortion: Float
    val avgDistortion: Vec3
    val maxDistortion: Float

    init {
        if (statsOverride != null) {
            // The viewer's morph clones (duplicate/direction/cleavage) copy the
            // source's stats verbatim and never recompute them, even when the
            // clone's coords differ — carried here via the override.
            totalDistortion = statsOverride.first
            avgDistortion = statsOverride.second
            maxDistortion = statsOverride.third
        } else {
            var total = 0f
            var max = 0f
            var ax = 0f
            var ay = 0f
            var az = 0f
            for (c in coords) {
                val m = c.length()
                total += m
                if (m > max) max = m
                ax += kotlin.math.abs(c.x)
                ay += kotlin.math.abs(c.y)
                az += kotlin.math.abs(c.z)
            }
            totalDistortion = total
            maxDistortion = max
            avgDistortion = if (numIndices > 0) {
                Vec3(ax / numIndices, ay / numIndices, az / numIndices).let {
                    val l = it.length()
                    if (l > 1e-12f) it * (1f / l) else Vec3.ZERO
                }
            } else {
                Vec3.ZERO
            }
        }
    }

    /** The stats as an override triple, for building viewer-style clones of this target. */
    fun statsTriple(): Triple<Float, Vec3, Float> = Triple(totalDistortion, avgDistortion, maxDistortion)
}

/**
 * A decoded base avatar mesh (LLPolyMeshSharedData): base (undeformed) geometry plus
 * its morph targets by name. Produced by [LlmMesh]; consumed by [MorphEngine].
 * [sharedVerts] is the .llm vertex-remap table (src -> dst) the viewer keeps for
 * mask generation. Position/rotation/scale are the mesh's placement in the .llm
 * header, carried as data for the platform renderers (AV-8).
 */
class AvatarBaseMesh(
    val coords: Array<Vec3>,
    val normals: Array<Vec3>,
    val binormals: Array<Vec3>,
    val texCoords: Array<Vec2>,
    val detailTexCoords: Array<Vec2>?,
    val weights: FloatArray?,
    val faces: IntArray,
    val jointNames: List<String>,
    val morphs: Map<String, MorphTargetData>,
    val sharedVerts: Map<Int, Int>,
    val position: Vec3,
    val rotationAngles: Vec3,
    val rotationOrder: Int,
    val scale: Vec3,
) {
    val numVertices: Int get() = coords.size

    /** The viewer's getMorphData with the setInfo "_Driven" fallback (llpolymorph.cpp). */
    fun morphData(name: String): MorphTargetData? {
        morphs[name]?.let { return it }
        val drivenTag = "_Driven"
        val pos = name.indexOf(drivenTag)
        if (pos > 0) {
            return morphs[name.substring(0, pos)]
        }
        return null
    }
}

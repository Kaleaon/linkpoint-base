package app.linkpoint.core.render

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.LlsdBinary
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.scene.AppearanceTextures
import app.linkpoint.core.scene.BakedTexture
import app.linkpoint.core.scene.LlMesh
import app.linkpoint.core.scene.ParticleParams
import app.linkpoint.core.scene.SculptKind
import app.linkpoint.core.scene.Vec3
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Avatar Rendering Complexity (design §14 U-57) — the core side of the
 * official viewer's ARC mechanism, reproduced verbatim from
 * `secondlife/viewer` @ `cf5868712b8a6cad93f7bdca550206a318f6c7fa`
 * (release 26.5.1): `llvoavatar.cpp`
 * (`calculateUpdateRenderComplexity`, `calculateBodyPartsComplexity`,
 * `accountRenderComplexityForObject`), `llvovolume.cpp`
 * (`getRenderCost`, `getTextureCost`), `llmeshrepository.cpp`
 * (`LLMeshCostData::init`, `getRadiusWeightedTris`,
 * `getEstTrisForStreamingCost`).
 *
 * The viewer carries the same warning on both halves, and this core
 * honours it: *"This calculation should not be modified by third party
 * viewers, since it is used to limit rendering and should be uniform
 * for everyone."* The functions here are the formula, not an
 * improvement on it. Where the base cannot yet feed an input, the
 * gatherer ([AvatarComplexityGatherer]) passes the viewer's own
 * fallback and the gap is recorded in its KDoc — the calculator itself
 * never guesses.
 *
 * Units: costs are whole numbers (the viewer's U32 shame values).
 * Per-volume and per-attachment costs fit in [Int]; an avatar total is
 * a [Long] because the viewer sums U32s and the POST body clamps to
 * S32_MAX (see [AvatarRenderInfo]).
 */

/** The viewer's invisible-texture id (`indra_constants.cpp`). */
val IMG_INVISIBLE_ID: Uuid = Uuid.fromString("3a367d1c-bef1-6d43-7595-e88c1e3aadb3")

/** The two alpha-gradient textures hardcode a 320 texture cost (`getTextureCost`). */
val IMG_ALPHA_GRAD_ID: Uuid = Uuid.fromString("e97cf410-8e61-7005-ec06-629eba4cd1fb")
val IMG_ALPHA_GRAD_2D_ID: Uuid = Uuid.fromString("38b86f85-2575-52a9-a531-23108d8da837")

/** Cost of one defined baked body-part slot (`calculateBodyPartsComplexity`). */
const val BODY_PART_COST: Int = 200

/** Per-attachment clamp floor (`MIN_ATTACHMENT_COMPLEXITY`, llvoavatar.cpp:131). */
const val MIN_ATTACHMENT_COMPLEXITY: Float = 0f

/** Per-attachment clamp ceiling default (`MaxAttachmentComplexity`, settings.xml). */
const val DEFAULT_MAX_ATTACHMENT_COMPLEXITY: Float = 1.0e6f

/** Animated-object streaming constants (`llmeshrepository.h`). */
const val ANIMATED_OBJECT_BASE_COST: Float = 15.0f
const val ANIMATED_OBJECT_COST_PER_KTRI: Float = 1.5f

/**
 * `LlMesh.costData`: the mesh's ARC cost data from its LLSD header
 * alone (no geometry decode — `LLMeshCostData::init` reads the same
 * header sizes). Returns null when the header is unusable or has no
 * high LOD (`MeshCostData.fromLodSizes`'s rule) — the caller's "no
 * cost data" case, which the volume formula prices at the 4-triangle
 * fallback (or at 0 for a mesh sculpt with no mesh size).
 */
fun LlMesh.costData(asset: ByteArray): MeshCostData? {
    val header = runCatching { LlsdBinary.parse(asset) }.getOrNull() ?: return null
    val map = header.value.asLlsdMap() ?: return null
    fun sizeOf(lod: String): Int {
        val entry = map[lod].asLlsdMap() ?: return 0
        return (entry["size"] as? Number)?.toInt() ?: 0
    }
    return MeshCostData.fromLodSizes(
        intArrayOf(sizeOf("lowest_lod"), sizeOf("low_lod"), sizeOf("medium_lod"), sizeOf("high_lod")),
    )
}

/**
 * A mesh's estimated triangle counts per LOD (`LLMeshCostData`), index
 * order [lowest, low, mid, high] — the viewer's `mEstTrisByLOD`.
 *
 * Derived from the mesh header's per-LOD byte sizes (`init`): a missing
 * LOD inherits the next-higher LOD's size, then each count is
 * `max(size - 384, 16) / 16` (`MeshMetaDataDiscount` 384,
 * `MeshMinimumByteSize` 16, `MeshBytesPerTriangle` 16 — all settings
 * defaults, used here as constants because the core has no settings
 * store yet; see [RenderSettings]).
 */
class MeshCostData(val estTrisByLOD: FloatArray) {
    init {
        require(estTrisByLOD.size == 4) { "MeshCostData needs 4 LOD counts, got ${estTrisByLOD.size}" }
    }

    /** `getRadiusWeightedTris`, verbatim. */
    fun radiusWeightedTris(radius: Float): Float {
        val maxDistance = 512f
        val dlowest = min(radius / 0.03f, maxDistance)
        val dlow = min(radius / 0.06f, maxDistance)
        val dmid = min(radius / 0.24f, maxDistance)
        val trianglesLowest = estTrisByLOD[0]
        val trianglesLow = estTrisByLOD[1]
        val trianglesMid = estTrisByLOD[2]
        val trianglesHigh = estTrisByLOD[3]
        val maxArea = 102944f
        val minArea = 1f
        val highArea = min(PI_F * dmid * dmid, maxArea)
        val midArea = min(PI_F * dlow * dlow, maxArea)
        val lowArea = min(PI_F * dlowest * dlowest, maxArea)
        var lowestArea = maxArea
        lowestArea -= lowArea
        val lowArea2 = lowArea - midArea
        val midArea2 = midArea - highArea
        val highClamped = highArea.coerceIn(minArea, maxArea)
        val midClamped = midArea2.coerceIn(minArea, maxArea)
        val lowClamped = lowArea2.coerceIn(minArea, maxArea)
        val lowestClamped = lowestArea.coerceIn(minArea, maxArea)
        val totalArea = highClamped + midClamped + lowClamped + lowestClamped
        return trianglesHigh * (highClamped / totalArea) +
            trianglesMid * (midClamped / totalArea) +
            trianglesLow * (lowClamped / totalArea) +
            trianglesLowest * (lowestClamped / totalArea)
    }

    /** `getEstTrisForStreamingCost`, verbatim. */
    fun estTrisForStreamingCost(): Float {
        var chargedTris = estTrisByLOD[3]
        var allowedTris = estTrisByLOD[3]
        val enforceFloor = 64.0f
        for (i in 2 downTo 0) {
            // How many tris can we have in this LOD without affecting land
            // impact? Normally an LOD should be at most half the size of
            // the previous one; once we reach the floor, don't require
            // LODs to get any smaller.
            allowedTris = min(max(allowedTris / 2.0f, enforceFloor), estTrisByLOD[i])
            val excessTris = estTrisByLOD[i] - allowedTris
            if (excessTris > 0f) chargedTris += excessTris
        }
        return chargedTris
    }

    companion object {
        private const val PI_F: Float = 3.141592653589793f

        /**
         * Build from the mesh header's per-LOD byte sizes, index order
         * [lowest, low, mid, high] (`LLMeshHeader::mLodSize`). A missing
         * LOD inherits the next-higher LOD's size, exactly as `init`
         * does. Null when the header has no usable high LOD (size 0) —
         * the caller's "no cost data" case.
         */
        fun fromLodSizes(sizes: IntArray): MeshCostData? {
            require(sizes.size == 4) { "MeshCostData needs 4 LOD sizes, got ${sizes.size}" }
            if (sizes[3] <= 0) return null
            val filled = IntArray(4)
            filled[3] = sizes[3]
            filled[2] = if (sizes[2] == 0) filled[3] else sizes[2]
            filled[1] = if (sizes[1] == 0) filled[2] else sizes[1]
            filled[0] = if (sizes[0] == 0) filled[1] else sizes[0]
            val tris = FloatArray(4) { i -> max(filled[i].toFloat() - 384f, 16f) / 16f }
            return MeshCostData(tris)
        }
    }
}

/** One face of a volume, as the ARC face loop sees it (`getRenderCost`). */
data class VolumeFace(
    val textureId: Uuid,
    /** The face's glow value; any value > 0 sets the glow multiplier. */
    val glow: Float = 0f,
    /** The texture-entry bump value (material byte, low 5 bits); any non-zero value sets the bump multiplier. */
    val bump: Int = 0,
    /** The texture-entry shiny value (material byte, top 2 bits); any non-zero value sets the shiny multiplier. */
    val shiny: Int = 0,
    /** The face carries media (texture-entry media byte, bit 0x01); each media face adds 1500. */
    val hasMedia: Boolean = false,
    /** The texture-entry texgen value (media byte, bits 1-2); any non-zero value sets the planar multiplier (×1.0 — a no-op numerically, kept for fidelity). */
    val texGen: Int = 0,
    /** The face is in the alpha draw pool; sets the alpha multiplier. Not tracked by the base yet — the gatherer passes false (gap F57.3). */
    val alphaPool: Boolean = false,
    /** The face texture's primary format is GL_ALPHA; sets the invisi multiplier. Not tracked by the base yet — the gatherer passes false (gap F57.3). */
    val primaryAlpha: Boolean = false,
    /** The face has an animated texture matrix; sets the animtex multiplier. Not tracked by the base yet — the gatherer passes false (gap F57.3). */
    val animTex: Boolean = false,
)

/**
 * Everything `LLVOVolume::getRenderCost` needs for one volume, gathered
 * from a [app.linkpoint.core.scene.SimObject] plus the mesh/texture
 * providers (see [AvatarComplexityGatherer]). A volume the gatherer
 * cannot cost at all is never built — the viewer returns 0 only for
 * objects with no volume, which the scene store never holds.
 */
data class VolumeCostInputs(
    /** Object scale; the radius is `scale.length() * 0.5`. */
    val scale: Vec3,
    val sculptKind: SculptKind,
    /** The sculpt map texture, inserted into the linkset texture set for a non-mesh sculpt; null otherwise. */
    val sculptTextureId: Uuid? = null,
    /** The mesh cost data for this volume's mesh, or null when unknown (the viewer `getCostData` false path: 4-triangle fallback). */
    val meshCostData: MeshCostData? = null,
    /** The mesh repository holds a size for this volume's mesh id (the viewer `getMeshSize(...) > 0` check); false makes a mesh sculpt cost 0. */
    val meshKnown: Boolean = false,
    /** A rigged mesh (the viewer `isRiggedMeshFast`); sets the weighted-mesh multiplier when the mesh is known, and selects the streaming-cost triangle form for animated objects. */
    val isRiggedMesh: Boolean = false,
    /** An animated object (the viewer `isAnimatedObjectFast`). */
    val isAnimatedObject: Boolean = false,
    /** The root of an animated object (`isRootEdit`); adds the animated-object base charge. */
    val isAnimatedObjectRoot: Boolean = false,
    /** A flexible prim (`hasFlexible`); sets the flexi multiplier. */
    val isFlexible: Boolean = false,
    /** The particle system this volume emits, or null; feeds the particle term. */
    val particles: ParticleParams? = null,
    /** The volume produces light; adds 500. The base decodes the light extra param (0x20) — see [app.linkpoint.core.scene.SimObject.hasLight]. */
    val producesLight: Boolean = false,
    /** The volume's faces, in any order; flags are per-volume (any face sets them) and texture ids are deduped across the linkset by the caller. */
    val faces: List<VolumeFace> = emptyList(),
)

/**
 * `LLVOVolume::getTextureCost`, verbatim. [width]/[height] are the
 * texture's full dimensions; unknown dimensions (the provider has no
 * size) are passed as 0, which the formula prices at 256 — the same
 * value the viewer's formula yields for a 0×0 texture. The two
 * alpha-gradient textures hardcode 320 because they flip between
 * 4×256 and 256×256 and would otherwise make complexity flicker.
 */
fun textureCost(id: Uuid, width: Int, height: Int): Int {
    if (id == IMG_ALPHA_GRAD_ID || id == IMG_ALPHA_GRAD_2D_ID) return 320
    return 256 + (16f * (height / 128f + width / 128f)).toInt()
}

/**
 * `LLVOVolume::getRenderCost`, verbatim, minus the renderer: [textures]
 * is the linkset-wide dedup set the caller owns (root + children share
 * it, so a texture used by two prims is priced once); the returned
 * value excludes texture costs, exactly as the viewer's comment says
 * ("total cost is returned value + 5 * size of the resulting set" is
 * stale — the caller adds [textureCost] per unique texture; see
 * [attachmentCost]).
 *
 * Returns 0 for a mesh sculpt whose mesh is unknown (`meshKnown`
 * false) — the viewer drops the cost deliberately ("something went
 * wrong - user should know their content isn't render-free"). A
 * non-mesh volume with no cost data falls back to 4 triangles
 * (`num_triangles <= 0` → 4), as the viewer does.
 */
fun volumeRenderCost(inputs: VolumeCostInputs, textures: MutableSet<Uuid>): Int {
    if (inputs.sculptKind == SculptKind.MESH && !inputs.meshKnown) return 0
    var numTriangles: Int
    val costs = inputs.meshCostData
    if (costs != null) {
        numTriangles = if (inputs.isAnimatedObject && inputs.isRiggedMesh) {
            // Scaling here is to make animated object vs non-animated
            // object ARC proportional to the corresponding calculations
            // for streaming cost.
            ((ANIMATED_OBJECT_COST_PER_KTRI * 0.001f * costs.estTrisForStreamingCost()) / 0.06f).toInt()
        } else {
            val radius = inputs.scale.length() * 0.5f
            costs.radiusWeightedTris(radius).toInt()
        }
    } else {
        numTriangles = 0
    }
    if (numTriangles <= 0) numTriangles = 4

    if (inputs.sculptKind == SculptKind.SCULPT) {
        inputs.sculptTextureId?.let { if (!textures.contains(it)) textures.add(it) }
    }

    var planar = false
    var animTex = false
    var alpha = false
    var invisi = false
    var glow = false
    var bump = false
    var shiny = false
    var weightedMesh = false
    if (inputs.sculptKind == SculptKind.MESH && inputs.meshKnown && inputs.isRiggedMesh) weightedMesh = true
    val flexi = inputs.isFlexible
    val particles = inputs.particles != null
    val producesLight = inputs.producesLight
    var mediaFaces = 0
    for (face in inputs.faces) {
        textures.add(face.textureId)
        if (face.alphaPool) {
            alpha = true
        } else if (face.primaryAlpha) {
            invisi = true
        }
        if (face.hasMedia) mediaFaces++
        if (face.bump != 0) bump = true
        if (face.shiny != 0) shiny = true
        if (face.glow > 0f) glow = true
        if (face.animTex) animTex = true
        if (face.texGen != 0) planar = true
    }

    // shame currently has the "base" cost of 1 point per 15 triangles, min 2.
    var shame = numTriangles * 5f
    if (shame < 2f) shame = 2f
    if (planar) shame *= 1.0f
    if (animTex) shame *= 4f
    if (alpha) shame *= 4f
    if (invisi) shame *= 1.2f
    if (glow) shame *= 1.5f
    if (bump) shame *= 1.25f
    if (shiny) shame *= 1.6f
    if (weightedMesh) shame *= 1.2f
    if (flexi) shame *= 5f

    if (particles) {
        val params = inputs.particles!!
        // part_data->mMaxAge is the PARTICLE max age (partMaxAge), not
        // the system max age (maxAge): the particle count is how many
        // particles are alive at once, burst rate × particle lifetime.
        val raw = params.burstPartCount * ceil(params.partMaxAge / params.burstRate)
        val numParticles = when {
            !raw.isFinite() -> 2048
            raw <= 0f -> 0
            else -> min(raw.toInt(), 2048)
        }
        val partSize = (max(params.startScaleX, params.endScaleX) + max(params.startScaleY, params.endScaleY)) / 2f
        shame += numParticles * partSize * 1f
    }
    if (producesLight) shame += 500f
    if (mediaFaces > 0) shame += mediaFaces * 1500f
    // Streaming cost for animated objects includes a fixed cost per
    // linkset. Add a corresponding charge here translated into
    // triangles, but not weighted by any graphics properties.
    if (inputs.isAnimatedObject && inputs.isAnimatedObjectRoot) {
        shame += (ANIMATED_OBJECT_BASE_COST / 0.06f) * 5.0f
    }
    return shame.toInt()
}

/** The breakdown `accountRenderComplexityForObject` keeps for one attachment. */
data class AttachmentCost(
    /** The clamped cost that joins the avatar total. */
    val cost: Int,
    /** The unclamped total (volume + textures + children) — the object-complexity list carries this, not the clamped value. */
    val unclampedTotal: Float,
    val volumeCost: Int,
    val textureCost: Int,
    val childrenCost: Int,
    /** Triangle/surface accumulations the viewer keeps for its breakdown display; the core does not track them (they feed no gate), so they read 0. */
    val visibleTriangleCount: Int = 0,
    val estTriangleCount: Float = 0f,
    val surfaceArea: Float = 0f,
)

/**
 * `LLVOAvatar::accountRenderComplexityForObject`, non-HUD half,
 * verbatim: the root volume's cost (plus the 1000 animated-object
 * surcharge when the root is an animated object) + the linkset's
 * unique-texture costs + the children's volume costs, clamped to
 * `[MIN_ATTACHMENT_COMPLEXITY, maxAttachmentComplexity]` before the
 * clamped value joins the avatar total — so one griefing attachment
 * cannot flip the wearer's total negative through S32 overflow.
 * [textures] is the caller's linkset-wide dedup set, shared across
 * the root and all children.
 */
fun attachmentCost(
    root: VolumeCostInputs,
    children: List<VolumeCostInputs>,
    textures: MutableSet<Uuid>,
    textureSizes: (Uuid) -> Pair<Int, Int>?,
    maxAttachmentComplexity: Float = DEFAULT_MAX_ATTACHMENT_COMPLEXITY,
): AttachmentCost {
    var volumeCost = 0
    if (root.isAnimatedObject) volumeCost += 1000
    volumeCost += volumeRenderCost(root, textures)
    var childrenCost = 0
    for (child in children) childrenCost += volumeRenderCost(child, textures)
    var texCost = 0
    for (id in textures) {
        val size = textureSizes(id)
        texCost += textureCost(id, size?.first ?: 0, size?.second ?: 0)
    }
    val total = volumeCost + texCost + childrenCost
    val clamped = total.toFloat().coerceIn(MIN_ATTACHMENT_COMPLEXITY, maxAttachmentComplexity).toInt()
    return AttachmentCost(clamped, total.toFloat(), volumeCost, texCost, childrenCost)
}

/** The breakdown the viewer keeps for one HUD attachment (self only; HUD costs never join the avatar total). */
data class HudCost(
    val objectsCost: Int,
    val texturesCost: Int,
    val texturesCount: Int,
    /** A rigged mesh sits on the HUD — the viewer warns once per attachment; the core reports it and the shell notifies. */
    val riggedMeshOnHud: Boolean,
)

/**
 * The HUD half of `accountRenderComplexityForObject`: the root and
 * children volume costs plus the unique-texture costs, unclamped and
 * kept out of the avatar total. No animated-object surcharge here.
 */
fun hudAttachmentCost(
    root: VolumeCostInputs,
    children: List<VolumeCostInputs>,
    textures: MutableSet<Uuid>,
    textureSizes: (Uuid) -> Pair<Int, Int>?,
): HudCost {
    var objectsCost = volumeRenderCost(root, textures)
    var rigged = root.isRiggedMesh && root.sculptKind == SculptKind.MESH
    for (child in children) {
        objectsCost += volumeRenderCost(child, textures)
        if (child.isRiggedMesh && child.sculptKind == SculptKind.MESH) rigged = true
    }
    var texCost = 0
    for (id in textures) {
        val size = textureSizes(id)
        texCost += textureCost(id, size?.first ?: 0, size?.second ?: 0)
    }
    return HudCost(objectsCost, texCost, textures.size, rigged)
}

/**
 * `LLVOAvatar::calculateBodyPartsComplexity`, verbatim: 200 per
 * defined baked slot (the eleven `BAKED_NUM_INDICES` channels), the
 * skirt channel only when a skirt wearable is worn, and a slot counts
 * only when its baked texture is defined and not [IMG_INVISIBLE].
 * [defined] is the caller's filtered set — the gatherer builds it
 * from [AppearanceTextures.bakedTextures], dropping zero and
 * invisible ids.
 */
fun bodyPartsCost(defined: Set<BakedTexture>, wearingSkirt: Boolean): Int {
    var cost = 0
    for (bake in defined) {
        if (bake == BakedTexture.BAKED_SKIRT && !wearingSkirt) continue
        cost += BODY_PART_COST
    }
    return cost
}

/**
 * The avatar total (`calculateUpdateRenderComplexity` accumulation):
 * body parts + each attachment's clamped cost + the control-avatar
 * component (0 until U-58 animesh lands — control avatars do not
 * exist in the base yet). The viewer also accumulates HUD/object
 * breakdown lists on the side; those are the shell's notifier data,
 * not part of the total.
 */
fun avatarComplexity(bodyParts: Int, attachments: List<Int>, controlAvatar: Int = 0): Long {
    var total = bodyParts.toLong() + controlAvatar
    for (cost in attachments) total += cost
    return total
}

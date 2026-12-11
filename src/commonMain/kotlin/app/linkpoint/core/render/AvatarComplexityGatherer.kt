package app.linkpoint.core.render

import app.linkpoint.base.Uuid
import app.linkpoint.core.scene.AttachmentPoint
import app.linkpoint.core.scene.AttachmentStore
import app.linkpoint.core.scene.AvatarAppearanceStore
import app.linkpoint.core.scene.SceneStore
import app.linkpoint.core.scene.SculptKind
import app.linkpoint.core.scene.SimObject
import app.linkpoint.core.scene.TextureIndex

/**
 * The ARC gatherer (design §14 U-57) — turns the scene + appearance
 * stores into per-avatar complexity values, feeding the scene store
 * the way the design doc's core half asks ("per-avatar complexity
 * values feeding the scene store", adjacent to U-27/U-28).
 *
 * The calculator ([volumeRenderCost], [attachmentCost]) is the
 * official formula verbatim; this class is the honest bridge from the
 * base's decoded state to that formula's inputs. Where the base cannot
 * feed an input, the gatherer passes the viewer's own fallback and the
 * gap is named here — the calculator never guesses:
 *
 * - F57.1 (prim triangles): a non-mesh volume has no mesh cost data in
 *   the base (prim triangle counts need the generated volume mesh's
 *   LOD sizes — a volume-geometry chunk), so it costs the viewer's
 *   4-triangle fallback plus its multipliers. The core's totals are a
 *   lower bound until that chunk lands; the gates still function.
 * - F57.2 (texture sizes): the fetcher knows sizes but the cost path
 *   does not — [ComplexityProviders.textureSizes] defaults to unknown
 *   (256 per texture, the formula's 0×0 value); the shell passes its
 *   texture cache when it has one.
 * - F57.3 (alpha pool / primary-alpha / animtex): not tracked by the
 *   base (the alpha pool needs the draw-pool assignment, animtex the
 *   texture-animation block, primary-alpha the fetched texture's
 *   format) — the face flags pass false, so the alpha/invisi/animtex
 *   multipliers never fire from core data.
 * - F57.4 (animated objects, RETIRED by U-58): `SimObject` now carries
 *   the 0x70 extended-mesh flags and the gatherer feeds the
 *   animated-object terms from the linkset root (see [gather]);
 *   attached animesh roots join the owning avatar's total as the
 *   control-avatar component, unattached ones via [controlAvatarCost].
 * - F57.5 (surface area): the attachment surface area is not computed
 *   (it needs prim surface areas) — the gatherer passes 0, so the
 *   area gate never fires; the complexity gate is the live one.
 * - F57.6 (media face count): the core does not know a prim's face
 *   count, so the media term counts each explicit media face plus the
 *   default face once; a prim whose every face carries media
 *   under-counts by (faces − 1) × 1500. Media is normally set on one
 *   face explicitly, where the count is exact.
 * - F57.7 (skirt): "wearing a skirt wearable" is proxied by the
 *   skirt local texture being defined in the appearance textures — a
 *   skirt wearable's texture is only sent when one is worn.
 */

/** The providers the gatherer reads mesh/texture facts from; the shell passes its caches, the defaults are "unknown". */
data class ComplexityProviders(
    /** Mesh cost data by mesh asset id (the shell's mesh cache, via [LlMesh.costData]); null = unknown. */
    val meshCosts: (Uuid) -> MeshCostData? = { null },
    /** Texture dimensions by texture id (the shell's texture cache); null = unknown (256 per texture). */
    val textureSizes: (Uuid) -> Pair<Int, Int>? = { null },
    /** Whether a mesh asset is rigged (has a skin); false = unknown / not rigged. */
    val meshRigged: (Uuid) -> Boolean = { false },
)

/** One world attachment's cost (joins the avatar total). */
data class AttachmentComplexity(
    val objectId: Uuid,
    val point: Int,
    val isHud: Boolean,
    val cost: AttachmentCost,
)

/** One HUD attachment's cost (never joins the avatar total; the shell's notifier data). */
data class HudComplexity(
    val objectId: Uuid,
    val point: Int,
    val cost: HudCost,
)

/** One avatar's full ARC breakdown. */
data class AvatarComplexityBreakdown(
    val agentId: Uuid,
    val bodyPartsCost: Int,
    val attachments: List<AttachmentComplexity>,
    val hud: List<HudComplexity>,
    /** Attached animesh roots, costed as control avatars (U-58): their cost joins the total via the control-avatar component, not the attachment list. */
    val controlAvatars: List<AttachmentComplexity> = emptyList(),
    val total: Long,
)

class AvatarComplexityGatherer(
    private val scene: SceneStore,
    private val appearances: AvatarAppearanceStore,
    private val attachments: AttachmentStore,
) {

    /**
     * Immutable single-pass index over one [SceneStore.snapshot], shared across
     * all avatars and animesh roots in a recomputation pass so complexity
     * gathering scales linearly with scene size instead of snapshotting and
     * re-indexing per root.
     */
    class SceneIndex private constructor(
        val objects: List<SimObject>,
        val byLocalId: Map<Long, SimObject>,
        val byParentId: Map<Long, List<SimObject>>,
        private val attachmentRootsByAgent: Map<Uuid, List<SimObject>>,
    ) {
        /** Attachment roots for one avatar: scene objects whose parent is that avatar. */
        fun attachmentRoots(agentId: Uuid): List<SimObject> =
            attachmentRootsByAgent[agentId] ?: emptyList()

        /** All descendants of a root, breadth-first by parent link. */
        fun descendants(root: SimObject): List<SimObject> {
            val direct = byParentId[root.localId] ?: return emptyList()
            val out = ArrayList<SimObject>(direct.size)
            val queue = ArrayDeque<SimObject>(direct.size)
            for (child in direct) {
                out += child
                queue.add(child)
            }
            while (queue.isNotEmpty()) {
                val cur = queue.removeFirst()
                val next = byParentId[cur.localId] ?: continue
                for (child in next) {
                    out += child
                    queue.add(child)
                }
            }
            return out
        }

        /**
         * The linkset root of [obj] within this snapshot (matching
         * [SceneStore.linkRoot]: avatar parenting stops the walk).
         */
        fun linkRoot(obj: SimObject): SimObject? {
            var cur = obj
            var depth = 0
            while (cur.parentId != 0L) {
                val parent = byLocalId[cur.parentId] ?: return null
                if (parent.isAvatar) return cur
                cur = parent
                if (++depth > 8) return null
            }
            return cur
        }

        companion object {
            fun build(all: List<SimObject>): SceneIndex {
                val byLocalId = HashMap<Long, SimObject>(maxOf(16, all.size * 2))
                val byParentId = HashMap<Long, MutableList<SimObject>>()
                for (obj in all) {
                    byLocalId[obj.localId] = obj
                    if (obj.parentId != 0L) {
                        byParentId.getOrPut(obj.parentId) { ArrayList() }.add(obj)
                    }
                }
                val attachmentRootsByAgent = HashMap<Uuid, MutableList<SimObject>>()
                for (obj in all) {
                    if (obj.parentId == 0L) continue
                    val parent = byLocalId[obj.parentId] ?: continue
                    if (parent.isAvatar) {
                        val agentId = parent.fullId ?: continue
                        attachmentRootsByAgent.getOrPut(agentId) { ArrayList() }.add(obj)
                    }
                }
                return SceneIndex(all, byLocalId, byParentId, attachmentRootsByAgent)
            }
        }
    }

    /** Snapshot the scene once and build a reusable [SceneIndex] for one recomputation pass. */
    fun snapshotIndex(): SceneIndex = SceneIndex.build(scene.snapshot())

    /** Gather one avatar's breakdown (body parts + world attachments + HUD). Never null — an avatar with no appearance record costs 0 body parts. */
    fun gather(
        agentId: Uuid,
        providers: ComplexityProviders = ComplexityProviders(),
        index: SceneIndex = snapshotIndex(),
    ): AvatarComplexityBreakdown {
        val appearance = appearances.appearance(agentId)
        val defined = appearance?.textures?.bakedTextures?.entries
            ?.filter { (_, id) -> id != Uuid.ZERO && id != IMG_INVISIBLE_ID }
            ?.map { it.key }
            ?.toSet() ?: emptySet()
        val wearingSkirt = appearance?.textures?.explicitTextures?.get(TextureIndex.TEX_SKIRT)
            ?.let { it != IMG_INVISIBLE_ID } ?: false
        val bodyParts = bodyPartsCost(defined, wearingSkirt)

        val roots = index.attachmentRoots(agentId)
        val world = ArrayList<AttachmentComplexity>()
        val hud = ArrayList<HudComplexity>()
        val control = ArrayList<AttachmentComplexity>()
        for (root in roots) {
            val point = AttachmentPoint.fromId(root.state)?.id
                ?: root.fullId?.let { attachments.attachmentByObjectId(it)?.point?.id }
                ?: -1
            val isHud = AttachmentPoint.fromId(point)?.isHud ?: false
            val children = index.descendants(root)
            val textures = LinkedHashSet<Uuid>()
            val rootInputs = volumeInputs(root, providers, isRigged(root, providers), index)
            val childInputs = children.map { volumeInputs(it, providers, isRigged(it, providers), index) }
            if (root.isAnimeshRoot) {
                // An attached animesh root is a control avatar, not an
                // attachment (U-58, D58.5): the viewer accounts its ARC
                // with the avatar it is attached to, via the
                // control-avatar component — never as a plain attachment,
                // and never on a HUD point.
                val cost = attachmentCost(rootInputs, childInputs, textures, providers.textureSizes)
                control += AttachmentComplexity(root.fullId ?: Uuid.ZERO, point, false, cost)
            } else if (isHud) {
                val cost = hudAttachmentCost(rootInputs, childInputs, textures, providers.textureSizes)
                hud += HudComplexity(root.fullId ?: Uuid.ZERO, point, cost)
            } else {
                val cost = attachmentCost(rootInputs, childInputs, textures, providers.textureSizes)
                world += AttachmentComplexity(root.fullId ?: Uuid.ZERO, point, isHud, cost)
            }
        }
        val total = avatarComplexity(bodyParts, world.map { it.cost.cost }, control.sumOf { it.cost.cost })
        return AvatarComplexityBreakdown(agentId, bodyParts, world, hud, control, total)
    }

    /** Gather every listed avatar's breakdown (the session's recompute). */
    fun gatherAll(
        agentIds: Collection<Uuid>,
        providers: ComplexityProviders = ComplexityProviders(),
        index: SceneIndex = snapshotIndex(),
    ): Map<Uuid, AvatarComplexityBreakdown> =
        agentIds.associateWith { gather(it, providers, index) }

    /**
     * One animesh root's own cost (U-58): the viewer's
     * `calculateControlAvatarComplexity` — `accountRenderComplexityForObject`
     * on the root volume. The session keeps one of these per known animesh
     * root (attached or in-world) so the control avatar's own render
     * decision reads its own complexity; attached roots additionally join
     * their owner's total through [gather]'s control-avatar component.
     */
    fun controlAvatarCost(
        root: SimObject,
        providers: ComplexityProviders = ComplexityProviders(),
        index: SceneIndex = snapshotIndex(),
    ): Int {
        val children = index.descendants(root)
        val textures = LinkedHashSet<Uuid>()
        val rootInputs = volumeInputs(root, providers, isRigged(root, providers), index)
        val childInputs = children.map { volumeInputs(it, providers, isRigged(it, providers), index) }
        return attachmentCost(rootInputs, childInputs, textures, providers.textureSizes).cost
    }

    /** Whether a volume's mesh is rigged: the attachment store's flag, or the mesh provider's skin knowledge. */
    private fun isRigged(obj: SimObject, providers: ComplexityProviders): Boolean {
        val stored = obj.fullId?.let { attachments.attachmentByObjectId(it)?.isRigged } ?: false
        if (stored) return true
        val meshId = obj.sculpt?.assetId ?: return false
        return obj.sculpt?.kind == SculptKind.MESH && providers.meshRigged(meshId)
    }

    /** One [SimObject] as the calculator's volume inputs. */
    private fun volumeInputs(
        obj: SimObject,
        providers: ComplexityProviders,
        isRigged: Boolean,
        index: SceneIndex,
    ): VolumeCostInputs {
        val sculptKind = obj.sculpt?.kind ?: SculptKind.NONE
        val meshId = obj.sculpt?.assetId
        val costs = if (sculptKind != SculptKind.NONE && meshId != null) providers.meshCosts(meshId) else null
        val faces = obj.textures?.let { te ->
            val explicit = te.explicitFaces.sorted().map { te.face(it) }
            explicit + te.default
        } ?: emptyList()
        // An animesh volume reads the flag from its linkset root (U-58):
        // the root's own flag for the root volume, the root's flag for any
        // child of the linkset — the viewer's `isAnimatedObject()` is a
        // property of the root, consulted per volume.
        val linkRoot = if (obj.parentId == 0L) obj else index.linkRoot(obj)
        val isAnimated = linkRoot?.isAnimeshRoot == true
        return VolumeCostInputs(
            scale = obj.scale,
            sculptKind = sculptKind,
            sculptTextureId = if (sculptKind == SculptKind.SCULPT) meshId else null,
            meshCostData = costs,
            // The early return only fires for a mesh sculpt with no
            // mesh size; a non-mesh sculpt with unknown cost data
            // falls back to the 4-triangle minimum, as the viewer does.
            meshKnown = sculptKind != SculptKind.MESH || costs != null,
            isRiggedMesh = isRigged && sculptKind == SculptKind.MESH,
            isAnimatedObject = isAnimated,
            isAnimatedObjectRoot = obj.isAnimeshRoot,
            isFlexible = obj.hasFlexible,
            particles = obj.particles,
            producesLight = obj.hasLight,
            faces = faces.map { VolumeFace(it.textureId, it.glow, it.bump, it.shiny, it.hasMedia, it.texGen) },
        )
    }
}

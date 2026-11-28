package app.linkpoint.core.scene

/**
 * AV-7: the visual-param apply path — turns a set of visual-param weights into
 * deformed avatar geometry, following the official viewer's apply() implementations
 * at the avatar-kit pin (cc3888cf), read for this item:
 *
 * - Weight clamping per LLVisualParam::setWeight (clamp to the param's own
 *   [min, max]; the mNext chain passes one weight to every copy of a param, each
 *   copy clamping independently — [MorphTables] keeps every copy's own range).
 * - Driver cascade per LLDriverParam::setWeight/getDrivenWeight: each driven
 *   param's weight is the trapezoid of the driver weight (see [drivenWeight]).
 *   No driven param in the LAD is itself a driver (verified over the table), so
 *   the viewer's set-time cascade is a single pass in driver order. The
 *   mIsAnimating extrapolation branches are not implemented: the core has no
 *   weight-animation system, and appearance weights arrive final.
 * - Morph application per LLPolyMorphTarget::apply: a DIFFERENTIAL update —
 *   each target tracks its last applied weight and adds
 *   `delta * (curWeight - lastWeight)` (or the param default when the param's
 *   sex does not match the avatar's). Positions accumulate raw; normals
 *   accumulate into a scaled-normal buffer at NORMAL_SOFTEN_FACTOR and are
 *   re-normalised; binormals likewise, re-orthogonalised against the normal;
 *   tex coords accumulate raw. Clothing morphs additionally accumulate the
 *   clothing-weight offsets. Volume morphs shift collision volumes.
 * - Skeletal distortion per LLPolySkeletalDistortion::apply: joint scales and
 *   offsets move by (effective - last) * deformation. Collision volumes are
 *   the skeleton's scale-inheriting children (LLAvatarJointCollisionVolume is
 *   the only inheritScale()==true joint), so a bone deformation also registers
 *   on its volumes, weighted by their rest scale.
 *
 * Working state is seeded per LLPolyMesh::initializeForMorph — including its
 * quirk of seeding the working binormals from the base NORMALS, not the base
 * binormals (llpolymesh.cpp; reproduced deliberately, it is the viewer's
 * behaviour and downstream binormal math depends on it).
 *
 * Sex is an input: the engine defaults to [AvatarSex.BOTH] (every param
 * applies), matching a character whose sex has not been specialised.
 */
object MorphMath {
    /** NORMAL_SOFTEN_FACTOR in llpolymorph.cpp. */
    const val NORMAL_SOFTEN_FACTOR: Float = 0.65f

    fun clampWeight(weight: Float, min: Float, max: Float): Float =
        if (weight < min) min else if (weight > max) max else weight

    /**
     * LLDriverParam::getDrivenWeight (non-animating path): the trapezoid —
     * driven_min below min1, ramp to driven_max across [min1, max1], flat
     * driven_max across [max1, max2], ramp back down across [max2, min2],
     * and beyond min2 the endpoint rule (driven_max iff max2 >= driver max).
     * [drivenMin]/[drivenMax] are the driven param's head-of-chain range.
     */
    fun drivenWeight(
        driverWeight: Float,
        entry: DrivenEntry,
        drivenMin: Float,
        drivenMax: Float,
        driverMin: Float,
        driverMax: Float,
    ): Float {
        return when {
            driverWeight <= entry.min1 ->
                if (entry.min1 == entry.max1 && entry.min1 <= driverMin) drivenMax else drivenMin
            driverWeight <= entry.max1 -> {
                val t = (driverWeight - entry.min1) / (entry.max1 - entry.min1)
                drivenMin + t * (drivenMax - drivenMin)
            }
            driverWeight <= entry.max2 -> drivenMax
            driverWeight <= entry.min2 -> {
                val t = (driverWeight - entry.max2) / (entry.min2 - entry.max2)
                drivenMax + t * (drivenMin - drivenMax)
            }
            else -> if (entry.max2 >= driverMax) drivenMax else drivenMin
        }
    }

    /**
     * Resolve a raw weight set (e.g. AV-3's decoded AvatarAppearance weights)
     * into effective weights for every param: transmitted params clamp to
     * their AV-2 ranges (absent = default), then the driver cascade fills in
     * every driven param. Non-transmitted, non-driven params keep their
     * canonical defaults.
     */
    fun resolveWeights(input: Map<Int, Float>): Map<Int, Float> {
        // Start from the caller's weights: params that are neither transmitted
        // nor driven still carry caller-set weights in the viewer (every LAD
        // param has a weight); the passes below then impose the wire clamps
        // and the driver cascade on top.
        val out = HashMap<Int, Float>(input)
        for (p in VisualParams.TRANSMITTED) {
            val raw = input[p.id] ?: p.defaultWeight
            out[p.id] = clampWeight(raw, p.minWeight, p.maxWeight)
        }
        for (driver in MorphTables.DRIVERS) {
            val driverWeight = out[driver.id]
                ?: clampWeight(input[driver.id] ?: driver.defaultWeight, driver.minWeight, driver.maxWeight)
            out[driver.id] = driverWeight
            for (entry in driver.driven) {
                val range = MorphTables.canonicalRange(entry.drivenId) ?: continue
                out[entry.drivenId] = drivenWeight(
                    driverWeight, entry, range.first, range.second,
                    driver.minWeight, driver.maxWeight,
                )
            }
        }
        return out
    }
}

/**
 * Stateful morph application for one avatar: attach base meshes by LAD mesh
 * type, set weights, and read back deformed geometry. Mirrors the viewer's
 * per-avatar param instances: every morph/skeleton param starts at its
 * default weight with last-applied weight 0, so the first [apply] deforms by
 * the defaults exactly as the viewer's first apply() does.
 */
class MorphEngine {
    /** Per-mesh working state (LLPolyMesh's writable arrays + per-target last weights). */
    private class MeshState(val meshType: String, val base: AvatarBaseMesh) {
        val coords: Array<Vec3> = base.coords.copyOf()
        val normals: Array<Vec3> = base.normals.copyOf()
        val scaledNormals: Array<Vec3> = base.normals.copyOf()
        // initializeForMorph seeds binormals AND scaled binormals from the base normals.
        val binormals: Array<Vec3> = base.normals.copyOf()
        val scaledBinormals: Array<Vec3> = base.normals.copyOf()
        val texCoords: Array<Vec2> = base.texCoords.copyOf()
        val clothingWeights: Array<Vec3> = Array(base.numVertices) { Vec3.ZERO }
        val clothingMaskW: FloatArray = FloatArray(base.numVertices) { 1f }

        /** LAD entries for this mesh type that found morph data (viewer drops the rest). */
        val entries: List<MorphParam> =
            MorphTables.MORPHS_BY_MESH[meshType].orEmpty().filter { base.morphData(it.name) != null }
        val lastWeights: FloatArray = FloatArray(entries.size)
        val masks: Array<FloatArray?> = arrayOfNulls(entries.size)
    }

    private val meshes = LinkedHashMap<String, MeshState>()

    // Skeletal distortion state: working joint scales/positions start at the
    // AV-2 rest pose; collision volumes likewise (keyed "VOLUME:<name>" in the
    // scale map, since in the viewer they are joints of the skeleton tree).
    private val jointScales = HashMap<String, Vec3>()
    private val jointPositions = HashMap<String, Vec3>()
    private val skeletonLastWeights = HashMap<Int, Float>()

    /** Registered per-unit-weight scale deltas: bone name (or volume name) -> delta. */
    private val scaleDeltas = HashMap<Int, Map<String, Vec3>>()
    private val offsetDeltas = HashMap<Int, Map<String, Vec3>>()

    // Collision-volume working state for volume morphs (keyed by volume name).
    private val volumeScales = HashMap<String, Vec3>()
    private val volumePositions = HashMap<String, Vec3>()
    private val volumeLastWeights = HashMap<Int, Float>()

    init {
        for (bone in AvatarSkeleton.BONE_TABLE) {
            jointScales[bone.name] = bone.scale
            jointPositions[bone.name] = bone.pos
        }
        for (vol in AvatarSkeleton.COLLISION_VOLUME_TABLE) {
            volumeScales[vol.name] = vol.scale
            volumePositions[vol.name] = vol.pos
        }
        // LLPolySkeletalDistortion::setInfo registration: each bone entry stores
        // its raw scale deformation; each collision volume parented to that bone
        // (the scale-inheriting children) stores restScale * deformation.
        val volumesByParent = AvatarSkeleton.COLLISION_VOLUME_TABLE.groupBy { it.parentBone }
        for (param in MorphTables.SKELETON_PARAMS) {
            val scales = LinkedHashMap<String, Vec3>()
            val offsets = LinkedHashMap<String, Vec3>()
            for (bone in param.bones) {
                scales[bone.bone] = bone.scale
                for (vol in volumesByParent[bone.bone].orEmpty()) {
                    scales[vol.name] = Vec3(
                        vol.scale.x * bone.scale.x,
                        vol.scale.y * bone.scale.y,
                        vol.scale.z * bone.scale.z,
                    )
                }
                if (bone.offset != null) offsets[bone.bone] = bone.offset
            }
            scaleDeltas[param.id] = scales
            offsetDeltas[param.id] = offsets
            skeletonLastWeights[param.id] = 0f
        }
    }

    /** Attach a decoded base mesh under its LAD mesh type (e.g. "headMesh"). */
    fun attachMesh(meshType: String, base: AvatarBaseMesh) {
        meshes[meshType] = MeshState(meshType, base)
    }

    fun attachedMeshTypes(): Set<String> = meshes.keys

    /** The current deformed positions for an attached mesh (live array; do not mutate). */
    fun coords(meshType: String): Array<Vec3>? = meshes[meshType]?.coords

    /** The current deformed normals for an attached mesh. */
    fun normals(meshType: String): Array<Vec3>? = meshes[meshType]?.normals

    /** The current deformed binormals for an attached mesh. */
    fun binormals(meshType: String): Array<Vec3>? = meshes[meshType]?.binormals

    /** The current deformed tex coords for an attached mesh. */
    fun texCoords(meshType: String): Array<Vec2>? = meshes[meshType]?.texCoords

    /** Clothing-morph offset accumulation (xyz) + last mask weight (w) per vertex. */
    fun clothingWeights(meshType: String): Array<Vec3>? = meshes[meshType]?.clothingWeights

    /** Working scale of a skeleton joint (bone name) after distortion. */
    fun jointScale(bone: String): Vec3? = jointScales[bone]

    /** Working position of a skeleton joint (bone name) after distortion. */
    fun jointPosition(bone: String): Vec3? = jointPositions[bone]

    /** Working scale of a collision volume (volume-morph target). */
    fun volumeScale(volume: String): Vec3? = volumeScales[volume]

    /** Working position of a collision volume (volume-morph target). */
    fun volumePosition(volume: String): Vec3? = volumePositions[volume]

    /**
     * Apply a raw weight set: resolves clamps + the driver cascade, then runs
     * the differential apply for every morph target and skeleton param.
     * Repeated calls with changed weights move the geometry by the deltas,
     * exactly as the viewer's successive apply() calls do.
     */
    fun apply(rawWeights: Map<Int, Float>, avatarSex: AvatarSex = AvatarSex.BOTH) {
        val weights = MorphMath.resolveWeights(rawWeights)
        for (state in meshes.values) {
            applyMesh(state, weights, avatarSex)
        }
        applyVolumeMorphs(weights, avatarSex)
        applySkeleton(weights, avatarSex)
    }

    /**
     * Volume morphs are a property of the PARAM in the LAD (the viewer hangs
     * them on the morph target, but the same param's copies in other meshes
     * carry none — the data is authored once per param), so the core applies
     * them in one param-level pass with their own differential state, whether
     * or not the carrying mesh is attached.
     */
    private fun applyVolumeMorphs(weights: Map<Int, Float>, avatarSex: AvatarSex) {
        for (entry in VOLUME_MORPH_PARAMS) {
            var curWeight = weights[entry.id] ?: entry.defaultWeight
            if (curWeight.isNaN()) curWeight = 0f
            curWeight = MorphMath.clampWeight(curWeight, entry.minWeight, entry.maxWeight)
            val effective = if (avatarSex.matches(entry.sex)) curWeight else entry.defaultWeight
            val last = volumeLastWeights[entry.id] ?: 0f
            val delta = effective - last
            volumeLastWeights[entry.id] = effective
            if (delta == 0f) continue
            for (volumeMorph in entry.volumeMorphs) {
                volumeScales[volumeMorph.volume]?.let {
                    volumeScales[volumeMorph.volume] = it + volumeMorph.scale * delta
                }
                volumePositions[volumeMorph.volume]?.let {
                    volumePositions[volumeMorph.volume] = it + volumeMorph.pos * delta
                }
            }
        }
    }

    private fun applyMesh(state: MeshState, weights: Map<Int, Float>, avatarSex: AvatarSex) {
        for (index in state.entries.indices) {
            applyMeshEntry(state, index, weights, avatarSex)
        }
    }

    private fun applySkeleton(weights: Map<Int, Float>, avatarSex: AvatarSex) {
        for (param in MorphTables.SKELETON_PARAMS) {
            var curWeight = weights[param.id] ?: param.defaultWeight
            if (curWeight.isNaN()) curWeight = 0f
            curWeight = MorphMath.clampWeight(curWeight, param.minWeight, param.maxWeight)
            val effective = if (avatarSex.matches(param.sex)) curWeight else param.defaultWeight
            val last = skeletonLastWeights[param.id] ?: 0f
            val delta = effective - last
            skeletonLastWeights[param.id] = effective
            if (delta == 0f) continue
            for ((joint, scaleDelta) in scaleDeltas[param.id].orEmpty()) {
                val current = jointScales[joint] ?: volumeScales[joint] ?: continue
                val updated = current + scaleDelta * delta
                if (jointScales.containsKey(joint)) jointScales[joint] = updated else volumeScales[joint] = updated
            }
            for ((joint, posDelta) in offsetDeltas[param.id].orEmpty()) {
                val current = jointPositions[joint] ?: continue
                jointPositions[joint] = current + posDelta * delta
            }
        }
    }

    /**
     * LLPolyMorphTarget::applyMask equivalent: install (or replace, or clear
     * with null) the per-vertex mask of one morph target. Replacing a mask
     * first removes the old masked contribution, resets the target's last
     * weight to 0 and re-applies at the current weights — the viewer's exact
     * dance. [weights] are the already-resolved weights to re-apply with.
     */
    fun setMorphMask(
        meshType: String,
        paramId: Int,
        maskWeights: FloatArray?,
        weights: Map<Int, Float>,
        avatarSex: AvatarSex = AvatarSex.BOTH,
    ) {
        val state = meshes[meshType] ?: return
        val index = state.entries.indexOfFirst { it.id == paramId }
        if (index < 0) return
        val entry = state.entries[index]
        val data = state.base.morphData(entry.name) ?: return
        val oldMask = state.masks[index]
        if (oldMask != null) {
            removeMaskedContribution(state, entry, data, oldMask, state.lastWeights[index])
        }
        state.masks[index] = maskWeights
        state.lastWeights[index] = 0f
        applyMeshEntry(state, index, MorphMath.resolveWeights(weights), avatarSex)
    }

    private fun applyMeshEntry(state: MeshState, index: Int, weights: Map<Int, Float>, avatarSex: AvatarSex) {
        val entry = state.entries[index]
        val data = state.base.morphData(entry.name) ?: return
        var curWeight = weights[entry.id] ?: entry.defaultWeight
        if (curWeight.isNaN()) curWeight = 0f
        curWeight = MorphMath.clampWeight(curWeight, entry.minWeight, entry.maxWeight)
        val effective = if (avatarSex.matches(entry.sex)) curWeight else entry.defaultWeight
        var lastWeight = state.lastWeights[index]
        if (lastWeight.isNaN()) lastWeight = curWeight + 0.001f
        val delta = effective - lastWeight
        state.lastWeights[index] = lastWeight + delta
        if (delta == 0f) return
        val mask = state.masks[index]
        for (v in 0 until data.numIndices) {
            val meshVert = data.vertexIndices[v]
            val maskWeight = mask?.get(v) ?: 1f
            val dw = delta * maskWeight
            state.coords[meshVert] = state.coords[meshVert] + data.coords[v] * dw
            if (entry.clothingMorph) {
                state.clothingWeights[meshVert] = state.clothingWeights[meshVert] + data.coords[v] * dw
                state.clothingMaskW[meshVert] = maskWeight
            }
            val scaledNormal = state.scaledNormals[meshVert] + data.normals[v] * (dw * MorphMath.NORMAL_SOFTEN_FACTOR)
            state.scaledNormals[meshVert] = scaledNormal
            val norm = normalizeFast(scaledNormal)
            state.normals[meshVert] = norm
            var binorm = data.binormals[v]
            if (!isFinite(binorm) || binorm.dot(binorm) <= APPROXIMATELY_ZERO) binorm = Vec3(1f, 0f, 0f)
            val scaledBinormal = state.scaledBinormals[meshVert] + binorm * (dw * MorphMath.NORMAL_SOFTEN_FACTOR)
            state.scaledBinormals[meshVert] = scaledBinormal
            val tangent = scaledBinormal.cross(norm)
            state.binormals[meshVert] = normalizeFast(norm.cross(tangent))
            state.texCoords[meshVert] = state.texCoords[meshVert] + data.texCoords[v] * dw
        }
    }

    /** Subtract a masked morph contribution (applyMask's removal pass). */
    private fun removeMaskedContribution(
        state: MeshState,
        entry: MorphParam,
        data: MorphTargetData,
        mask: FloatArray,
        lastWeight: Float,
    ) {
        for (v in 0 until data.numIndices) {
            val meshVert = data.vertexIndices[v]
            val w = lastWeight * mask[v]
            state.coords[meshVert] = state.coords[meshVert] - data.coords[v] * w
            state.scaledNormals[meshVert] =
                state.scaledNormals[meshVert] - data.normals[v] * (w * MorphMath.NORMAL_SOFTEN_FACTOR)
            state.scaledBinormals[meshVert] =
                state.scaledBinormals[meshVert] - data.binormals[v] * (w * MorphMath.NORMAL_SOFTEN_FACTOR)
            state.texCoords[meshVert] = state.texCoords[meshVert] - data.texCoords[v] * w
            if (entry.clothingMorph) {
                state.clothingWeights[meshVert] = state.clothingWeights[meshVert] - data.coords[v] * w
            }
        }
        // The viewer does not re-normalise normals on the removal pass; the
        // next apply() rewrites them from the scaled buffers.
    }

    private fun isFinite(v: Vec3): Boolean =
        v.x.isFinite() && v.y.isFinite() && v.z.isFinite()

    /** The viewer's normalize3fast is a fast approximate normalise; exact here. */
    private fun normalizeFast(v: Vec3): Vec3 {
        val l = v.length()
        return if (l > 1e-12f) v * (1f / l) else v
    }

    companion object {
        /** F_APPROXIMATELY_ZERO in the viewer's math headers. */
        private const val APPROXIMATELY_ZERO: Float = 1e-6f

        /** Every LAD morph param carrying volume morphs, one entry per param ID. */
        private val VOLUME_MORPH_PARAMS: List<MorphParam> =
            MorphTables.MORPHS_BY_MESH.values.flatten()
                .filter { it.volumeMorphs.isNotEmpty() }
                .distinctBy { it.id }

        /**
         * LLPolyVertexMask::generateMask: per morph vertex, sample the mask
         * texture at the vertex's UV (the shared-vert destination's UV when a
         * remap exists), taking the LAST component, /255, optionally inverted.
         * Returns null when there is no texture data (the viewer's weights
         * are then all 0).
         */
        fun generateMask(
            mesh: AvatarBaseMesh,
            data: MorphTargetData,
            textureData: ByteArray?,
            width: Int,
            height: Int,
            numComponents: Int,
            invert: Boolean,
        ): FloatArray {
            val out = FloatArray(data.numIndices)
            for (i in 0 until data.numIndices) {
                val vertIndex = data.vertexIndices[i]
                val shared = mesh.sharedVerts[vertIndex]
                val uv = mesh.texCoords[shared ?: vertIndex]
                val s = (uv.x * (width - 1)).toInt().coerceIn(0, width - 1)
                val t = (uv.y * (height - 1)).toInt().coerceIn(0, height - 1)
                var w = if (textureData != null) {
                    (textureData[(t * width + s) * numComponents + (numComponents - 1)].toInt() and 0xFF) / 255f
                } else {
                    0f
                }
                if (invert) w = 1f - w
                out[i] = w
            }
            return out
        }

    }
}

package app.linkpoint.core.scene

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pose-aware skinning bounds (design §14 U-31, core side): the §6 performance
 * rule — "frustum culling against per-mesh bounds; skinned objects excluded
 * from culling until bounds are pose-aware" — becomes implementable with
 * this file. The shell owns the frustum test's call cadence and the Filament
 * bounding-box write; the core owns the math, which is pure functions of
 * mesh + rig + pose already stored elsewhere, so the session verbs are
 * on-demand, never a churning flow.
 *
 * Viewer model (official viewer `release`, read 2026-11-30):
 *
 *  - `LLRiggedVolume::update` (llvovolume.cpp:4881+) builds a matrix palette
 *    via `LLSkinningUtil::initSkinningMatrixPalette` (joint world matrix ×
 *    inverse bind), deforms each vertex as `dst = final_mat * (bindShape * v)`
 *    with `final_mat` the weight-blended palette, and takes per-face extents
 *    from the deformed positions; `genBBoxes` (llvovolume.cpp:1751+) unions
 *    them into the drawable's spatial extents — the culling bounds. That
 *    exact path is [SkinningBounds.skinnedBounds] here.
 *  - `LLVOAvatar::calculateSpatialExtents` (llvoavatar.cpp:1371+) builds the
 *    avatar's own dynamic box: seed at the pelvis world position, stretch by
 *    all polymesh joint world positions, pad 0.25 on all sides, add static
 *    (non-rigged) attachment spatial extents, skip rigged attachments (they
 *    carry their own dynamic boxes). That is
 *    [SkinningBounds.avatarSpatialExtents] here.
 *  - Joint world matrices come from `LLJoint::setRotation`, which REPLACES
 *    the local rotation (llkeyframemotion.cpp:408 sets joint state directly
 *    from curve values), so a sampled pose rotation is absolute, not an
 *    offset from rest. Rest rotations come from the skeleton XML `rot` via
 *    `mayaQ(x, y, z, XYZ)` (llavatarappearance.cpp:633) —
 *    [mayaQuatXyz] here; the ZYX twin for legacy .anim keys already lives
 *    in `KeyframeMotion`.
 *  - The alternate inverse-bind translations become per-joint position
 *    overrides when they differ from the skeleton rest position by more than
 *    0.1 mm (`LLJoint::aboveJointPosThreshold`, lljoint.cpp:396-401,
 *    `LL_JOINT_TRESHOLD_POS_OFFSET`); the pelvis offset of a skin block is a
 *    Z offset (`pelvisZOffset`, llvoavatar.cpp:6674, applied as a pelvis
 *    fixup). Both are [SkeletonPose] inputs.
 *  - Amortisation precedent: `AvatarExtentRefreshPeriodBatch` (default 4
 *    frames) / `AvatarExtentRefreshMaxPerBatch` (default 5 avatars) — the
 *    viewer refreshes avatar extents in batches across frames, not every
 *    frame for every avatar. Shells should refresh on pose change or in a
 *    capped batch, not per frame per avatar.
 *
 * Matrix layout: column-major `FloatArray(16)`, translation at indices
 * 12/13/14 — the in-house TS stack's layout
 * (`avatar-skeleton.ts`: "SL stores matrices in a row-vector layout, which
 * read as column-major is exactly the column-vector form, so no transpose
 * is needed"), matching `LlMesh`'s "column major, as the official viewer
 * reads them" skin matrices. `Mat4.multiply(a, b)` is the standard
 * column-major product a·b, so `world * inverseBind * bindShape` reads
 * left to right.
 *
 * All bounds are in **avatar space** (the space of the joint world
 * matrices): the shell composes with the avatar's region transform (8
 * corners) to get region-space bounds for culling — the viewer's drawable
 * render matrix. A rigged mesh is positioned by the skeleton, not by the
 * attachment object's transform, so the object transform is not composed
 * here. HUD attachments (points 31–38) are screen-space, Pass 2 — no
 * world culling; their avatar-space bound serves Pass-2 hit-testing and
 * layout instead.
 *
 * Morphs: the viewer deforms whatever positions the volume currently holds,
 * so morphed positions are included implicitly. The functions here take the
 * faces (with positions) as input, so a caller that applied morphs passes
 * post-morph positions. The session verbs use the stored (unmorphed)
 * decoded faces; a morph-aware session verb is not part of this chunk.
 */
object Mat4 {
    fun identity(): FloatArray =
        floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

    /** The standard column-major product a·b: C[c*4+r] = Σ_k A[k*4+r]·B[c*4+k]. */
    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        require(a.size == 16 && b.size == 16) { "Mat4.multiply needs 16-float matrices" }
        val out = FloatArray(16)
        for (c in 0..3) for (r in 0..3) {
            var s = 0f
            for (k in 0..3) s += a[k * 4 + r] * b[c * 4 + k]
            out[c * 4 + r] = s
        }
        return out
    }

    /** TRS compose: M = T · R · S, R from the quaternion (column-major). */
    fun compose(position: Vec3, rotation: Quat, scale: Vec3): FloatArray {
        val x = rotation.x; val y = rotation.y; val z = rotation.z; val w = rotation.w
        val xx = x * x; val yy = y * y; val zz = z * z
        val xy = x * y; val xz = x * z; val yz = y * z
        val wx = w * x; val wy = w * y; val wz = w * z
        // Rotation columns; each column is then scaled by the matching scale axis (T·R·S).
        val r = floatArrayOf(
            1f - 2f * (yy + zz), 2f * (xy + wz), 2f * (xz - wy), 0f,
            2f * (xy - wz), 1f - 2f * (xx + zz), 2f * (yz + wx), 0f,
            2f * (xz + wy), 2f * (yz - wx), 1f - 2f * (xx + yy), 0f,
            0f, 0f, 0f, 1f,
        )
        val out = FloatArray(16)
        for (c in 0..2) {
            val s = when (c) { 0 -> scale.x; 1 -> scale.y; else -> scale.z }
            for (row in 0..2) out[c * 4 + row] = r[c * 4 + row] * s
        }
        out[12] = position.x; out[13] = position.y; out[14] = position.z; out[15] = 1f
        return out
    }

    /** The affine image of a point (w = 1). */
    fun transformPoint(m: FloatArray, v: Vec3): Vec3 {
        require(m.size == 16) { "Mat4.transformPoint needs a 16-float matrix" }
        return Vec3(
            m[0] * v.x + m[4] * v.y + m[8] * v.z + m[12],
            m[1] * v.x + m[5] * v.y + m[9] * v.z + m[13],
            m[2] * v.x + m[6] * v.y + m[10] * v.z + m[14],
        )
    }

    fun translation(m: FloatArray): Vec3 {
        require(m.size == 16) { "Mat4.translation needs a 16-float matrix" }
        return Vec3(m[12], m[13], m[14])
    }
}

/** An axis-aligned bounding box: min ≤ max on every axis. Null is "no points yet" at call sites. */
data class Aabb(val min: Vec3, val max: Vec3) {
    init {
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) { "Aabb needs min <= max on every axis" }
    }

    fun expand(p: Vec3): Aabb = Aabb(
        Vec3(minOf(min.x, p.x), minOf(min.y, p.y), minOf(min.z, p.z)),
        Vec3(maxOf(max.x, p.x), maxOf(max.y, p.y), maxOf(max.z, p.z)),
    )

    fun union(o: Aabb): Aabb = Aabb(
        Vec3(minOf(min.x, o.min.x), minOf(min.y, o.min.y), minOf(min.z, o.min.z)),
        Vec3(maxOf(max.x, o.max.x), maxOf(max.y, o.max.y), maxOf(max.z, o.max.z)),
    )

    fun contains(p: Vec3): Boolean =
        p.x in min.x..max.x && p.y in min.y..max.y && p.z in min.z..max.z

    /** The AABB of the affine image: transform all 8 corners and take min/max. */
    fun transformed(m: FloatArray): Aabb {
        var box: Aabb? = null
        for (cx in 0..1) for (cy in 0..1) for (cz in 0..1) {
            val p = Mat4.transformPoint(
                m,
                Vec3(
                    if (cx == 0) min.x else max.x,
                    if (cy == 0) min.y else max.y,
                    if (cz == 0) min.z else max.z,
                ),
            )
            box = box?.expand(p) ?: Aabb(p, p)
        }
        return box!!
    }

    /**
     * True when the box intersects the frustum given as 6 planes of 4 floats
     * (nx, ny, nz, d), inside being n·p + d >= 0. A box is outside a plane
     * exactly when its positive vertex (the corner maximising n·p) is outside.
     */
    fun intersectsFrustum(planes: FloatArray): Boolean {
        require(planes.size == 24) { "intersectsFrustum needs 6 planes of 4 floats" }
        for (i in 0..5) {
            val nx = planes[i * 4]; val ny = planes[i * 4 + 1]; val nz = planes[i * 4 + 2]; val d = planes[i * 4 + 3]
            val px = if (nx >= 0f) max.x else min.x
            val py = if (ny >= 0f) max.y else min.y
            val pz = if (nz >= 0f) max.z else min.z
            if (nx * px + ny * py + nz * pz + d < 0f) return false
        }
        return true
    }
}

/**
 * The viewer's `mayaQ(x, y, z, XYZ)` (llquaternion.cpp:761, called from
 * `setupBone`, llavatarappearance.cpp:633): `xQ * yQ * zQ` under the
 * viewer's `operator*`, which is the REVERSED Hamilton product
 * (llquaternion.cpp:535: `operator*(a, b)` computes H(b, a)) — so in
 * Kotlin's standard product the XYZ order is `qz * qy * qx` (apply X first,
 * then Y, then Z), not `qx * qy * qz`. The ZYX twin for legacy .anim keys
 * lives in `KeyframeMotion.mayaQuatZyx` with the mirror form. The deg→rad
 * form (`deg * (PI / 180)`) matches `KeyframeMotion`'s, which was probed
 * bit-identical to `Math.toRadians` over 200k values.
 * Line numbers are from the `release` fetch in `~/workspace/linkpoint-u31/`
 * (2026-11-30); the branch moves, so later fetches may differ.
 */
fun mayaQuatXyz(eulerDegrees: Vec3): Quat {
    fun axis(angleDegrees: Float, x: Float, y: Float, z: Float): Quat {
        val half = (angleDegrees.toDouble() * (PI / 180.0)).toFloat() / 2f
        val s = sin(half)
        return Quat(x * s, y * s, z * s, cos(half))
    }
    val qx = axis(eulerDegrees.x, 1f, 0f, 0f)
    val qy = axis(eulerDegrees.y, 0f, 1f, 0f)
    val qz = axis(eulerDegrees.z, 0f, 0f, 1f)
    // The viewer's operator* is the REVERSED Hamilton product
    // (llquaternion.cpp:535: operator*(a, b) computes H(b, a)), so the
    // viewer's mayaQ XYZ — `xQ * yQ * zQ` in viewer terms — is the standard
    // H(zQ, H(yQ, xQ)): apply X first, then Y, then Z. In Kotlin's standard
    // product that is `qz * qy * qx`, NOT `qx * qy * qz` (audit F285.1:
    // (90, 90, 0) must come out (0.5, 0.5, -0.5, 0.5), not +0.5 on z).
    return qz * qy * qx
}

/**
 * Forward kinematics over the AV-2 skeleton: the in-house TS stack's
 * `worldMatrices` (`avatar-skeleton.ts`), ported verbatim in order:
 * position starts from the override, else the bone's rest position; the root
 * (mPelvis) then adds [pelvisOffset]; a sampled pose position then adds to
 * the root's position and replaces any other joint's; the rotation is the
 * sampled pose rotation, else the rest rotation via [mayaQuatXyz]; the scale
 * is the override, else the bone's rest scale. World = parentWorld * local,
 * parents first — `AvatarSkeleton.BONE_TABLE` is topologically ordered
 * (pinned by test). One line differs from the TS stack: it uses identity
 * when no pose joint exists (its `BoneData` carries no rest rotation),
 * while this falls back to `mayaQuatXyz(bone.rot)` — what the viewer does
 * (`setupBone`, llavatarappearance.cpp:633). Numerically identical today
 * (every `Bone.rot` in the table is (0,0,0)); the viewer-faithful form is
 * kept so a future non-zero rest rotation lands correctly.
 */
object SkeletonPose {
    private val INDEX_BY_NAME: Map<String, Int> =
        AvatarSkeleton.BONE_TABLE.withIndex().associate { it.value.name to it.index }
    private val PARENT_INDEX: IntArray = IntArray(AvatarSkeleton.BONE_TABLE.size) { i ->
        AvatarSkeleton.BONE_TABLE[i].parent?.let { INDEX_BY_NAME[it] } ?: -1
    }

    fun worldMatrices(
        pose: Map<String, JointPose> = emptyMap(),
        positionOverrides: Map<String, Vec3> = emptyMap(),
        pelvisOffset: Vec3 = Vec3.ZERO,
        scaleOverrides: Map<String, Vec3> = emptyMap(),
    ): List<FloatArray> {
        val table = AvatarSkeleton.BONE_TABLE
        val world = ArrayList<FloatArray>(table.size)
        for ((i, bone) in table.withIndex()) {
            var position = positionOverrides[bone.name] ?: bone.pos
            if (bone.parent == null) position += pelvisOffset
            val joint = pose[bone.name]
            if (joint?.position != null) {
                position = if (bone.parent == null) position + joint.position else joint.position
            }
            val rotation = joint?.rotation ?: mayaQuatXyz(bone.rot)
            val scale = scaleOverrides[bone.name] ?: bone.scale
            val local = Mat4.compose(position, rotation, scale)
            val parent = PARENT_INDEX[i]
            world += if (parent < 0) local else Mat4.multiply(world[parent], local)
        }
        return world
    }

    /**
     * Per-joint position overrides from a mesh skin's alternate inverse-bind
     * matrices: the raw alt translation, keyed by canonical bone name, kept
     * only when it differs from the skeleton rest position by more than
     * 0.1 mm — the viewer's `aboveJointPosThreshold` rule
     * (lljoint.cpp:396-401) and the TS stack's `jointPositionOverrides`
     * (same threshold, same comparison, same raw value). Unknown joints are
     * skipped, never mapped to mPelvis here — the pelvis fallback belongs to
     * the skinning palette ([SkinningBounds.skinMatrices]), not to overrides.
     */
    fun jointPositionOverrides(skin: LlMesh.MeshSkin): Map<String, Vec3> {
        val alt = skin.altInverseBind ?: return emptyMap()
        val out = HashMap<String, Vec3>()
        for ((i, name) in skin.jointNames.withIndex()) {
            val m = alt.getOrNull(i) ?: continue
            if (m.size != 16) continue
            val bone = AvatarSkeleton.boneResolvingAlias(name) ?: continue
            val t = Vec3(m[12], m[13], m[14])
            if (!t.x.isFinite() || !t.y.isFinite() || !t.z.isFinite()) continue
            if ((t - bone.pos).length() > 0.0001f) out[bone.name] = t
        }
        return out
    }
}

/** Pose-aware bounds over decoded mesh faces and a rig, in avatar space. */
object SkinningBounds {
    /** The viewer's 0.25 m padding in `calculateSpatialExtents` (llvoavatar.cpp:1371+). */
    const val AVATAR_EXTENTS_PADDING = 0.25f

    /** Tight rest bound: min/max over the faces' positions. Null when there are no vertices. */
    fun restBounds(faces: List<MeshFace>): Aabb? {
        var box: Aabb? = null
        for (face in faces) for (v in 0 until face.vertexCount) {
            val p = Vec3(face.positions[v * 3], face.positions[v * 3 + 1], face.positions[v * 3 + 2])
            box = box?.expand(p) ?: Aabb(p, p)
        }
        return box
    }

    /**
     * Per rig joint, the rest-space AABB of the vertices with non-zero weight
     * on that joint — the precompute the cheap per-frame path needs. Null
     * per joint with no weighted vertex. Unrigged faces contribute nothing.
     * The viewer uses a 0.2 weight threshold for its per-joint rigging info;
     * this includes any weight > 0, which is more conservative and keeps the
     * cheap path conservative (session 285, O285.6).
     */
    fun jointExtents(faces: List<MeshFace>, rig: RigBinding): List<Aabb?> {
        val out = arrayOfNulls<Aabb>(rig.jointNames.size)
        for (face in faces) {
            if (!face.isRigged) continue
            val joints = face.skinJoints!!
            val weights = face.skinWeights!!
            for (v in 0 until face.vertexCount) {
                val p = Vec3(face.positions[v * 3], face.positions[v * 3 + 1], face.positions[v * 3 + 2])
                for (k in 0..3) {
                    if (weights[v * 4 + k] <= 0f) continue
                    val j = joints[v * 4 + k]
                    if (j < 0 || j >= out.size) continue
                    out[j] = out[j]?.expand(p) ?: Aabb(p, p)
                }
            }
        }
        return out.toList()
    }

    /**
     * The skinning palette: M_i = world * inverseBind * bindShape, one per
     * rig joint. A joint the skeleton does not know maps to mPelvis (index
     * 0) — the viewer's `scrubInvalidJoints` rule, as the TS stack's
     * `skinMatrices` has it. A missing or malformed inverse bind falls back
     * to identity, so the palette stays dense (M = world * bindShape).
     * Divergence, recorded not resolved (session 285, O285.4): the viewer
     * uses the inverse bind alone for a missing joint's palette entry, the
     * TS stack uses the bind shape alone, this uses world * bind shape.
     * Nearly unreachable — `LlMesh` decode yields 16-float matrices or
     * fails the skin — so the difference is noted here, not chased.
     */
    fun skinMatrices(rig: RigBinding, world: List<FloatArray>): List<FloatArray> {
        val bind = rig.bindShape.takeIf { it.size == 16 } ?: Mat4.identity()
        return rig.jointNames.indices.map { j ->
            val bone = rig.boneIndices.getOrNull(j) ?: -1
            val jointWorld = world.getOrNull(if (bone < 0) 0 else bone) ?: Mat4.identity()
            val inv = rig.inverseBind.getOrNull(j)?.takeIf { it.size == 16 } ?: Mat4.identity()
            Mat4.multiply(Mat4.multiply(jointWorld, inv), bind)
        }
    }

    /**
     * The exact pose-aware bound — the viewer's `LLRiggedVolume::update` +
     * `genBBoxes` path: deform every vertex (Σ w·(M·p), weights renormalised
     * by their sum, the viewer's `getPerVertexSkinMatrix` rule; a vertex with
     * zero total weight stays at its bind position, the TS stack's
     * `skinPoint` rule) and take the AABB, per face then unioned. (The TS
     * stack does not renormalise — it assumes weights sum to 1; `LlMesh`
     * decode renormalises after dropping unknown joints, so the two agree in
     * practice.) Unrigged faces use their rest positions. Null when there
     * are no vertices. This is the correctness anchor; [poseBounds] is the
     * cheap approximation.
     */
    fun skinnedBounds(faces: List<MeshFace>, matrices: List<FloatArray>): Aabb? {
        var box: Aabb? = null
        for (face in faces) {
            val fb = skinnedFaceBounds(face, matrices) ?: continue
            box = box?.union(fb) ?: fb
        }
        return box
    }

    /** The exact bound of one face (see [skinnedBounds]). */
    fun skinnedFaceBounds(face: MeshFace, matrices: List<FloatArray>): Aabb? {
        var box: Aabb? = null
        for (v in 0 until face.vertexCount) {
            val p = Vec3(face.positions[v * 3], face.positions[v * 3 + 1], face.positions[v * 3 + 2])
            val deformed = if (!face.isRigged) p else skinPoint(face, v, p, matrices)
            box = box?.expand(deformed) ?: Aabb(deformed, deformed)
        }
        return box
    }

    private fun skinPoint(face: MeshFace, vertex: Int, bindPos: Vec3, matrices: List<FloatArray>): Vec3 {
        val joints = face.skinJoints!!
        val weights = face.skinWeights!!
        var total = 0f
        for (k in 0..3) {
            val j = joints[vertex * 4 + k]
            if (weights[vertex * 4 + k] > 0f && j >= 0 && j < matrices.size) total += weights[vertex * 4 + k]
        }
        if (total <= 0f) return bindPos
        var x = 0f; var y = 0f; var z = 0f
        for (k in 0..3) {
            val w = weights[vertex * 4 + k]
            if (w <= 0f) continue
            val j = joints[vertex * 4 + k]
            if (j < 0 || j >= matrices.size) continue
            val q = Mat4.transformPoint(matrices[j], bindPos)
            val f = w / total
            x += f * q.x; y += f * q.y; z += f * q.z
        }
        return Vec3(x, y, z)
    }

    /**
     * The cheap pose-aware bound: transform each joint's rest AABB by its
     * current skinning matrix (8 corners) and take the AABB of the union.
     * Conservative — a skinned position is a convex combination of points
     * each inside one joint's transformed box, and every coordinate of a
     * convex combination lies between the constituents' coordinate extrema,
     * so the union's AABB always contains the exact bound — but loose: a
     * 50/50 vertex between two far-apart joints lands midway, inside the
     * union's AABB while inside neither joint's box (session 283's O283.2,
     * resolved here: the union *as a set of boxes* is not conservative, its
     * AABB is). Prefer [skinnedBounds] when the vertex count allows; use
     * this when O(J×8) per query is the budget.
     */
    fun poseBounds(extents: List<Aabb?>, matrices: List<FloatArray>): Aabb? {
        var box: Aabb? = null
        for ((j, e) in extents.withIndex()) {
            if (e == null) continue
            val m = matrices.getOrNull(j) ?: continue
            val t = e.transformed(m)
            box = box?.union(t) ?: t
        }
        return box
    }

    /**
     * The avatar's own dynamic box — the viewer's `calculateSpatialExtents`:
     * the AABB over all joint world positions, padded 0.25 on all sides,
     * unioned with the caller's static (non-rigged) attachment boxes.
     * Rigged attachments are NOT passed in: they carry their own dynamic
     * boxes ([ViewerSession.riggedAttachmentBounds]). Difference from the
     * viewer, recorded (session 285, O285.5): it stretches by polymesh
     * joint render-data positions, this uses all 133 joint world positions
     * — a conservative superset, slightly looser for culling.
     */
    fun avatarSpatialExtents(world: List<FloatArray>, staticAttachmentBoxes: List<Aabb> = emptyList()): Aabb {
        var box: Aabb? = null
        for (m in world) {
            if (m.size != 16) continue
            val t = Mat4.translation(m)
            box = box?.expand(t) ?: Aabb(t, t)
        }
        var result = box ?: Aabb(Vec3.ZERO, Vec3.ZERO)
        val pad = Vec3(AVATAR_EXTENTS_PADDING, AVATAR_EXTENTS_PADDING, AVATAR_EXTENTS_PADDING)
        result = Aabb(result.min - pad, result.max + pad)
        for (s in staticAttachmentBoxes) result = result.union(s)
        return result
    }
}

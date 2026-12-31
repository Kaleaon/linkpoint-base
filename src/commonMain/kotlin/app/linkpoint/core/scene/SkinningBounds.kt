package app.linkpoint.core.scene

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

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
private const val MAT4_SIZE = 16
private const val MAT4_COL_STRIDE = 4
private const val VEC3_STRIDE = 3
private const val INFLUENCE_STRIDE = 4
private const val M00 = 0
private const val M10 = 1
private const val M20 = 2
private const val M30 = 3
private const val M01 = 4
private const val M11 = 5
private const val M21 = 6
private const val M31 = 7
private const val M02 = 8
private const val M12 = 9
private const val M22 = 10
private const val M32 = 11
private const val M03 = 12
private const val M13 = 13
private const val M23 = 14
private const val M33 = 15
private const val JOINT_POS_THRESHOLD = 0.0001f
private const val JOINT_POS_THRESHOLD_SQ = JOINT_POS_THRESHOLD * JOINT_POS_THRESHOLD
private const val IDX_MIN_X = 0
private const val IDX_MIN_Y = 1
private const val IDX_MIN_Z = 2
private const val IDX_MAX_X = 3
private const val IDX_MAX_Y = 4
private const val IDX_MAX_Z = 5

object Mat4 {
    private val IDENTITY_MATRIX: FloatArray =
        floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

    fun identity(): FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)

    internal fun identityReadOnly(): FloatArray = IDENTITY_MATRIX

    /** The standard column-major product a·b: C[c*4+r] = Σ_k A[k*4+r]·B[c*4+k]. */
    fun multiply(
        a: FloatArray,
        b: FloatArray,
    ): FloatArray {
        require(a.size == MAT4_SIZE && b.size == MAT4_SIZE) { "Mat4.multiply needs 16-float matrices" }
        val out = FloatArray(MAT4_SIZE)
        multiplyInto(a, 0, b, 0, out, 0)
        return out
    }

    /**
     * Writes the column-major product `a[aOffset..+15] · b[bOffset..+15]` directly into
     * `out[outOffset..+15]`. Callers must ensure `out` does not alias `a` or `b` at the
     * same offset range.
     */
    @Suppress("LongParameterList")
    internal fun multiplyInto(
        a: FloatArray,
        aOffset: Int,
        b: FloatArray,
        bOffset: Int,
        out: FloatArray,
        outOffset: Int,
    ) {
        for (c in 0 until MAT4_COL_STRIDE) {
            val bCol = bOffset + c * MAT4_COL_STRIDE
            val b0 = b[bCol]
            val b1 = b[bCol + 1]
            val b2 = b[bCol + 2]
            val b3 = b[bCol + M30]
            val outCol = outOffset + c * MAT4_COL_STRIDE
            out[outCol] =
                a[aOffset + M00] * b0 + a[aOffset + M01] * b1 + a[aOffset + M02] * b2 + a[aOffset + M03] * b3
            out[outCol + 1] =
                a[aOffset + M10] * b0 + a[aOffset + M11] * b1 + a[aOffset + M12] * b2 + a[aOffset + M13] * b3
            out[outCol + 2] =
                a[aOffset + M20] * b0 + a[aOffset + M21] * b1 + a[aOffset + M22] * b2 + a[aOffset + M23] * b3
            out[outCol + M30] =
                a[aOffset + M30] * b0 + a[aOffset + M31] * b1 + a[aOffset + M32] * b2 + a[aOffset + M33] * b3
        }
    }

    /**
     * Writes the rotation-and-scale columns of `T · R · S` and `m[15] = 1f` directly into
     * `out[offset..+15]` without allocating intermediate buffers. Callers write translation
     * to `out[offset + 12..+14]`.
     */
    internal fun composeRotationScaleInto(
        out: FloatArray,
        offset: Int,
        rotation: Quat,
        scale: Vec3,
    ) {
        val x = rotation.x
        val y = rotation.y
        val z = rotation.z
        val w = rotation.w
        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z
        val sx = scale.x
        val sy = scale.y
        val sz = scale.z
        out[offset + M00] = (1f - 2f * (yy + zz)) * sx
        out[offset + M10] = (2f * (xy + wz)) * sx
        out[offset + M20] = (2f * (xz - wy)) * sx
        out[offset + M30] = 0f
        out[offset + M01] = (2f * (xy - wz)) * sy
        out[offset + M11] = (1f - 2f * (xx + zz)) * sy
        out[offset + M21] = (2f * (yz + wx)) * sy
        out[offset + M31] = 0f
        out[offset + M02] = (2f * (xz + wy)) * sz
        out[offset + M12] = (2f * (yz - wx)) * sz
        out[offset + M22] = (1f - 2f * (xx + yy)) * sz
        out[offset + M32] = 0f
        out[offset + M33] = 1f
    }

    /** TRS compose: M = T · R · S, R from the quaternion (column-major). */
    fun compose(
        position: Vec3,
        rotation: Quat,
        scale: Vec3,
    ): FloatArray {
        val out = FloatArray(MAT4_SIZE)
        composeRotationScaleInto(out, 0, rotation, scale)
        out[M03] = position.x
        out[M13] = position.y
        out[M23] = position.z
        return out
    }

    /** The affine image of a point (w = 1). */
    fun transformPoint(
        m: FloatArray,
        v: Vec3,
    ): Vec3 {
        require(m.size == MAT4_SIZE) { "Mat4.transformPoint needs a 16-float matrix" }
        return Vec3(
            m[M00] * v.x + m[M01] * v.y + m[M02] * v.z + m[M03],
            m[M10] * v.x + m[M11] * v.y + m[M12] * v.z + m[M13],
            m[M20] * v.x + m[M21] * v.y + m[M22] * v.z + m[M23],
        )
    }

    fun translation(m: FloatArray): Vec3 {
        require(m.size == MAT4_SIZE) { "Mat4.translation needs a 16-float matrix" }
        return Vec3(m[M03], m[M13], m[M23])
    }
}

/** An axis-aligned bounding box: min ≤ max on every axis. Null is "no points yet" at call sites. */
data class Aabb(
    val min: Vec3,
    val max: Vec3,
) {
    init {
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) { "Aabb needs min <= max on every axis" }
    }

    fun expand(p: Vec3): Aabb =
        Aabb(
            Vec3(minOf(min.x, p.x), minOf(min.y, p.y), minOf(min.z, p.z)),
            Vec3(maxOf(max.x, p.x), maxOf(max.y, p.y), maxOf(max.z, p.z)),
        )

    fun union(o: Aabb): Aabb =
        Aabb(
            Vec3(minOf(min.x, o.min.x), minOf(min.y, o.min.y), minOf(min.z, o.min.z)),
            Vec3(maxOf(max.x, o.max.x), maxOf(max.y, o.max.y), maxOf(max.z, o.max.z)),
        )

    fun contains(p: Vec3): Boolean = p.x in min.x..max.x && p.y in min.y..max.y && p.z in min.z..max.z

    /** The AABB of the affine image via Arvo's method (exact for all affine transforms). */
    fun transformed(m: FloatArray): Aabb {
        require(m.size == MAT4_SIZE) { "Aabb.transformed needs a 16-float matrix" }
        val m0a = m[M00] * min.x
        val m0b = m[M00] * max.x
        val m4a = m[M01] * min.y
        val m4b = m[M01] * max.y
        val m8a = m[M02] * min.z
        val m8b = m[M02] * max.z
        val minX = m[M03] + minOf(m0a, m0b) + minOf(m4a, m4b) + minOf(m8a, m8b)
        val maxX = m[M03] + maxOf(m0a, m0b) + maxOf(m4a, m4b) + maxOf(m8a, m8b)

        val m1a = m[M10] * min.x
        val m1b = m[M10] * max.x
        val m5a = m[M11] * min.y
        val m5b = m[M11] * max.y
        val m9a = m[M12] * min.z
        val m9b = m[M12] * max.z
        val minY = m[M13] + minOf(m1a, m1b) + minOf(m5a, m5b) + minOf(m9a, m9b)
        val maxY = m[M13] + maxOf(m1a, m1b) + maxOf(m5a, m5b) + maxOf(m9a, m9b)

        val m2a = m[M20] * min.x
        val m2b = m[M20] * max.x
        val m6a = m[M21] * min.y
        val m6b = m[M21] * max.y
        val m10a = m[M22] * min.z
        val m10b = m[M22] * max.z
        val minZ = m[M23] + minOf(m2a, m2b) + minOf(m6a, m6b) + minOf(m10a, m10b)
        val maxZ = m[M23] + maxOf(m2a, m2b) + maxOf(m6a, m6b) + maxOf(m10a, m10b)

        return Aabb(Vec3(minX, minY, minZ), Vec3(maxX, maxY, maxZ))
    }

    /**
     * True when the box intersects the frustum given as 6 planes of 4 floats
     * (nx, ny, nz, d), inside being n·p + d >= 0. A box is outside a plane
     * exactly when its positive vertex (the corner maximising n·p) is outside.
     */
    fun intersectsFrustum(planes: FloatArray): Boolean {
        require(planes.size == 24) { "intersectsFrustum needs 6 planes of 4 floats" }
        for (i in 0..5) {
            val nx = planes[i * MAT4_COL_STRIDE]
            val ny = planes[i * MAT4_COL_STRIDE + 1]
            val nz = planes[i * MAT4_COL_STRIDE + 2]
            val d = planes[i * MAT4_COL_STRIDE + M30]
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
    fun axis(
        angleDegrees: Float,
        x: Float,
        y: Float,
        z: Float,
    ): Quat {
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
    private val PARENT_INDEX: IntArray =
        IntArray(AvatarSkeleton.BONE_TABLE.size) { i ->
            AvatarSkeleton.BONE_TABLE[i].parent?.let { INDEX_BY_NAME[it] } ?: -1
        }
    internal val REST_ROTATIONS: Array<Quat> =
        Array(AvatarSkeleton.BONE_TABLE.size) { i ->
            mayaQuatXyz(AvatarSkeleton.BONE_TABLE[i].rot)
        }

    fun worldMatrices(
        pose: Map<String, JointPose> = emptyMap(),
        positionOverrides: Map<String, Vec3> = emptyMap(),
        pelvisOffset: Vec3 = Vec3.ZERO,
        scaleOverrides: Map<String, Vec3> = emptyMap(),
    ): List<FloatArray> {
        val table = AvatarSkeleton.BONE_TABLE
        val world = ArrayList<FloatArray>(table.size)
        val local = FloatArray(MAT4_SIZE)
        for (i in table.indices) {
            val bone = table[i]
            val basePos = positionOverrides[bone.name] ?: bone.pos
            var px = basePos.x
            var py = basePos.y
            var pz = basePos.z
            val isRoot = bone.parent == null
            if (isRoot) {
                px += pelvisOffset.x
                py += pelvisOffset.y
                pz += pelvisOffset.z
            }
            val joint = pose[bone.name]
            val jointPos = joint?.position
            if (jointPos != null) {
                if (isRoot) {
                    px += jointPos.x
                    py += jointPos.y
                    pz += jointPos.z
                } else {
                    px = jointPos.x
                    py = jointPos.y
                    pz = jointPos.z
                }
            }
            val rotation = joint?.rotation ?: REST_ROTATIONS[i]
            val scale = scaleOverrides[bone.name] ?: bone.scale
            val out = FloatArray(MAT4_SIZE)
            val parent = PARENT_INDEX[i]
            if (parent < 0) {
                Mat4.composeRotationScaleInto(out, 0, rotation, scale)
                out[M03] = px
                out[M13] = py
                out[M23] = pz
            } else {
                Mat4.composeRotationScaleInto(local, 0, rotation, scale)
                local[M03] = px
                local[M13] = py
                local[M23] = pz
                Mat4.multiplyInto(world[parent], 0, local, 0, out, 0)
            }
            world.add(out)
        }
        return world
    }

    /**
     * Flat-buffer variant of [worldMatrices] returning a packed `FloatArray(BONE_TABLE.size * 16)`
     * where bone `i` occupies indices `i * 16 .. i * 16 + 15`.
     */
    internal fun worldMatricesFlat(
        pose: Map<String, JointPose> = emptyMap(),
        positionOverrides: Map<String, Vec3> = emptyMap(),
        pelvisOffset: Vec3 = Vec3.ZERO,
        scaleOverrides: Map<String, Vec3> = emptyMap(),
    ): FloatArray {
        val table = AvatarSkeleton.BONE_TABLE
        val world = FloatArray(table.size * MAT4_SIZE)
        val local = FloatArray(MAT4_SIZE)
        for (i in table.indices) {
            val bone = table[i]
            val basePos = positionOverrides[bone.name] ?: bone.pos
            var px = basePos.x
            var py = basePos.y
            var pz = basePos.z
            val isRoot = bone.parent == null
            if (isRoot) {
                px += pelvisOffset.x
                py += pelvisOffset.y
                pz += pelvisOffset.z
            }
            val joint = pose[bone.name]
            val jointPos = joint?.position
            if (jointPos != null) {
                if (isRoot) {
                    px += jointPos.x
                    py += jointPos.y
                    pz += jointPos.z
                } else {
                    px = jointPos.x
                    py = jointPos.y
                    pz = jointPos.z
                }
            }
            val rotation = joint?.rotation ?: REST_ROTATIONS[i]
            val scale = scaleOverrides[bone.name] ?: bone.scale
            val outOffset = i * MAT4_SIZE
            val parent = PARENT_INDEX[i]
            if (parent < 0) {
                Mat4.composeRotationScaleInto(world, outOffset, rotation, scale)
                world[outOffset + M03] = px
                world[outOffset + M13] = py
                world[outOffset + M23] = pz
            } else {
                Mat4.composeRotationScaleInto(local, 0, rotation, scale)
                local[M03] = px
                local[M13] = py
                local[M23] = pz
                Mat4.multiplyInto(world, parent * MAT4_SIZE, local, 0, world, outOffset)
            }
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
            if (m.size != MAT4_SIZE) continue
            val bone = AvatarSkeleton.boneResolvingAlias(name) ?: continue
            val tx = m[M03]
            val ty = m[M13]
            val tz = m[M23]
            if (!tx.isFinite() || !ty.isFinite() || !tz.isFinite()) continue
            val dx = tx - bone.pos.x
            val dy = ty - bone.pos.y
            val dz = tz - bone.pos.z
            if (dx * dx + dy * dy + dz * dz > JOINT_POS_THRESHOLD_SQ) {
                out[bone.name] = Vec3(tx, ty, tz)
            }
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
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var hasPoints = false
        for (face in faces) {
            val positions = face.positions
            val count = face.vertexCount
            if (count <= 0) continue
            hasPoints = true
            for (v in 0 until count) {
                val base = v * VEC3_STRIDE
                val x = positions[base]
                val y = positions[base + 1]
                val z = positions[base + 2]
                minX = minOf(minX, x)
                minY = minOf(minY, y)
                minZ = minOf(minZ, z)
                maxX = maxOf(maxX, x)
                maxY = maxOf(maxY, y)
                maxZ = maxOf(maxZ, z)
            }
        }
        return if (hasPoints) Aabb(Vec3(minX, minY, minZ), Vec3(maxX, maxY, maxZ)) else null
    }

    /**
     * Per rig joint, the rest-space AABB of the vertices with non-zero weight
     * on that joint — the precompute the cheap per-frame path needs. Null
     * per joint with no weighted vertex. Unrigged faces contribute nothing.
     * The viewer uses a 0.2 weight threshold for its per-joint rigging info;
     * this includes any weight > 0, which is more conservative and keeps the
     * cheap path conservative (session 285, O285.6).
     */
    fun jointExtents(
        faces: List<MeshFace>,
        rig: RigBinding,
    ): List<Aabb?> {
        val jointCount = rig.jointNames.size
        val minX = FloatArray(jointCount) { Float.POSITIVE_INFINITY }
        val minY = FloatArray(jointCount) { Float.POSITIVE_INFINITY }
        val minZ = FloatArray(jointCount) { Float.POSITIVE_INFINITY }
        val maxX = FloatArray(jointCount) { Float.NEGATIVE_INFINITY }
        val maxY = FloatArray(jointCount) { Float.NEGATIVE_INFINITY }
        val maxZ = FloatArray(jointCount) { Float.NEGATIVE_INFINITY }
        val populated = BooleanArray(jointCount)
        for (face in faces) {
            if (!face.isRigged) continue
            accumulateFaceJointExtents(face, jointCount, minX, minY, minZ, maxX, maxY, maxZ, populated)
        }
        return List(jointCount) { j ->
            if (populated[j]) Aabb(Vec3(minX[j], minY[j], minZ[j]), Vec3(maxX[j], maxY[j], maxZ[j])) else null
        }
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
    fun skinMatrices(
        rig: RigBinding,
        world: List<FloatArray>,
    ): List<FloatArray> {
        val identity = Mat4.identityReadOnly()
        val bind = rig.bindShape.takeIf { it.size == MAT4_SIZE } ?: identity
        val jointCount = rig.jointNames.size
        val boneIndices = rig.boneIndices
        val inverseBind = rig.inverseBind
        val worldSize = world.size
        val out = ArrayList<FloatArray>(jointCount)
        val temp = FloatArray(MAT4_SIZE)
        for (j in 0 until jointCount) {
            val bone = if (j < boneIndices.size) boneIndices[j] else -1
            val resolvedBone = if (bone < 0) 0 else bone
            val jointWorld = if (resolvedBone < worldSize) world[resolvedBone] else identity
            val rawInv = if (j < inverseBind.size) inverseBind[j] else null
            val inv = if (rawInv != null && rawInv.size == MAT4_SIZE) rawInv else identity
            require(jointWorld.size == MAT4_SIZE) { "Mat4.multiply needs 16-float matrices" }
            val result = FloatArray(MAT4_SIZE)
            Mat4.multiplyInto(jointWorld, 0, inv, 0, temp, 0)
            Mat4.multiplyInto(temp, 0, bind, 0, result, 0)
            out.add(result)
        }
        return out
    }

    /**
     * Flat-buffer variant of [skinMatrices] reading packed bone matrices from [worldFlat]
     * (`boneCount * 16`) and returning packed skin matrices (`rig.jointNames.size * 16`).
     */
    internal fun skinMatricesFlat(
        rig: RigBinding,
        worldFlat: FloatArray,
    ): FloatArray {
        val identity = Mat4.identityReadOnly()
        val bind = rig.bindShape.takeIf { it.size == MAT4_SIZE } ?: identity
        val jointCount = rig.jointNames.size
        val worldCount = worldFlat.size / MAT4_SIZE
        val out = FloatArray(jointCount * MAT4_SIZE)
        val temp = FloatArray(MAT4_SIZE)
        for (j in 0 until jointCount) {
            val bone = rig.boneIndices.getOrNull(j) ?: -1
            val resolvedBone = if (bone < 0) 0 else bone
            val inv = rig.inverseBind.getOrNull(j)?.takeIf { it.size == MAT4_SIZE } ?: identity
            if (resolvedBone < worldCount) {
                Mat4.multiplyInto(worldFlat, resolvedBone * MAT4_SIZE, inv, 0, temp, 0)
            } else {
                Mat4.multiplyInto(identity, 0, inv, 0, temp, 0)
            }
            Mat4.multiplyInto(temp, 0, bind, 0, out, j * MAT4_SIZE)
        }
        return out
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
    fun skinnedBounds(
        faces: List<MeshFace>,
        matrices: List<FloatArray>,
    ): Aabb? {
        val bounds = newEmptyBounds()
        var hasPoints = false
        for (face in faces) {
            if (face.vertexCount <= 0) continue
            hasPoints = true
            if (face.isRigged) {
                accumulateRiggedFace(face, matrices, bounds)
            } else {
                accumulateUnriggedFace(face, bounds)
            }
        }
        return if (hasPoints) boundsToAabb(bounds) else null
    }

    /** The exact bound of one face (see [skinnedBounds]). */
    fun skinnedFaceBounds(
        face: MeshFace,
        matrices: List<FloatArray>,
    ): Aabb? {
        if (face.vertexCount <= 0) return null
        val bounds = newEmptyBounds()
        if (face.isRigged) {
            accumulateRiggedFace(face, matrices, bounds)
        } else {
            accumulateUnriggedFace(face, bounds)
        }
        return boundsToAabb(bounds)
    }

    /**
     * The cheap pose-aware bound: transform each joint's rest AABB by its
     * current skinning matrix (via Arvo's method) and take the AABB of the
     * union. Conservative — a skinned position is a convex combination of
     * points each inside one joint's transformed box, and every coordinate
     * of a convex combination lies between the constituents' coordinate
     * extrema, so the union's AABB always contains the exact bound — but
     * loose: a 50/50 vertex between two far-apart joints lands midway, inside
     * the union's AABB while inside neither joint's box (session 283's
     * O283.2, resolved here: the union *as a set of boxes* is not
     * conservative, its AABB is). Prefer [skinnedBounds] when the vertex
     * count allows; use this when O(J) per query is the budget.
     */
    fun poseBounds(
        extents: List<Aabb?>,
        matrices: List<FloatArray>,
    ): Aabb? {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var hasBox = false
        for (j in extents.indices) {
            val e = extents[j] ?: continue
            val m = matrices.getOrNull(j) ?: continue
            require(m.size == MAT4_SIZE) { "Aabb.transformed needs a 16-float matrix" }
            val eMin = e.min
            val eMax = e.max

            val m0a = m[M00] * eMin.x
            val m0b = m[M00] * eMax.x
            val m4a = m[M01] * eMin.y
            val m4b = m[M01] * eMax.y
            val m8a = m[M02] * eMin.z
            val m8b = m[M02] * eMax.z
            val tMinX = m[M03] + minOf(m0a, m0b) + minOf(m4a, m4b) + minOf(m8a, m8b)
            val tMaxX = m[M03] + maxOf(m0a, m0b) + maxOf(m4a, m4b) + maxOf(m8a, m8b)

            val m1a = m[M10] * eMin.x
            val m1b = m[M10] * eMax.x
            val m5a = m[M11] * eMin.y
            val m5b = m[M11] * eMax.y
            val m9a = m[M12] * eMin.z
            val m9b = m[M12] * eMax.z
            val tMinY = m[M13] + minOf(m1a, m1b) + minOf(m5a, m5b) + minOf(m9a, m9b)
            val tMaxY = m[M13] + maxOf(m1a, m1b) + maxOf(m5a, m5b) + maxOf(m9a, m9b)

            val m2a = m[M20] * eMin.x
            val m2b = m[M20] * eMax.x
            val m6a = m[M21] * eMin.y
            val m6b = m[M21] * eMax.y
            val m10a = m[M22] * eMin.z
            val m10b = m[M22] * eMax.z
            val tMinZ = m[M23] + minOf(m2a, m2b) + minOf(m6a, m6b) + minOf(m10a, m10b)
            val tMaxZ = m[M23] + maxOf(m2a, m2b) + maxOf(m6a, m6b) + maxOf(m10a, m10b)

            minX = minOf(minX, tMinX)
            minY = minOf(minY, tMinY)
            minZ = minOf(minZ, tMinZ)
            maxX = maxOf(maxX, tMaxX)
            maxY = maxOf(maxY, tMaxY)
            maxZ = maxOf(maxZ, tMaxZ)
            hasBox = true
        }
        return if (hasBox) Aabb(Vec3(minX, minY, minZ), Vec3(maxX, maxY, maxZ)) else null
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
    fun avatarSpatialExtents(
        world: List<FloatArray>,
        staticAttachmentBoxes: List<Aabb> = emptyList(),
    ): Aabb {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        var hasPoints = false
        for (m in world) {
            if (m.size != MAT4_SIZE) continue
            val tx = m[M03]
            val ty = m[M13]
            val tz = m[M23]
            minX = minOf(minX, tx)
            minY = minOf(minY, ty)
            minZ = minOf(minZ, tz)
            maxX = maxOf(maxX, tx)
            maxY = maxOf(maxY, ty)
            maxZ = maxOf(maxZ, tz)
            hasPoints = true
        }
        if (!hasPoints) {
            minX = 0f
            minY = 0f
            minZ = 0f
            maxX = 0f
            maxY = 0f
            maxZ = 0f
        }
        minX -= AVATAR_EXTENTS_PADDING
        minY -= AVATAR_EXTENTS_PADDING
        minZ -= AVATAR_EXTENTS_PADDING
        maxX += AVATAR_EXTENTS_PADDING
        maxY += AVATAR_EXTENTS_PADDING
        maxZ += AVATAR_EXTENTS_PADDING
        for (s in staticAttachmentBoxes) {
            minX = minOf(minX, s.min.x)
            minY = minOf(minY, s.min.y)
            minZ = minOf(minZ, s.min.z)
            maxX = maxOf(maxX, s.max.x)
            maxY = maxOf(maxY, s.max.y)
            maxZ = maxOf(maxZ, s.max.z)
        }
        return Aabb(Vec3(minX, minY, minZ), Vec3(maxX, maxY, maxZ))
    }
}

private fun minFast(
    a: Float,
    b: Float,
): Float = if (b < a) b else a

private fun maxFast(
    a: Float,
    b: Float,
): Float = if (b > a) b else a

private fun newEmptyBounds(): FloatArray =
    floatArrayOf(
        Float.POSITIVE_INFINITY,
        Float.POSITIVE_INFINITY,
        Float.POSITIVE_INFINITY,
        Float.NEGATIVE_INFINITY,
        Float.NEGATIVE_INFINITY,
        Float.NEGATIVE_INFINITY,
    )

private fun boundsToAabb(bounds: FloatArray): Aabb =
    Aabb(
        Vec3(bounds[IDX_MIN_X], bounds[IDX_MIN_Y], bounds[IDX_MIN_Z]),
        Vec3(bounds[IDX_MAX_X], bounds[IDX_MAX_Y], bounds[IDX_MAX_Z]),
    )

@Suppress("LongParameterList")
private fun accumulateFaceJointExtents(
    face: MeshFace,
    jointCount: Int,
    minX: FloatArray,
    minY: FloatArray,
    minZ: FloatArray,
    maxX: FloatArray,
    maxY: FloatArray,
    maxZ: FloatArray,
    populated: BooleanArray,
) {
    val positions = face.positions
    val joints = face.skinJoints!!
    val weights = face.skinWeights!!
    for (v in 0 until face.vertexCount) {
        val base3 = v * VEC3_STRIDE
        val px = positions[base3]
        val py = positions[base3 + 1]
        val pz = positions[base3 + 2]
        val base4 = v * INFLUENCE_STRIDE
        for (k in 0 until INFLUENCE_STRIDE) {
            val j = joints[base4 + k]
            if (weights[base4 + k] > 0f && j >= 0 && j < jointCount) {
                minX[j] = minFast(minX[j], px)
                minY[j] = minFast(minY[j], py)
                minZ[j] = minFast(minZ[j], pz)
                maxX[j] = maxFast(maxX[j], px)
                maxY[j] = maxFast(maxY[j], py)
                maxZ[j] = maxFast(maxZ[j], pz)
                populated[j] = true
            }
        }
    }
}

private fun accumulateUnriggedFace(
    face: MeshFace,
    bounds: FloatArray,
) {
    var minX = bounds[IDX_MIN_X]
    var minY = bounds[IDX_MIN_Y]
    var minZ = bounds[IDX_MIN_Z]
    var maxX = bounds[IDX_MAX_X]
    var maxY = bounds[IDX_MAX_Y]
    var maxZ = bounds[IDX_MAX_Z]
    val positions = face.positions
    for (v in 0 until face.vertexCount) {
        val base3 = v * VEC3_STRIDE
        val x = positions[base3]
        val y = positions[base3 + 1]
        val z = positions[base3 + 2]
        minX = minFast(minX, x)
        minY = minFast(minY, y)
        minZ = minFast(minZ, z)
        maxX = maxFast(maxX, x)
        maxY = maxFast(maxY, y)
        maxZ = maxFast(maxZ, z)
    }
    bounds[IDX_MIN_X] = minX
    bounds[IDX_MIN_Y] = minY
    bounds[IDX_MIN_Z] = minZ
    bounds[IDX_MAX_X] = maxX
    bounds[IDX_MAX_Y] = maxY
    bounds[IDX_MAX_Z] = maxZ
}

private fun accumulateRiggedFace(
    face: MeshFace,
    matrices: List<FloatArray>,
    bounds: FloatArray,
) {
    var minX = bounds[IDX_MIN_X]
    var minY = bounds[IDX_MIN_Y]
    var minZ = bounds[IDX_MIN_Z]
    var maxX = bounds[IDX_MAX_X]
    var maxY = bounds[IDX_MAX_Y]
    var maxZ = bounds[IDX_MAX_Z]
    val positions = face.positions
    val joints = face.skinJoints!!
    val weights = face.skinWeights!!
    val matrixCount = matrices.size
    for (v in 0 until face.vertexCount) {
        val base3 = v * VEC3_STRIDE
        val px = positions[base3]
        val py = positions[base3 + 1]
        val pz = positions[base3 + 2]
        val base4 = v * INFLUENCE_STRIDE
        var total = 0f
        var sx = 0f
        var sy = 0f
        var sz = 0f
        for (k in 0 until INFLUENCE_STRIDE) {
            val w = weights[base4 + k]
            val j = joints[base4 + k]
            if (w > 0f && j >= 0 && j < matrixCount) {
                val m = matrices[j]
                require(m.size == MAT4_SIZE) { "Mat4.transformPoint needs a 16-float matrix" }
                sx += w * (m[M00] * px + m[M01] * py + m[M02] * pz + m[M03])
                sy += w * (m[M10] * px + m[M11] * py + m[M12] * pz + m[M13])
                sz += w * (m[M20] * px + m[M21] * py + m[M22] * pz + m[M23])
                total += w
            }
        }
        val invTotal = if (total > 0f) 1f / total else 0f
        val dx = if (total > 0f) sx * invTotal else px
        val dy = if (total > 0f) sy * invTotal else py
        val dz = if (total > 0f) sz * invTotal else pz
        minX = minFast(minX, dx)
        minY = minFast(minY, dy)
        minZ = minFast(minZ, dz)
        maxX = maxFast(maxX, dx)
        maxY = maxFast(maxY, dy)
        maxZ = maxFast(maxZ, dz)
    }
    bounds[IDX_MIN_X] = minX
    bounds[IDX_MIN_Y] = minY
    bounds[IDX_MIN_Z] = minZ
    bounds[IDX_MAX_X] = maxX
    bounds[IDX_MAX_Y] = maxY
    bounds[IDX_MAX_Z] = maxZ
}

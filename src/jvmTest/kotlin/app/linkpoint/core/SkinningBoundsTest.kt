package app.linkpoint.core

import app.linkpoint.core.mock.Wire
import app.linkpoint.core.scene.Aabb
import app.linkpoint.core.scene.AvatarSkeleton
import app.linkpoint.core.scene.JointPose
import app.linkpoint.core.scene.LlMesh
import app.linkpoint.core.scene.Mat4
import app.linkpoint.core.scene.MeshFace
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.RigBinding
import app.linkpoint.core.scene.SkeletonPose
import app.linkpoint.core.scene.SkinningBounds
import app.linkpoint.core.scene.Vec3
import app.linkpoint.core.scene.mayaQuatXyz
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sqrt

/**
 * Pose-aware skinning bounds (U-31): Mat4 math, the mayaQ XYZ rest-rotation
 * path, forward kinematics over the AV-2 skeleton, skinning matrices, and
 * the exact vs cheap pose-aware bounds, with the hand-computed expectations
 * from the official viewer's model (LLRiggedVolume::update + genBBoxes,
 * LLVOAvatar::calculateSpatialExtents).
 */
class SkinningBoundsTest {
    private fun assertVec(
        expected: Vec3,
        actual: Vec3,
        eps: Float = 1e-4f,
    ) {
        assertEquals(expected.x, actual.x, eps)
        assertEquals(expected.y, actual.y, eps)
        assertEquals(expected.z, actual.z, eps)
    }

    private fun assertAabb(
        expected: Aabb,
        actual: Aabb,
        eps: Float = 1e-4f,
    ) {
        assertVec(expected.min, actual.min, eps)
        assertVec(expected.max, actual.max, eps)
    }

    private fun assertQuat(
        expected: Quat,
        actual: Quat,
        eps: Float = 1e-5f,
    ) {
        assertEquals(expected.x, actual.x, eps)
        assertEquals(expected.y, actual.y, eps)
        assertEquals(expected.z, actual.z, eps)
        assertEquals(expected.w, actual.w, eps)
    }

    // ---- Mat4 ----------------------------------------------------------------

    @Test fun mat4IdentityLeavesPointsAlone() {
        val p = Vec3(1f, 2f, 3f)
        assertVec(p, Mat4.transformPoint(Mat4.identity(), p))
        assertVec(Vec3.ZERO, Mat4.translation(Mat4.identity()))
    }

    @Test fun mat4MultiplyComposesTranslations() {
        val a = Mat4.compose(Vec3(1f, 2f, 3f), Quat.IDENTITY, Vec3(1f, 1f, 1f))
        val b = Mat4.compose(Vec3(4f, 5f, 6f), Quat.IDENTITY, Vec3(1f, 1f, 1f))
        assertVec(Vec3(5f, 7f, 9f), Mat4.translation(Mat4.multiply(a, b)))
    }

    @Test fun mat4MultiplyAppliesOuterRotationToInnerTranslation() {
        // Rz(90°) · T(1,0,0) carries the translation to (0,1,0).
        val rot = Mat4.compose(Vec3.ZERO, Quat.aroundZ(PI.toFloat() / 2f), Vec3(1f, 1f, 1f))
        val trans = Mat4.compose(Vec3(1f, 0f, 0f), Quat.IDENTITY, Vec3(1f, 1f, 1f))
        assertVec(Vec3(0f, 1f, 0f), Mat4.translation(Mat4.multiply(rot, trans)))
    }

    @Test fun mat4ComposeMatchesQuatRotate() {
        val quats =
            listOf(
                Quat.IDENTITY,
                Quat.aroundAxis(Vec3(1f, 0f, 0f), 0.7f),
                Quat.aroundAxis(Vec3(1f, 2f, 3f), 1.1f),
                Quat.aroundZ(-0.4f),
            )
        val v = Vec3(0.3f, -0.5f, 0.8f)
        for (q in quats) {
            val m = Mat4.compose(Vec3(1f, 2f, 3f), q, Vec3(1f, 1f, 1f))
            assertVec(q.rotate(v) + Vec3(1f, 2f, 3f), Mat4.transformPoint(m, v), 1e-5f)
            // TRS: scale applies before rotation.
            val ms = Mat4.compose(Vec3(1f, 2f, 3f), q, Vec3(2f, 3f, 4f))
            val scaled = Vec3(v.x * 2f, v.y * 3f, v.z * 4f)
            assertVec(q.rotate(scaled) + Vec3(1f, 2f, 3f), Mat4.transformPoint(ms, v), 1e-5f)
        }
    }

    // ---- mayaQuatXyz ----------------------------------------------------------

    @Test fun mayaQuatXyzIdentityAndSingleAxes() {
        assertQuat(Quat.IDENTITY, mayaQuatXyz(Vec3(0f, 0f, 0f)))
        val s = (sqrt(2.0) / 2).toFloat()
        assertQuat(Quat(s, 0f, 0f, s), mayaQuatXyz(Vec3(90f, 0f, 0f)))
        assertQuat(Quat(0f, s, 0f, s), mayaQuatXyz(Vec3(0f, 90f, 0f)))
        assertQuat(Quat(0f, 0f, s, s), mayaQuatXyz(Vec3(0f, 0f, 90f)))
    }

    @Test fun mayaQuatXyzOrderIsXThenYThenZ() {
        // mayaQ XYZ = xQ * yQ * zQ under the viewer's REVERSED operator*
        // (llquaternion.cpp:535), i.e. standard H(zQ, H(yQ, xQ)): (90, 90, 0)
        // is (0.5, 0.5, -0.5, 0.5) by direct axis-angle composition — the
        // z sign is what distinguishes the viewer order from the naive
        // Kotlin `qx * qy * qz` (audit F285.1). The viewer's own setQuat
        // (roll/pitch/yaw) gives +0.5 here; mayaQ is the function used for
        // rest rotations, and it differs.
        assertQuat(Quat(0.5f, 0.5f, -0.5f, 0.5f), mayaQuatXyz(Vec3(90f, 90f, 0f)))
    }

    // ---- SkeletonPose ----------------------------------------------------------

    @Test fun boneTableIsTopologicallyOrdered() {
        val indexByName = AvatarSkeleton.BONE_TABLE.withIndex().associate { it.value.name to it.index }
        for ((i, bone) in AvatarSkeleton.BONE_TABLE.withIndex()) {
            val parent = bone.parent ?: continue
            val parentIndex = indexByName[parent]
            assertNotNull("parent $parent of ${bone.name} missing from BONE_TABLE", parentIndex)
            assertTrue("parent $parent (index $parentIndex) must precede ${bone.name} (index $i)", parentIndex!! < i)
        }
        assertEquals(133, AvatarSkeleton.BONE_TABLE.size)
    }

    @Test fun worldMatricesRestPoseFollowsTheChain() {
        val world = SkeletonPose.worldMatrices()
        assertEquals(133, world.size)

        fun translationOf(name: String): Vec3 {
            val i = AvatarSkeleton.BONE_TABLE.indexOfFirst { it.name == name }
            return Mat4.translation(world[i])
        }
        // Hand-summed along the rest chain (all rest rotations are identity):
        // mPelvis (0,0,1.067); mCollarLeft adds (-0.021,0.085,0.165) after the
        // spine/torso chain nets (-0.015,0,0.289); mShoulderLeft adds (0,0.079,0).
        assertVec(Vec3(0f, 0f, 1.067f), translationOf("mPelvis"))
        assertVec(Vec3(-0.036f, 0.164f, 1.521f), translationOf("mShoulderLeft"))
        assertVec(Vec3(-0.036f, 0.412f, 1.521f), translationOf("mElbowLeft"))
        assertVec(Vec3(-0.036f, 0.617f, 1.521f), translationOf("mWristLeft"))
        assertVec(Vec3(-0.005f, 0.643f, 1.525f), translationOf("mHandThumb1Left"))
    }

    @Test fun worldMatricesPoseRotationReplacesRestRotation() {
        // A 90° X rotation on the shoulder swings the forearm from +Y to +Z:
        // the elbow moves from (-0.036, 0.412, 1.521) to (-0.036, 0.164, 1.769),
        // the wrist from (-0.036, 0.617, 1.521) to (-0.036, 0.164, 1.974).
        val pose = mapOf("mShoulderLeft" to JointPose(Quat.aroundAxis(Vec3(1f, 0f, 0f), PI.toFloat() / 2f), null))
        val world = SkeletonPose.worldMatrices(pose)

        fun translationOf(name: String): Vec3 {
            val i = AvatarSkeleton.BONE_TABLE.indexOfFirst { it.name == name }
            return Mat4.translation(world[i])
        }
        assertVec(Vec3(-0.036f, 0.164f, 1.769f), translationOf("mElbowLeft"))
        assertVec(Vec3(-0.036f, 0.164f, 1.974f), translationOf("mWristLeft"))
        // The shoulder itself does not move: its own rotation spins in place.
        assertVec(Vec3(-0.036f, 0.164f, 1.521f), translationOf("mShoulderLeft"))
    }

    @Test fun worldMatricesPelvisPositionAddsAndOtherPositionsReplace() {
        val pose =
            mapOf(
                "mPelvis" to JointPose(Quat.IDENTITY, Vec3(0.1f, 0.2f, 0.3f)),
                "mElbowLeft" to JointPose(Quat.IDENTITY, Vec3(1f, 2f, 3f)),
            )
        val world = SkeletonPose.worldMatrices(pose)

        fun translationOf(name: String): Vec3 {
            val i = AvatarSkeleton.BONE_TABLE.indexOfFirst { it.name == name }
            return Mat4.translation(world[i])
        }
        // Pelvis position is an offset from rest (the TS stack's rule).
        assertVec(Vec3(0.1f, 0.2f, 1.367f), translationOf("mPelvis"))
        // Any other joint's position replaces its rest offset outright — but
        // the pelvis offset still propagates down the chain to the shoulder.
        assertVec(Vec3(1.064f, 2.364f, 4.821f), translationOf("mElbowLeft"))
    }

    @Test fun worldMatricesPositionOverrideAndPelvisOffset() {
        // An override replaces the rest position; the pelvis offset (the skin
        // block's Z fixup, llvoavatar.cpp:6674) adds to the root on top.
        val world =
            SkeletonPose.worldMatrices(
                positionOverrides = mapOf("mElbowLeft" to Vec3(0f, 1f, 0f)),
                pelvisOffset = Vec3(0f, 0f, 0.05f),
            )

        fun translationOf(name: String): Vec3 {
            val i = AvatarSkeleton.BONE_TABLE.indexOfFirst { it.name == name }
            return Mat4.translation(world[i])
        }
        assertVec(Vec3(0f, 0f, 1.117f), translationOf("mPelvis"))
        // Elbow world = shoulder world + overridden local (0,1,0).
        assertVec(Vec3(-0.036f, 1.164f, 1.571f), translationOf("mElbowLeft"))
    }

    @Test fun jointPositionOverridesFollowTheViewerThreshold() {
        val identity = Mat4.identity()

        fun altWithTranslation(
            x: Float,
            y: Float,
            z: Float,
        ): FloatArray {
            val m = Mat4.identity()
            m[12] = x
            m[13] = y
            m[14] = z
            return m
        }
        // mShoulderLeft rest pos is (0, 0.079, 0): +1 mm in x clears the 0.1 mm
        // threshold, so the raw alt translation is kept. mElbowLeft's alt
        // equals its rest pos exactly, so no override. An unknown joint and a
        // malformed matrix are skipped, never mapped to mPelvis here.
        val skin =
            LlMesh.MeshSkin(
                jointNames = listOf("mShoulderLeft", "mElbowLeft", "mBogusJoint", "mWristLeft"),
                bindShape = identity,
                inverseBind = listOf(identity, identity, identity, identity),
                altInverseBind =
                    listOf(
                        altWithTranslation(0.001f, 0.079f, 0f),
                        altWithTranslation(0f, 0.248f, 0f),
                        altWithTranslation(9f, 9f, 9f),
                        FloatArray(15),
                    ),
                pelvisOffset = null,
            )
        val overrides = SkeletonPose.jointPositionOverrides(skin)
        assertEquals(setOf("mShoulderLeft"), overrides.keys)
        assertVec(Vec3(0.001f, 0.079f, 0f), overrides.getValue("mShoulderLeft"))
        assertTrue(
            SkeletonPose
                .jointPositionOverrides(
                    LlMesh.MeshSkin(listOf("mPelvis"), identity, listOf(identity), null, null),
                ).isEmpty(),
        )
    }

    // ---- skinMatrices ------------------------------------------------------------

    private fun fixtureRig(): RigBinding {
        val decoded = LlMesh.decode(Wire.riggedLimbMesh())
        assertNotNull(decoded)
        return RigBinding.resolve(decoded!!.skin)!!
    }

    @Test fun skinMatricesRestPoseMatchHandComputedTranslations() {
        val rig = fixtureRig()
        val matrices = SkinningBounds.skinMatrices(rig, SkeletonPose.worldMatrices())
        assertEquals(4, matrices.size)
        // M_i = world_i * inverseBind_i * bindShape; the fixture's inverse
        // binds translate z by -0.25*i and its bind shape is identity.
        assertVec(Vec3(-0.036f, 0.164f, 1.521f), Mat4.translation(matrices[0]))
        assertVec(Vec3(-0.036f, 0.412f, 1.271f), Mat4.translation(matrices[1]))
        assertVec(Vec3(-0.036f, 0.617f, 1.021f), Mat4.translation(matrices[2]))
        assertVec(Vec3(-0.005f, 0.643f, 0.775f), Mat4.translation(matrices[3]))
    }

    @Test fun skinMatricesUnknownJointFallsBackToPelvis() {
        val rig =
            RigBinding(
                jointNames = listOf("mBogusJoint"),
                boneIndices = intArrayOf(-1),
                inverseBind = listOf(Mat4.identity()),
                altInverseBind = null,
                bindShape = Mat4.identity(),
                pelvisOffset = null,
            )
        val world = SkeletonPose.worldMatrices()
        val matrices = SkinningBounds.skinMatrices(rig, world)
        assertEquals(1, matrices.size)
        // The viewer's scrubInvalidJoints rule: unknown joints use mPelvis.
        assertVec(Mat4.translation(world[0]), Mat4.translation(matrices[0]))
    }

    // ---- bounds ------------------------------------------------------------------

    @Test fun restBoundsEqualsPositionMinMax() {
        val decoded = LlMesh.decode(Wire.riggedLimbMesh())!!
        // u16 dequantization: tolerate one quantum (1/65535) plus float error.
        assertAabb(
            Aabb(Vec3(-0.25f, -0.25f, -0.5f), Vec3(0.25f, 0.25f, 0.5f)),
            SkinningBounds.restBounds(decoded.faces)!!,
            1e-3f,
        )
        assertNull(SkinningBounds.restBounds(emptyList()))
    }

    @Test fun skinnedBoundsRestPoseMatchesHandComputedBox() {
        val decoded = LlMesh.decode(Wire.riggedLimbMesh())!!
        val rig = RigBinding.resolve(decoded.skin)!!
        val matrices = SkinningBounds.skinMatrices(rig, SkeletonPose.worldMatrices())
        val bounds = SkinningBounds.skinnedBounds(decoded.faces, matrices)!!
        // Hand-computed per ring (see the test's ring analysis): ring 0 at
        // z 1.021, ring 1 at 1.396, ring 2's four-influence vertex at 1.647.
        // (Ring 2's 100%-joint-3 vertex sits at x = -0.25, so max.x comes
        // from the ring-0/1/2 vertices at x = 0.25, not from the thumb.)
        assertAabb(
            Aabb(Vec3(-0.286f, -0.086f, 1.021f), Vec3(0.214f, 0.893f, 1.647f)),
            bounds,
            1e-3f,
        )
    }

    @Test fun skinnedBoundsRaisedArmMovesTheBound() {
        val decoded = LlMesh.decode(Wire.riggedLimbMesh())!!
        val rig = RigBinding.resolve(decoded.skin)!!
        val pose = mapOf("mShoulderLeft" to JointPose(Quat.aroundAxis(Vec3(1f, 0f, 0f), PI.toFloat() / 2f), null))
        val matrices = SkinningBounds.skinMatrices(rig, SkeletonPose.worldMatrices(pose))
        val bounds = SkinningBounds.skinnedBounds(decoded.faces, matrices)!!
        val rest =
            SkinningBounds.skinnedBounds(
                decoded.faces,
                SkinningBounds.skinMatrices(rig, SkeletonPose.worldMatrices()),
            )!!
        // The arm swings up: the bound's y extent collapses toward the
        // shoulder plane and its z extent rises well above the rest pose.
        assertTrue("raised max.z ${bounds.max.z} should exceed rest ${rest.max.z}", bounds.max.z > rest.max.z + 0.2f)
        assertTrue(
            "raised max.y ${bounds.max.y} should shrink below rest ${rest.max.y}",
            bounds.max.y < rest.max.y - 0.2f,
        )
    }

    @Test fun skinnedBoundsZeroWeightVertexStaysAtBind() {
        // One vertex with all-zero weights: the viewer's checkSkinWeights
        // rejects it in a real asset, but the core keeps it at bind.
        val face =
            MeshFace(
                0,
                floatArrayOf(1f, 2f, 3f),
                floatArrayOf(0f, 0f, 1f),
                floatArrayOf(0f, 0f),
                intArrayOf(0),
                skinJoints = intArrayOf(0, 0, 0, 0),
                skinWeights = floatArrayOf(0f, 0f, 0f, 0f),
            )
        val shifted = Mat4.compose(Vec3(10f, 0f, 0f), Quat.IDENTITY, Vec3(1f, 1f, 1f))
        assertAabb(
            Aabb(Vec3(1f, 2f, 3f), Vec3(1f, 2f, 3f)),
            SkinningBounds.skinnedBounds(listOf(face), listOf(shifted))!!,
        )
    }

    @Test fun skinnedBoundsUnriggedFaceUsesRestPositions() {
        val decoded = LlMesh.decode(Wire.riggedLimbMesh(withSkin = false))!!
        assertEquals(SkinningBounds.restBounds(decoded.faces), SkinningBounds.skinnedBounds(decoded.faces, emptyList()))
    }

    @Test fun jointExtentsCoverExactlyTheWeightedVertices() {
        val decoded = LlMesh.decode(Wire.riggedLimbMesh())!!
        val rig = RigBinding.resolve(decoded.skin)!!
        val extents = SkinningBounds.jointExtents(decoded.faces, rig)
        assertEquals(4, extents.size)
        // Joint 0 weights ring 0, ring 1 and ring 2's first vertex: the full box.
        assertAabb(
            Aabb(Vec3(-0.25f, -0.25f, -0.5f), Vec3(0.25f, 0.25f, 0.5f)),
            extents[0]!!,
            1e-3f,
        )
        // Joint 3 weights only ring 2's first vertex (-0.25,-0.25,0.5) and
        // last vertex (-0.25,0.25,0.5): a flat box at z = 0.5, x = -0.25.
        assertAabb(
            Aabb(Vec3(-0.25f, -0.25f, 0.5f), Vec3(-0.25f, 0.25f, 0.5f)),
            extents[3]!!,
            1e-3f,
        )
    }

    @Test fun poseBoundsIsConservativeButLooseOnSplitWeights() {
        // Session 283's O283.2 gap case: two joints 10 m apart, one vertex
        // weighted 50/50. The skinned position lands midway (x = 0.5), inside
        // neither joint's box — but inside the AABB of their union.
        val m0 = Mat4.compose(Vec3(-5f, 0f, 0f), Quat.IDENTITY, Vec3(1f, 1f, 1f))
        val m1 = Mat4.compose(Vec3(5f, 0f, 0f), Quat.IDENTITY, Vec3(1f, 1f, 1f))
        val matrices = listOf(m0, m1)
        val jointBox = Aabb(Vec3(0f, 0f, 0f), Vec3(1f, 1f, 1f))
        val face =
            MeshFace(
                0,
                floatArrayOf(0.5f, 0.5f, 0.5f),
                floatArrayOf(0f, 0f, 1f),
                floatArrayOf(0f, 0f),
                intArrayOf(0),
                skinJoints = intArrayOf(0, 1, 0, 0),
                skinWeights = floatArrayOf(0.5f, 0.5f, 0f, 0f),
            )
        val exact = SkinningBounds.skinnedBounds(listOf(face), matrices)!!
        assertAabb(Aabb(Vec3(0.5f, 0.5f, 0.5f), Vec3(0.5f, 0.5f, 0.5f)), exact)
        val cheap = SkinningBounds.poseBounds(listOf(jointBox, jointBox), matrices)!!
        assertAabb(Aabb(Vec3(-5f, 0f, 0f), Vec3(6f, 1f, 1f)), cheap)
        // The exact point is inside the union's AABB but inside neither
        // transformed joint box on its own — the gap, and its resolution.
        assertTrue(cheap.contains(Vec3(0.5f, 0.5f, 0.5f)))
        assertFalse(jointBox.transformed(m0).contains(Vec3(0.5f, 0.5f, 0.5f)))
        assertFalse(jointBox.transformed(m1).contains(Vec3(0.5f, 0.5f, 0.5f)))
        assertTrue(
            "union AABB should be wider than the exact bound",
            cheap.max.x - cheap.min.x > exact.max.x - exact.min.x + 10f,
        )
    }

    @Test fun avatarSpatialExtentsPadsJointPositions() {
        val world = SkeletonPose.worldMatrices()
        val box = SkinningBounds.avatarSpatialExtents(world)
        // The pelvis and the head joints sit inside, with the 0.25 m pad.
        assertTrue(box.contains(Vec3(0f, 0f, 1.067f)))
        assertTrue(box.min.z <= 1.067f - 0.25f + 1e-4f)
        // Highest joints are mFaceForeheadLeft/Right (z 1.811): max.z is forehead + pad.
        assertEquals(1.811f + 0.25f, box.max.z, 1e-3f)
        // Every joint translation, padded, is inside.
        for (m in world) assertTrue(box.contains(Mat4.translation(m)))
        // A static attachment box unions in.
        val withStatic =
            SkinningBounds.avatarSpatialExtents(
                world,
                listOf(Aabb(Vec3(10f, 10f, 10f), Vec3(11f, 11f, 11f))),
            )
        assertTrue(withStatic.contains(Vec3(11f, 11f, 11f)))
        assertEquals(box.min, withStatic.min)
    }

    @Test fun avatarSpatialExtentsGrowsWithARaisedArm() {
        val rest = SkinningBounds.avatarSpatialExtents(SkeletonPose.worldMatrices())
        val pose = mapOf("mShoulderLeft" to JointPose(Quat.aroundAxis(Vec3(1f, 0f, 0f), PI.toFloat() / 2f), null))
        val raised = SkinningBounds.avatarSpatialExtents(SkeletonPose.worldMatrices(pose))
        assertTrue(raised.max.z > rest.max.z + 0.2f)
        assertTrue(raised.contains(Vec3(-0.036f, 0.164f, 1.769f)))
    }

    // ---- Aabb --------------------------------------------------------------------

    @Test fun aabbTransformRotatesTheBox() {
        val box = Aabb(Vec3(0f, 0f, 0f), Vec3(1f, 2f, 3f))
        val rot = Mat4.compose(Vec3.ZERO, Quat.aroundZ(PI.toFloat() / 2f), Vec3(1f, 1f, 1f))
        // Rz(90°): (x,y) -> (-y,x): the box becomes x in [-2,0], y in [0,1].
        assertAabb(Aabb(Vec3(-2f, 0f, 0f), Vec3(0f, 1f, 3f)), box.transformed(rot), 1e-5f)
    }

    @Test fun aabbFrustumIntersection() {
        // The [-1,1]^3 box as six planes (nx,ny,nz,d), inside n·p + d >= 0.
        val planes =
            floatArrayOf(
                1f,
                0f,
                0f,
                1f,
                -1f,
                0f,
                0f,
                1f,
                0f,
                1f,
                0f,
                1f,
                0f,
                -1f,
                0f,
                1f,
                0f,
                0f,
                1f,
                1f,
                0f,
                0f,
                -1f,
                1f,
            )
        assertTrue(Aabb(Vec3(-0.5f, -0.5f, -0.5f), Vec3(0.5f, 0.5f, 0.5f)).intersectsFrustum(planes))
        assertTrue(Aabb(Vec3(0.5f, 0.5f, 0.5f), Vec3(2f, 2f, 2f)).intersectsFrustum(planes))
        assertFalse(Aabb(Vec3(2f, 2f, 2f), Vec3(3f, 3f, 3f)).intersectsFrustum(planes))
        assertFalse(Aabb(Vec3(-3f, -3f, -3f), Vec3(-2f, -2f, -2f)).intersectsFrustum(planes))
    }

    private fun transformEightCorners(
        box: Aabb,
        m: FloatArray,
    ): Aabb {
        var acc: Aabb? = null
        for (corner in 0..7) {
            val p =
                Mat4.transformPoint(
                    m,
                    Vec3(
                        if ((corner and 1) == 0) box.min.x else box.max.x,
                        if ((corner and 2) == 0) box.min.y else box.max.y,
                        if ((corner and 4) == 0) box.min.z else box.max.z,
                    ),
                )
            acc = acc?.expand(p) ?: Aabb(p, p)
        }
        return acc!!
    }

    @Test fun aabbTransformedMatchesEightCornerReference() {
        val boxes =
            listOf(
                Aabb(Vec3(-1f, -2f, -3f), Vec3(4f, 5f, 6f)),
                Aabb(Vec3(0.5f, -0.25f, 1.25f), Vec3(0.5f, 0.75f, 2.5f)),
                Aabb(Vec3(-3f, -1f, -2f), Vec3(-0.5f, -0.1f, -0.2f)),
            )
        val transforms =
            buildList {
                val rotations =
                    listOf(
                        Quat.IDENTITY,
                        Quat.aroundZ(PI.toFloat() / 2f),
                        Quat.aroundAxis(Vec3(1f, 2f, 3f), 1.23f),
                        Quat.aroundAxis(Vec3(-2f, 0.5f, 1.5f), -2.41f),
                    )
                val scales =
                    listOf(
                        Vec3(1f, 1f, 1f),
                        Vec3(2f, 0.5f, 3f),
                        Vec3(-1f, 1f, 1f),
                        Vec3(-2f, -3f, -0.5f),
                        Vec3(0f, -1.5f, 2.25f),
                    )
                val translations =
                    listOf(
                        Vec3.ZERO,
                        Vec3(1.5f, -2.75f, 4.125f),
                        Vec3(-10f, 3.25f, -0.5f),
                    )
                for (rot in rotations) {
                    for (scale in scales) {
                        for (trans in translations) {
                            add(Mat4.compose(trans, rot, scale))
                        }
                    }
                }
            }
        for (box in boxes) {
            for (m in transforms) {
                assertAabb(transformEightCorners(box, m), box.transformed(m), 1e-5f)
            }
        }
    }

    @Test fun restRotationsMatchMayaQuatXyzForAllBones() {
        val table = AvatarSkeleton.BONE_TABLE
        assertEquals(133, table.size)
        assertEquals(table.size, SkeletonPose.REST_ROTATIONS.size)
        for (i in table.indices) {
            assertQuat(mayaQuatXyz(table[i].rot), SkeletonPose.REST_ROTATIONS[i], 1e-6f)
        }
    }

    @Test fun flatMatrixHelpersMatchListOutputs() {
        val pose =
            mapOf(
                "mPelvis" to JointPose(Quat.aroundZ(0.3f), Vec3(0.1f, -0.2f, 0.05f)),
                "mShoulderLeft" to JointPose(Quat.aroundAxis(Vec3(1f, 0f, 0f), PI.toFloat() / 2f), null),
                "mElbowLeft" to JointPose(Quat.aroundAxis(Vec3(0f, 1f, 0f), -0.6f), Vec3(0.2f, 0.3f, 0.4f)),
            )
        val overrides = mapOf("mWristLeft" to Vec3(0.01f, 0.22f, -0.02f))
        val pelvisOffset = Vec3(0f, 0f, 0.125f)
        val worldList = SkeletonPose.worldMatrices(pose, overrides, pelvisOffset)
        val worldFlat = SkeletonPose.worldMatricesFlat(pose, overrides, pelvisOffset)
        assertEquals(worldList.size * 16, worldFlat.size)
        for (i in worldList.indices) {
            for (k in 0..15) {
                assertEquals(worldList[i][k], worldFlat[i * 16 + k], 1e-6f)
            }
        }

        val rig = fixtureRig()
        val skinList = SkinningBounds.skinMatrices(rig, worldList)
        val skinFlat = SkinningBounds.skinMatricesFlat(rig, worldFlat)
        assertEquals(skinList.size * 16, skinFlat.size)
        for (j in skinList.indices) {
            for (k in 0..15) {
                assertEquals(skinList[j][k], skinFlat[j * 16 + k], 1e-6f)
            }
        }
    }
}

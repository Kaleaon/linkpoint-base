package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.toJava
import app.linkpoint.core.scene.AnimationBlending
import app.linkpoint.core.scene.JointMotion
import app.linkpoint.core.scene.KeyframeAnimation
import app.linkpoint.core.scene.KeyframeMotion
import app.linkpoint.core.scene.PosKey
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.RotKey
import app.linkpoint.core.scene.RunningMotion
import app.linkpoint.core.scene.Vec3
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

/**
 * AV-5: the `.anim` (LLKeyframeMotion) decoder, sampler, timing model and
 * blend rule, checked against the avatar kit's grounded captures of the
 * official viewer (animation/phase3-anim-keyframemotion.md; vectors
 * B8/B9/B12 in baked-textures/avatar-bom-anim-vectors.md; the blend rule
 * against animation/motion-controller-blend-weight-verification.md).
 * Fixtures are built byte-by-byte in the viewer's own layout (U32
 * hand-pose and joint counts — the React port's i32 fixture layout is
 * one of its documented divergences and is not copied).
 */
class KeyframeMotionTest {

    // ------------------------------------------------------------------
    // Fixture builder (viewer's deserialize layout, little-endian)
    // ------------------------------------------------------------------

    private class B {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun s32(v: Int) { for (s in 0..24 step 8) out.write((v ushr s) and 0xFF) }
        fun f32(v: Float) = s32(java.lang.Float.floatToIntBits(v))
        fun str(s: String) { out.write(s.toByteArray(Charsets.UTF_8)); out.write(0) }
        fun raw(b: ByteArray) { out.write(b) }
        fun bytes(): ByteArray = out.toByteArray()
    }

    private data class JointInput(
        val name: String,
        val priority: Int = 0,
        val rotKeys: List<Pair<Int, Triple<Int, Int, Int>>> = emptyList(),
        val posKeys: List<Pair<Int, Triple<Int, Int, Int>>> = emptyList(),
        val rotCountOverride: Int? = null,
        val posCountOverride: Int? = null,
    )

    private fun qTime(t: Float, duration: Float) = (t / duration * 65535f).roundToInt()
    private fun qRot(v: Float) = ((v + 1f) / 2f * 65535f).roundToInt()
    private fun qPos(v: Float) = ((v + 5f) / 10f * 65535f).roundToInt()
    private fun rk(t: Float, x: Float, y: Float, z: Float, duration: Float) =
        qTime(t, duration) to Triple(qRot(x), qRot(y), qRot(z))
    private fun pk(t: Float, x: Float, y: Float, z: Float, duration: Float) =
        qTime(t, duration) to Triple(qPos(x), qPos(y), qPos(z))

    private fun animFile(
        version: Int = 1,
        subVersion: Int = 0,
        basePriority: Int = 3,
        duration: Float = 2f,
        emote: String = "",
        loopIn: Float = 0f,
        loopOut: Float = 2f,
        loop: Int = 1,
        easeIn: Float = 0.25f,
        easeOut: Float = 0.25f,
        handPose: Int = 0,
        joints: List<JointInput> = listOf(JointInput("mPelvis")),
        jointCountOverride: Int? = null,
        constraintCount: Int = 0,
        tail: (B) -> Unit = {},
    ): ByteArray {
        val b = B()
        b.u16(version); b.u16(subVersion)
        b.s32(basePriority); b.f32(duration); b.str(emote)
        b.f32(loopIn); b.f32(loopOut); b.s32(loop)
        b.f32(easeIn); b.f32(easeOut); b.s32(handPose)
        b.s32(jointCountOverride ?: joints.size)
        for (j in joints) {
            b.str(j.name); b.s32(j.priority)
            b.s32(j.rotCountOverride ?: j.rotKeys.size)
            for ((t, v) in j.rotKeys) { b.u16(t); b.u16(v.first); b.u16(v.second); b.u16(v.third) }
            b.s32(j.posCountOverride ?: j.posKeys.size)
            for ((t, v) in j.posKeys) { b.u16(t); b.u16(v.first); b.u16(v.second); b.u16(v.third) }
        }
        b.s32(constraintCount)
        tail(b)
        return b.bytes()
    }

    // ------------------------------------------------------------------
    // Decoder: happy path
    // ------------------------------------------------------------------

    @Test fun parsesHeaderJointsAndDequantisedKeys() {
        val anim = KeyframeMotion.decode(
            animFile(
                joints = listOf(
                    JointInput(
                        "mPelvis", priority = 4,
                        rotKeys = listOf(rk(0f, 0f, 0f, 0f, 2f), rk(1f, 0.5f, 0f, 0f, 2f)),
                        posKeys = listOf(pk(0f, 1f, 2f, -3f, 2f)),
                    ),
                ),
            ),
        )!!
        assertEquals(3, anim.basePriority)
        assertEquals(2f, anim.duration, 1e-6f)
        assertTrue(anim.loop)
        assertEquals(0.25f, anim.easeIn, 1e-6f)
        assertEquals(1, anim.joints.size)
        val joint = anim.joints[0]
        assertEquals("mPelvis", joint.name)
        assertEquals(4, joint.priority)
        assertEquals(4, anim.maxPriority)
        assertEquals(1f, joint.rotations[1].time, 1e-3f)
        assertEquals(0.5f, joint.rotations[1].rotation.x, 1e-3f)
        assertEquals(sqrt(0.75f), joint.rotations[1].rotation.w, 1e-3f)
        assertEquals(2f, joint.positions[0].position.y, 1e-3f)
        assertEquals(-3f, joint.positions[0].position.z, 1e-3f)
    }

    @Test fun documentedHeaderExampleDecodes() {
        // B8's verified real-file header: 038fcec9-... — priority 5,
        // 2.558 s, loop 1, in = out = 2.558, ease 0.1 / 1.0, hand 1, 19 joints.
        val bones = listOf(
            "mPelvis", "mTorso", "mChest", "mNeck", "mHead", "mSkull", "mEyeLeft", "mEyeRight",
            "mShoulderLeft", "mShoulderRight", "mElbowLeft", "mElbowRight", "mWristLeft", "mWristRight",
            "mHipLeft", "mHipRight", "mKneeLeft", "mKneeRight", "mAnkleLeft",
        )
        val anim = KeyframeMotion.decode(
            animFile(
                basePriority = 5, duration = 2.558f, loopIn = 2.558f, loopOut = 2.558f,
                easeIn = 0.1f, easeOut = 1.0f, handPose = 1,
                joints = bones.map { JointInput(it) },
            ),
        )!!
        assertEquals(5, anim.basePriority)
        assertEquals(2.558f, anim.duration, 1e-4f)
        assertTrue(anim.loop)
        assertEquals(1, anim.handPose)
        assertEquals(19, anim.joints.size)
    }

    @Test fun aliasNamesAreNotResolvedOnTheAnimPath() {
        // Kit note O8: findJoint is exact-match only; the alias map is
        // an import-time (BVH/DAE) convenience. "hip" stays a dummy.
        val anim = KeyframeMotion.decode(animFile(joints = listOf(JointInput("hip"))))!!
        assertEquals("hip", anim.joints[0].name)
    }

    @Test fun outOfOrderKeyTimesComeBackSorted() {
        // Seam #9 §6 V5: the TreeMap replacement (plain map + sorted read)
        // must keep the sorted-iteration contract — keys recorded out of
        // order come back in time order, for rotations and positions.
        val anim = KeyframeMotion.decode(
            animFile(
                joints = listOf(
                    JointInput(
                        "mPelvis",
                        rotKeys = listOf(
                            rk(1.5f, 0.15f, 0f, 0f, 2f),
                            rk(0.5f, 0.05f, 0f, 0f, 2f),
                            rk(1.0f, 0.10f, 0f, 0f, 2f),
                        ),
                        posKeys = listOf(
                            pk(1.75f, 0f, 0f, 0f, 2f),
                            pk(0.25f, 0f, 0f, 0f, 2f),
                        ),
                    ),
                ),
            ),
        )!!
        val rotTimes = anim.joints[0].rotations.map { it.time }
        assertEquals(3, rotTimes.size)
        assertEquals(rotTimes.sorted(), rotTimes)
        // The middle key is the one planted at t = 1.0 (x = 0.10).
        assertEquals(0.10f, anim.joints[0].rotations[1].rotation.x, 1e-3f)
        val posTimes = anim.joints[0].positions.map { it.time }
        assertEquals(2, posTimes.size)
        assertEquals(posTimes.sorted(), posTimes)
    }

    @Test fun duplicateKeyTimesCollapseLastWins() {
        val anim = KeyframeMotion.decode(
            animFile(
                joints = listOf(
                    JointInput(
                        "mPelvis",
                        rotKeys = listOf(rk(0f, 0f, 0f, 0f, 2f), rk(0f, 0.5f, 0f, 0f, 2f)),
                    ),
                ),
            ),
        )!!
        assertEquals(1, anim.joints[0].rotations.size)
        assertEquals(0.5f, anim.joints[0].rotations[0].rotation.x, 1e-3f)
    }

    @Test fun closedMouthEmoteClearedOtherEmotesKept() {
        assertEquals("", KeyframeMotion.decode(animFile(emote = "Closed_Mouth"))!!.emoteName)
        assertEquals(
            "Express_Surprise_Emote",
            KeyframeMotion.decode(animFile(emote = "Express_Surprise_Emote"))!!.emoteName,
        )
    }

    @Test fun constraintsParseAndOutOfRangeCountIsIgnored() {
        val withOne = KeyframeMotion.decode(
            animFile(constraintCount = 1, tail = { b ->
                b.out.write(2); b.out.write(0) // chain length 2, type POINT
                val src = ByteArray(16); "PELVIS".toByteArray().copyInto(src); b.raw(src)
                b.f32(0.1f); b.f32(0.2f); b.f32(0.3f)
                val tgt = ByteArray(16); "GROUND".toByteArray().copyInto(tgt); b.raw(tgt)
                b.f32(0f); b.f32(0f); b.f32(0f)
                b.f32(0f); b.f32(1f); b.f32(0f)
                b.f32(0f); b.f32(0.5f); b.f32(1f); b.f32(1.5f)
            }),
        )!!
        assertEquals(1, withOne.constraints.size)
        val c = withOne.constraints[0]
        assertEquals(2, c.chainLength)
        assertEquals(KeyframeMotion.CONSTRAINT_TYPE_POINT, c.type)
        assertEquals("PELVIS", c.sourceVolume)
        assertEquals("GROUND", c.targetVolume)
        assertEquals(0.2f, c.sourceOffset.y, 1e-6f)
        assertEquals(1.5f, c.easeOutStop, 1e-6f)

        val ignored = KeyframeMotion.decode(animFile(constraintCount = 99))!!
        assertTrue(ignored.constraints.isEmpty())
    }

    @Test fun legacyVersion01EulerKeysDecode() {
        val b = B()
        b.u16(0); b.u16(1) // legacy 0.1
        b.s32(2); b.f32(1f); b.str("")
        b.f32(0f); b.f32(1f); b.s32(0)
        b.f32(0f); b.f32(0f); b.s32(0)
        b.s32(1)
        b.str("mPelvis"); b.s32(0)
        b.s32(1); b.f32(0f); b.f32(0f); b.f32(0f); b.f32(90f) // one rot key: euler (0, 0, 90) degrees
        b.s32(1); b.f32(0f); b.f32(10f); b.f32(0f); b.f32(0f) // one pos key: x = 10, clamps to 5
        b.s32(0)
        val anim = KeyframeMotion.decode(b.bytes())!!
        val q = anim.joints[0].rotations[0].rotation
        assertEquals(0f, q.x, 1e-5f)
        assertEquals(0f, q.y, 1e-5f)
        assertEquals(0.70710678f, q.z, 1e-5f)
        assertEquals(0.70710678f, q.w, 1e-5f)
        assertEquals(5f, anim.joints[0].positions[0].position.x, 1e-6f)
    }

    @Test fun legacyVersion01MultiAxisEulerKeysFollowViewerZyx() {
        // A single-axis Euler key cannot tell the composition order apart
        // (the axes commute); a two-axis key can. The viewer builds legacy
        // keys as mayaQ ZYX (llkeyframemotion.cpp:1619-1620), which under its
        // reversed operator* is the standard qx * qy * qz — so (90, 90, 0)
        // decodes to (0.5, 0.5, +0.5, 0.5). The pre-F285.1 twin returned
        // qz * qy * qx, which gives -0.5 on z here. Same Euler triple as
        // mayaQuatXyz's test, opposite sign: the two orders are mirrors.
        val b = B()
        b.u16(0); b.u16(1) // legacy 0.1
        b.s32(2); b.f32(1f); b.str("")
        b.f32(0f); b.f32(1f); b.s32(0)
        b.f32(0f); b.f32(0f); b.s32(0)
        b.s32(1)
        b.str("mPelvis"); b.s32(0)
        b.s32(1); b.f32(0f); b.f32(90f); b.f32(90f); b.f32(0f) // one rot key: euler (90, 90, 0) degrees
        b.s32(1); b.f32(0f); b.f32(10f); b.f32(0f); b.f32(0f) // one pos key: x = 10, clamps to 5
        b.s32(0)
        val anim = KeyframeMotion.decode(b.bytes())!!
        val q = anim.joints[0].rotations[0].rotation
        assertEquals(0.5f, q.x, 1e-5f)
        assertEquals(0.5f, q.y, 1e-5f)
        assertEquals(0.5f, q.z, 1e-5f)
        assertEquals(0.5f, q.w, 1e-5f)
    }

    // ------------------------------------------------------------------
    // Decoder: the viewer's rejection rules
    // ------------------------------------------------------------------

    @Test fun rejectsTruncatedData() {
        val full = animFile(joints = listOf(JointInput("mPelvis", rotKeys = listOf(rk(0f, 0f, 0f, 0f, 2f)))))
        assertNull(KeyframeMotion.decode(full.copyOf(40)))
        assertNull(KeyframeMotion.decode(ByteArray(0)))
        assertNull(KeyframeMotion.decode(byteArrayOf(1, 0)))
    }

    @Test fun rejectsBadVersions() {
        assertNull(KeyframeMotion.decode(animFile(version = 2, subVersion = 0)))
        assertNull(KeyframeMotion.decode(animFile(version = 1, subVersion = 1)))
        assertNull(KeyframeMotion.decode(animFile(version = 0, subVersion = 0)))
    }

    @Test fun rejectsBadDurations() {
        assertNull(KeyframeMotion.decode(animFile(duration = 60.5f)))
        assertNull(KeyframeMotion.decode(animFile(duration = Float.NaN)))
        assertNull(KeyframeMotion.decode(animFile(duration = Float.POSITIVE_INFINITY)))
        assertNotNull(KeyframeMotion.decode(animFile(duration = 60f)))
    }

    @Test fun basePriorityClampedAndFloored() {
        assertEquals(6, KeyframeMotion.decode(animFile(basePriority = 7))!!.basePriority)
        assertEquals(6, KeyframeMotion.decode(animFile(basePriority = 100))!!.basePriority)
        assertEquals(-1, KeyframeMotion.decode(animFile(basePriority = -1))!!.basePriority)
        assertNull(KeyframeMotion.decode(animFile(basePriority = -2)))
    }

    @Test fun rejectsZeroJointsAndBadKeyCountsAndPriorities() {
        assertNull(KeyframeMotion.decode(animFile(joints = emptyList())))
        assertNull(KeyframeMotion.decode(animFile(jointCountOverride = 217)))
        assertNull(KeyframeMotion.decode(animFile(joints = listOf(JointInput("mPelvis", rotCountOverride = -1)))))
        assertNull(KeyframeMotion.decode(animFile(joints = listOf(JointInput("mPelvis", posCountOverride = -1)))))
        assertNull(KeyframeMotion.decode(animFile(joints = listOf(JointInput("mPelvis", priority = -2)))))
    }

    @Test fun screenAndRootRejectUnknownJointsAreDummiesByDefault() {
        assertNull(KeyframeMotion.decode(animFile(joints = listOf(JointInput("mScreen")))))
        assertNull(KeyframeMotion.decode(animFile(joints = listOf(JointInput("mRoot")))))
        // Kit note O8: both live viewer call sites use
        // allow_invalid_joints = true — an unknown name (a prop joint
        // like the built-ins' "bow_and_arrow") becomes an inert dummy
        // entry and the animation still plays.
        val tolerated = KeyframeMotion.decode(
            animFile(joints = listOf(JointInput("bow_and_arrow"), JointInput("mHead"))),
        )!!
        assertEquals(listOf("bow_and_arrow", "mHead"), tolerated.joints.map { it.name })
        // The strict path exists for upload-style validation.
        assertNull(
            KeyframeMotion.decode(
                animFile(joints = listOf(JointInput("mNotABone"))),
                allowInvalidJoints = false,
            ),
        )
    }

    @Test fun sl17206ForcesLoopOffForTheTwoLandAnimations() {
        val femaleLand = Uuid.fromString("ca1baf4d-0a18-5a1f-0330-e4bd1e71f09e")
        val formalLand = Uuid.fromString("6a9a173b-61fa-3ad5-01fa-a851cfc5f66a")
        assertFalse(KeyframeMotion.decode(animFile(loop = 1), assetId = femaleLand)!!.loop)
        assertFalse(KeyframeMotion.decode(animFile(loop = 1), assetId = formalLand)!!.loop)
        assertTrue(KeyframeMotion.decode(animFile(loop = 1), assetId = Uuid.random())!!.loop)
    }

    @Test fun emoteEqualToAssetIdRejects() {
        val id = Uuid.random()
        assertNull(KeyframeMotion.decode(animFile(emote = id.toString()), assetId = id))
    }

    // ------------------------------------------------------------------
    // Quantization + sampling
    // ------------------------------------------------------------------

    @Test fun u16DequantisationSnapsToZero() {
        assertEquals(0f, KeyframeMotion.u16ToF32(32768, -1f, 1f), 0f)
        assertEquals(-1f, KeyframeMotion.u16ToF32(0, -1f, 1f), 0f)
        assertEquals(2f, KeyframeMotion.u16ToF32(65535, 0f, 2f), 0f)
        assertEquals(0f, KeyframeMotion.u16ToF32(0, 0f, 2f), 0f)
    }

    @Test fun exactAndSingleKeysReturnRawUnnormalised() {
        // (1, 1, 0) dequantised has length sqrt(2); the viewer returns
        // such a key verbatim on exact/single/past-last sampling (O3).
        val anim = KeyframeMotion.decode(
            animFile(
                joints = listOf(
                    JointInput("mPelvis", rotKeys = listOf(0 to Triple(65535, 65535, 32768))),
                ),
            ),
        )!!
        val joint = anim.joints[0]
        val atKey = KeyframeMotion.sampleRotation(joint, 0f)!!
        assertEquals(1f, atKey.x, 0f)
        assertEquals(1f, atKey.y, 0f)
        assertEquals(0f, atKey.w, 0f)
        val pastLast = KeyframeMotion.sampleRotation(joint, 1.5f)!!
        assertEquals(1f, pastLast.x, 0f)
    }

    @Test fun betweenKeysSamplingInterpolatesAndNormalises() {
        val anim = KeyframeMotion.decode(
            animFile(
                joints = listOf(
                    JointInput(
                        "mPelvis",
                        rotKeys = listOf(rk(0.5f, 0f, 0f, 0f, 2f), rk(1.5f, 0.6f, 0f, 0f, 2f)),
                        posKeys = listOf(pk(0.5f, 0f, 0f, 0f, 2f), pk(1.5f, 2f, 0f, 0f, 2f)),
                    ),
                ),
            ),
        )!!
        val joint = anim.joints[0]
        assertEquals(1f, KeyframeMotion.samplePosition(joint, 1f)!!.x, 0.01f)
        assertEquals(0f, KeyframeMotion.samplePosition(joint, 0.1f)!!.x, 0.01f)
        assertEquals(2f, KeyframeMotion.samplePosition(joint, 1.9f)!!.x, 0.01f)
        val mid = KeyframeMotion.sampleRotation(joint, 1f)!!
        val len = sqrt(mid.x * mid.x + mid.y * mid.y + mid.z * mid.z + mid.w * mid.w)
        assertEquals(1f, len, 1e-5f)
        assertTrue(mid.x > 0.2f)
    }

    // ------------------------------------------------------------------
    // Timing
    // ------------------------------------------------------------------

    private fun timingAnim(loop: Boolean, easeIn: Float = 0.5f, easeOut: Float = 0.5f) = KeyframeAnimation(
        basePriority = 1, duration = 2f, emoteName = "",
        loopIn = 0.5f, loopOut = 1.5f, loop = loop,
        easeIn = easeIn, easeOut = easeOut, handPose = 0,
        joints = emptyList(), constraints = emptyList(),
    )

    @Test fun loopWrapAndEaseIn() {
        val a = timingAnim(loop = true)
        assertEquals(0.5f, KeyframeMotion.animationTiming(a, 0.25f).weight, 1e-5f)
        assertEquals(0.25f, KeyframeMotion.animationTiming(a, 0.25f).time, 1e-6f)
        assertEquals(0.75f, KeyframeMotion.animationTiming(a, 1.75f).time, 1e-6f)
        assertEquals(1f, KeyframeMotion.animationTiming(a, 10f).weight, 0f)
    }

    @Test fun nonLoopingClampsAndEasesOutOverTail() {
        val a = timingAnim(loop = false)
        assertEquals(2f, KeyframeMotion.animationTiming(a, 5f).time, 0f)
        assertEquals(0.5f, KeyframeMotion.animationTiming(a, 1.75f).weight, 1e-5f)
    }

    @Test fun stoppedMotionsEaseOut() {
        val a = timingAnim(loop = true)
        assertEquals(0.5f, KeyframeMotion.animationTiming(a, 3f, stoppedFor = 0.25f).weight, 1e-5f)
        val noEase = timingAnim(loop = true, easeOut = 0f)
        assertEquals(0f, KeyframeMotion.animationTiming(noEase, 3f, stoppedFor = 0.1f).weight, 0f)
    }

    @Test fun stoppedLoopingMotionFinishesPassThenRunsToEnd() {
        val a = timingAnim(loop = true)
        // Stop signalled at elapsed 3.2 (loop pass position 1.2); at
        // elapsed 3.7 the sample has run past loopOut into the tail.
        val t = KeyframeMotion.animationTiming(a, 3.7f, stoppedFor = 0.5f)
        assertEquals(1.7f, t.time, 1e-5f)
        val end = KeyframeMotion.animationTiming(a, 4.5f, stoppedFor = 1.3f)
        assertEquals(2f, end.time, 1e-6f)
    }

    // ------------------------------------------------------------------
    // Blending (the viewer's rule; O4 numerical cases)
    // ------------------------------------------------------------------

    private fun blendAnim(
        base: Int = 0,
        easeIn: Float = 0f,
        joints: List<JointMotion>,
    ) = KeyframeAnimation(
        basePriority = base, duration = 4f, emoteName = "",
        loopIn = 0f, loopOut = 4f, loop = true,
        easeIn = easeIn, easeOut = 0f, handPose = 0,
        joints = joints, constraints = emptyList(),
    )

    private fun oneKeyJoint(name: String, priority: Int, rot: Quat? = null, pos: Vec3? = null) = JointMotion(
        name, priority,
        listOfNotNull(rot?.let { RotKey(0f, it) }),
        listOfNotNull(pos?.let { PosKey(0f, it) }),
    )

    @Test fun viewerRotationBlendThreeMotionsHalfWeight() {
        // O4 case 2: qA rotX60 (earliest), qB rotY60, qC rotZ60
        // (newest), all weight 0.5 -> (0, 0.267261, 0.267261, 0.92582).
        // Weight 0.5 exactly via cubicStep(elapsed / easeIn) at ratio 0.5.
        val s = 0.5f; val c = 0.8660254f
        val a = blendAnim(easeIn = 4f, joints = listOf(oneKeyJoint("mHead", 0, rot = Quat(s, 0f, 0f, c))))
        val b = blendAnim(easeIn = 3f, joints = listOf(oneKeyJoint("mHead", 0, rot = Quat(0f, s, 0f, c))))
        val cc = blendAnim(easeIn = 2f, joints = listOf(oneKeyJoint("mHead", 0, rot = Quat(0f, 0f, s, c))))
        val pose = AnimationBlending.samplePose(
            listOf(
                RunningMotion(a, startedAt = 0.0),
                RunningMotion(b, startedAt = 0.5),
                RunningMotion(cc, startedAt = 1.0),
            ),
            now = 2.0,
        ).getValue("mHead")
        assertEquals(0f, pose.rotation.x, 1e-3f)
        assertEquals(0.267261f, pose.rotation.y, 1e-3f)
        assertEquals(0.267261f, pose.rotation.z, 1e-3f)
        assertEquals(0.92582f, pose.rotation.w, 1e-3f)
    }

    @Test fun viewerPositionBlendLoneContributorIsFullAtAnyWeight() {
        // O4 position case 1: one motion at weight 0.5 sets the full
        // keyframed position (the port's raw sum would halve it).
        val a = blendAnim(easeIn = 4f, joints = listOf(oneKeyJoint("mPelvis", 0, pos = Vec3(1f, 0f, 0f))))
        val pose = AnimationBlending.samplePose(listOf(RunningMotion(a, startedAt = 0.0)), now = 2.0)
            .getValue("mPelvis")
        assertEquals(Vec3(1f, 0f, 0f), pose.position)
    }

    @Test fun viewerPositionBlendIsTheSameCappedAverageAsRotations() {
        // O4 position case 2 under the note's own quoted llpose.cpp
        // formula (lerp(new, blended, sum/newSum) — the same capped
        // running weighted average as rotations, per the note's rule
        // "positions must use the same normalised average"): two
        // motions at equal weight w = cubicStep(0.6) = 0.648, keys
        // (1,0,0) earlier / (0,1,0) later. The newest copies outright
        // (share 0.648); the earlier blends in with the truncated
        // remainder (share 0.352). (The note's summary table prints
        // the shares transposed; the formula and rule govern.)
        val earlier = blendAnim(easeIn = 10f / 3f, joints = listOf(oneKeyJoint("mPelvis", 0, pos = Vec3(1f, 0f, 0f))))
        val later = blendAnim(easeIn = 5f / 3f, joints = listOf(oneKeyJoint("mPelvis", 0, pos = Vec3(0f, 1f, 0f))))
        val pose = AnimationBlending.samplePose(
            listOf(RunningMotion(earlier, startedAt = 0.0), RunningMotion(later, startedAt = 1.0)),
            now = 2.0,
        ).getValue("mPelvis")
        assertEquals(0.352f, pose.position!!.x, 0.01f)
        assertEquals(0.648f, pose.position!!.y, 0.01f)
        assertEquals(0f, pose.position!!.z, 0.01f)
    }

    @Test fun higherPriorityOwnsTheJoint() {
        val lo = blendAnim(joints = listOf(oneKeyJoint("mHead", 1, rot = Quat(0f, 0f, 0f, 1f))))
        val hi = blendAnim(joints = listOf(oneKeyJoint("mHead", 4, rot = Quat(0.7071f, 0f, 0f, 0.7071f))))
        val pose = AnimationBlending.samplePose(
            listOf(RunningMotion(lo, startedAt = 0.0), RunningMotion(hi, startedAt = 0.0)),
            now = 5.0,
        ).getValue("mHead")
        assertEquals(0.7071f, pose.rotation.x, 0.01f)
        val len = sqrt(pose.rotation.x * pose.rotation.x + pose.rotation.w * pose.rotation.w)
        assertEquals(1f, len, 1e-4f)
    }

    @Test fun useMotionPriorityResolvesToBasePriority() {
        val a = blendAnim(base = 3, joints = listOf(oneKeyJoint("mHead", -1, rot = Quat(0.7071f, 0f, 0f, 0.7071f))))
        val b = blendAnim(base = 0, joints = listOf(oneKeyJoint("mHead", 2, rot = Quat(0f, 0.7071f, 0f, 0.7071f))))
        val pose = AnimationBlending.samplePose(
            listOf(RunningMotion(a, startedAt = 0.0), RunningMotion(b, startedAt = 1.0)),
            now = 5.0,
        ).getValue("mHead")
        // A wins (effective 3 > 2) despite B starting later.
        assertEquals(0.7071f, pose.rotation.x, 0.01f)
        assertEquals(0f, pose.rotation.y, 0.01f)
    }

    @Test fun sixJointStatesPerJointCapDropsTheSeventh() {
        // Six newest motions hold identity; the oldest flips 180 around
        // Z. With the viewer's 6-state cap the flip never contributes.
        val motions = ArrayList<RunningMotion>()
        motions.add(
            RunningMotion(
                blendAnim(easeIn = 40f, joints = listOf(oneKeyJoint("mHead", 0, rot = Quat(0f, 0f, 1f, 0f)))),
                startedAt = 0.0,
            ),
        )
        for (i in 1..6) {
            val elapsed = 10.0 - i
            motions.add(
                RunningMotion(
                    blendAnim(easeIn = (elapsed / 0.25).toFloat(), joints = listOf(oneKeyJoint("mHead", 0, rot = Quat.IDENTITY))),
                    startedAt = i.toDouble(),
                ),
            )
        }
        val pose = AnimationBlending.samplePose(motions, now = 10.0).getValue("mHead")
        assertEquals(0f, pose.rotation.z, 0.01f)
        assertEquals(1f, pose.rotation.w, 0.01f)
    }

    // ------------------------------------------------------------------
    // Outbound AgentAnimation
    // ------------------------------------------------------------------

    @Test fun agentAnimationWireShape() {
        val agent = Uuid.random()
        val session = Uuid.random()
        val animA = Uuid.random()
        val animB = Uuid.random()
        val out = Messages.agentAnimation(agent, session, listOf(animA to true, animB to false))
        assertEquals(Msg.AgentAnimation, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(session, r.uuid())
        assertEquals(2, r.u8())
        assertEquals(animA, r.uuid()); assertTrue(r.bool())
        assertEquals(animB, r.uuid()); assertFalse(r.bool())
        // One PhysicalAvatarEventList block with 0-byte TypeData.
        assertEquals(1, r.u8())
        assertEquals(0, r.bin1().size)
        assertEquals(0, r.remaining)
    }
}

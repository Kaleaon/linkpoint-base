package app.linkpoint.core

import app.linkpoint.core.scene.AnimationBlending
import app.linkpoint.core.scene.JointMotion
import app.linkpoint.core.scene.KeyframeAnimation
import app.linkpoint.core.scene.KeyframeMotion
import app.linkpoint.core.scene.PosKey
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.RotKey
import app.linkpoint.core.scene.RunningMotion
import app.linkpoint.core.scene.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * Edge-case and parity tests for binary-search keyframe sampling in [KeyframeMotion]
 * and lean pose blending in [AnimationBlending].
 */
class KeyframeMotionSamplingTest {
    private fun blendAnim(
        base: Int = 0,
        easeIn: Float = 0f,
        joints: List<JointMotion>,
    ) = KeyframeAnimation(
        basePriority = base,
        duration = 4f,
        emoteName = "",
        loopIn = 0f,
        loopOut = 4f,
        loop = true,
        easeIn = easeIn,
        easeOut = 0f,
        handPose = 0,
        joints = joints,
        constraints = emptyList(),
    )

    private fun oneKeyJoint(
        name: String,
        priority: Int,
        rot: Quat? = null,
        pos: Vec3? = null,
    ) = JointMotion(
        name,
        priority,
        listOfNotNull(rot?.let { RotKey(0f, it) }),
        listOfNotNull(pos?.let { PosKey(0f, it) }),
    )

    private fun linearOracleRot(
        rotKeys: List<RotKey>,
        time: Float,
    ): Quat {
        val idx = rotKeys.indexOfFirst { it.time >= time }
        return when {
            idx < 0 -> rotKeys.last().rotation
            idx == 0 || time == rotKeys[idx].time -> rotKeys[idx].rotation
            else -> {
                val prev = rotKeys[idx - 1]
                val next = rotKeys[idx]
                val span = next.time - prev.time
                if (span == 0f) {
                    next.rotation
                } else {
                    KeyframeMotion.nlerp((time - prev.time) / span, prev.rotation, next.rotation)
                }
            }
        }
    }

    private fun linearOraclePos(
        posKeys: List<PosKey>,
        time: Float,
    ): Vec3 {
        val idx = posKeys.indexOfFirst { it.time >= time }
        return when {
            idx < 0 -> posKeys.last().position
            idx == 0 || time == posKeys[idx].time -> posKeys[idx].position
            else -> {
                val prev = posKeys[idx - 1]
                val next = posKeys[idx]
                val span = next.time - prev.time
                if (span == 0f) {
                    next.position
                } else {
                    val u = (time - prev.time) / span
                    Vec3(
                        prev.position.x + (next.position.x - prev.position.x) * u,
                        prev.position.y + (next.position.y - prev.position.y) * u,
                        prev.position.z + (next.position.z - prev.position.z) * u,
                    )
                }
            }
        }
    }

    @Test
    fun binarySearchBoundariesAndOracleParityForRotationAndPosition() {
        val emptyJoint = JointMotion("mPelvis", 0, emptyList(), emptyList())
        assertNull(KeyframeMotion.sampleRotation(emptyJoint, 0f))
        assertNull(KeyframeMotion.samplePosition(emptyJoint, 0f))
        assertNull(KeyframeMotion.sampleRotation(emptyJoint, Float.NaN))
        assertNull(KeyframeMotion.samplePosition(emptyJoint, Float.NaN))

        // Single key: raw unnormalised quaternion preserved for before, exact, after, NaN, +/-Inf.
        val rawQuat = Quat(1f, 1f, 0f, 0f)
        val singlePos = Vec3(1.5f, -2.5f, 3.25f)
        val singleJoint = JointMotion("mPelvis", 0, listOf(RotKey(1f, rawQuat)), listOf(PosKey(1f, singlePos)))
        for (t in listOf(Float.NEGATIVE_INFINITY, -1f, 0.5f, 1f, 2f, Float.POSITIVE_INFINITY, Float.NaN)) {
            assertEquals(rawQuat, KeyframeMotion.sampleRotation(singleJoint, t))
            assertEquals(singlePos, KeyframeMotion.samplePosition(singleJoint, t))
        }

        // 300-key curve compared bit-for-bit against linear indexOfFirst oracle.
        val rotKeys =
            List(300) { i ->
                val t = i * 0.05f + 0.1f
                val angle = i * 0.01f
                RotKey(t, Quat(sin(angle), 0f, 0f, cos(angle)))
            }
        val posKeys =
            List(300) { i ->
                val t = i * 0.05f + 0.1f
                PosKey(t, Vec3(i * 0.01f, -i * 0.005f, i * 0.0025f))
            }
        val joint = JointMotion("mPelvis", 0, rotKeys, posKeys)

        val probes =
            mutableListOf(
                Float.NEGATIVE_INFINITY,
                -1f,
                0f,
                rotKeys.first().time,
                rotKeys[1].time,
                rotKeys[149].time,
                rotKeys[150].time,
                rotKeys.last().time,
                rotKeys.last().time + 1f,
                Float.POSITIVE_INFINITY,
                Float.NaN,
            )
        for (i in 0 until 299 step 3) {
            probes.add((rotKeys[i].time + rotKeys[i + 1].time) * 0.5f)
            probes.add(rotKeys[i].time + (rotKeys[i + 1].time - rotKeys[i].time) * 0.25f)
        }
        for (t in probes) {
            assertEquals("rot at t=$t", linearOracleRot(rotKeys, t), KeyframeMotion.sampleRotation(joint, t))
            assertEquals("pos at t=$t", linearOraclePos(posKeys, t), KeyframeMotion.samplePosition(joint, t))
        }
    }

    @Test
    fun duplicateTimestampsMatchLinearLowerBound() {
        val q0 = Quat(0.1f, 0f, 0f, 1f)
        val q1 = Quat(0.2f, 0f, 0f, 1f)
        val q2 = Quat(0.3f, 0f, 0f, 1f)
        val q3 = Quat(0.4f, 0f, 0f, 1f)
        val q4 = Quat(0.5f, 0f, 0f, 1f)
        val q5 = Quat(0.6f, 0f, 0f, 1f)
        val p0 = Vec3(0f, 0f, 0f)
        val p1 = Vec3(1f, 0f, 0f)
        val p2 = Vec3(2f, 0f, 0f)
        val p3 = Vec3(3f, 0f, 0f)
        val p4 = Vec3(4f, 0f, 0f)
        val p5 = Vec3(5f, 0f, 0f)
        val joint =
            JointMotion(
                "mPelvis",
                0,
                listOf(
                    RotKey(0f, q0),
                    RotKey(0f, q1),
                    RotKey(0.5f, q2),
                    RotKey(0.5f, q3),
                    RotKey(1f, q4),
                    RotKey(1f, q5),
                ),
                listOf(
                    PosKey(0f, p0),
                    PosKey(0f, p1),
                    PosKey(0.5f, p2),
                    PosKey(0.5f, p3),
                    PosKey(1f, p4),
                    PosKey(1f, p5),
                ),
            )
        // Exact queries at duplicate timestamps return the FIRST key with that timestamp.
        assertEquals(q0, KeyframeMotion.sampleRotation(joint, 0f))
        assertEquals(q2, KeyframeMotion.sampleRotation(joint, 0.5f))
        assertEquals(q4, KeyframeMotion.sampleRotation(joint, 1f))
        assertEquals(p0, KeyframeMotion.samplePosition(joint, 0f))
        assertEquals(p2, KeyframeMotion.samplePosition(joint, 0.5f))
        assertEquals(p4, KeyframeMotion.samplePosition(joint, 1f))

        // Past-last and NaN return the LAST key.
        assertEquals(q5, KeyframeMotion.sampleRotation(joint, 1.5f))
        assertEquals(q5, KeyframeMotion.sampleRotation(joint, Float.NaN))
        assertEquals(p5, KeyframeMotion.samplePosition(joint, 1.5f))
        assertEquals(p5, KeyframeMotion.samplePosition(joint, Float.NaN))

        // Midpoint between duplicate blocks interpolates from last duplicate (p1=1) to first next (p2=2).
        assertEquals(Vec3(1.5f, 0f, 0f), KeyframeMotion.samplePosition(joint, 0.25f))
        assertEquals(Vec3(3.5f, 0f, 0f), KeyframeMotion.samplePosition(joint, 0.75f))
    }

    @Test
    fun blendEmptyZeroWeightAndSingleMotionFastPath() {
        assertTrue(AnimationBlending.samplePose(emptyList(), now = 1.0).isEmpty())

        // Zero-weight motion (stopped with easeOut = 0) yields empty map.
        val anim =
            blendAnim(
                joints =
                    listOf(
                        oneKeyJoint("mHead", 0, rot = Quat(0.5f, 0f, 0f, 0.8660254f)),
                        JointMotion("mEmpty", 0, emptyList(), emptyList()),
                    ),
            )
        assertTrue(
            AnimationBlending
                .samplePose(listOf(RunningMotion(anim, startedAt = 0.0, stoppedAt = 1.0)), now = 1.5)
                .isEmpty(),
        )

        // Single active motion fast path skips empty-key joints and returns sampled joint.
        val singlePose = AnimationBlending.samplePose(listOf(RunningMotion(anim, startedAt = 0.0)), now = 1.0)
        assertEquals(setOf("mHead"), singlePose.keys)
        assertEquals(Quat(0.5f, 0f, 0f, 0.8660254f), singlePose.getValue("mHead").rotation)
        assertNull(singlePose.getValue("mHead").position)

        // Single active motion with duplicate joint names falls back to priority blending.
        val dupAnim =
            blendAnim(
                joints =
                    listOf(
                        oneKeyJoint("mHead", priority = 1, rot = Quat.IDENTITY),
                        oneKeyJoint("mHead", priority = 4, rot = Quat(0f, 1f, 0f, 0f)),
                    ),
            )
        val dupPose = AnimationBlending.samplePose(listOf(RunningMotion(dupAnim, startedAt = 0.0)), now = 1.0)
        assertEquals(Quat(0f, 1f, 0f, 0f), dupPose.getValue("mHead").rotation)
    }

    @Test
    fun blendRotationSaturationStillAllowsLowerPriorityPosition() {
        val hiRotOnly =
            blendAnim(
                joints = listOf(oneKeyJoint("mPelvis", priority = 4, rot = Quat(0f, 0f, 1f, 0f), pos = null)),
            )
        val loRotAndPos =
            blendAnim(
                joints =
                    listOf(
                        oneKeyJoint("mPelvis", priority = 1, rot = Quat.IDENTITY, pos = Vec3(1f, 2f, 3f)),
                    ),
            )
        val pose =
            AnimationBlending
                .samplePose(
                    listOf(RunningMotion(loRotAndPos, startedAt = 0.0), RunningMotion(hiRotOnly, startedAt = 0.0)),
                    now = 2.0,
                ).getValue("mPelvis")
        // High-priority motion saturates rotation (rotSum = 1f), yet lower-priority motion still supplies position.
        assertEquals(Quat(0f, 0f, 1f, 0f), pose.rotation)
        assertEquals(Vec3(1f, 2f, 3f), pose.position)

        // Mirror: high-priority position-only motion saturates posSum, lower-priority motion still supplies rotation.
        val hiPosOnly =
            blendAnim(
                joints = listOf(oneKeyJoint("mPelvis", priority = 4, rot = null, pos = Vec3(4f, 5f, 6f))),
            )
        val loRotOnly =
            blendAnim(
                joints = listOf(oneKeyJoint("mPelvis", priority = 1, rot = Quat(0f, 1f, 0f, 0f), pos = null)),
            )
        val mirrorPose =
            AnimationBlending
                .samplePose(
                    listOf(RunningMotion(loRotOnly, startedAt = 0.0), RunningMotion(hiPosOnly, startedAt = 0.0)),
                    now = 2.0,
                ).getValue("mPelvis")
        assertEquals(Quat(0f, 1f, 0f, 0f), mirrorPose.rotation)
        assertEquals(Vec3(4f, 5f, 6f), mirrorPose.position)
    }

    @Test
    fun blendTieBreakingNewestFirstAndSixStateCapDropsSeventhPosition() {
        // Equal priority breaks ties by startedAt descending.
        val older = blendAnim(joints = listOf(oneKeyJoint("mHead", priority = 2, rot = Quat.IDENTITY)))
        val newer = blendAnim(joints = listOf(oneKeyJoint("mHead", priority = 2, rot = Quat(1f, 0f, 0f, 0f))))
        val tiePose =
            AnimationBlending
                .samplePose(
                    listOf(RunningMotion(older, startedAt = 1.0), RunningMotion(newer, startedAt = 5.0)),
                    now = 10.0,
                ).getValue("mHead")
        assertEquals(Quat(1f, 0f, 0f, 0f), tiePose.rotation)

        // Six newest motions carry rotation only; seventh (oldest) carries position -> capped out.
        val motions = ArrayList<RunningMotion>()
        motions.add(
            RunningMotion(
                blendAnim(joints = listOf(oneKeyJoint("mPelvis", priority = 1, pos = Vec3(9f, 9f, 9f)))),
                startedAt = 0.0,
            ),
        )
        for (i in 1..6) {
            motions.add(
                RunningMotion(
                    blendAnim(joints = listOf(oneKeyJoint("mPelvis", priority = 1, rot = Quat.IDENTITY))),
                    startedAt = i.toDouble(),
                ),
            )
        }
        val cappedPose = AnimationBlending.samplePose(motions, now = 10.0).getValue("mPelvis")
        assertNull(cappedPose.position)
        assertEquals(Quat.IDENTITY, cappedPose.rotation)
    }
}

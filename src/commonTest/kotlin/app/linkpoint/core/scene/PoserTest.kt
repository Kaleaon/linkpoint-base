package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * U-53 poser model tests (pure, no sockets): the override map over the
 * player's pose, the Firestorm interpolation constants, mirror/clone/
 * swap, undo/redo, T-pose, the LLSD save record and motion-state capture.
 */
class PoserTest {

    private val subject = Uuid(11L, 22L)
    private val other = Uuid(33L, 44L)

    private fun rotZ(degrees: Float): Quat {
        val half = degrees * (3.14159265f / 180f) / 2f
        return Quat(0f, 0f, kotlin.math.sin(half), kotlin.math.cos(half))
    }

    private fun close(a: Quat, b: Quat, eps: Float = 1e-5f): Boolean =
        abs(a.x - b.x) < eps && abs(a.y - b.y) < eps && abs(a.z - b.z) < eps && abs(a.w - b.w) < eps

    private fun close(a: Vec3, b: Vec3, eps: Float = 1e-5f): Boolean =
        abs(a.x - b.x) < eps && abs(a.y - b.y) < eps && abs(a.z - b.z) < eps

    @Test
    fun restPoseComesFromTheSkeletonTable() {
        // Every Bone.rot in the table is (0,0,0) today (pinned by the U-31
        // audit); the rest rotation is identity and mPelvis rests at z 1.067.
        assertEquals(Quat.IDENTITY, Poser.restRotation("mPelvis"))
        assertEquals(Vec3(0f, 0f, 1.067f), Poser.restPosition("mPelvis"))
        assertEquals(Quat.IDENTITY, Poser.restRotation("mHandIndex1Left"))
        assertEquals(Vec3(1f, 1f, 1f), Poser.restScale("mChest"))
        assertEquals(Quat.IDENTITY, Poser.restRotation("unknown-joint"))
    }

    @Test
    fun unknownJointNamesAreRefused() {
        val poser = Poser()
        assertFalse(poser.setJointRotation(subject, "not-a-joint", Quat.IDENTITY))
        assertFalse(poser.setJointPosition(subject, "not-a-joint", Vec3.ZERO))
        assertFalse(poser.setJointScale(subject, "not-a-joint", Vec3.ZERO))
        assertTrue(poser.sessionOrNull(subject) == null)
    }

    @Test
    fun rotationDeltaMultipliesTheBase() {
        val poser = Poser()
        val base = mapOf("mPelvis" to JointPose(rotZ(30f), null))
        assertTrue(poser.setJointRotation(subject, "mPelvis", rotZ(10f)))
        val posed = poser.posedPose(subject, base, 0.0)
        // Target = delta * base = rotZ(10) * rotZ(30) = rotZ(40).
        assertTrue(close(rotZ(40f), posed["mPelvis"]!!.rotation))
        // A joint with no override passes through untouched.
        val base2 = mapOf("mPelvis" to JointPose(rotZ(30f), null), "mChest" to JointPose(rotZ(7f), null))
        val posed2 = poser.posedPose(subject, base2, 1.0)
        assertTrue(close(rotZ(7f), posed2["mChest"]!!.rotation))
    }

    @Test
    fun zeroBaseMakesTheDeltaAbsolute() {
        val poser = Poser()
        val base = mapOf("mPelvis" to JointPose(rotZ(30f), null))
        assertTrue(poser.setJointRotation(subject, "mPelvis", rotZ(10f), zeroBase = true))
        val posed = poser.posedPose(subject, base, 0.0)
        assertTrue(close(rotZ(10f), posed["mPelvis"]!!.rotation))
    }

    @Test
    fun positionDeltaAddsToBaseAndFallsBackToRest() {
        val poser = Poser()
        // No base entry for mChest: the rest position is the base.
        assertTrue(poser.setJointPosition(subject, "mChest", Vec3(0.1f, 0f, 0f)))
        val posed = poser.posedPose(subject, emptyMap(), 0.0)
        val rest = Poser.restPosition("mChest")
        assertTrue(close(Vec3(rest.x + 0.1f, rest.y, rest.z), posed["mChest"]!!.position!!))
        // With a base position, the delta adds to it.
        val base = mapOf("mChest" to JointPose(Quat.IDENTITY, Vec3(1f, 2f, 3f)))
        val posed2 = poser.posedPose(subject, base, 100.0)
        assertTrue(close(Vec3(1.1f, 2f, 3f), posed2["mChest"]!!.position!!))
    }

    @Test
    fun idlePosedPoseReturnsTheBaseMapUnchanged() {
        val poser = Poser()
        val base = mapOf("mPelvis" to JointPose(Quat.IDENTITY, null))
        assertTrue(poser.posedPose(subject, base, 0.0) === base)
        poser.session(subject)
        assertTrue(poser.posedPose(subject, base, 0.0) === base)
    }

    @Test
    fun interpolationApproachesTheTargetAndSnaps() {
        val poser = Poser()
        val base = emptyMap<String, JointPose>()
        poser.setJointRotation(subject, "mPelvis", rotZ(90f))
        // First call applies the target outright (no previous current).
        val first = poser.posedPose(subject, base, 0.0)
        assertTrue(close(rotZ(90f), first["mPelvis"]!!.rotation))
        // Retarget to 0: at +0.1 s (factor 1 - exp(-0.4) ~= 0.33) the pose
        // is between 90 and 0 — neither endpoint.
        poser.setJointRotation(subject, "mPelvis", Quat.IDENTITY)
        val mid = poser.posedPose(subject, base, 0.1)
        val midRot = mid["mPelvis"]!!.rotation
        assertFalse(close(rotZ(90f), midRot))
        assertFalse(close(Quat.IDENTITY, midRot))
        // After 10 s the residual is far below closeEnough: snapped to 0,
        // and the interpolation entry is gone (the pose is the base again).
        val late = poser.posedPose(subject, base, 10.0)
        assertTrue(close(Quat.IDENTITY, late["mPelvis"]?.rotation ?: Quat.IDENTITY))
        assertTrue(poser.posedPose(subject, base, 11.0) === base)
    }

    @Test
    fun mirrorCloneAndSwap() {
        val poser = Poser()
        val base = mapOf(
            "mShoulderLeft" to JointPose(rotZ(20f), null),
            "mShoulderRight" to JointPose(rotZ(-20f), null),
            "mElbowLeft" to JointPose(Quat.IDENTITY, null),
        )
        // Mirror left shoulder onto right: negate x/z of the target.
        assertTrue(poser.mirrorJointTo(subject, "mShoulderLeft", "mShoulderRight", base))
        val mirrored = poser.posedPose(subject, base, 0.0)
        // rotZ(20) mirrored is rotZ(-20); the right base is already -20, so the delta is identity...
        // ...except the mirror is computed against the right base: delta * (-20) = -20 -> delta identity.
        assertTrue(close(rotZ(-20f), mirrored["mShoulderRight"]!!.rotation))
        // Clone left elbow's (identity) target onto the left shoulder: the shoulder becomes identity.
        assertTrue(poser.cloneJointTo(subject, "mElbowLeft", "mShoulderLeft", base))
        // Snap time: the interpolation has long settled by +10 s.
        val cloned = poser.posedPose(subject, base, 10.0)
        assertTrue(close(Quat.IDENTITY, cloned["mShoulderLeft"]!!.rotation))
        // Swap the two shoulders: left takes right's -20, right takes left's (now identity) 0.
        assertTrue(poser.swapJoints(subject, "mShoulderLeft", "mShoulderRight", base))
        val swapped = poser.posedPose(subject, base, 20.0)
        assertTrue(close(rotZ(-20f), swapped["mShoulderLeft"]!!.rotation))
        assertTrue(close(Quat.IDENTITY, swapped["mShoulderRight"]!!.rotation))
        // Unknown names fail without touching the map.
        assertFalse(poser.mirrorJointTo(subject, "mShoulderLeft", "nope", base))
        assertFalse(poser.cloneJointTo(subject, "nope", "mShoulderRight", base))
        assertFalse(poser.swapJoints(subject, "mShoulderLeft", "nope", base))
    }

    @Test
    fun undoRedoAndBound() {
        val poser = Poser()
        poser.setJointRotation(subject, "mPelvis", rotZ(10f))
        poser.setJointRotation(subject, "mPelvis", rotZ(20f))
        assertTrue(poser.session(subject).undo())
        assertTrue(close(rotZ(10f), poser.posedPose(subject, emptyMap(), 0.0)["mPelvis"]!!.rotation))
        assertTrue(poser.session(subject).undo())
        // Snapped back to the base by +10 s: the joint leaves the map.
        assertTrue(poser.posedPose(subject, emptyMap(), 10.0)["mPelvis"] == null)
        assertFalse(poser.session(subject).undo())
        assertTrue(poser.session(subject).redo())
        assertTrue(close(rotZ(10f), poser.posedPose(subject, emptyMap(), 20.0)["mPelvis"]!!.rotation))
        assertTrue(poser.session(subject).redo())
        assertTrue(close(rotZ(20f), poser.posedPose(subject, emptyMap(), 30.0)["mPelvis"]!!.rotation))
        assertFalse(poser.session(subject).redo())
        // The stack is bounded: 70 edits keep only the last 64 undo steps.
        val p2 = Poser()
        repeat(70) { p2.setJointRotation(other, "mPelvis", rotZ(it.toFloat())) }
        var undos = 0
        while (p2.session(other).undo()) undos++
        assertEquals(Poser.MAX_UNDO, undos)
    }

    @Test
    fun toRestPosesEveryBoneAtRestAndClearsUndo() {
        val poser = Poser()
        val base = mapOf("mPelvis" to JointPose(rotZ(45f), null), "mChest" to JointPose(rotZ(-30f), null))
        poser.setJointRotation(subject, "mPelvis", rotZ(5f))
        poser.toRest(subject, base)
        val posed = poser.posedPose(subject, base, 0.0)
        assertTrue(close(Quat.IDENTITY, posed["mPelvis"]!!.rotation))
        assertTrue(close(Quat.IDENTITY, posed["mChest"]!!.rotation))
        // No undo back out of a T-pose (Firestorm clears the queue).
        assertFalse(poser.session(subject).undo())
    }

    @Test
    fun clearJointAndClearJoints() {
        val poser = Poser()
        poser.setJointRotation(subject, "mPelvis", rotZ(10f))
        poser.setJointRotation(subject, "mChest", rotZ(20f))
        assertFalse(poser.clearJoint(subject, "mNeck"))
        assertTrue(poser.clearJoint(subject, "mPelvis"))
        assertEquals(setOf("mChest"), poser.session(subject).overrides.keys)
        poser.clearJoints(subject)
        assertTrue(poser.session(subject).overrides.isEmpty())
        poser.clearJoints(subject) // no-op, no crash
    }

    @Test
    fun scaleDeltaIsSavedButNotRendered() {
        val poser = Poser()
        poser.setJointScale(subject, "mChest", Vec3(1.5f, 1.5f, 1.5f))
        val posed = poser.posedPose(subject, emptyMap(), 0.0)
        // The pose map has no scale channel: the rendered pose is the rest pose.
        assertTrue(close(Quat.IDENTITY, posed["mChest"]?.rotation ?: Quat.IDENTITY))
        // ...but the record keeps the scale (round-trip fidelity).
        val record = poser.savePose(subject)
        @Suppress("UNCHECKED_CAST")
        val joints = record["joints"] as List<Map<String, Any?>>
        assertEquals(listOf(1.5, 1.5, 1.5), joints[0]["scale"])
    }

    @Test
    fun saveLoadRoundTripThroughLlsdXml() {
        val poser = Poser()
        poser.setJointRotation(subject, "mPelvis", rotZ(33f))
        poser.setJointPosition(subject, "mChest", Vec3(0.1f, 0.2f, 0.3f))
        poser.setJointRotation(subject, "mHandIndex1Left", rotZ(-15f), zeroBase = true)
        poser.captureMotionStates(subject, mapOf(Uuid(7L, 8L) to 10.0, Uuid(9L, 10L) to 12.5), 15.0)
        val xml = Llsd.toXml(poser.savePose(subject))
        val record = Llsd.parseXml(xml) as Map<String, Any?>
        val poser2 = Poser()
        val base = mapOf("mPelvis" to JointPose(rotZ(30f), null))
        assertTrue(poser2.loadPose(other, record, base))
        val posed = poser2.posedPose(other, base, 0.0)
        assertTrue(close(rotZ(63f), posed["mPelvis"]!!.rotation))
        assertTrue(close(Vec3(0.1f, 0.2f, 0.3f) + Poser.restPosition("mChest"), posed["mChest"]!!.position!!))
        assertTrue(close(rotZ(-15f), posed["mHandIndex1Left"]!!.rotation))
        val states = poser2.session(other).motionStates
        assertEquals(2, states.size)
        assertEquals(Uuid(7L, 8L), states[0].motionId)
        assertEquals(5.0, states[0].lastUpdateTime, 1e-9)
        assertEquals(2.5, states[1].lastUpdateTime, 1e-9)
        // The save is a delta-save: loading the same record twice applies
        // the same deltas, not double.
        val poser3 = Poser()
        assertTrue(poser3.loadPose(other, record, base))
        assertTrue(close(rotZ(63f), poser3.posedPose(other, base, 0.0)["mPelvis"]!!.rotation))
    }

    @Test
    fun loadRejectsBadRecordsAndSkipsUnknownJoints() {
        val poser = Poser()
        val base = emptyMap<String, JointPose>()
        assertFalse(poser.loadPose(subject, mapOf("format" to "other", "version" to 1, "joints" to emptyList<Any?>()), base))
        assertFalse(poser.loadPose(subject, mapOf("format" to "linkpoint-pose", "version" to 99, "joints" to emptyList<Any?>()), base))
        assertFalse(poser.loadPose(subject, mapOf("format" to "linkpoint-pose", "version" to 1, "joints" to listOf("nope")), base))
        assertFalse(
            poser.loadPose(
                subject,
                mapOf(
                    "format" to "linkpoint-pose", "version" to 1,
                    "joints" to listOf(mapOf("name" to "mPelvis", "rotation" to listOf(0.0, 0.0))),
                ),
                base,
            ),
        )
        assertFalse(poser.loadPose(subject, mapOf("format" to "linkpoint-pose", "version" to 1), base))
        // Nothing applied by any failed load.
        assertTrue(poser.sessionOrNull(subject) == null || poser.session(subject).overrides.isEmpty())
        // Unknown joint names are skipped, not failed. (The mPelvis
        // rotation is a real 10-degree delta: an identity delta is a
        // no-op and is not stored.)
        val ok = poser.loadPose(
            subject,
            mapOf(
                "format" to "linkpoint-pose", "version" to 1,
                "joints" to listOf(
                    mapOf("name" to "mPelvis", "rotation" to listOf(0.0, 0.0, 0.08715574, 0.9961947), "zero_base" to false),
                    mapOf("name" to "not-a-joint", "rotation" to listOf(0.0, 0.0, 0.0, 1.0), "zero_base" to false),
                ),
            ),
            base,
        )
        assertTrue(ok)
        assertEquals(setOf("mPelvis"), poser.session(subject).overrides.keys)
    }

    @Test
    fun legacyAbsoluteLoadComputesDeltasAgainstTheBase() {
        val poser = Poser()
        val base = mapOf("mPelvis" to JointPose(rotZ(30f), null))
        // No version: pre-format-version-4 legacy, read as absolutes.
        val record = mapOf<String, Any?>(
            "format" to "linkpoint-pose",
            "joints" to listOf(
                mapOf("name" to "mPelvis", "rotation" to listOf(0.0, 0.0, 0.5, 0.8660254), "zero_base" to false),
            ),
        )
        assertTrue(poser.loadPose(subject, record, base))
        val posed = poser.posedPose(subject, base, 0.0)
        // Absolute 60 degrees about Z, whatever the base was.
        assertTrue(close(rotZ(60f), posed["mPelvis"]!!.rotation, 1e-4f))
    }

    @Test
    fun fingerBonesPose() {
        val poser = Poser()
        // All 30 finger bones are in the table (survey gate).
        val fingers = AvatarSkeleton.BONE_TABLE.map { it.name }.filter { it.startsWith("mHand") }
        assertEquals(30, fingers.size)
        assertTrue(poser.setJointRotation(subject, "mHandIndex1Left", rotZ(45f)))
        assertTrue(poser.setJointRotation(subject, "mHandPinky3Right", rotZ(-20f)))
        val posed = poser.posedPose(subject, emptyMap(), 0.0)
        assertTrue(close(rotZ(45f), posed["mHandIndex1Left"]!!.rotation))
        assertTrue(close(rotZ(-20f), posed["mHandPinky3Right"]!!.rotation))
    }

    @Test
    fun stopPosingDropsTheSession() {
        val poser = Poser()
        poser.session(subject)
        assertTrue(poser.subjects().contains(subject))
        poser.remove(subject)
        assertFalse(poser.subjects().contains(subject))
        poser.session(subject)
        poser.clear()
        assertTrue(poser.subjects().isEmpty())
    }

    @Test
    fun quatInverseRoundTrips() {
        val q = rotZ(37f)
        assertTrue(close(Quat.IDENTITY, q * q.inversed()))
        assertTrue(close(Quat.IDENTITY, q.inversed() * q))
        assertEquals(Quat.IDENTITY, Quat(0f, 0f, 0f, 0f).inversed())
        // Conjugating identity gives (-0, -0, -0, 1): numerically identity
        // (Float -0.0 != 0.0 under data-class equals, so compare loosely).
        assertTrue(close(Quat.IDENTITY, Quat(0f, 0f, 0f, 1f).conjugated()))
    }
}

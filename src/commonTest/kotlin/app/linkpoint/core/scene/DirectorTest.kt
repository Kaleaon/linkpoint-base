package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * U-66 Director model + sampler + pace + persistence + orbit + roll
 * tests (pure, commonTest): track validation, pace edits (total
 * stretch, even speed, keyframe-time clamp, segment-duration tail),
 * the Catmull-Rom sampler on the timeline's own spacing, the
 * recorder frame clock, the `linkpoint-director` v1 round-trip, the
 * orbit controller, and roll round-tripping through lookAt.
 */
class DirectorTest {
    private fun assertVecEquals(expected: Vec3, actual: Vec3, eps: Float = 1e-3f) {
        assertTrue(abs(expected.x - actual.x) <= eps, "x: expected $expected, got $actual")
        assertTrue(abs(expected.y - actual.y) <= eps, "y: expected $expected, got $actual")
        assertTrue(abs(expected.z - actual.z) <= eps, "z: expected $expected, got $actual")
    }

    private fun assertQuatEquals(expected: Quat, actual: Quat, eps: Float = 1e-4f) {
        assertTrue(abs(expected.x - actual.x) <= eps, "x: expected $expected, got $actual")
        assertTrue(abs(expected.y - actual.y) <= eps, "y: expected $expected, got $actual")
        assertTrue(abs(expected.z - actual.z) <= eps, "z: expected $expected, got $actual")
        assertTrue(abs(expected.w - actual.w) <= eps, "w: expected $expected, got $actual")
    }

    /** Keyframes at (0,0,0) → (0,10,0) → (10,10,0) → (10,0,0), facing +X, 3 s apart. */
    private fun kf(
        time: Double,
        x: Float,
        y: Float,
        duration: Double = 3.0,
        stop: Boolean = false,
        lock: DirectorLockTarget? = null,
        fov: Float = CameraPreset.DEFAULT_FOV_RADIANS,
    ): DirectorKeyframe {
        val pos = Vec3(x, y, 0f)
        return DirectorKeyframe(
            timeSeconds = time,
            position = pos,
            rotation = CameraState.lookAt(pos, pos + Vec3(1f, 0f, 0f)),
            fovRadians = fov,
            durationSeconds = duration,
            stop = stop,
            lock = lock,
        )
    }

    private fun track(
        curve: DirectorCurve = DirectorCurve.CATMULL_ROM,
        stopAt1: Boolean = false,
        lastDuration: Double = 0.0,
    ) = DirectorTrack(
        name = "Test",
        keyframes = listOf(
            kf(0.0, 0f, 0f),
            kf(3.0, 0f, 10f, stop = stopAt1),
            kf(6.0, 10f, 10f),
            kf(9.0, 10f, 0f, duration = lastDuration),
        ),
        curve = curve,
    )

    private val avatarId = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val objectId = Uuid.fromString("22222222-3333-4444-5555-666666666666")

    // ---- Validation ----

    @Test fun validTrackPassesValidation() {
        val t = track()
        assertTrue(t.isValid())
        assertEquals(emptyList(), t.validate())
        assertEquals(3, t.segmentCount())
    }

    @Test fun firstKeyframeMustStayAtZero() {
        val t = track().copy(keyframes = listOf(kf(1.0, 0f, 0f), kf(3.0, 0f, 10f)))
        assertFalse(t.isValid())
        assertTrue(t.validate().any { it.contains("first") })
    }

    @Test fun timesMustStrictlyAscend() {
        val t = track().copy(keyframes = listOf(kf(0.0, 0f, 0f), kf(3.0, 0f, 10f), kf(3.0, 10f, 10f)))
        assertFalse(t.isValid())
    }

    @Test fun nonLastDurationMustBePositive() {
        val t = track().copy(keyframes = listOf(kf(0.0, 0f, 0f, duration = 0.0), kf(3.0, 0f, 10f)))
        assertFalse(t.isValid())
    }

    @Test fun fovRangeEnforced() {
        assertFalse(track().copy(keyframes = listOf(kf(0.0, 0f, 0f, fov = 0.1f))).isValid())
        assertFalse(track().copy(keyframes = listOf(kf(0.0, 0f, 0f, fov = 3.0f))).isValid())
        assertTrue(track().copy(keyframes = listOf(kf(0.0, 0f, 0f, fov = 0.6f))).isValid())
    }

    @Test fun quaternionMustBeUnit() {
        val bad = kf(0.0, 0f, 0f).copy(rotation = Quat(1f, 1f, 1f, 1f))
        assertFalse(track().copy(keyframes = listOf(bad, kf(3.0, 0f, 10f))).isValid())
    }

    @Test fun lockMustBeWellFormed() {
        val bad = DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, avatarId, null)
        val t = track().copy(keyframes = listOf(kf(0.0, 0f, 0f, lock = bad), kf(3.0, 0f, 10f)))
        assertFalse(t.isValid())
    }

    @Test fun blankNameRejected() {
        assertFalse(track().copy(name = "  ").isValid())
    }

    // ---- Pace ----

    @Test fun totalDurationSumsTraversalOnly() {
        assertEquals(9.0, track(lastDuration = 5.0).totalDuration())
        assertEquals(9.0, track().totalDuration())
    }

    @Test fun stopSegmentIsTheFollowingSegment() {
        val t = track(stopAt1 = true)
        assertTrue(t.isStopSegment(1))
        assertFalse(t.isStopSegment(0))
        assertFalse(t.isStopSegment(2))
        assertEquals(9.0, t.totalDuration())
    }

    @Test fun withTotalDurationStretches() {
        val t = track().withTotalDuration(18.0)
        assertEquals(listOf(0.0, 6.0, 12.0, 18.0), t.keyframes.map { it.timeSeconds })
        assertEquals(18.0, t.totalDuration())
        assertEquals(listOf(6.0, 6.0, 6.0), t.keyframes.dropLast(1).map { it.durationSeconds })
    }

    @Test fun withEvenSpeedNormalisesByLength() {
        // Genuinely different segment lengths: 30 m, ~22.36 m, 10 m.
        val uneven = DirectorTrack(
            name = "Uneven",
            keyframes = listOf(kf(0.0, 0f, 0f), kf(3.0, 0f, 30f), kf(6.0, 10f, 10f), kf(9.0, 10f, 0f, duration = 0.0)),
        )
        val t = uneven.withEvenSpeed(true)
        assertEquals(9.0, t.totalDuration(), 1e-9)
        val speeds = (0 until 3).map { t.meanSpeed(it) }
        assertTrue(abs(speeds[0] - speeds[1]) < 1e-6, "speeds: $speeds")
        assertTrue(abs(speeds[1] - speeds[2]) < 1e-6, "speeds: $speeds")
        assertTrue(t.keyframes[0].durationSeconds > t.keyframes[2].durationSeconds)
    }

    @Test fun withKeyframeTimeClampsBetweenNeighboursAndLeavesTheTail() {
        val t = track().withKeyframeTime(1, 5.0)
        assertEquals(listOf(0.0, 5.0, 6.0, 9.0), t.keyframes.map { it.timeSeconds })
        assertEquals(5.0, t.keyframes[0].durationSeconds, 1e-9)
        assertEquals(1.0, t.keyframes[1].durationSeconds, 1e-9)
        val clamped = track().withKeyframeTime(1, 100.0)
        assertTrue(clamped.keyframes[1].timeSeconds < 6.0)
        assertTrue(clamped.keyframes[1].timeSeconds > 0.0)
        assertEquals(6.0, clamped.keyframes[2].timeSeconds)
        assertEquals(9.0, clamped.keyframes[3].timeSeconds)
        // The first keyframe never moves.
        assertEquals(0.0, track().withKeyframeTime(0, 2.0).keyframes[0].timeSeconds)
    }

    @Test fun withSegmentDurationMovesTheTail() {
        val t = track().withSegmentDuration(0, 5.0)
        assertEquals(listOf(0.0, 5.0, 8.0, 11.0), t.keyframes.map { it.timeSeconds })
        assertEquals(11.0, t.totalDuration())
    }

    @Test fun addKeyframeKeepsTimeOrder() {
        val extra = kf(4.5, 5f, 10f)
        val t = track().addKeyframe(extra)
        assertEquals(listOf(0.0, 3.0, 4.5, 6.0, 9.0), t.keyframes.map { it.timeSeconds })
        assertTrue(t.isValid())
    }

    @Test fun deletingFirstReZerosTimes() {
        val t = track().withoutKeyframe(track().keyframes[0].id)
        assertEquals(0.0, t.keyframes[0].timeSeconds)
        assertTrue(t.isValid())
    }

    // ---- Sampler ----

    @Test fun catmullRomCanonicalVector() {
        // The verified vector: P0(0,0,0) P1(0,10,0) P2(10,10,0) P3(10,0,0) at u=0.5 → (5, 11.25, 0).
        val v = DirectorSampler.catmullRom(Vec3(0f, 0f, 0f), Vec3(0f, 10f, 0f), Vec3(10f, 10f, 0f), Vec3(10f, 0f, 0f), 0.5f)
        assertVecEquals(Vec3(5f, 11.25f, 0f), v)
    }

    @Test fun samplerCatmullRomMidpoint() {
        val frame = DirectorSampler.sampleAt(track(), 4.5)!!
        assertVecEquals(Vec3(5f, 11.25f, 0f), frame.position)
    }

    @Test fun samplerStraightMidpoint() {
        val frame = DirectorSampler.sampleAt(track(curve = DirectorCurve.STRAIGHT), 4.5)!!
        assertVecEquals(Vec3(5f, 10f, 0f), frame.position)
    }

    @Test fun samplerClampsToEnds() {
        assertVecEquals(Vec3(0f, 0f, 0f), DirectorSampler.sampleAt(track(), -1.0)!!.position)
        assertVecEquals(Vec3(10f, 0f, 0f), DirectorSampler.sampleAt(track(), 99.0)!!.position)
    }

    @Test fun samplerFovLerps() {
        val t = track().copy(keyframes = listOf(kf(0.0, 0f, 0f, fov = 1.0f), kf(3.0, 0f, 10f, fov = 1.5f)))
        assertEquals(1.25f, DirectorSampler.sampleAt(t, 1.5)!!.fovRadians, 1e-5f)
    }

    @Test fun freeFrameFocusDefaultsTenMetresAhead() {
        val frame = DirectorSampler.sampleAt(track(), 0.0)!!
        assertVecEquals(Vec3(10f, 0f, 0f), frame.focus)
        // The focus POSITION is 10 m ahead; the distance field stays
        // null (no lens distance set — the shell resolves its default).
        assertNull(frame.focusDistance)
        assertEquals(CameraMode.Flycam, frame.cameraState.mode)
    }

    @Test fun lensFocusDistanceOverridesDefault() {
        val t = track().copy(lens = DirectorLens(focusDistance = 5f))
        assertVecEquals(Vec3(5f, 0f, 0f), DirectorSampler.sampleAt(t, 0.0)!!.focus)
    }

    @Test fun lockedFrameFocusIsTheTarget() {
        val target = DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, avatarId, DirectorJoint.HEAD)
        val t = track().copy(keyframes = listOf(kf(0.0, 0f, 0f, lock = target), kf(3.0, 0f, 10f)))
        val frame = DirectorSampler.sampleAt(t, 1.5) { if (it == target) Vec3(100f, 100f, 100f) else null }!!
        assertVecEquals(Vec3(100f, 100f, 100f), frame.focus)
        assertEquals(target, frame.lock)
    }

    @Test fun lockedFrameFallsBackFreeWhenTargetIsGone() {
        val target = DirectorLockTarget(DirectorLockTarget.Kind.OBJECT, objectId)
        val t = track().copy(keyframes = listOf(kf(0.0, 0f, 0f, lock = target), kf(3.0, 0f, 10f)))
        val frame = DirectorSampler.sampleAt(t, 1.5) { null }!!
        // Two-keyframe track: the frame at 1.5 s is the segment midpoint
        // (0, 5, 0), facing +X, so the free focus is (10, 5, 0).
        assertVecEquals(Vec3(10f, 5f, 0f), frame.focus)
    }

    // ---- Frame clock ----

    @Test fun frameClockRepeatsLateFrames() {
        assertEquals(0L, DirectorFrameClock.frameIndexAt(0L, 30))
        assertEquals(0L, DirectorFrameClock.frameIndexAt(33L, 30))
        assertEquals(1L, DirectorFrameClock.frameIndexAt(34L, 30))
        assertEquals(3L, DirectorFrameClock.frameIndexAt(100L, 30))
        assertEquals(30L, DirectorFrameClock.frameIndexAt(1000L, 30))
        assertEquals(33L, DirectorFrameClock.presentationTimeMs(1L, 30))
    }

    // ---- Persistence ----

    @Test fun persistenceRoundTrip() {
        val target = DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, avatarId, DirectorJoint.HEAD)
        val original = track(stopAt1 = true).copy(
            lens = DirectorLens(aperture = 2.8f, focusMode = DirectorFocusMode.DISTANCE, focusDistance = 7.5f),
            isolation = DirectorIsolation(DirectorIsolationMode.CHOSEN, listOf(objectId), DirectorBackground.FLAT, "#FF0000"),
            format = DirectorFormat.TWO_THREE_NINE,
            smoothStartEnd = true,
        ).copy(keyframes = listOf(kf(0.0, 0f, 0f, lock = target), kf(3.0, 0f, 10f), kf(6.0, 10f, 10f), kf(9.0, 10f, 0f)))
        val loaded = DirectorPersistence.loadTrack(DirectorPersistence.saveTrack(original))
        assertNotNull(loaded)
        assertEquals(original.name, loaded.name)
        assertEquals(original.curve, loaded.curve)
        assertEquals(original.format, loaded.format)
        assertEquals(original.smoothStartEnd, loaded.smoothStartEnd)
        assertEquals(original.lens, loaded.lens)
        assertEquals(original.isolation, loaded.isolation)
        assertEquals(original.keyframes.size, loaded.keyframes.size)
        for ((a, b) in original.keyframes.zip(loaded.keyframes)) {
            assertEquals(a.timeSeconds, b.timeSeconds, 1e-9)
            assertVecEquals(a.position, b.position, 1e-5f)
            assertQuatEquals(a.rotation, b.rotation, 1e-5f)
            assertEquals(a.fovRadians, b.fovRadians, 1e-5f)
            assertEquals(a.durationSeconds, b.durationSeconds, 1e-9)
            assertEquals(a.stop, b.stop)
            assertEquals(a.lock, b.lock)
        }
        assertTrue(loaded.isValid())
    }

    @Test fun persistenceRejectsWrongFormat() {
        val record = DirectorPersistence.saveTrack(track()).toMutableMap()
        record["format"] = "linkpoint-pose"
        assertNull(DirectorPersistence.loadTrack(record))
    }

    @Test fun persistenceRejectsWrongVersion() {
        val record = DirectorPersistence.saveTrack(track()).toMutableMap()
        record["version"] = 2
        assertNull(DirectorPersistence.loadTrack(record))
    }

    @Test fun persistenceRejectsMalformedKeyframe() {
        val record = DirectorPersistence.saveTrack(track()).toMutableMap()
        record["keyframes"] = listOf(mapOf("time" to 0.0))
        assertNull(DirectorPersistence.loadTrack(record))
    }

    @Test fun persistenceRejectsUnknownCurve() {
        val record = DirectorPersistence.saveTrack(track()).toMutableMap()
        record["curve"] = "bezier"
        assertNull(DirectorPersistence.loadTrack(record))
    }

    @Test fun persistenceRejectsInvalidTrack() {
        val record = DirectorPersistence.saveTrack(track()).toMutableMap()
        record["keyframes"] = listOf(
            mapOf<String, Any?>("time" to 1.0, "position" to listOf(0.0, 0.0, 0.0),
                "rotation" to listOf(0.0, 0.0, 0.0, 1.0), "fov" to 1.0, "duration" to 3.0, "stop" to false),
        )
        assertNull(DirectorPersistence.loadTrack(record))
    }

    // ---- Roll ----

    @Test fun rollRoundTripsThroughLookAt() {
        val eye = Vec3(0f, 0f, 0f)
        val target = Vec3(1f, 0f, 0f)
        val roll = (PI / 4).toFloat()
        val q = CameraState.lookAt(eye, target, roll)
        assertEquals(roll, rollOf(q), 1e-5f)
    }

    @Test fun rollZeroReproducesPlainLookAt() {
        val eye = Vec3(0f, 0f, 0f)
        val target = Vec3(1f, 2f, 3f)
        assertQuatEquals(CameraState.lookAt(eye, target), CameraState.lookAt(eye, target, 0f))
    }

    @Test fun withRollComposesAndRollRadiansReadsIt() {
        val state = CameraState(
            position = Vec3(0f, 0f, 0f),
            rotation = CameraState.lookAt(Vec3(0f, 0f, 0f), Vec3(1f, 0f, 0f)),
            focus = Vec3(1f, 0f, 0f),
            fovRadians = CameraPreset.DEFAULT_FOV_RADIANS,
            mode = CameraMode.ThirdPerson,
        )
        val rolled = state.withRoll((PI / 3).toFloat())
        assertEquals((PI / 3).toFloat(), rolled.rollRadians(), 1e-5f)
        assertEquals(0f, state.rollRadians(), 1e-5f)
        // Roll never changes the forward direction.
        assertVecEquals(Vec3(1f, 0f, 0f), rolled.rotation.rotate(Vec3(1f, 0f, 0f)))
    }

    @Test fun keyframeCaptureSharesTheCmdLineSpec() {
        val state = CameraState(
            position = Vec3(1f, 2f, 3f),
            rotation = CameraState.lookAt(Vec3(1f, 2f, 3f), Vec3(4f, 5f, 6f)),
            focus = Vec3(4f, 5f, 6f),
            fovRadians = CameraPreset.DEFAULT_FOV_RADIANS,
            mode = CameraMode.Flycam,
        ).withRoll(0.25f)
        val kf = DirectorKeyframe.fromCameraState(state, 6.0, 3.0)
        assertVecEquals(Vec3(1f, 2f, 3f), kf.position)
        assertEquals(0.25f, rollOf(kf.rotation), 1e-5f)
        // toCameraSpec is the same `pos|focus|roll` string CmdLine parses.
        val spec = app.linkpoint.core.cmdline.CmdLine.parseCameraSpec(kf.toCameraSpec(10f))
        assertNotNull(spec)
        assertEquals(Triple(1f, 2f, 3f), spec.position)
        assertEquals(0.25f, spec.roll, 1e-5f)
    }

    // ---- Orbit ----

    @Test fun orbitFromCameraStateRoundTrips() {
        val state = CameraPreset.REAR.resolve(Vec3(128f, 128f, 30f), Quat.IDENTITY)
        val orbit = OrbitController(OrbitController.fromCameraState(state))
        assertVecEquals(state.position, orbit.cameraState().position, 1e-3f)
        assertVecEquals(state.focus, orbit.cameraState().focus, 1e-3f)
        assertEquals(CameraMode.Orbit, orbit.cameraState().mode)
    }

    @Test fun orbitDollyChangesDistance() {
        val state = CameraPreset.REAR.resolve(Vec3(128f, 128f, 30f), Quat.IDENTITY)
        val orbit = OrbitController(OrbitController.fromCameraState(state))
        val before = orbit.state.distanceMeters
        orbit.dolly(2f)
        assertEquals(before + 2f, orbit.state.distanceMeters, 1e-5f)
        orbit.dolly(-100f)
        assertEquals(OrbitController.MIN_DISTANCE_METRES, orbit.state.distanceMeters, 1e-5f)
    }

    @Test fun orbitElevationClamps() {
        val orbit = OrbitController(OrbitState(Vec3(128f, 128f, 30f), 0f, 0f, 5f))
        orbit.orbit(0f, 10f)
        assertEquals(OrbitController.MAX_ELEVATION_RADIANS, orbit.state.elevationRadians, 1e-5f)
    }

    // ---- Lock targets ----

    @Test fun lockTargetWellFormedRules() {
        assertFalse(DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, avatarId, null).isWellFormed())
        assertTrue(DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, avatarId, DirectorJoint.HEAD).isWellFormed())
        assertTrue(DirectorLockTarget(DirectorLockTarget.Kind.OBJECT, objectId, null).isWellFormed())
        // Objects have no joints — an object lock carrying one is malformed.
        assertFalse(DirectorLockTarget(DirectorLockTarget.Kind.OBJECT, objectId, DirectorJoint.HEAD).isWellFormed())
    }

    @Test fun headJointOffsetIsAboveTheRoot() {
        val offset = DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, avatarId, DirectorJoint.HEAD).jointWorldOffset()
        assertTrue(offset.length() > 0.1f, "head offset: $offset")
        assertTrue(offset.z > 0.1f, "head offset: $offset")
    }
}

package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.macro.AllowAllMacroEnforcement
import app.linkpoint.core.macro.EnforcementDecision
import app.linkpoint.core.macro.MacroEnforcement
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * U-66 Director playback machine tests (pure, commonTest, fake clock):
 * delay → playing → stop-hold → end-hold → idle, loop restart with
 * delay, scrub (idle + playing), the RLVa gate at start and per tick,
 * the live lock, teleport end, and the recorder frame index.
 */
class DirectorPlaybackTest {
    private val avatarId = Uuid.fromString("11111111-2222-3333-4444-555555555555")

    private fun kf(time: Double, x: Float, y: Float, duration: Double = 3.0, stop: Boolean = false, lock: DirectorLockTarget? = null): DirectorKeyframe {
        val pos = Vec3(x, y, 0f)
        return DirectorKeyframe(
            timeSeconds = time,
            position = pos,
            rotation = CameraState.lookAt(pos, pos + Vec3(1f, 0f, 0f)),
            fovRadians = CameraPreset.DEFAULT_FOV_RADIANS,
            durationSeconds = duration,
            stop = stop,
            lock = lock,
        )
    }

    /** (0,0,0) → (0,10,0) [stop] → (10,10,0) → (10,0,0); 9 s total. */
    private fun track() = DirectorTrack(
        name = "Test",
        keyframes = listOf(
            kf(0.0, 0f, 0f),
            kf(3.0, 0f, 10f, stop = true),
            kf(6.0, 10f, 10f),
            kf(9.0, 10f, 0f, duration = 0.0),
        ),
    )

    private val startView = CameraState(
        position = Vec3(128f, 128f, 30f),
        rotation = Quat.IDENTITY,
        focus = Vec3(129f, 128f, 31f),
        fovRadians = CameraPreset.DEFAULT_FOV_RADIANS,
        mode = CameraMode.ThirdPerson,
    )

    private fun machine(
        clock: FakeDirectorClock,
        enforcement: MacroEnforcement = AllowAllMacroEnforcement,
        resolver: DirectorLockResolver = object : DirectorLockResolver {
            override fun resolveTarget(target: DirectorLockTarget): Vec3? = null
        },
    ) = DirectorPlaybackMachine(clock, { enforcement }, resolver)

    private fun assertVecEquals(expected: Vec3, actual: Vec3, eps: Float = 1e-3f) {
        assertTrue(abs(expected.x - actual.x) <= eps, "x: expected $expected, got $actual")
        assertTrue(abs(expected.y - actual.y) <= eps, "y: expected $expected, got $actual")
        assertTrue(abs(expected.z - actual.z) <= eps, "z: expected $expected, got $actual")
    }

    @Test fun delayHoldsFirstViewThenPlays() {
        val clock = FakeDirectorClock(1000L)
        val m = machine(clock)
        m.setTrack(track())
        assertTrue(m.play(startView, startDelayMs = 2000L))
        assertEquals(DirectorPlaybackState.DELAY, m.state)
        // Still in the delay at +1 s: the first view is held.
        clock.advance(1000L)
        assertVecEquals(Vec3(0f, 0f, 0f), m.tick(startView)!!.position)
        assertEquals(DirectorPlaybackState.DELAY, m.state)
        // At the delay's end the playhead starts at 0.
        clock.advance(1000L)
        val first = m.tick(startView)!!
        assertEquals(DirectorPlaybackState.PLAYING, m.state)
        assertVecEquals(Vec3(0f, 0f, 0f), first.position)
        // +1.5 s into the track: segment 0, halfway.
        clock.advance(1500L)
        val mid = m.tick(first)!!
        assertEquals(1.5, m.trackTimeSeconds, 1e-9)
        assertTrue(mid.position.y > 4f && mid.position.y < 6f, "mid: ${mid.position}")
    }

    @Test fun stopHoldThenResumeThenEndHold() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        m.setTrack(track())
        assertTrue(m.play(startView, startDelayMs = 0L))
        var view = m.tick(startView)!!
        // Advance to the stop keyframe at 3 s: the hold engages.
        clock.advance(3000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.STOP_HOLD, m.state)
        assertEquals(3.0, m.trackTimeSeconds, 1e-9)
        // Ticks during the hold stay put.
        clock.advance(5000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.STOP_HOLD, m.state)
        assertEquals(3.0, m.trackTimeSeconds, 1e-9)
        // Resume: the next segment plays.
        assertTrue(m.resume())
        clock.advance(1000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.PLAYING, m.state)
        assertEquals(4.0, m.trackTimeSeconds, 1e-9)
        // To the end: the last view holds 1 s, then the camera returns.
        clock.advance(5000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.END_HOLD, m.state)
        assertEquals(9.0, m.trackTimeSeconds, 1e-9)
        clock.advance(500L)
        m.tick(view)
        assertEquals(DirectorPlaybackState.END_HOLD, m.state)
        clock.advance(500L)
        val ret = m.tick(view)
        assertEquals(DirectorPlaybackState.IDLE, m.state)
        assertNotNull(ret)
        assertVecEquals(startView.position, ret.position)
        assertFalse(m.isActive)
    }

    @Test fun loopRestartsWithDelayPerLoop() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        // No stop keyframe here — the track must run to the end to loop.
        val noStop = track().copy(keyframes = track().keyframes.map { it.copy(stop = false) })
        m.setTrack(noStop)
        // Default 2 s start delay; the loop restarts with the same delay.
        assertTrue(m.play(startView, loop = true))
        var view = m.tick(startView)!!
        assertEquals(DirectorPlaybackState.DELAY, m.state)
        clock.advance(2000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.PLAYING, m.state)
        clock.advance(9000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.END_HOLD, m.state)
        clock.advance(1000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.DELAY, m.state)
        // The second loop's delay holds the first view again.
        clock.advance(1000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.DELAY, m.state)
        assertVecEquals(Vec3(0f, 0f, 0f), view.position)
        clock.advance(1000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.PLAYING, m.state)
        assertEquals(0.0, m.trackTimeSeconds, 1e-9)
    }

    @Test fun escapeReturnsToPrePlayView() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        m.setTrack(track())
        assertTrue(m.play(startView, startDelayMs = 0L))
        var view = m.tick(startView)!!
        clock.advance(2000L)
        view = m.tick(view)!!
        assertEquals(DirectorPlaybackState.PLAYING, m.state)
        val ret = m.stop()
        assertNotNull(ret)
        assertVecEquals(startView.position, ret.position)
        assertEquals(DirectorPlaybackState.IDLE, m.state)
    }

    @Test fun teleportEndsPlaybackAndReturnsView() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        m.setTrack(track())
        assertTrue(m.play(startView, startDelayMs = 0L))
        var view = m.tick(startView)!!
        clock.advance(2000L)
        view = m.tick(view)!!
        val ret = m.endForTeleport()
        assertNotNull(ret)
        assertVecEquals(startView.position, ret.position)
        assertEquals(DirectorPlaybackState.IDLE, m.state)
    }

    @Test fun scrubIdlePublishesTheSampledView() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        m.setTrack(track())
        val frame = m.scrubTo(4.5, startView)
        assertNotNull(frame)
        assertVecEquals(Vec3(5f, 11.25f, 0f), frame.position)
        assertEquals(DirectorPlaybackState.IDLE, m.state)
        assertEquals(4.5, m.trackTimeSeconds, 1e-9)
    }

    @Test fun scrubWhilePlayingReAnchors() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        m.setTrack(track())
        assertTrue(m.play(startView, startDelayMs = 0L))
        var view = m.tick(startView)!!
        clock.advance(1000L)
        view = m.tick(view)!!
        val scrubbed = m.scrubTo(6.0, view)
        assertNotNull(scrubbed)
        assertVecEquals(Vec3(10f, 10f, 0f), scrubbed.position)
        assertEquals(DirectorPlaybackState.PLAYING, m.state)
        clock.advance(1000L)
        view = m.tick(scrubbed)!!
        assertEquals(7.0, m.trackTimeSeconds, 1e-9)
    }

    @Test fun scrubClampsToTheTrack() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        m.setTrack(track())
        assertNotNull(m.scrubTo(99.0, startView))
        assertEquals(9.0, m.trackTimeSeconds, 1e-9)
        assertNotNull(m.scrubTo(-5.0, startView))
        assertEquals(0.0, m.trackTimeSeconds, 1e-9)
    }

    @Test fun playRequiresAValidTrack() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        assertFalse(m.play(startView))
        m.setTrack(track().copy(name = ""))
        assertFalse(m.play(startView))
        m.setTrack(DirectorTrack(name = "Empty", keyframes = emptyList()))
        assertFalse(m.play(startView))
    }

    @Test fun gateDenialAtStartBlocksPlayback() {
        val clock = FakeDirectorClock(0L)
        val denying = object : MacroEnforcement {
            override fun check(action: String): EnforcementDecision =
                EnforcementDecision.Deny("RLVa restricts the camera")
        }
        val m = machine(clock, denying)
        m.setTrack(track())
        assertFalse(m.play(startView))
        assertEquals("RLVa restricts the camera", m.lastDenial)
        assertEquals(DirectorPlaybackState.IDLE, m.state)
    }

    @Test fun gateDenialPerTickEndsPlayback() {
        val clock = FakeDirectorClock(0L)
        var ticks = 0
        val flaky = object : MacroEnforcement {
            override fun check(action: String): EnforcementDecision {
                ticks++
                return if (ticks > 2) EnforcementDecision.Deny("RLVa took the camera") else EnforcementDecision.Allow
            }
        }
        val m = machine(clock, flaky)
        m.setTrack(track())
        assertTrue(m.play(startView, startDelayMs = 0L))
        var view = m.tick(startView)!!
        assertEquals(DirectorPlaybackState.PLAYING, m.state)
        clock.advance(1000L)
        val ret = m.tick(view)
        assertNotNull(ret)
        assertEquals(DirectorPlaybackState.IDLE, m.state)
        assertVecEquals(startView.position, ret.position)
        assertEquals("RLVa took the camera", m.lastDenial)
    }

    @Test fun liveLockSteersTheIdleCamera() {
        val clock = FakeDirectorClock(0L)
        val target = DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, avatarId, DirectorJoint.HEAD)
        val resolver = object : DirectorLockResolver {
            override fun resolveTarget(t: DirectorLockTarget): Vec3? = Vec3(200f, 200f, 40f)
        }
        val m = machine(clock, resolver = resolver)
        assertTrue(m.setLiveLock(target))
        // The first ticks blend the rotation toward the target; the
        // camera position stays where the user put it.
        var view = startView
        repeat(60) {
            clock.advance(16L)
            view = m.tick(view) ?: view
        }
        assertEquals(DirectorPlaybackState.IDLE, m.state)
        assertVecEquals(startView.position, view.position)
        // After a second of blending the forward is ~at the target.
        val forward = view.rotation.rotate(Vec3(1f, 0f, 0f))
        val toTarget = (Vec3(200f, 200f, 40f) - view.position).normalized()
        assertTrue(forward.dot(toTarget) > 0.99f, "forward $forward vs $toTarget")
        // Clearing the lock stops the steering.
        assertTrue(m.setLiveLock(null))
        assertNull(m.liveLock())
    }

    @Test fun liveLockDenialLeavesThePreviousLock() {
        val clock = FakeDirectorClock(0L)
        val target = DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, avatarId, DirectorJoint.HEAD)
        val denying = object : MacroEnforcement {
            override fun check(action: String): EnforcementDecision =
                if (action == "director-lock") EnforcementDecision.Deny("no locks") else EnforcementDecision.Allow
        }
        val m = machine(clock, denying)
        assertFalse(m.setLiveLock(target))
        assertNull(m.liveLock())
    }

    @Test fun frameIndexIsNegativeOneWhenIdle() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        assertEquals(-1L, m.frameIndexAt(0L, 30))
        m.setTrack(track())
        assertTrue(m.play(startView, startDelayMs = 0L))
        assertEquals(0L, m.frameIndexAt(0L, 30))
        assertEquals(30L, m.frameIndexAt(1000L, 30))
    }

    @Test fun resetClearsEverything() {
        val clock = FakeDirectorClock(0L)
        val m = machine(clock)
        m.setTrack(track())
        assertTrue(m.play(startView, startDelayMs = 0L))
        m.reset()
        assertEquals(DirectorPlaybackState.IDLE, m.state)
        assertNull(m.track)
        assertNull(m.liveLock())
        assertEquals(0.0, m.trackTimeSeconds, 1e-9)
    }
}

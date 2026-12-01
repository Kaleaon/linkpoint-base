package app.linkpoint.core.scene

import app.linkpoint.core.macro.EnforcementDecision
import app.linkpoint.core.macro.MacroEnforcement
import kotlin.math.exp

/** Playback states (spec §9): idle → delay → playing → hold → idle, plus the stop-keyframe hold. */
enum class DirectorPlaybackState {
    /** Nothing playing. */
    IDLE,
    /** Holding the first view for the start delay (default 2 s). */
    DELAY,
    /** Playing the track. */
    PLAYING,
    /** Holding on a stop keyframe until the user resumes. */
    STOP_HOLD,
    /** The last view, held 1 s after the track ends. */
    END_HOLD,
}

/**
 * Resolves lock targets to world positions (the session implements
 * this against the scene: avatar joints via the skeleton rest chain +
 * body yaw, objects via the scene store). A target that no longer
 * exists resolves to null — the segment plays FREE, never aborts
 * (spec §6.3).
 */
interface DirectorLockResolver {
    /** The target's current position (global), or null when it is gone. */
    fun resolveTarget(target: DirectorLockTarget): Vec3?

    /**
     * True when the target is dancing — the lock snaps per step rather
     * than lagging (survey (3)). False at v1: no dance-state signal
     * exists in core yet (follow-up, recorded in DESIGN.md).
     */
    fun isDancing(target: DirectorLockTarget): Boolean = false
}

/**
 * The Director playback machine (§14 U-66 (13)): idle → 2 s delay
 * holding the first view → playing → last view held 1 s → idle.
 * Escape/stop ends it; Loop restarts (delay included on each loop);
 * a stop keyframe holds until resume; teleport / region crossing ends
 * it (the session calls [endForTeleport]); the RLVa gate is checked at
 * start, on every scrub / Go-to / lock, AND on every tick (D66.8) — a
 * restriction appearing mid-play ends playback with return to the
 * pre-play view.
 *
 * The machine is time-driven on [DirectorClock] (the clock U-72's
 * recorder reuses): the session ticks it on a timer and publishes the
 * returned camera state through `updateCameraState` — the machine
 * keeps no second camera state (F368.3). The machine owns no
 * coroutines and no rendering; the recorder seam is [frameIndexAt].
 */
class DirectorPlaybackMachine(
    private val clock: DirectorClock,
    /** The enforcement gate, read live (U-42 plugs the real gate here later; allow-all until then). */
    private val enforcement: () -> MacroEnforcement,
    private val lockResolver: DirectorLockResolver,
) {
    /** The track being played (a snapshot at play start; edits publish a new track). */
    var track: DirectorTrack? = null
        private set

    val state: DirectorPlaybackState get() = _state
    private var _state: DirectorPlaybackState = DirectorPlaybackState.IDLE

    /** The playhead in track seconds. */
    var trackTimeSeconds: Double = 0.0
        private set

    /** Why the last playback ended (gate denial reason, or null). */
    var lastDenial: String? = null
        private set

    /** True while the machine is driving the camera (any state but IDLE). */
    val isActive: Boolean get() = _state != DirectorPlaybackState.IDLE

    /** Wall time the current play started (the frame clock's origin). */
    private var playStartedAtMs: Long = 0L
    private var delayUntilMs: Long = 0L
    private var endHoldUntilMs: Long = 0L
    private var loop: Boolean = false
    private var startDelayMs: Long = DEFAULT_START_DELAY_MS
    private var returnView: CameraState? = null
    private var lastTickMs: Long = 0L
    private var currentRotation: Quat = Quat.IDENTITY
    private var wasLocked: Boolean = false
    private var liveLock: DirectorLockTarget? = null
    /** True until the first live-lock tick seeds the blend from the live camera. */
    private var liveLockArmed: Boolean = false

    /** Publishes [newTrack] as the current track. Stops playback first (returning the view). */
    fun setTrack(newTrack: DirectorTrack): CameraState? {
        val ret = if (isActive) stopInternal() else null
        track = newTrack
        return ret
    }

    /**
     * Starts playback of the current track from [returnView] (the
     * pre-play view, restored on any end). Returns false (and does not
     * start) when the RLVa gate refuses, the track is missing, empty,
     * unnamed, or invalid.
     */
    fun play(view: CameraState, loop: Boolean = false, startDelayMs: Long = DEFAULT_START_DELAY_MS): Boolean {
        val t = track ?: return false
        if (t.keyframes.isEmpty() || t.name.isBlank() || !t.isValid()) return false
        if (!gate("director-playback")) return false
        lastDenial = null
        this.loop = loop
        this.startDelayMs = startDelayMs
        returnView = view
        liveLock = null
        trackTimeSeconds = 0.0
        playStartedAtMs = clock.nowMs()
        delayUntilMs = playStartedAtMs + startDelayMs
        lastTickMs = playStartedAtMs
        val first = DirectorSampler.sampleAt(t, 0.0, ::resolveLock)
            ?: return false
        currentRotation = first.rotation
        wasLocked = false
        _state = DirectorPlaybackState.DELAY
        return true
    }

    /** Ends playback and returns the pre-play view (or null when idle). */
    fun stop(): CameraState? = stopInternal()

    /** Ends playback for a teleport / region crossing (D66.1): same as [stop], the reason is recorded. */
    fun endForTeleport(): CameraState? = stopInternal()

    /**
     * Moves the playhead to [timeSeconds] (GO TO / hold-playhead / GO TO
     * START). RLVa-gated ("director-scrub"), clamped to [0,
     * totalDuration]. While idle it publishes the scrubbed view at
     * once; while playing it continues from there. Returns the view to
     * publish, or null on gate denial / no track.
     */
    fun scrubTo(timeSeconds: Double, currentCamera: CameraState): CameraState? {
        val t = track ?: return null
        if (!gate("director-scrub")) return null
        val clamped = timeSeconds.coerceIn(0.0, t.totalDuration())
        trackTimeSeconds = clamped
        lastTickMs = clock.nowMs()
        val frame = DirectorSampler.sampleAt(t, clamped, ::resolveLock) ?: return null
        currentRotation = frame.rotation
        wasLocked = frame.lock != null
        return frame.cameraState.copy(rotation = currentRotation, focus = frame.focus)
    }

    /** Resumes from a stop-keyframe hold. Returns false when not holding. */
    fun resume(): Boolean {
        if (_state != DirectorPlaybackState.STOP_HOLD) return false
        if (!gate("director-playback")) return false
        lastTickMs = clock.nowMs()
        _state = DirectorPlaybackState.PLAYING
        return true
    }

    /**
     * Sets the LIVE lock (survey (3)): with no keyframe, the lock turns
     * the user's own camera. RLVa-gated ("director-lock"). Null clears
     * it. Returns false on gate denial.
     */
    fun setLiveLock(target: DirectorLockTarget?): Boolean {
        if (target != null && !gate("director-lock")) return false
        liveLock = target
        liveLockArmed = target != null
        return true
    }

    /** The live lock target, if one is set. */
    fun liveLock(): DirectorLockTarget? = liveLock

    /**
     * Advances the machine one step. The session calls this on a timer
     * (~33 ms) and publishes the returned state through
     * `updateCameraState`. Returns null when nothing changes (idle with
     * no live lock). The returned state is the view to publish — the
     * pre-play view on any end.
     */
    fun tick(currentCamera: CameraState): CameraState? {
        val now = clock.nowMs()
        val t = track
        when (_state) {
            DirectorPlaybackState.IDLE -> {
                val lock = liveLock ?: return null
                val targetPos = lockResolver.resolveTarget(lock) ?: return null
                // Live lock: steer the user's own camera (position stays).
                if (liveLockArmed) {
                    currentRotation = currentCamera.rotation
                    liveLockArmed = false
                    lastTickMs = now
                }
                val desired = CameraState.lookAt(currentCamera.position, targetPos)
                val dt = ((now - lastTickMs).coerceAtLeast(0L)) / 1000.0
                lastTickMs = now
                val factor = if (lockResolver.isDancing(lock)) 1.0 else 1.0 - exp(-dt / LOCK_SMOOTHING_SECONDS)
                currentRotation = DirectorSampler.nlerp(currentRotation, desired, factor.toFloat())
                return currentCamera.copy(rotation = currentRotation, focus = targetPos)
            }
            DirectorPlaybackState.DELAY -> {
                if (t == null) return null
                if (now >= delayUntilMs) {
                    _state = DirectorPlaybackState.PLAYING
                    playStartedAtMs = now
                    lastTickMs = now
                    return tick(currentCamera)
                }
                val first = DirectorSampler.sampleAt(t, 0.0, ::resolveLock) ?: return null
                currentRotation = first.rotation
                return first.cameraState
            }
            DirectorPlaybackState.PLAYING -> {
                if (t == null) return null
                if (!gate("director-playback")) {
                    return stopInternal()
                }
                val dtMs = (now - lastTickMs).coerceAtLeast(0L)
                lastTickMs = now
                val before = trackTimeSeconds
                trackTimeSeconds += dtMs / 1000.0
                // A stop keyframe in (before, now] holds the camera until resume.
                val stopKf = t.keyframes.firstOrNull { kf ->
                    kf.stop && kf.timeSeconds > before && kf.timeSeconds <= trackTimeSeconds
                }
                if (stopKf != null) {
                    trackTimeSeconds = stopKf.timeSeconds
                    _state = DirectorPlaybackState.STOP_HOLD
                    val frame = DirectorSampler.sampleAt(t, trackTimeSeconds, ::resolveLock) ?: return null
                    currentRotation = frame.rotation
                    wasLocked = frame.lock != null
                    return frame.cameraState
                }
                if (trackTimeSeconds >= t.totalDuration()) {
                    trackTimeSeconds = t.totalDuration()
                    _state = DirectorPlaybackState.END_HOLD
                    endHoldUntilMs = now + END_HOLD_MS
                    val frame = DirectorSampler.sampleAt(t, trackTimeSeconds, ::resolveLock) ?: return null
                    currentRotation = frame.rotation
                    wasLocked = frame.lock != null
                    return frame.cameraState
                }
                return playFrame(t, dtMs / 1000.0)
            }
            DirectorPlaybackState.STOP_HOLD -> {
                if (t == null) return null
                if (!gate("director-playback")) {
                    return stopInternal()
                }
                // Hold the stop keyframe's view (the camera waits for resume).
                val frame = DirectorSampler.sampleAt(t, trackTimeSeconds, ::resolveLock) ?: return null
                return frame.cameraState.copy(rotation = currentRotation)
            }
            DirectorPlaybackState.END_HOLD -> {
                if (t == null) return null
                if (now >= endHoldUntilMs) {
                    if (loop) {
                        trackTimeSeconds = 0.0
                        delayUntilMs = now + startDelayMs
                        lastTickMs = now
                        _state = DirectorPlaybackState.DELAY
                        val first = DirectorSampler.sampleAt(t, 0.0, ::resolveLock) ?: return null
                        currentRotation = first.rotation
                        return first.cameraState
                    }
                    return stopInternal()
                }
                val frame = DirectorSampler.sampleAt(t, trackTimeSeconds, ::resolveLock) ?: return null
                return frame.cameraState.copy(rotation = currentRotation)
            }
        }
    }

    /**
     * The recorder seam (survey (7)): the frame index live at [nowMs]
     * at [fps], on the playback clock (wall time since play started;
     * the film keeps real time, a late frame is repeated). -1 when not
     * playing.
     */
    fun frameIndexAt(nowMs: Long, fps: Int): Long {
        if (!isActive) return -1
        return DirectorFrameClock.frameIndexAt(nowMs - playStartedAtMs, fps)
    }

    /** Clears the machine (disconnect): idle, no track, no live lock. */
    fun reset() {
        _state = DirectorPlaybackState.IDLE
        track = null
        liveLock = null
        liveLockArmed = false
        trackTimeSeconds = 0.0
        returnView = null
        lastDenial = null
        currentRotation = Quat.IDENTITY
        wasLocked = false
    }

    private fun resolveLock(target: DirectorLockTarget): Vec3? =
        lockResolver.resolveTarget(target)

    private fun gate(action: String): Boolean {
        return when (val d = enforcement().check(action)) {
            EnforcementDecision.Allow -> true
            is EnforcementDecision.Deny -> {
                lastDenial = d.reason
                false
            }
        }
    }

    private fun stopInternal(): CameraState? {
        if (!isActive) return null
        val ret = returnView
        _state = DirectorPlaybackState.IDLE
        returnView = null
        liveLock = null
        return ret
    }

    /** One playing frame: sampled position/fov, rotation blended toward the lock (D66.14). */
    private fun playFrame(t: DirectorTrack, dtSeconds: Double): CameraState? {
        val sampled = DirectorSampler.sampleAt(t, trackTimeSeconds, ::resolveLock) ?: return null
        val lock = sampled.lock
        val targetPos = lock?.let { lockResolver.resolveTarget(it) }
        return if (lock != null && targetPos != null) {
            val desired = CameraState.lookAt(sampled.position, targetPos)
            val factor = if (lockResolver.isDancing(lock)) 1.0
                else 1.0 - exp(-dtSeconds / LOCK_SMOOTHING_SECONDS)
            currentRotation = DirectorSampler.nlerp(currentRotation, desired, factor.toFloat())
            wasLocked = true
            sampled.cameraState.copy(rotation = currentRotation, focus = targetPos)
        } else {
            if (wasLocked) {
                // Locked → free transition: turn smoothly back onto the path (D66.14).
                val factor = 1.0 - exp(-dtSeconds / LOCK_SMOOTHING_SECONDS)
                currentRotation = DirectorSampler.nlerp(currentRotation, sampled.rotation, factor.toFloat())
                wasLocked = false
            } else {
                currentRotation = sampled.rotation
            }
            val forward = currentRotation.rotate(Vec3(1f, 0f, 0f))
            val d = sampled.focusDistance
            val focus = if (d != null) sampled.position + forward * d
                else sampled.position + forward * DirectorSampler.DEFAULT_FOCUS_DISTANCE_METRES
            sampled.cameraState.copy(rotation = currentRotation, focus = focus)
        }
    }

    companion object {
        /** Start delay default: 2 s (survey (1)). */
        const val DEFAULT_START_DELAY_MS: Long = 2000L
        /** Last view held: 1 s (survey (1)). */
        const val END_HOLD_MS: Long = 1000L
        /** Lock smoothing time constant: 0.15 s (survey (3); per-frame factor 0.1052 at 60 fps). */
        const val LOCK_SMOOTHING_SECONDS: Double = 0.15
    }
}

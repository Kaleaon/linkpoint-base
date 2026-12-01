package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.cmdline.CmdLine
import kotlin.math.PI

/**
 * Director — the keyframed machinima camera (§14 U-66), CORE side.
 *
 * Aurora 0.9.10's Director (PR #3815), surveyed by Apple session 338 and
 * re-verified by session 368 (59/59 vectors); the WinUI shell spec is
 * session 177 (shell follow-up only). The core owns the track model, the
 * sampler, the pace model, the playback machine, the lock resolver, the
 * RLVa gate hook, the recorder seam (frame clock), and the persistence
 * format. The shell owns the timeline strip + window, in-world path
 * drawing, format bars, isolation application, the free camera, undo/redo,
 * and the encoder (ffmpeg user-supplied, never shipped; Apple platform
 * capture).
 *
 * Positions are GLOBAL (D66.1, Aurora parity) — region coordinates are
 * never stored; playback resolves to the current region's agent frame.
 * A Director track is a LOCAL camera tool: it never moves the avatar,
 * never sends the track/playback state to the grid, and never shows
 * another avatar's name for a lock target.
 */

/** Path interpolation between keyframes (survey (1)). */
enum class DirectorCurve {
    /** Catmull-Rom on the timeline's own spacing (default). */
    CATMULL_ROM,
    /** Straight lines between keyframes. */
    STRAIGHT,
}

/** Picture formats (survey (4)). The aspect ratio is the stored value; bar geometry is the shell's. */
enum class DirectorFormat(val label: String, val aspect: Double) {
    SIXTEEN_NINE("16:9", 16.0 / 9.0),
    ONE_EIGHT_FIVE("1.85:1", 1.85),
    TWO_ONE("2:1", 2.0),
    TWO_THREE_NINE("2.39:1", 2.39),
    FOUR_THREE("4:3", 4.0 / 3.0),
    ONE_ONE("1:1", 1.0),
    NINE_SIXTEEN("9:16", 9.0 / 16.0),
}

/** A lock target's joint (survey (3)); bone names pinned from [AvatarSkeleton]. */
enum class DirectorJoint(val label: String, val boneName: String) {
    HEAD("head", "mHead"),
    NECK("neck", "mNeck"),
    CHEST("chest", "mChest"),
    PELVIS("pelvis", "mPelvis"),
    HAND_LEFT("hand_left", "mWristLeft"),
    HAND_RIGHT("hand_right", "mWristRight"),
}

/** Where the track's lens focuses (survey (12) landing shape). */
enum class DirectorFocusMode {
    /** Focus follows the active lock target (falls back to [DirectorLens.focusDistance] with no lock). */
    LOCK_TARGET,
    /** Focus at a fixed distance in metres. */
    DISTANCE,
}

/**
 * The track's lens (D66.3): the Director's own lens extends U-53's
 * [PhotoTools], it does not duplicate it. Aperture is
 * `DepthOfFieldSettings.maxApertureDiameter`; focus distance is
 * `DepthOfFieldSettings.focusDistance`. Null = shell default in both
 * cases (the PhotoTools convention) — no number is invented here.
 */
data class DirectorLens(
    val aperture: Float? = null,
    val focusMode: DirectorFocusMode = DirectorFocusMode.LOCK_TARGET,
    val focusDistance: Float? = null,
)

/** Isolation mode (survey (5)); M3-gated — the core carries it for round-trip, never applies it. */
enum class DirectorIsolationMode { EVERYTHING, SELF_ONLY, CHOSEN }

/** The isolation background (survey (5)). */
enum class DirectorBackground { LIVE, FLAT }

/**
 * Isolation, stored in the track for round-trip (spec §8): everything,
 * our avatar alone, or chosen avatars/objects, on a live or flat
 * background with a key color (green first). Targets are UUIDs, never
 * names (D-U66-10). Application is the M3 renderer's, not the core's.
 */
data class DirectorIsolation(
    val mode: DirectorIsolationMode = DirectorIsolationMode.EVERYTHING,
    val targets: List<Uuid> = emptyList(),
    val background: DirectorBackground = DirectorBackground.LIVE,
    val keyColor: String = "#00FF00",
)

/**
 * A lock target (survey (3)): a joint of our avatar or another, or an
 * object, taken from the camera's focus. A worn body counts as its
 * wearer (resolved by the session, not by a name lookup). No name is
 * ever shown for the target (D-U66-10).
 */
data class DirectorLockTarget(
    val kind: Kind,
    val id: Uuid,
    /** The joint, avatar targets only; null for objects. */
    val joint: DirectorJoint? = null,
) {
    enum class Kind { AVATAR, OBJECT }

    /** Well-formed: an avatar target carries a joint, an object target carries none. */
    fun isWellFormed(): Boolean = when (kind) {
        Kind.AVATAR -> joint != null
        Kind.OBJECT -> joint == null
    }

    /**
     * The joint's rest offset from the avatar root, in the avatar's frame
     * (chain sum of the skeleton table's parent-relative positions —
     * [Poser.restPosition] is parent-relative, not world, so the chain is
     * summed here). Zero for objects (no joint). Used by the session's
     * lock resolver; the live pose is not tracked — the rest offset is
     * the honest v1 approximation, recorded in DESIGN.md.
     */
    fun jointWorldOffset(): Vec3 {
        if (kind != Kind.AVATAR || joint == null) return Vec3.ZERO
        var offset = Vec3.ZERO
        var bone = AvatarSkeleton.bone(joint.boneName)
        while (bone != null) {
            offset += bone.pos
            bone = bone.parent?.let { AvatarSkeleton.bone(it) }
        }
        return offset
    }
}

/**
 * One keyframe (survey (1)): the view at [timeSeconds] — position (GLOBAL),
 * full rotation WITH roll, view angle. [durationSeconds] is the time from
 * this keyframe to the next (the LAST keyframe's duration is ignored — no
 * following segment); [stop] makes the camera hold here until the user
 * resumes; [lock] is the optional per-keyframe lock target.
 */
data class DirectorKeyframe(
    /** Shell-assigned stable id; generated when the core creates one. */
    val id: String = Uuid.random().toString(),
    val timeSeconds: Double,
    val position: Vec3,
    val rotation: Quat,
    val fovRadians: Float = CameraPreset.DEFAULT_FOV_RADIANS,
    val durationSeconds: Double = DEFAULT_SEGMENT_SECONDS,
    val stop: Boolean = false,
    val lock: DirectorLockTarget? = null,
) {
    /** The view-forward direction (+X through the rotation). */
    fun forward(): Vec3 = rotation.rotate(Vec3(1f, 0f, 0f))

    /** The focus point at [focusDistance] metres along the view. */
    fun focusAt(focusDistance: Float): Vec3 = position + forward() * focusDistance

    /**
     * The keyframe as a U-65 CmdLine `pos|focus|roll` spec (D66.16,
     * F368.5): the capture operation shared with `cpcampos` /
     * `pstcampos`. The focus is the view at [focusDistance]; the roll
     * is the keyframe rotation's roll around the view axis.
     */
    fun toCameraSpec(focusDistance: Float): String = CmdLine.formatCameraSpec(
        Triple(position.x, position.y, position.z),
        focusAt(focusDistance).let { Triple(it.x, it.y, it.z) },
        rollOf(rotation),
    )

    companion object {
        /** Keyframes added in a row are 3 s apart (survey (1)). */
        const val DEFAULT_SEGMENT_SECONDS: Double = 3.0

        /** Captures the current view: position, full rotation with roll, view angle (F368.5). */
        fun fromCameraState(state: CameraState, timeSeconds: Double, durationSeconds: Double = DEFAULT_SEGMENT_SECONDS): DirectorKeyframe =
            DirectorKeyframe(
                timeSeconds = timeSeconds,
                position = state.position,
                rotation = state.rotation,
                fovRadians = state.fovRadians,
                durationSeconds = durationSeconds,
            )

        /**
         * Parses a U-65 CmdLine `pos|focus|roll` spec into a keyframe
         (D66.16): position + focus give the view direction, the roll
         composes onto it; the view angle is the caller's (the spec
         carries no fov). Null when the spec is malformed.
         */
        fun fromCameraSpec(spec: CmdLine.CameraSpec, timeSeconds: Double, durationSeconds: Double = DEFAULT_SEGMENT_SECONDS, fovRadians: Float = CameraPreset.DEFAULT_FOV_RADIANS): DirectorKeyframe =
            DirectorKeyframe(
                timeSeconds = timeSeconds,
                position = Vec3(spec.position.first, spec.position.second, spec.position.third),
                rotation = CameraState.lookAt(
                    Vec3(spec.position.first, spec.position.second, spec.position.third),
                    Vec3(spec.focus.first, spec.focus.second, spec.focus.third),
                    spec.roll,
                ),
                fovRadians = fovRadians,
                durationSeconds = durationSeconds,
            )
    }
}

/**
 * A Director track: the saved sequence (survey (1) — "Tracking" is a
 * movement, "Track" is the saved sequence). Keyframes are ordered by
 * [DirectorKeyframe.timeSeconds] ascending; the first is always at 0.
 */
data class DirectorTrack(
    val name: String,
    val keyframes: List<DirectorKeyframe> = emptyList(),
    val curve: DirectorCurve = DirectorCurve.CATMULL_ROM,
    val evenSpeed: Boolean = false,
    /** Ease the time parameter on the first/last segment (default OFF — no source pins a default). */
    val smoothStartEnd: Boolean = false,
    val format: DirectorFormat = DirectorFormat.SIXTEEN_NINE,
    val lens: DirectorLens = DirectorLens(),
    val isolation: DirectorIsolation = DirectorIsolation(),
) {
    /** Number of segments (keyframe pairs); 0 for an empty or single-keyframe track. */
    fun segmentCount(): Int = maxOf(0, keyframes.size - 1)

    /**
     * Total duration: the sum of the traversal durations of all
     * segments (D66.12). The last keyframe's duration is ignored (no
     * following segment); an indefinite stop hold adds nothing — it is
     * not a duration.
     */
    fun totalDuration(): Double =
        keyframes.dropLast(1).sumOf { it.durationSeconds }

    /** True when the segment starting at keyframe [index] is held: the camera stops on its keyframe. */
    fun isStopSegment(index: Int): Boolean =
        index in keyframes.indices && keyframes[index].stop

    /** The path length of segment [index] (sampled polyline; exact for straight lines). */
    fun segmentLength(index: Int): Double =
        DirectorSampler.segmentLength(this, index)

    /** The segment's mean speed: length ÷ duration (0 when the duration is 0). */
    fun meanSpeed(index: Int): Double {
        if (index !in 0 until segmentCount()) return 0.0
        val d = keyframes[index].durationSeconds
        return if (d > 0.0) segmentLength(index) / d else 0.0
    }

    /**
     * D66.23 — the duration/time invariant: a segment's duration IS the
     * time to the next keyframe. [timesFromDurations] re-derives every
     * time from the durations (cumulative from 0 — pace edits that
     * rewrite durations); [durationsFromTimes] re-derives every
     * non-last duration from the times (edits that move keyframes).
     */
    private fun timesFromDurations(kfs: List<DirectorKeyframe>): List<DirectorKeyframe> {
        var t = 0.0
        return kfs.mapIndexed { i, kf ->
            val out = kf.copy(timeSeconds = t)
            if (i < kfs.size - 1) t += kf.durationSeconds
            out
        }
    }

    private fun durationsFromTimes(kfs: List<DirectorKeyframe>): List<DirectorKeyframe> =
        kfs.mapIndexed { i, kf ->
            if (i < kfs.size - 1) kf.copy(durationSeconds = kfs[i + 1].timeSeconds - kf.timeSeconds) else kf
        }

    /**
     * Validation (the shell enforces the same rules at publish —
     * `lp_director_set_track` returns LP_INVALID_ARGUMENT on a
     * malformed track). Empty is legal (an empty track plays nothing).
     * Returns every error found, in check order.
     */
    fun validate(): List<String> {
        val errors = ArrayList<String>()
        if (name.isBlank()) errors += "track name is blank"
        if (keyframes.isEmpty()) return errors
        if (keyframes.first().timeSeconds != 0.0) errors += "first keyframe must be at 0"
        for (i in keyframes.indices) {
            val kf = keyframes[i]
            if (i > 0 && kf.timeSeconds <= keyframes[i - 1].timeSeconds) errors += "keyframe $i time ${kf.timeSeconds} is not after ${keyframes[i - 1].timeSeconds}"
            if (i < keyframes.size - 1 && kf.durationSeconds <= 0.0) errors += "keyframe $i duration ${kf.durationSeconds} must be > 0"
            // D66.23: a segment's duration IS the time to the next
            // keyframe — the sampler paces on times, the total sums
            // durations; a disagreement makes the track incoherent.
            if (i < keyframes.size - 1) {
                val gap = keyframes[i + 1].timeSeconds - kf.timeSeconds
                if (kotlin.math.abs(kf.durationSeconds - gap) > 1e-6) errors += "keyframe $i duration ${kf.durationSeconds} does not match the time to the next keyframe $gap"
            }
            if (kf.fovRadians < MIN_FOV_RADIANS || kf.fovRadians > MAX_FOV_RADIANS) errors += "keyframe $i fov ${kf.fovRadians} outside 30..120 degrees"
            if (!kf.position.isFinite()) errors += "keyframe $i position is not finite"
            if (!kf.rotation.isFinite()) errors += "keyframe $i rotation is not finite"
            val len = kf.rotation.lengthSquared()
            if (len < 0.999f || len > 1.001f) errors += "keyframe $i rotation is not a unit quaternion"
            if (kf.lock != null && !kf.lock.isWellFormed()) errors += "keyframe $i lock is malformed"
        }
        return errors
    }

    /** True when [validate] finds nothing. */
    fun isValid(): Boolean = validate().isEmpty()

    /**
     * Sets segment [index]'s duration to [seconds] and moves all LATER
     * keyframes with it (spec (2) / T4: times [0,3,6,9], kf2 duration
     * 3 → 5 s, later keyframes become [0,3,8,11]). No-op outside
     * 0..<segmentCount or for seconds ≤ 0.
     */
    fun withSegmentDuration(index: Int, seconds: Double): DirectorTrack {
        if (index !in 0 until segmentCount() || seconds <= 0.0) return this
        val delta = seconds - keyframes[index].durationSeconds
        if (delta == 0.0) return this
        return copy(keyframes = keyframes.mapIndexed { i, kf ->
            when {
                i == index -> kf.copy(durationSeconds = seconds)
                i > index -> kf.copy(timeSeconds = kf.timeSeconds + delta)
                else -> kf
            }
        })
    }

    /**
     * Stretches the total duration to [seconds], every segment alike
     * (spec (2) / T3: 9 s → 18 s makes each 3 s segment 6 s). No-op for
     * seconds ≤ 0 or a zero total duration.
     */
    fun withTotalDuration(seconds: Double): DirectorTrack {
        val total = totalDuration()
        if (seconds <= 0.0 || total <= 0.0) return this
        val factor = seconds / total
        val scaled = keyframes.mapIndexed { i, kf ->
            if (i < keyframes.size - 1) kf.copy(durationSeconds = kf.durationSeconds * factor) else kf
        }
        // D66.23: the times move with the durations (the total is the
        // sum of durations AND the last keyframe's time — they must agree).
        return copy(keyframes = timesFromDurations(scaled))
    }

    /**
     * Even speed (spec (2) / T5): the whole path at one speed —
     * total length ÷ total duration — rewriting every segment
     * duration. Turning it OFF leaves the durations as they are (the
     * pre-even durations are a shell undo step). Zero-length segments
     * keep their duration (no speed is definable for them).
     */
    fun withEvenSpeed(enabled: Boolean): DirectorTrack {
        if (!enabled || segmentCount() == 0) return copy(evenSpeed = enabled)
        val total = totalDuration()
        if (total <= 0.0) return copy(evenSpeed = enabled)
        val length = (0 until segmentCount()).sumOf { segmentLength(it) }
        if (length <= 0.0) return copy(evenSpeed = enabled)
        val speed = length / total
        val even = keyframes.mapIndexed { i, kf ->
            if (i < keyframes.size - 1) {
                val segLen = segmentLength(i)
                if (segLen > 0.0) kf.copy(durationSeconds = segLen / speed) else kf
            } else kf
        }
        return copy(
            evenSpeed = true,
            // D66.23: the times move with the durations.
            keyframes = timesFromDurations(even),
        )
    }

    /**
     * Moves keyframe [index] to [seconds] (D66.20 — the decided reading
     * of the spec's ambiguous "editing time moves later keyframes with
     * it": the drag clamp "never past a neighbour" only makes sense
     * when the neighbours stay put). The keyframe moves only; the two
     * adjacent segment durations adjust (preceding grows, following
     * shrinks by the same delta); later keyframes do NOT move. Only a
     * SEGMENT DURATION edit ([withSegmentDuration] / Shift+drag) moves
     * the tail. The first keyframe stays at 0; a move is clamped to
     * (previous time, next time).
     */
    fun withKeyframeTime(index: Int, seconds: Double): DirectorTrack {
        if (index !in keyframes.indices) return this
        if (index == 0) return this
        val prev = keyframes[index - 1].timeSeconds
        val next = keyframes.getOrNull(index + 1)?.timeSeconds
        val clamped = seconds.coerceIn(prev + 1e-6, if (next != null) next - 1e-6 else Double.MAX_VALUE)
        val old = keyframes[index].timeSeconds
        if (clamped == old) return this
        return copy(keyframes = keyframes.mapIndexed { i, kf ->
            when (i) {
                index - 1 -> kf.copy(durationSeconds = clamped - prev)
                index -> kf.copy(
                    timeSeconds = clamped,
                    durationSeconds = if (next != null) next - clamped else kf.durationSeconds,
                )
                else -> kf
            }
        })
    }

    /** Replaces the keyframe with [id] (durations re-derived from times — D66.23 — when the replacement moves it). */
    fun withKeyframe(keyframe: DirectorKeyframe): DirectorTrack {
        val idx = keyframes.indexOfFirst { it.id == keyframe.id }
        if (idx < 0) return this
        val replaced = keyframes.mapIndexed { i, kf -> if (i == idx) keyframe else kf }
        return copy(keyframes = durationsFromTimes(replaced))
    }

    /**
     * Adds a keyframe at [atSeconds], or at the keyframe's own time when
     * it is set (> 0), or 3 s after the last (row-add spacing, survey
     * (1)) when neither is given (D66.24 — the keyframe's own time is
     * the playhead capture; silently re-timing a capture to the end
     * duplicated the last keyframe's time and failed validation).
     */
    fun addKeyframe(keyframe: DirectorKeyframe, atSeconds: Double? = null): DirectorTrack {
        val t = atSeconds ?: if (keyframe.timeSeconds > 0.0) keyframe.timeSeconds
            else (keyframes.lastOrNull()?.let { it.timeSeconds + it.durationSeconds } ?: 0.0)
        val placed = keyframe.copy(timeSeconds = t)
        val all = (keyframes + placed).sortedBy { it.timeSeconds }
        // D66.23: inserting between two keyframes splits their segment —
        // the two adjacent durations become the two new time gaps.
        return copy(keyframes = durationsFromTimes(all))
    }

    /** Deletes the keyframe with [id]; deleting the first moves time 0 to the next keyframe. */
    fun withoutKeyframe(id: String): DirectorTrack {
        val remaining = keyframes.filterNot { it.id == id }
        if (remaining.size == keyframes.size) return this
        val shifted = if (remaining.isNotEmpty() && keyframes.first().id == id) {
            val first = remaining.first()
            val delta = first.timeSeconds
            remaining.map { kf -> kf.copy(timeSeconds = kf.timeSeconds - delta) }
        } else remaining
        // D66.23: deleting a middle keyframe merges its two segments —
        // the predecessor's duration becomes the merged gap.
        return copy(keyframes = durationsFromTimes(shifted))
    }

    companion object {
        /** View angle range: the window's 30°–120° slider (spec §3.2). */
        const val MIN_FOV_RADIANS: Float = (30.0 * PI / 180.0).toFloat()
        const val MAX_FOV_RADIANS: Float = (120.0 * PI / 180.0).toFloat()
    }
}

private fun Vec3.isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()

private fun Quat.isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite() && w.isFinite()

private fun Quat.lengthSquared(): Float = x * x + y * y + z * z + w * w

package app.linkpoint.core.scene

import kotlin.math.sqrt

/**
 * The Director sampler (§14 U-66 (13)): pure Catmull-Rom on the
 * timeline's own spacing, plus the straight-line option.
 *
 * Per-segment parameter u = (t − t0)/(t1 − t0) with the uniform CR
 * formula on segment-local u (D66.11 — whether Aurora weights tangents
 * by segment duration is unverified, G-U66-5; the uniform form is the
 * pinned default). Rotation is nlerp between the segment's keyframe
 * rotations at the same u (the KeyframeMotion pattern, not the class:
 * `sampleRotation` nlerps between keys). With `smoothStartEnd` the time
 * parameter is eased (smoothstep) on the first/last segment only.
 *
 * The sampler is pure time → frame: stop holds live in the playback
 * machine, which maps wall time to track time and pauses at stops.
 */

/** One sampled view: the camera state of record at a track time. */
data class DirectorFrame(
    val position: Vec3,
    val rotation: Quat,
    /** The focus point (lock target when locked, else position + forward × resolved focus distance). */
    val focus: Vec3,
    val fovRadians: Float,
    /** The resolved focus distance in metres (lock-target distance when locked, else the lens value). */
    val focusDistance: Float?,
    /** The lock target active at this frame, if any. */
    val lock: DirectorLockTarget?,
    /** The camera state this frame publishes (mode Flycam — a free path camera, D66.21). */
    val cameraState: CameraState,
)

object DirectorSampler {
    /** Samples [track] at [timeSeconds] (clamped to [0, totalDuration]). */
    fun sampleAt(
        track: DirectorTrack,
        timeSeconds: Double,
        resolveLock: (DirectorLockTarget) -> Vec3? = { null },
    ): DirectorFrame? {
        val kfs = track.keyframes
        if (kfs.isEmpty()) return null
        if (kfs.size == 1) {
            val kf = kfs[0]
            return frameAt(track, kf, kf.rotation, kf.fovRadians, resolveLock)
        }
        val total = track.totalDuration()
        val t = timeSeconds.coerceIn(0.0, total)
        // The segment containing t (the last segment at exactly total).
        var seg = 0
        while (seg < track.segmentCount() - 1 && t >= kfs[seg + 1].timeSeconds) seg++
        val k0 = kfs[seg]
        val k1 = kfs[seg + 1]
        val span = k1.timeSeconds - k0.timeSeconds
        var u = if (span > 0.0) (t - k0.timeSeconds) / span else 0.0
        if (track.smoothStartEnd && (seg == 0 || seg == track.segmentCount() - 1)) {
            u = smoothstep(u)
        }
        val position = when (track.curve) {
            DirectorCurve.STRAIGHT -> lerpVec(k0.position, k1.position, u.toFloat())
            DirectorCurve.CATMULL_ROM -> {
                val p0 = kfs.getOrNull(seg - 1)?.position ?: k0.position
                val p3 = kfs.getOrNull(seg + 2)?.position ?: k1.position
                catmullRom(p0, k0.position, k1.position, p3, u.toFloat())
            }
        }
        val rotation = nlerp(k0.rotation, k1.rotation, u.toFloat())
        val fov = k0.fovRadians + ((k1.fovRadians - k0.fovRadians) * u).toFloat()
        return frameAt(track, DirectorKeyframe(
            timeSeconds = t, position = position, rotation = rotation,
            fovRadians = fov, durationSeconds = 0.0, lock = k0.lock,
        ), rotation, fov, resolveLock)
    }

    /**
     * The path length of segment [index] (sampled polyline, 16 steps;
     * exact for straight lines — the polyline collapses to the chord).
     */
    fun segmentLength(track: DirectorTrack, index: Int): Double {
        if (index !in 0 until track.segmentCount()) return 0.0
        val kfs = track.keyframes
        val k0 = kfs[index]
        val k1 = kfs[index + 1]
        val steps = 16
        var length = 0.0
        var prev = k0.position
        for (s in 1..steps) {
            val u = s.toFloat() / steps
            val p = when (track.curve) {
                DirectorCurve.STRAIGHT -> lerpVec(k0.position, k1.position, u)
                DirectorCurve.CATMULL_ROM -> {
                    val p0 = kfs.getOrNull(index - 1)?.position ?: k0.position
                    val p3 = kfs.getOrNull(index + 2)?.position ?: k1.position
                    catmullRom(p0, k0.position, k1.position, p3, u)
                }
            }
            length += (p - prev).length().toDouble()
            prev = p
        }
        return length
    }

    /**
     * The standard uniform Catmull-Rom point at [u] in [0, 1] through
     * P1 → P2 with neighbours P0, P3:
     * 0.5 × [(2P1) + (−P0+P2)u + (2P0−5P1+4P2−P3)u² + (−P0+3P1−3P2+P3)u³].
     */
    fun catmullRom(p0: Vec3, p1: Vec3, p2: Vec3, p3: Vec3, u: Float): Vec3 {
        val u2 = u * u
        val u3 = u2 * u
        return Vec3(
            0.5f * ((2f * p1.x) + (-p0.x + p2.x) * u + (2f * p0.x - 5f * p1.x + 4f * p2.x - p3.x) * u2 + (-p0.x + 3f * p1.x - 3f * p2.x + p3.x) * u3),
            0.5f * ((2f * p1.y) + (-p0.y + p2.y) * u + (2f * p0.y - 5f * p1.y + 4f * p2.y - p3.y) * u2 + (-p0.y + 3f * p1.y - 3f * p2.y + p3.y) * u3),
            0.5f * ((2f * p1.z) + (-p0.z + p2.z) * u + (2f * p0.z - 5f * p1.z + 4f * p2.z - p3.z) * u2 + (-p0.z + 3f * p1.z - 3f * p2.z + p3.z) * u3),
        )
    }

    /** Normalized lerp between unit quaternions (antipodal-safe: the short way round). */
    fun nlerp(a: Quat, b: Quat, t: Float): Quat {
        val bb = if (a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w < 0f) Quat(-b.x, -b.y, -b.z, -b.w) else b
        val x = a.x + (bb.x - a.x) * t
        val y = a.y + (bb.y - a.y) * t
        val z = a.z + (bb.z - a.z) * t
        val w = a.w + (bb.w - a.w) * t
        val len = sqrt(x * x + y * y + z * z + w * w)
        return if (len > 1e-6f) Quat(x / len, y / len, z / len, w / len) else a
    }

    private fun lerpVec(a: Vec3, b: Vec3, t: Float): Vec3 =
        Vec3(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t, a.z + (b.z - a.z) * t)

    private fun smoothstep(u: Double): Double {
        val c = u.coerceIn(0.0, 1.0)
        return c * c * (3.0 - 2.0 * c)
    }

    /**
     * Builds the frame for a sampled keyframe view: the focus is the
     * lock target's position when locked (D66.13), else position +
     * forward × resolved focus distance (the lens value; null = shell
     * default, carried through unresolved).
     */
    private fun frameAt(
        track: DirectorTrack,
        kf: DirectorKeyframe,
        rotation: Quat,
        fovRadians: Float,
        resolveLock: (DirectorLockTarget) -> Vec3?,
    ): DirectorFrame {
        val lock = kf.lock
        val lockPos = lock?.let { resolveLock(it) }
        val (focus, focusDistance) = if (lock != null && lockPos != null) {
            lockPos to (lockPos - kf.position).length()
        } else {
            val d = track.lens.focusDistance
            val f = if (d != null) kf.position + kf.rotation.rotate(Vec3(1f, 0f, 0f)) * d else kf.position + kf.rotation.rotate(Vec3(1f, 0f, 0f)) * DEFAULT_FOCUS_DISTANCE_METRES
            f to d
        }
        return DirectorFrame(
            position = kf.position,
            rotation = rotation,
            focus = focus,
            fovRadians = fovRadians,
            focusDistance = focusDistance,
            lock = if (lockPos != null) lock else null,
            cameraState = CameraState(kf.position, rotation, focus, fovRadians, CameraMode.Flycam),
        )
    }

    /** Focus distance used when the track lens carries none (shell default unresolved in core). */
    const val DEFAULT_FOCUS_DISTANCE_METRES: Float = 10f
}

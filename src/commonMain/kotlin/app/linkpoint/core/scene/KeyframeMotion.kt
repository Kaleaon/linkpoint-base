package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.io.ByteCursor
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** One rotation key of a [JointMotion]: a compressed quaternion (w reconstructed) at [time]. */
data class RotKey(
    val time: Float,
    val rotation: Quat,
)

/** One position key of a [JointMotion] (only the pelvis carries these in practice). */
data class PosKey(
    val time: Float,
    val position: Vec3,
)

/** One joint's curves inside a [KeyframeAnimation]: rotation and position keys, time-ordered. */
data class JointMotion(
    /**
     * The joint name from the file. Playback lookup is exact-match
     * against the skeleton's canonical names (the viewer's `findJoint`
     * does not consult the alias map on this path — kit note O8); a
     * name that matches no bone is an inert dummy entry.
     */
    val name: String,
    /** The file's per-joint priority; [KeyframeMotion.USE_MOTION_PRIORITY] means "use the base priority". */
    val priority: Int,
    val rotations: List<RotKey>,
    val positions: List<PosKey>,
)

/**
 * One IK constraint record of a `.anim` file, carried as data. Constraint
 * *application* (the spring-damper chain solver) is not part of AV-5; the
 * records decode so nothing in the format is silently dropped.
 */
data class AnimConstraint(
    val chainLength: Int,
    /** [KeyframeMotion.CONSTRAINT_TYPE_POINT] or [KeyframeMotion.CONSTRAINT_TYPE_PLANE]. */
    val type: Int,
    val sourceVolume: String,
    val sourceOffset: Vec3,
    /** The literal name "GROUND" targets the ground instead of a collision volume. */
    val targetVolume: String,
    val targetOffset: Vec3,
    val targetDir: Vec3,
    val easeInStart: Float,
    val easeInStop: Float,
    val easeOutStart: Float,
    val easeOutStop: Float,
)

/**
 * A decoded `.anim` asset (the viewer's LLKeyframeMotion data): header
 * playback parameters plus per-joint keyframe curves. Produced by
 * [KeyframeMotion.decode]; sampled by [KeyframeMotion.sampleRotation] /
 * [KeyframeMotion.samplePosition] and blended by [AnimationBlending].
 */
data class KeyframeAnimation(
    /** The file's base priority, clamped by the decoder to at most [KeyframeMotion.ADDITIVE_PRIORITY] - 1. */
    val basePriority: Int,
    val duration: Float,
    /** Emote name from the file; "" when none. ("Closed_Mouth" is cleared by the decoder, as in the viewer.) */
    val emoteName: String,
    val loopIn: Float,
    val loopOut: Float,
    val loop: Boolean,
    val easeIn: Float,
    val easeOut: Float,
    /** Raw hand-pose value from the file (LLHandMotion index; the character layer interprets it). */
    val handPose: Int,
    val joints: List<JointMotion>,
    val constraints: List<AnimConstraint>,
) {
    /** Highest effective joint priority in the file (per-joint, with USE_MOTION_PRIORITY resolved). */
    val maxPriority: Int =
        joints.maxOfOrNull { if (it.priority == KeyframeMotion.USE_MOTION_PRIORITY) basePriority else it.priority }
            ?: basePriority

    fun joint(name: String): JointMotion? = joints.firstOrNull { it.name == name }
}

/** Where a running motion is sampled and how strongly it applies; see [KeyframeMotion.animationTiming]. */
data class MotionTiming(
    val time: Float,
    val weight: Float,
)

/**
 * The `.anim` (LLKeyframeMotion) decoder and sampler.
 *
 * Format authority: the official viewer's `llkeyframemotion.cpp`
 * `deserialize` (release 26.5.1), captured in the avatar kit
 * (`animation/phase3-anim-keyframemotion.md`, vectors B8/B9 in
 * `baked-textures/avatar-bom-anim-vectors.md`). Little-endian, version
 * 1.0 (plus the legacy 0.1 Euler path), U16-quantized keys, compressed
 * quaternions, no scale keys — the format cannot carry them.
 *
 * The viewer's rejection rules are honoured: a file that fails one
 * decodes to null here, exactly as `deserialize` returning false keeps
 * the motion from ever starting. Two deliberate deviations, both
 * documented in the kit: the hand-pose upper bound is not enforced
 * (the viewer's `LLHandMotion::NUM_HAND_POSES` could not be verified
 * against a local source — OpenSim's mirror ends at 12 while a
 * verified built-in asset carries 13 — so the raw value is stored for
 * the character layer), and an unknown emote name is kept rather than
 * cleared (clearing is the viewer's animation-library lookup; the core
 * has no emote table yet — "Closed_Mouth" IS cleared, that rule is in
 * `deserialize` itself).
 */
object KeyframeMotion {
    const val VERSION: Int = 1
    const val SUBVERSION: Int = 0
    const val MAX_ANIM_DURATION: Float = 60f
    const val MAX_ANIMATED_JOINTS: Int = 216
    const val MAX_CONSTRAINTS: Int = 10
    const val MAX_PELVIS_OFFSET: Float = 5f

    // JointPriority (lljoint.h).
    const val USE_MOTION_PRIORITY: Int = -1
    const val LOW_PRIORITY: Int = 0
    const val MEDIUM_PRIORITY: Int = 1
    const val HIGH_PRIORITY: Int = 2
    const val HIGHER_PRIORITY: Int = 3
    const val HIGHEST_PRIORITY: Int = 4
    const val ADDITIVE_PRIORITY: Int = 7

    const val CONSTRAINT_TYPE_POINT: Int = 0
    const val CONSTRAINT_TYPE_PLANE: Int = 1

    /** SL-17206: these two built-ins are forced non-looping by the viewer regardless of the file. */
    private val FORCE_NO_LOOP: Set<Uuid> =
        setOf(
            Uuid.fromString("ca1baf4d-0a18-5a1f-0330-e4bd1e71f09e"), // female land
            Uuid.fromString("6a9a173b-61fa-3ad5-01fa-a851cfc5f66a"), // formal female land
        )

    /**
     * Decode [bytes] as a `.anim` asset. [assetId] is the UUID the bytes
     * were fetched under (drives the SL-17206 loop carve-out and the
     * emote-equals-asset rejection). Unknown joint names are tolerated
     * as inert dummy entries when [allowInvalidJoints] — the viewer's
     * default at both live call sites (its strict path has no caller);
     * pass false for the strict upload-style rejection. `mScreen` /
     * `mRoot` reject the file unconditionally. Returns null for any
     * file the viewer would refuse.
     */
    fun decode(
        bytes: ByteArray,
        assetId: Uuid? = null,
        allowInvalidJoints: Boolean = true,
    ): KeyframeAnimation? =
        try {
            Reader(bytes).decode(assetId, allowInvalidJoints)
        } catch (e: Exception) {
            null
        }

    /** U16 dequantization: linear map into [lo, hi], snapping values within one step of zero to zero. */
    fun u16ToF32(
        v: Int,
        lo: Float,
        hi: Float,
    ): Float {
        val span = hi - lo
        val result = v * (1f / 65535f) * span + lo
        return if (abs(result) < span * (1f / 65535f)) 0f else result
    }

    /**
     * The viewer's `nlerp`: normalized lerp when the quaternions are in
     * the same hemisphere, `slerp` (constant angular speed) when they
     * are more than 90 degrees apart.
     */
    fun nlerp(
        t: Float,
        a: Quat,
        b: Quat,
    ): Quat {
        val dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w
        if (dot < 0f) return slerp(t, a, b)
        val x = a.x + (b.x - a.x) * t
        val y = a.y + (b.y - a.y) * t
        val z = a.z + (b.z - a.z) * t
        val w = a.w + (b.w - a.w) * t
        val n = sqrt(x * x + y * y + z * z + w * w)
        return if (n > 1e-12f) Quat(x / n, y / n, z / n, w / n) else a
    }

    /** Shortest-path spherical interpolation (the viewer's `slerp` branch of `nlerp`). */
    fun slerp(
        t: Float,
        a: Quat,
        b: Quat,
    ): Quat {
        var dot = a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w
        var bx = b.x
        var by = b.y
        var bz = b.z
        var bw = b.w
        if (dot < 0f) {
            dot = -dot
            bx = -bx
            by = -by
            bz = -bz
            bw = -bw
        }
        if (dot > 0.9995f) return nlerpPositive(t, a, Quat(bx, by, bz, bw))
        val angle = acos(dot.coerceIn(-1f, 1f))
        val sinAngle = sin(angle)
        if (abs(sinAngle) < 1e-12f) return a
        val wa = sin((1f - t) * angle) / sinAngle
        val wb = sin(t * angle) / sinAngle
        return Quat(
            a.x * wa + bx * wb,
            a.y * wa + by * wb,
            a.z * wa + bz * wb,
            a.w * wa + bw * wb,
        )
    }

    private fun nlerpPositive(
        t: Float,
        a: Quat,
        b: Quat,
    ): Quat {
        val x = a.x + (b.x - a.x) * t
        val y = a.y + (b.y - a.y) * t
        val z = a.z + (b.z - a.z) * t
        val w = a.w + (b.w - a.w) * t
        val n = sqrt(x * x + y * y + z * z + w * w)
        return if (n > 1e-12f) Quat(x / n, y / n, z / n, w / n) else a
    }

    /**
     * Sample a joint's rotation curve at [time], the viewer's curve
     * semantics: before the first key and past the last key the end key
     * is returned raw; an exact key returns raw; between keys it is
     * [nlerp]. Null when the joint has no rotation keys.
     */
    fun sampleRotation(
        joint: JointMotion,
        time: Float,
    ): Quat? {
        val keys = joint.rotations
        if (keys.isEmpty()) return null
        val lastIndex = keys.lastIndex
        return when {
            !(time <= keys[lastIndex].time) -> keys[lastIndex].rotation
            time <= keys[0].time -> keys[0].rotation
            else -> sampleRotationBetween(keys, lastIndex, time)
        }
    }

    /** Sample a joint's position curve at [time]: same key rules as rotation, plain lerp between keys. */
    fun samplePosition(
        joint: JointMotion,
        time: Float,
    ): Vec3? {
        val keys = joint.positions
        if (keys.isEmpty()) return null
        val lastIndex = keys.lastIndex
        return when {
            !(time <= keys[lastIndex].time) -> keys[lastIndex].position
            time <= keys[0].time -> keys[0].position
            else -> samplePositionBetween(keys, lastIndex, time)
        }
    }

    /** The viewer's `cubic_step` ease curve: x squared times (3 - 2x), clamped to [0, 1]. */
    fun cubicStep(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    /**
     * Where to sample a motion and how strongly it applies, the timing
     * model of `llkeyframemotion.cpp` + `llmotioncontroller.cpp` as
     * captured in vectors B9: looping motions wrap with fmod between
     * the loop points; a stopped looping motion finishes its current
     * pass and then runs on to the end of the animation; a non-looping
     * motion clamps at its duration and eases out over its tail.
     *
     * [elapsed] is seconds since activation; [stoppedFor] is seconds
     * since the motion was told to stop, or negative while running.
     */
    fun animationTiming(
        anim: KeyframeAnimation,
        elapsed: Float,
        stoppedFor: Float = -1f,
    ): MotionTiming {
        val length = anim.duration
        val inPoint = anim.loopIn
        val outPoint = anim.loopOut
        val time: Float
        if (!anim.loop) {
            time = minOf(elapsed, length)
        } else if (elapsed < inPoint) {
            time = elapsed
        } else if (outPoint > inPoint) {
            val loopLen = outPoint - inPoint
            if (stoppedFor < 0f) {
                time = inPoint + (elapsed - inPoint) % loopLen
            } else {
                // Finish the current pass, then run on to the end of the animation.
                val loopStart = elapsed - stoppedFor
                val passes = kotlin.math.floor((loopStart - inPoint) / loopLen).toInt()
                time = minOf(elapsed - passes * loopLen, length)
            }
        } else {
            time = if (stoppedFor < 0f) inPoint else minOf(outPoint + stoppedFor, length)
        }
        val inFactor = if (elapsed >= anim.easeIn || anim.easeIn < 0.001f) 1f else cubicStep(elapsed / anim.easeIn)
        var outFactor = 1f

        fun easeOutAt(since: Float) = if (anim.easeOut < 0.001f) 0f else cubicStep(1f - since / anim.easeOut)
        if (stoppedFor >= 0f) {
            val naturalTail = elapsed - (length - anim.easeOut)
            val since = if (!anim.loop && naturalTail > 0f) maxOf(stoppedFor, naturalTail) else stoppedFor
            outFactor = easeOutAt(since)
        } else if (!anim.loop) {
            val into = elapsed - (length - anim.easeOut)
            if (into >= 0f) outFactor = easeOutAt(into)
        }
        return MotionTiming(time, inFactor * outFactor)
    }

    private class Reader(
        bytes: ByteArray,
    ) {
        // Seam #6: the common cursor replaces the LE ByteBuffer; its
        // truncation IllegalArgumentException lands in decode()'s
        // catch-all -> null, exactly where BufferUnderflowException did.
        private val cur = ByteCursor(bytes)

        private fun u16(): Int = cur.u16LE()

        private fun s32(): Int = cur.s32LE()

        private fun u32(): Long = cur.u32LE()

        private fun f32(): Float = cur.f32LE()

        private fun cstr(): String {
            val start = cur.pos
            var end = start
            while (end < cur.limit && cur.peekByteAt(end) != 0) end++
            require(end < cur.limit) { "unterminated string" }
            val text = bytesSlice(start, end - start).decodeToString()
            cur.pos = end + 1
            return text
        }

        private fun bytesSlice(
            offset: Int,
            length: Int,
        ): ByteArray {
            val dup = cur.copy()
            dup.pos = offset
            return dup.bytes(length)
        }

        /** A 16-byte fixed field holding a NUL-padded name (constraint volumes). */
        private fun fixedName16(): String {
            val raw = cur.bytes(16)
            val nul = raw.indexOf(0)
            return raw.decodeToString(0, if (nul >= 0) nul else 16)
        }

        private fun vec3f(): Vec3 = Vec3(f32(), f32(), f32())

        fun decode(
            assetId: Uuid?,
            allowInvalidJoints: Boolean,
        ): KeyframeAnimation? {
            val version = u16()
            val subVersion = u16()
            val oldVersion = version == 0 && subVersion == 1
            if (!oldVersion && (version != VERSION || subVersion != SUBVERSION)) return null

            var basePriority = s32()
            if (basePriority < USE_MOTION_PRIORITY) return null
            if (basePriority >= ADDITIVE_PRIORITY) basePriority = ADDITIVE_PRIORITY - 1

            val duration = f32()
            if (!duration.isFinite() || duration < 0f || duration > MAX_ANIM_DURATION) return null

            var emote = cstr()
            if (emote == "Closed_Mouth") emote = ""
            if (assetId != null &&
                emote.isNotEmpty() &&
                emote.equals(assetId.toString(), ignoreCase = true)
            ) {
                return null
            }

            val loopIn = f32()
            val loopOut = f32()
            var loop = s32() != 0
            if (assetId != null && assetId in FORCE_NO_LOOP) loop = false

            val easeIn = f32()
            val easeOut = f32()
            val handPose = s32() // read as U32; the raw bits are the value (see class doc)

            val numJoints = u32()
            if (numJoints == 0L || numJoints > MAX_ANIMATED_JOINTS) return null

            val joints = ArrayList<JointMotion>(numJoints.toInt())
            for (j in 0 until numJoints.toInt()) {
                // File rejection is signalled by DecodeReject, caught outside.
                joints.add(readJoint(duration, oldVersion, allowInvalidJoints))
            }

            val numConstraints = s32()
            val constraints = ArrayList<AnimConstraint>()
            if (numConstraints in 0..MAX_CONSTRAINTS) {
                for (c in 0 until numConstraints) {
                    constraints.add(
                        AnimConstraint(
                            chainLength = cur.u8(),
                            type = cur.u8(),
                            sourceVolume = fixedName16(),
                            sourceOffset = vec3f(),
                            targetVolume = fixedName16(),
                            targetOffset = vec3f(),
                            targetDir = vec3f(),
                            easeInStart = f32(),
                            easeInStop = f32(),
                            easeOutStart = f32(),
                            easeOutStop = f32(),
                        ),
                    )
                }
            }
            // An out-of-range constraint count is ignored with the rest of
            // the file unread, as in the viewer (constraints come last).

            return KeyframeAnimation(
                basePriority = basePriority,
                duration = duration,
                emoteName = emote,
                loopIn = loopIn,
                loopOut = loopOut,
                loop = loop,
                easeIn = easeIn,
                easeOut = easeOut,
                handPose = handPose,
                joints = joints,
                constraints = constraints,
            )
        }

        /**
         * One joint record. File rejection throws [DecodeReject];
         * an unknown joint name under [allowInvalidJoints] is kept
         * as an inert dummy entry.
         */
        private fun readJoint(
            duration: Float,
            oldVersion: Boolean,
            allowInvalidJoints: Boolean,
        ): JointMotion {
            val name = cstr()
            if (name == "mScreen" || name == "mRoot") throw DecodeReject()
            val priority = s32()
            if (priority < USE_MOTION_PRIORITY) throw DecodeReject()

            val numRotKeys = s32()
            if (numRotKeys < 0) throw DecodeReject()
            // Seam #9 (§2 9e): no stdlib sorted map exists on Kotlin/Native,
            // so keys collect in a plain map (put still collapses duplicate
            // times) and the reads below sort by key — same iteration order.
            val rotMap = mutableMapOf<Float, Quat>()
            for (k in 0 until numRotKeys) {
                val (time, quat) =
                    if (oldVersion) {
                        val t = f32()
                        val e = vec3f()
                        t to mayaQuatZyx(e)
                    } else {
                        val t = u16ToF32(u16(), 0f, duration)
                        val q =
                            Quat.fromPacked(
                                u16ToF32(u16(), -1f, 1f),
                                u16ToF32(u16(), -1f, 1f),
                                u16ToF32(u16(), -1f, 1f),
                            )
                        t to q
                    }
                rotMap[time] = quat // duplicate times collapse, as in the viewer's std::map
            }

            val numPosKeys = s32()
            if (numPosKeys < 0) throw DecodeReject()
            val posMap = mutableMapOf<Float, Vec3>()
            for (k in 0 until numPosKeys) {
                val (time, pos) =
                    if (oldVersion) {
                        val t = f32()
                        val p = vec3f()
                        t to
                            Vec3(
                                p.x.coerceIn(-MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET),
                                p.y.coerceIn(-MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET),
                                p.z.coerceIn(-MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET),
                            )
                    } else {
                        val t = u16ToF32(u16(), 0f, duration)
                        val p =
                            Vec3(
                                u16ToF32(u16(), -MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET),
                                u16ToF32(u16(), -MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET),
                                u16ToF32(u16(), -MAX_PELVIS_OFFSET, MAX_PELVIS_OFFSET),
                            )
                        t to p
                    }
                posMap[time] = pos
            }

            // Exact-name match only (kit note O8): the viewer's
            // findJoint never consults the alias map on the .anim path,
            // so "hip" is as unknown as "bow_and_arrow". Unknown names
            // stay as inert dummy entries under allowInvalidJoints
            // (the keys above are already consumed either way).
            if (name !in AvatarSkeleton.BONE_NAMES && !allowInvalidJoints) throw DecodeReject()
            return JointMotion(
                name = name,
                priority = priority,
                rotations = rotMap.entries.sortedBy { it.key }.map { RotKey(it.key, it.value) },
                positions = posMap.entries.sortedBy { it.key }.map { PosKey(it.key, it.value) },
            )
        }

        /**
         * Legacy (0.1) rotation keys store Euler angles in degrees; the viewer
         * builds the quaternion ZYX: the old-version loader calls
         * `mayaQ(angles, StringToOrder("ZYX"))` (llkeyframemotion.cpp:1619-1620),
         * i.e. `zQ * yQ * xQ` under the viewer's `operator*`, which is the
         * REVERSED Hamilton product (llquaternion.cpp:535: `operator*(a, b)`
         * computes H(b, a)) — so in Kotlin's standard product the ZYX order
         * is `qx * qy * qz` (apply Z first, then Y, then X), NOT `qz * qy * qx`
         * (audit F285.1: (90, 90, 0) must come out (0.5, 0.5, +0.5, 0.5)).
         * The XYZ twin for rest rotations lives in `SkinningBounds.mayaQuatXyz`
         * with the mirror form. A multi-axis legacy vector pins this direction
         * in `KeyframeMotionTest.legacyVersion01MultiAxisEulerKeysFollowViewerZyx`.
         */
        private fun mayaQuatZyx(eulerDegrees: Vec3): Quat {
            fun axis(
                angleDegrees: Float,
                x: Float,
                y: Float,
                z: Float,
            ): Quat {
                // Seam #6: deg * (PI / 180) — probed bit-identical to
                // java.lang.Math.toRadians over 200k values (JDK 21);
                // the naive deg / 180 * PI form is NOT bit-identical.
                val half = (angleDegrees.toDouble() * (PI / 180.0)).toFloat() / 2f
                val s = sin(half)
                return Quat(x * s, y * s, z * s, cos(half))
            }
            val qx = axis(eulerDegrees.x, 1f, 0f, 0f)
            val qy = axis(eulerDegrees.y, 0f, 1f, 0f)
            val qz = axis(eulerDegrees.z, 0f, 0f, 1f)
            return qx * qy * qz
        }

        private class DecodeReject : Exception()
    }
}

private fun sampleRotationBetween(
    keys: List<RotKey>,
    lastIndex: Int,
    time: Float,
): Quat {
    var lo = 1
    var hi = lastIndex
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (keys[mid].time < time) {
            lo = mid + 1
        } else {
            hi = mid
        }
    }
    val next = keys[lo]
    val prev = keys[lo - 1]
    val span = next.time - prev.time
    return if (time == next.time || span == 0f) {
        next.rotation
    } else {
        KeyframeMotion.nlerp((time - prev.time) / span, prev.rotation, next.rotation)
    }
}

private fun samplePositionBetween(
    keys: List<PosKey>,
    lastIndex: Int,
    time: Float,
): Vec3 {
    var lo = 1
    var hi = lastIndex
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (keys[mid].time < time) {
            lo = mid + 1
        } else {
            hi = mid
        }
    }
    val next = keys[lo]
    val prev = keys[lo - 1]
    val span = next.time - prev.time
    return if (time == next.time || span == 0f) {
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

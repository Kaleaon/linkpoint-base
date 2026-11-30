package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Photo-studio poser (Firestorm's Poser), §14 U-53 — the core side.
 *
 * Firestorm's poser (`fsposeranimator.h` / `fsposingmotion.h` /
 * `fsjointpose.h` / `fsposestate.h` @ 4c731f55, read in full by Apple
 * session 293) poses an avatar bone-by-bone on top of whatever animation
 * is already playing: each joint keeps a base (the live joint's rotation,
 * position and scale when posing started) and a delta the user edits, with
 * target rotation = delta * base, target position = delta + base, target
 * scale = delta + base. A looping additive-priority motion
 * (`FSPosingMotion`: loop, duration 0, ease-out 0.5 s, interpolation
 * time 0.25 s) drives each live joint toward its target exponentially;
 * the user closes the loop by inputting more change.
 *
 * # The base's translation (survey F293.1)
 *
 * The base has no additive-motion concept — `AnimationBlending` has no
 * additive blend, and `KeyframeMotion`'s own KDoc says no `.anim` file can
 * be additive. So the poser here is NOT a motion fed to the player. It is
 * an override map applied to the player's output, at the pose-map level:
 * [Poser.posedPose] takes `AnimationPlayer.pose()` and returns the posed
 * map. The pose already flows into [SkinningBounds], so rigged-attachment
 * skinning follows a posed avatar with no further plumbing, and the
 * session's bounds verbs ([ViewerSession.avatarSpatialExtents],
 * [ViewerSession.riggedAttachmentBounds]) read the posed map, so a posed
 * avatar culls by its posed bounds.
 *
 * The base of a joint here is its blended pose rotation/position (falling
 * back to the skeleton rest pose for joints no motion touches — the same
 * fallback `SkeletonPose.worldMatrices` uses). The delta is stored, never
 * the absolute target, so a pose survives the underlying animation
 * changing underneath it — exactly Firestorm's delta model.
 *
 * # What is deliberately not in this file
 *
 * - No wire traffic: Firestorm's poser sends only ordinary
 *   `AgentAnimation` START/STOP (`FSPose::setPose` stops the old pose
 *   animation, then starts the new one). The legacy pose-as-animation
 *   path is one session verb ([ViewerSession.setLegacyPoseAnimation]);
 *   the poser itself sends nothing.
 * - No `.anim` encoder: Firestorm saves poses as LLSD records, not
 *   `.anim` assets (survey F293.2). The save form is [Poser.savePose] /
 *   [Poser.loadPose] below.
 * - No BVH export (survey O293.5): a follow-up. The per-joint
 *   `zeroBase` flag is carried so the BVH zero-base intent round-trips.
 * - No orbit camera (survey O293.3): the camera half overlaps U-61
 *   (presets) and U-66 (Director); it is not built here.
 * - No scale channel in the rendered pose: [JointPose] carries rotation
 *   plus an optional position, no scale. A scale override is stored and
 *   saved (Firestorm saves it; dropping it would corrupt a round-trip),
 *   but it does not change the rendered pose until a scale channel lands
 *   in the pose map. That limit is stated here, not hidden.
 * - Undo is a whole-map snapshot, not Firestorm's per-joint deque of
 *   `FSJointState` values: simpler, and the shell's undo button does not
 *   need per-joint granularity. Bounded to [MAX_UNDO] entries.
 */

/** One joint's poser delta, Firestorm's `FSJointPose` current state. */
data class JointOverride(
    /** Multiplied on the left of the base rotation (identity = no change). */
    val rotationDelta: Quat = Quat.IDENTITY,
    /** Added to the base position (null = no change). */
    val positionDelta: Vec3? = null,
    /** Added to the base scale (null = no change). Carried for save fidelity; see the file KDoc. */
    val scaleDelta: Vec3? = null,
    /**
     * Firestorm's zero-base: the delta is an absolute rotation, not one on
     * top of the base (BVH mode — the joint is free in a BVH export).
     * Position/scale are unaffected: zero-base is rotation-only in
     * Firestorm (`FSJointPose::setPublicRotation`).
     */
    val zeroBase: Boolean = false,
) {
    /** True when this override changes nothing. */
    val isIdentity: Boolean
        get() = rotationDelta == Quat.IDENTITY && positionDelta == null && scaleDelta == null
}

/** One captured animation posing a subject, Firestorm's `FSPoseState::fsMotionState`. */
data class MotionState(
    /** The animation asset posing the subject. */
    val motionId: Uuid,
    /** Seconds the motion had played when captured. */
    val lastUpdateTime: Double,
    /** Capture layer (0 for this core's single-layer capture). */
    val captureOrder: Int = 0,
    /** Order inside the layer. */
    val inLayerOrder: Int = 0,
    /**
     * Joint numbers this motion should affect on reload; empty means all
     * joints (the header's own rule: "if not-empty, the bone-numbers this
     * motionId should affect").
     */
    val jointNumbersAnimated: List<Int> = emptyList(),
)

/**
 * One subject's live posing session: the override map, the interpolation
 * state, the undo/redo stacks and the captured motion states.
 *
 * The interpolation state ([current] + [lastTime]) is what makes the
 * posed joints approach their targets instead of snapping (Firestorm's
 * `mInterpolationTime = 0.25f`, `closeEnough = 1e-6f`): each call to
 * [Poser.posedPose] moves the current pose toward the target by
 * `1 - exp(-dt / 0.25)` and snaps when the residual is below 1e-6.
 */
class PoserSession {
    /** The overrides, keyed by canonical joint name. */
    var overrides: Map<String, JointOverride> = emptyMap()
        private set

    /** Animations captured posing the subject (see [Poser.captureMotionStates]). */
    var motionStates: List<MotionState> = emptyList()
        private set

    /** The interpolated pose the shell last saw, keyed by joint name. */
    internal var current: Map<String, JointPose> = emptyMap()

    /** Player-clock seconds [current] was computed at. */
    internal var lastTime: Double? = null

    private val undoStack = ArrayDeque<Map<String, JointOverride>>()
    private val redoStack = ArrayDeque<Map<String, JointOverride>>()

    /** Record the pre-change map for undo (bounded; oldest entries drop). */
    internal fun pushUndo() {
        undoStack.addLast(overrides)
        while (undoStack.size > Poser.MAX_UNDO) undoStack.removeFirst()
        redoStack.clear()
    }

    /** Undo the last change; false when there is nothing to undo. */
    fun undo(): Boolean {
        val prev = undoStack.removeLastOrNull() ?: return false
        redoStack.addLast(overrides)
        overrides = prev
        return true
    }

    /** Redo the last undone change; false when there is nothing to redo. */
    fun redo(): Boolean {
        val next = redoStack.removeLastOrNull() ?: return false
        undoStack.addLast(overrides)
        overrides = next
        return true
    }

    internal fun setOverrides(next: Map<String, JointOverride>) {
        overrides = next
    }

    internal fun setMotionStates(next: List<MotionState>) {
        motionStates = next
    }

    /** Drop the undo/redo stacks (Firestorm's T-pose clears the undo queue). */
    internal fun clearUndo() {
        undoStack.clear()
        redoStack.clear()
    }

    /** Drop every override and reset the interpolation + undo state. */
    internal fun clearAll() {
        overrides = emptyMap()
        motionStates = emptyList()
        current = emptyMap()
        lastTime = null
        undoStack.clear()
        redoStack.clear()
    }
}

/**
 * The poser store: one live posing session per subject, plus the pose
 * save/load record. Subjects are any [Uuid] — self and other avatars pose
 * through the same store, as in Firestorm (one posing motion per avatar).
 */
class Poser {
    private val sessions = HashMap<Uuid, PoserSession>()

    /** The live session for [subjectId], creating it when absent. */
    fun session(subjectId: Uuid): PoserSession = sessions.getOrPut(subjectId) { PoserSession() }

    /** The live session for [subjectId], or null when never posed. */
    fun sessionOrNull(subjectId: Uuid): PoserSession? = sessions[subjectId]

    /** Drop the live session for [subjectId] (stop posing it). */
    fun remove(subjectId: Uuid) {
        sessions.remove(subjectId)
    }

    /** Drop every live session (disconnect). */
    fun clear() {
        sessions.clear()
    }

    /** The subjects with a live posing session. */
    fun subjects(): Set<Uuid> = sessions.keys.toSet()

    /**
     * Set a joint's rotation delta. [jointName] must be a known bone or
     * collision volume ([AvatarSkeleton.isKnown]); unknown names are
     * refused (false) rather than stored — a typo must not create a
     * phantom joint that never renders. An identity delta clears the
     * joint's rotation entry (the override itself stays only when it
     * still carries a position/scale delta or a zero-base flag).
     */
    fun setJointRotation(subjectId: Uuid, jointName: String, delta: Quat, zeroBase: Boolean = false): Boolean {
        if (!AvatarSkeleton.isKnown(jointName)) return false
        val s = session(subjectId)
        s.pushUndo()
        s.setOverrides(updateOverride(s.overrides, jointName) { it.copy(rotationDelta = delta, zeroBase = zeroBase) })
        return true
    }

    /** Set a joint's position delta (null clears it); false on an unknown joint name. */
    fun setJointPosition(subjectId: Uuid, jointName: String, delta: Vec3?): Boolean {
        if (!AvatarSkeleton.isKnown(jointName)) return false
        val s = session(subjectId)
        s.pushUndo()
        s.setOverrides(updateOverride(s.overrides, jointName) { it.copy(positionDelta = delta) })
        return true
    }

    /** Set a joint's scale delta (null clears it); false on an unknown joint name. See the file KDoc on scale. */
    fun setJointScale(subjectId: Uuid, jointName: String, delta: Vec3?): Boolean {
        if (!AvatarSkeleton.isKnown(jointName)) return false
        val s = session(subjectId)
        s.pushUndo()
        s.setOverrides(updateOverride(s.overrides, jointName) { it.copy(scaleDelta = delta) })
        return true
    }

    private fun updateOverride(
        overrides: Map<String, JointOverride>,
        jointName: String,
        update: (JointOverride) -> JointOverride,
    ): Map<String, JointOverride> {
        val next = update(overrides[jointName] ?: JointOverride())
        val out = LinkedHashMap(overrides)
        if (next.isIdentity && !next.zeroBase) out.remove(jointName) else out[jointName] = next
        return out
    }

    /** Drop one joint's override entirely; false when there was none. */
    fun clearJoint(subjectId: Uuid, jointName: String): Boolean {
        val s = sessions[subjectId] ?: return false
        if (!s.overrides.containsKey(jointName)) return false
        s.pushUndo()
        val out = LinkedHashMap(s.overrides)
        out.remove(jointName)
        s.setOverrides(out)
        return true
    }

    /** Drop every override on [subjectId] (keeps the session itself). */
    fun clearJoints(subjectId: Uuid) {
        val s = sessions[subjectId] ?: return
        if (s.overrides.isEmpty()) return
        s.pushUndo()
        s.setOverrides(emptyMap())
    }

    /**
     * Mirror [fromJoint]'s current posed rotation onto [toJoint]
     * (Firestorm's `mirrorRotationFrom`): the source's target rotation is
     * reflected (its x and z quaternion components negated, exactly
     * `FSJointState::reflectRotation`) and stored on the target as the
     * delta that reproduces it against the target's base. False on an
     * unknown joint name. The target keeps its own position/scale deltas.
     */
    fun mirrorJointTo(subjectId: Uuid, fromJoint: String, toJoint: String, base: Map<String, JointPose>): Boolean {
        if (!AvatarSkeleton.isKnown(fromJoint) || !AvatarSkeleton.isKnown(toJoint)) return false
        val sourceTarget = targetRotation(subjectId, fromJoint, base) ?: return false
        val mirrored = Quat(-sourceTarget.x, sourceTarget.y, -sourceTarget.z, sourceTarget.w)
        return setTargetRotation(subjectId, toJoint, mirrored, base)
    }

    /**
     * Copy [fromJoint]'s current posed rotation onto [toJoint]
     * (Firestorm's `cloneRotationFrom`). False on an unknown joint name.
     */
    fun cloneJointTo(subjectId: Uuid, fromJoint: String, toJoint: String, base: Map<String, JointPose>): Boolean {
        if (!AvatarSkeleton.isKnown(fromJoint) || !AvatarSkeleton.isKnown(toJoint)) return false
        val sourceTarget = targetRotation(subjectId, fromJoint, base) ?: return false
        return setTargetRotation(subjectId, toJoint, sourceTarget, base)
    }

    /**
     * Exchange two joints' current posed rotations (Firestorm's
     * `swapRotationWith`). False on an unknown joint name.
     */
    fun swapJoints(subjectId: Uuid, aJoint: String, bJoint: String, base: Map<String, JointPose>): Boolean {
        if (!AvatarSkeleton.isKnown(aJoint) || !AvatarSkeleton.isKnown(bJoint)) return false
        val aTarget = targetRotation(subjectId, aJoint, base) ?: return false
        val bTarget = targetRotation(subjectId, bJoint, base) ?: return false
        val s = session(subjectId)
        s.pushUndo()
        var next = s.overrides
        next = updateOverride(next, aJoint) { it.copy(rotationDelta = rotationDeltaFor(bTarget, baseRotation(aJoint, base))) }
        next = updateOverride(next, bJoint) { it.copy(rotationDelta = rotationDeltaFor(aTarget, baseRotation(bJoint, base))) }
        s.setOverrides(next)
        return true
    }

    /** The joint's current target rotation (base + delta), or null on an unknown name. */
    private fun targetRotation(subjectId: Uuid, jointName: String, base: Map<String, JointPose>): Quat? {
        if (!AvatarSkeleton.isKnown(jointName)) return null
        val override = sessions[subjectId]?.overrides?.get(jointName)
        val baseRot = baseRotation(jointName, base)
        return if (override == null) baseRot
        else if (override.zeroBase) override.rotationDelta
        else override.rotationDelta * baseRot
    }

    /** Store the delta that makes [jointName]'s target [target] against its base. */
    private fun setTargetRotation(subjectId: Uuid, jointName: String, target: Quat, base: Map<String, JointPose>): Boolean {
        val s = session(subjectId)
        s.pushUndo()
        s.setOverrides(updateOverride(s.overrides, jointName) { it.copy(rotationDelta = rotationDeltaFor(target, baseRotation(jointName, base))) })
        return true
    }

    /** The delta that turns [baseRot] into [target]: `target * inverse(baseRot)`. */
    private fun rotationDeltaFor(target: Quat, baseRot: Quat): Quat = target * baseRot.inversed()

    /** The joint's base rotation: the blended pose, else the skeleton rest rotation. */
    private fun baseRotation(jointName: String, base: Map<String, JointPose>): Quat =
        base[jointName]?.rotation ?: restRotation(jointName)

    /** The joint's base position: the blended pose, else the skeleton rest position. */
    private fun basePosition(jointName: String, base: Map<String, JointPose>): Vec3 =
        base[jointName]?.position ?: restPosition(jointName)

    /**
     * Pose every bone at its rest rotation — Firestorm's T-pose
     * (`setAllRotationsToZeroAndClearUndo`, rotations only, collision
     * volumes untouched). The delta per bone is `rest * inverse(base)`,
     * so the posed result equals the rest pose whatever animation is
     * playing underneath. Bones already at rest get no entry. The undo
     * queue is cleared, as in Firestorm.
     */
    fun toRest(subjectId: Uuid, base: Map<String, JointPose>) {
        val s = session(subjectId)
        val next = LinkedHashMap(s.overrides)
        for (bone in AvatarSkeleton.BONE_TABLE) {
            val rest = restRotation(bone.name)
            val delta = rest * baseRotation(bone.name, base).inversed()
            next[bone.name] = (next[bone.name] ?: JointOverride()).copy(rotationDelta = delta)
            if (next[bone.name]!!.isIdentity && !next[bone.name]!!.zeroBase) next.remove(bone.name)
        }
        s.setOverrides(next)
        // Firestorm clears the undo queue on T-pose — a T-pose is a fresh
        // start, not an edit, so there is nothing to undo back to.
        s.clearUndo()
    }

    /**
     * The posed map for [subjectId]: [base] (the player's blended pose)
     * with this subject's overrides applied, each joint approaching its
     * target exponentially (time constant [INTERPOLATION_TIME] seconds,
     * snap when the residual is below [CLOSE_ENOUGH]). Returns [base]
     * unchanged — the same map — when the subject has no session, no
     * overrides and no interpolation left to run, so idle callers pay
     * nothing and U-31 bounds stay byte-identical.
     */
    fun posedPose(subjectId: Uuid, base: Map<String, JointPose>, now: Double): Map<String, JointPose> {
        val s = sessions[subjectId] ?: return base
        if (s.overrides.isEmpty() && s.current.isEmpty()) return base
        val last = s.lastTime
        val dt = if (last == null) Double.MAX_VALUE else (now - last).coerceAtLeast(0.0)
        // A first call (or a clock jump) applies the target outright.
        val factor = if (dt == Double.MAX_VALUE) 1.0 else 1.0 - exp(-dt / INTERPOLATION_TIME)
        val snap = (1.0 - factor) < CLOSE_ENOUGH
        val names = LinkedHashSet<String>()
        names.addAll(base.keys)
        names.addAll(s.overrides.keys)
        names.addAll(s.current.keys)
        val nextCurrent = LinkedHashMap<String, JointPose>()
        val out = LinkedHashMap<String, JointPose>(base)
        for (name in names) {
            val baseJoint = JointPose(baseRotation(name, base), basePosition(name, base))
            val target = targetJoint(s.overrides[name], baseJoint)
            val cur = s.current[name] ?: baseJoint
            val moved = if (snap) target else approach(cur, target, factor.toFloat())
            val override = s.overrides[name]
            if (override == null && moved == baseJoint) {
                // Settled back to the base: drop the interpolation entry.
                continue
            }
            nextCurrent[name] = moved
            out[name] = moved
        }
        s.current = nextCurrent
        s.lastTime = now
        return out
    }

    /** The target joint for an override on top of a base joint (rotation/position; scale has no channel). */
    private fun targetJoint(override: JointOverride?, baseJoint: JointPose): JointPose {
        if (override == null) return baseJoint
        val rotation = if (override.zeroBase) override.rotationDelta else override.rotationDelta * baseJoint.rotation
        val position = override.positionDelta?.let { (baseJoint.position ?: Vec3.ZERO) + it } ?: baseJoint.position
        return JointPose(rotation, position)
    }

    /** One interpolation step toward [target]: nlerp for rotation, linear for position. */
    private fun approach(cur: JointPose, target: JointPose, factor: Float): JointPose {
        val rotation = if (factor >= 1f) target.rotation else KeyframeMotion.nlerp(factor, cur.rotation, target.rotation)
        val position = when {
            cur.position == null && target.position == null -> null
            target.position == null -> cur.position
            cur.position == null -> target.position
            factor >= 1f -> target.position
            else -> Vec3(
                cur.position.x + (target.position.x - cur.position.x) * factor,
                cur.position.y + (target.position.y - cur.position.y) * factor,
                cur.position.z + (target.position.z - cur.position.z) * factor,
            )
        }
        return JointPose(rotation, position)
    }

    /**
     * Capture the animations currently posing [subjectId] (Firestorm's
     * `FSPoseState::captureMotionStates`): one [MotionState] per playing
     * animation, with `lastUpdateTime` = how long it has played.
     * [playingStartedAt] maps animation id → player-clock start time, from
     * `AnimationPlayer.playingStartedAt`. The capture replaces any earlier
     * one; it is what [savePose] writes.
     */
    fun captureMotionStates(subjectId: Uuid, playingStartedAt: Map<Uuid, Double>, now: Double) {
        val states = playingStartedAt.entries.sortedBy { it.value }.mapIndexed { i, (id, startedAt) ->
            MotionState(id, now - startedAt, captureOrder = 0, inLayerOrder = i)
        }
        session(subjectId).setMotionStates(states)
    }

    /**
     * The pose save record (Firestorm's `savePosingState`, Linkpoint's own
     * versioned LLSD form — the six headers name no filename or inventory
     * location, so the record is a caller-supplied value; persistence is
     * the shell's, per-account like U-51/U-52).
     *
     * ```
     * { "format": "linkpoint-pose", "version": 1, "delta_save": true,
     *   "joints": [ { "name": ..., "rotation": [x, y, z, w],
     *                 "position": [x, y, z], "scale": [x, y, z],
     *                 "zero_base": false } ... ],
     *   "motion_states": [ { "motion": "<uuid>", "last_update_time": ...,
     *                        "capture_order": 0, "in_layer_order": 0,
     *                        "joint_numbers": [] } ... ] }
     * ```
     *
     * Rotations are the stored deltas (a delta-save, always — the
     * overrides ARE deltas, so the record holds only the user's novel
     * work, Firestorm's own reason for delta saves). Joints with no
     * override are absent. `motion_states` is whatever the last
     * [captureMotionStates] recorded (empty when never captured).
     */
    fun savePose(subjectId: Uuid): Map<String, Any?> {
        val s = sessions[subjectId]
        val joints = (s?.overrides ?: emptyMap()).entries.sortedBy { it.key }.map { (name, o) ->
            val m = LinkedHashMap<String, Any?>()
            m["name"] = name
            m["rotation"] = listOf(o.rotationDelta.x.toDouble(), o.rotationDelta.y.toDouble(), o.rotationDelta.z.toDouble(), o.rotationDelta.w.toDouble())
            o.positionDelta?.let { m["position"] = listOf(it.x.toDouble(), it.y.toDouble(), it.z.toDouble()) }
            o.scaleDelta?.let { m["scale"] = listOf(it.x.toDouble(), it.y.toDouble(), it.z.toDouble()) }
            m["zero_base"] = o.zeroBase
            m
        }
        val states = (s?.motionStates ?: emptyList()).map { st ->
            mapOf<String, Any?>(
                "motion" to st.motionId.toString(),
                "last_update_time" to st.lastUpdateTime,
                "capture_order" to st.captureOrder,
                "in_layer_order" to st.inLayerOrder,
                "joint_numbers" to st.jointNumbersAnimated,
            )
        }
        return mapOf(
            "format" to POSE_FORMAT,
            "version" to POSE_VERSION,
            "delta_save" to true,
            "joints" to joints,
            "motion_states" to states,
        )
    }

    /**
     * Load a pose record onto [subjectId] (Firestorm's `loadPosingState` /
     * `restoreMotionStates`). Returns false and applies nothing when the
     * record is not a pose (wrong format, unknown version, malformed
     * joint/motion entries); unknown joint names are skipped, not failed.
     * A record without a `version` is read as a legacy absolute pose
     * (Firestorm's pre-format-version-4 rule: absolutes); version 1 is
     * read as deltas. The load is one undoable change.
     */
    fun loadPose(subjectId: Uuid, record: Map<String, Any?>, base: Map<String, JointPose>): Boolean {
        if (record["format"] != POSE_FORMAT) return false
        val version = (record["version"] as? Number)?.toInt()
        val absolute = version == null
        if (!absolute && version != POSE_VERSION) return false
        val jointList = (record["joints"] as? List<*>) ?: return false
        val parsed = LinkedHashMap<String, JointOverride>()
        for (raw in jointList) {
            val entry = raw as? Map<*, *> ?: return false
            val name = entry["name"] as? String ?: return false
            if (!AvatarSkeleton.isKnown(name)) continue
            // Rotation/position/scale are optional when absent (a joint
            // entry may carry only one channel); present-but-malformed
            // fails the whole load.
            val rotation = if (entry.containsKey("rotation")) (entry["rotation"] as? List<*>)?.let { vec4(it) } ?: return false else Quat.IDENTITY
            val position = if (entry.containsKey("position")) (entry["position"] as? List<*>)?.let { vec3(it) } ?: return false else null
            val scale = if (entry.containsKey("scale")) (entry["scale"] as? List<*>)?.let { vec3(it) } ?: return false else null
            val zeroBase = entry["zero_base"] as? Boolean ?: false
            val override = if (absolute) {
                val delta = rotation * baseRotation(name, base).inversed()
                val posDelta = position?.let { it - basePosition(name, base) }
                val scaleDelta = scale?.let { it - restScale(name) }
                JointOverride(delta, posDelta, scaleDelta, zeroBase)
            } else {
                JointOverride(rotation, position, scale, zeroBase)
            }
            if (!override.isIdentity || override.zeroBase) parsed[name] = override
        }
        val stateList = (record["motion_states"] as? List<*>) ?: emptyList<Any?>()
        val states = ArrayList<MotionState>()
        for (raw in stateList) {
            val entry = raw as? Map<*, *> ?: return false
            val motion = (entry["motion"] as? String)?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: return false
            val time = num(entry["last_update_time"]) ?: return false
            val order = (entry["capture_order"] as? Number)?.toInt() ?: return false
            val inLayer = (entry["in_layer_order"] as? Number)?.toInt() ?: return false
            val numbers = (entry["joint_numbers"] as? List<*>)?.map { (it as? Number)?.toInt() ?: return false } ?: return false
            states.add(MotionState(motion, time, order, inLayer, numbers))
        }
        val s = session(subjectId)
        s.pushUndo()
        s.setOverrides(parsed)
        s.setMotionStates(states)
        return true
    }

    private fun num(v: Any?): Double? = when (v) {
        is Number -> v.toDouble()
        else -> null
    }

    private fun vec3(list: List<*>): Vec3? {
        if (list.size != 3) return null
        val x = num(list[0]) ?: return null
        val y = num(list[1]) ?: return null
        val z = num(list[2]) ?: return null
        return Vec3(x.toFloat(), y.toFloat(), z.toFloat())
    }

    private fun vec4(list: List<*>): Quat? {
        if (list.size != 4) return null
        val x = num(list[0]) ?: return null
        val y = num(list[1]) ?: return null
        val z = num(list[2]) ?: return null
        val w = num(list[3]) ?: return null
        return Quat(x.toFloat(), y.toFloat(), z.toFloat(), w.toFloat())
    }

    companion object {
        /** Firestorm's interpolation time constant (fsposingmotion.h:235): joints decay toward targets at 0.25 s. */
        const val INTERPOLATION_TIME: Double = 0.25

        /** Firestorm's `closeEnough` (fsposingmotion.h:206): snap when the residual is below 1e-6. */
        const val CLOSE_ENOUGH: Double = 1e-6

        /** Undone changes kept per session (Firestorm keeps a deque per joint; this core keeps whole-map snapshots). */
        const val MAX_UNDO: Int = 64

        /** This core's pose save format marker. */
        const val POSE_FORMAT: String = "linkpoint-pose"

        /** The save format version written by [savePose]; older (absent) versions load as absolutes. */
        const val POSE_VERSION: Int = 1

        /** A joint's rest rotation: the skeleton table, via the viewer's maya XYZ order. */
        fun restRotation(jointName: String): Quat {
            val bone = AvatarSkeleton.bone(jointName)
            if (bone != null) return mayaQuatXyz(bone.rot)
            val volume = AvatarSkeleton.collisionVolume(jointName)
            if (volume != null) return mayaQuatXyz(volume.rot)
            return Quat.IDENTITY
        }

        /** A joint's rest position: the skeleton table. */
        fun restPosition(jointName: String): Vec3 {
            val bone = AvatarSkeleton.bone(jointName)
            if (bone != null) return bone.pos
            val volume = AvatarSkeleton.collisionVolume(jointName)
            if (volume != null) return volume.pos
            return Vec3.ZERO
        }

        /** A joint's rest scale: the skeleton table (1,1,1 unless the table says otherwise). */
        fun restScale(jointName: String): Vec3 {
            val bone = AvatarSkeleton.bone(jointName)
            if (bone != null) return bone.scale
            val volume = AvatarSkeleton.collisionVolume(jointName)
            if (volume != null) return volume.scale
            return Vec3(1f, 1f, 1f)
        }
    }
}

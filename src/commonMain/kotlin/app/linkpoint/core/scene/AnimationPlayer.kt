package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** One motion instance on a subject: the decoded animation, when it started, and when it was told to stop. */
data class RunningMotion(
    val animation: KeyframeAnimation,
    /** Seconds on the player's clock at activation. */
    val startedAt: Double,
    /** Seconds on the player's clock when the stop was requested, or null while running. */
    val stoppedAt: Double? = null,
)

/** One joint's blended pose: a rotation, and a position only when some contributing motion keys positions. */
data class JointPose(val rotation: Quat, val position: Vec3?)

/**
 * Blends running motions into one pose per joint, the official viewer's
 * rule (`LLJointStateBlender` in llpose.cpp, verified against the React
 * port in the avatar kit's O4 note,
 * `animation/motion-controller-blend-weight-verification.md`):
 *
 * - per joint, contributions are ordered by priority (descending), then
 *   by activation time (newest first — the viewer's active-motion list
 *   is front-loaded with the newest motion);
 * - at most [MAX_JOINT_STATES] contributions per joint per frame;
 * - each channel (rotation, position) is a running weighted average
 *   with the running weight sum capped at 1.0: the first contributor
 *   copies outright at any weight, later contributors blend in at
 *   `w_new / min(1, sum + w_new)`, and once the sum reaches 1.0 later
 *   contributors add nothing. A motion's weight is relative between
 *   motions, never an absolute fade toward rest — the one place the
 *   React port diverges (its raw weighted position sum) is NOT copied.
 *   (The O4 note's position *table* transposes the two-motion shares
 *   against its own quoted llpose.cpp formula and its "same normalised
 *   average" rule; the formula governs here.)
 *
 * Additive blending is out of scope: no `.anim` file can be additive
 * (the decoder clamps base priority below ADDITIVE_PRIORITY, and
 * LLKeyframeMotion's blend type is always NORMAL_BLEND).
 */
object AnimationBlending {
    const val MAX_JOINT_STATES: Int = 6

    private data class Contribution(
        val priority: Int,
        val startedAt: Double,
        val rotation: Quat?,
        val position: Vec3?,
        val weight: Float,
    )

    /** The blended pose of [running] at [now] (player-clock seconds), keyed by canonical joint name. */
    fun samplePose(running: List<RunningMotion>, now: Double): Map<String, JointPose> {
        val byJoint = HashMap<String, MutableList<Contribution>>()
        for (motion in running) {
            val stoppedFor = motion.stoppedAt?.let { (now - it).toFloat() } ?: -1f
            val timing = KeyframeMotion.animationTiming(motion.animation, (now - motion.startedAt).toFloat(), stoppedFor)
            if (timing.weight <= 0f) continue
            for (joint in motion.animation.joints) {
                val rotation = KeyframeMotion.sampleRotation(joint, timing.time)
                val position = KeyframeMotion.samplePosition(joint, timing.time)
                if (rotation == null && position == null) continue
                val priority =
                    if (joint.priority == KeyframeMotion.USE_MOTION_PRIORITY) motion.animation.basePriority else joint.priority
                byJoint.getOrPut(joint.name) { ArrayList() }.add(
                    Contribution(priority, motion.startedAt, rotation, position, timing.weight),
                )
            }
        }
        val out = HashMap<String, JointPose>()
        for ((name, list) in byJoint) {
            list.sortWith(compareByDescending<Contribution> { it.priority }.thenByDescending { it.startedAt })
            var rotAcc: Quat? = null
            var rotSum = 0f
            var posAcc: Vec3? = null
            var posSum = 0f
            for (c in list.take(MAX_JOINT_STATES)) {
                if (c.rotation != null && rotSum < 1f) {
                    val acc = rotAcc
                    if (acc == null) {
                        rotAcc = c.rotation; rotSum = c.weight
                    } else {
                        val newSum = minOf(1f, rotSum + c.weight)
                        rotAcc = KeyframeMotion.nlerp(rotSum / newSum, c.rotation, acc)
                        rotSum = newSum
                    }
                }
                if (c.position != null && posSum < 1f) {
                    val acc = posAcc
                    if (acc == null) {
                        posAcc = c.position; posSum = c.weight
                    } else {
                        val newSum = minOf(1f, posSum + c.weight)
                        val u = posSum / newSum
                        posAcc = Vec3(
                            c.position.x + (acc.x - c.position.x) * u,
                            c.position.y + (acc.y - c.position.y) * u,
                            c.position.z + (acc.z - c.position.z) * u,
                        )
                        posSum = newSum
                    }
                }
            }
            out[name] = JointPose(rotAcc ?: Quat.IDENTITY, posAcc)
        }
        return out
    }
}

/**
 * Per-subject animation playback state: the core's
 * `processAnimationStateChanges` equivalent, fed by AvatarAnimation
 * messages (through [ViewerSession]) and sampled by renderers.
 *
 * Semantics follow the wire state machine (avatar kit vectors B10) and
 * mirror the React port's `AvatarAnimator`, whose shape the kit
 * verified: the signaled list replaces the subject's set wholesale; a
 * changed AnimSequenceID restarts that animation; an ID that disappears
 * eases out over its easeOut instead of cutting; zero UUIDs are
 * skipped; a failed asset load is retried after [RETRY_AFTER_SECONDS],
 * at most [MAX_RETRIES] times, while the animation is still wanted.
 *
 * Animations are fetched by Uuid through the injected [loader] — the
 * session wires it to [AnimationFetcher] (the ViewerAsset cap). The 118
 * built-in animations are ordinary grid assets under this rule; nothing
 * is bundled. Subjects are any Uuid: avatars and Animesh objects share
 * one player, as in the port.
 *
 * [clock] returns seconds (monotonic); tests inject a fake.
 */
class AnimationPlayer(
    private val loader: suspend (Uuid) -> KeyframeAnimation?,
    private val scope: CoroutineScope,
    private val clock: () -> Double,
) {
    /** One wanted animation from a signaled list: its ID and the AnimSequenceID it arrived with. */
    data class Request(val id: Uuid, val sequenceId: Int)

    private sealed interface Slot {
        val sequenceId: Int
        val startedAt: Double
    }

    private data class Pending(
        override val sequenceId: Int,
        override val startedAt: Double,
    ) : Slot

    private data class Entry(
        val id: Uuid,
        override val sequenceId: Int,
        val animation: KeyframeAnimation,
        override val startedAt: Double,
        val stoppedAt: Double?,
    ) : Slot

    private class LoadEntry(val deferred: Deferred<KeyframeAnimation?>, var failedAt: Double?)

    private val lock = SynchronizedObject()
    private val cache = HashMap<Uuid, LoadEntry>()
    private val running = HashMap<Uuid, HashMap<Uuid, Slot>>()
    private val wanted = HashMap<Uuid, Map<Uuid, Request>>()
    private val retries = HashMap<String, Int>()

    /** Preload and cache an animation asset without playing it on any subject. */
    fun preload(id: Uuid) {
        load(id)
    }

    /** Drop cached load state for [id] so the next request fetches fresh bytes immediately. */
    fun invalidate(id: Uuid) {
        synchronized(lock) { cache.remove(id) }
    }

    private fun load(id: Uuid): Deferred<KeyframeAnimation?> {
        synchronized(lock) {
            val cached = cache[id]
            if (cached != null && (cached.failedAt == null || clock() - cached.failedAt!! < RETRY_AFTER_SECONDS)) {
                return cached.deferred
            }
            val result = kotlinx.coroutines.CompletableDeferred<KeyframeAnimation?>()
            val entry = LoadEntry(result, null)
            cache[id] = entry
            scope.launch {
                val anim = try {
                    loader(id)
                } catch (e: Exception) {
                    null
                }
                if (anim == null) {
                    synchronized(lock) { if (cache[id] === entry) entry.failedAt = clock() }
                }
                result.complete(anim)
            }
            return result
        }
    }

    /** A failed download is asked for again while the animation is still wanted, up to [MAX_RETRIES] times. */
    private fun retryLater(subjectId: Uuid, id: Uuid, sequenceId: Int) {
        val key = "$subjectId:$id"
        synchronized(lock) {
            val attempts = (retries[key] ?: 0) + 1
            if (attempts > MAX_RETRIES) {
                retries.remove(key)
                return
            }
            retries[key] = attempts
        }
        scope.launch {
            delay(((RETRY_AFTER_SECONDS + 0.1) * 1000).toLong())
            val request = synchronized(lock) {
                val req = wanted[subjectId]?.get(id)
                if (req == null || req.sequenceId != sequenceId || running[subjectId]?.containsKey(id) == true) null else req
            } ?: return@launch
            val current = synchronized(lock) { wanted[subjectId]?.values?.toList() } ?: return@launch
            if (current.any { it.id == request.id }) setAnimations(subjectId, current)
        }
    }

    /**
     * Replace the set of animations [subjectId] is running (one
     * AvatarAnimation list). New IDs start now, a changed sequence ID
     * restarts, disappeared IDs ease out.
     */
    fun setAnimations(subjectId: Uuid, animations: List<Request>) {
        val now = clock()
        val toLoad = ArrayList<Triple<Uuid, Int, Double>>()
        synchronized(lock) {
            val current = running.getOrPut(subjectId) { HashMap() }
            val newWanted = LinkedHashMap<Uuid, Request>()
            for (a in animations) {
                if (a.id.mostSignificantBits != 0L || a.id.leastSignificantBits != 0L) newWanted[a.id] = a
            }
            wanted[subjectId] = newWanted

            val it = current.entries.iterator()
            while (it.hasNext()) {
                val (id, slot) = it.next()
                if (!newWanted.containsKey(id)) {
                    when (slot) {
                        is Pending -> it.remove()
                        is Entry -> if (slot.stoppedAt == null) {
                            current[id] = slot.copy(stoppedAt = now)
                        }
                    }
                }
            }
            for ((id, request) in newWanted) {
                val existing = current[id]
                if (existing != null && existing.sequenceId == request.sequenceId &&
                    !(existing is Entry && existing.stoppedAt != null)
                ) {
                    continue
                }
                current[id] = Pending(request.sequenceId, now)
                toLoad.add(Triple(id, request.sequenceId, now))
            }
        }
        for ((id, sequenceId, startedAt) in toLoad) {
            val deferred = load(id)
            scope.launch {
                val anim = deferred.await()
                var retry = false
                synchronized(lock) {
                    val slot = running[subjectId]?.get(id)
                    if (anim == null) {
                        if (slot is Pending && slot.sequenceId == sequenceId) {
                            running[subjectId]?.remove(id)
                            retry = true
                        }
                    } else if (slot is Pending && slot.sequenceId == sequenceId) {
                        running[subjectId]?.set(id, Entry(id, sequenceId, anim, slot.startedAt, null))
                        retries.remove("$subjectId:$id")
                    }
                }
                if (retry) retryLater(subjectId, id, sequenceId)
            }
        }
    }

    /** Blended joint pose for [subjectId] at [now]; empty when nothing is running. Finished motions drop out. */
    fun pose(subjectId: Uuid, now: Double = clock()): Map<String, JointPose> {
        val live = ArrayList<RunningMotion>()
        synchronized(lock) {
            val current = running[subjectId] ?: return emptyMap()
            val it = current.entries.iterator()
            while (it.hasNext()) {
                val slot = it.next().value
                if (slot !is Entry) continue
                if (slot.stoppedAt != null && now - slot.stoppedAt >= maxOf(slot.animation.easeOut.toDouble(), 0.001)) {
                    it.remove()
                    continue
                }
                if (!slot.animation.loop && slot.stoppedAt == null && now - slot.startedAt >= slot.animation.duration) {
                    continue // finished: the joint falls back to lower-priority motion / rest
                }
                live.add(RunningMotion(slot.animation, slot.startedAt, slot.stoppedAt))
            }
        }
        return AnimationBlending.samplePose(live, now)
    }

    /** The animations currently loaded and playing (or easing out) on [subjectId]. */
    fun playing(subjectId: Uuid): Set<Uuid> = synchronized(lock) {
        running[subjectId]?.values?.filterIsInstance<Entry>()?.map { it.id }?.toSet() ?: emptySet()
    }

    /**
     * When each animation on [subjectId] started, in player-clock seconds
     * (pending loads included, keyed by animation id). U-53 reads this for
     * the poser's motion-state capture (`Poser.captureMotionStates`):
     * `lastUpdateTime` is `now - startedAt`.
     */
    fun playingStartedAt(subjectId: Uuid): Map<Uuid, Double> = synchronized(lock) {
        running[subjectId]?.entries?.associate { (id, slot) -> id to slot.startedAt } ?: emptyMap()
    }

    /** True while [subjectId] has any animation that still changes its pose. */
    fun isAnimating(subjectId: Uuid): Boolean = synchronized(lock) {
        val current = running[subjectId] ?: return false
        val now = clock()
        current.values.any { slot ->
            when (slot) {
                is Pending -> true
                is Entry ->
                    slot.animation.loop || slot.stoppedAt != null ||
                        now - slot.startedAt < slot.animation.duration + slot.animation.easeOut
            }
        }
    }

    fun remove(subjectId: Uuid) {
        synchronized(lock) {
            running.remove(subjectId)
            wanted.remove(subjectId)
            retries.keys.removeAll { it.startsWith("$subjectId:") }
        }
    }

    fun clear() {
        synchronized(lock) {
            running.clear()
            wanted.clear()
            retries.clear()
        }
    }

    fun subjects(): Set<Uuid> = synchronized(lock) { running.keys.toSet() }

    companion object {
        /** A failed download is retried after this many seconds (an unknown animation is not hammered every message). */
        const val RETRY_AFTER_SECONDS: Double = 30.0

        /** A download that fails is tried again this many times before waiting to be signaled again. */
        const val MAX_RETRIES: Int = 3
    }
}

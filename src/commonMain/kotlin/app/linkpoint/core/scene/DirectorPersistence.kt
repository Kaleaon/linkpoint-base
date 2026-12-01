package app.linkpoint.core.scene

import app.linkpoint.base.Uuid

/**
 * Director persistence (§14 U-66 (13), D66.5): the core-owned LLSD map
 * format `linkpoint-director` v1, the same record form as
 * `linkpoint-pose` v1 ([Poser.savePose] / [Poser.loadPose]) — the shell
 * owns the per-account file, the core owns the format. The shell
 * serializes the record (e.g. via [app.linkpoint.core.llsd.Llsd]).
 *
 * ```
 * { "format": "linkpoint-director", "version": 1, "name": ...,
 *   "curve": "catmull_rom" | "straight", "even_speed": bool,
 *   "smooth_start_end": bool, "picture_format": "16:9" | ...,
 *   "dof": { "aperture": <num|null>, "focus_mode": "lock_target" | "distance",
 *            "focus_distance": <num|null> },
 *   "isolation": { "mode": "everything" | "self_only" | "chosen",
 *                  "targets": ["<uuid>"...], "background": "live" | "flat",
 *                  "key_color": "#00FF00" },
 *   "keyframes": [ { "id": ..., "time": ..., "position": [x, y, z],
 *                    "rotation": [x, y, z, w], "fov": ..., "duration": ...,
 *                    "stop": bool,
 *                    "lock": { "kind": "avatar" | "object", "id": "<uuid>",
 *                              "joint": "head" | ... } | null } ... ] }
 * ```
 *
 * The picture format is `picture_format` here (not `format` — the
 * record's own `format` names the format itself, the Poser precedent;
 * the shell's track JSON (§2) calls it `format`, and the shell maps
 * between the two). Positions are GLOBAL (D66.1). Load is all-or-
 * nothing: a malformed record returns null and applies nothing.
 */
object DirectorPersistence {
    const val FORMAT: String = "linkpoint-director"
    const val VERSION: Int = 1

    fun saveTrack(track: DirectorTrack): Map<String, Any?> {
        val keyframes = track.keyframes.map { kf ->
            val m = LinkedHashMap<String, Any?>()
            m["id"] = kf.id
            m["time"] = kf.timeSeconds
            m["position"] = listOf(kf.position.x.toDouble(), kf.position.y.toDouble(), kf.position.z.toDouble())
            m["rotation"] = listOf(kf.rotation.x.toDouble(), kf.rotation.y.toDouble(), kf.rotation.z.toDouble(), kf.rotation.w.toDouble())
            m["fov"] = kf.fovRadians.toDouble()
            m["duration"] = kf.durationSeconds
            m["stop"] = kf.stop
            kf.lock?.let { lock ->
                val lm = LinkedHashMap<String, Any?>()
                lm["kind"] = lock.kind.name.lowercase()
                lm["id"] = lock.id.toString()
                lock.joint?.let { lm["joint"] = it.label }
                m["lock"] = lm
            }
            m
        }
        val dof = LinkedHashMap<String, Any?>()
        track.lens.aperture?.let { dof["aperture"] = it.toDouble() }
        dof["focus_mode"] = track.lens.focusMode.name.lowercase()
        track.lens.focusDistance?.let { dof["focus_distance"] = it.toDouble() }
        val isolation = mapOf<String, Any?>(
            "mode" to track.isolation.mode.name.lowercase(),
            "targets" to track.isolation.targets.map { it.toString() },
            "background" to track.isolation.background.name.lowercase(),
            "key_color" to track.isolation.keyColor,
        )
        return mapOf(
            "format" to FORMAT,
            "version" to VERSION,
            "name" to track.name,
            "curve" to track.curve.name.lowercase(),
            "even_speed" to track.evenSpeed,
            "smooth_start_end" to track.smoothStartEnd,
            "picture_format" to track.format.label,
            "dof" to dof,
            "isolation" to isolation,
            "keyframes" to keyframes,
        )
    }

    /**
     * Loads a track record. Returns null (and applies nothing — the
     * caller keeps its own track) when the record is not a Director
     * track (wrong format, unknown version, malformed keyframe/lock).
     * Unknown keys are ignored; unknown enum values fail the load.
     */
    fun loadTrack(record: Map<String, Any?>): DirectorTrack? {
        if (record["format"] != FORMAT) return null
        val version = (record["version"] as? Number)?.toInt() ?: return null
        if (version != VERSION) return null
        val name = record["name"] as? String ?: return null
        val curve = when ((record["curve"] as? String)?.lowercase()) {
            "catmull_rom" -> DirectorCurve.CATMULL_ROM
            "straight" -> DirectorCurve.STRAIGHT
            null -> DirectorCurve.CATMULL_ROM
            else -> return null
        }
        val evenSpeed = record["even_speed"] as? Boolean ?: false
        val smoothStartEnd = record["smooth_start_end"] as? Boolean ?: false
        val format = when (record["picture_format"] as? String) {
            null -> DirectorFormat.SIXTEEN_NINE
            else -> DirectorFormat.entries.firstOrNull { it.label == record["picture_format"] } ?: return null
        }
        val lens = parseLens(record["dof"] as? Map<*, *>) ?: return null
        val isolation = parseIsolation(record["isolation"] as? Map<*, *>) ?: return null
        val keyframeList = (record["keyframes"] as? List<*>) ?: return null
        val keyframes = ArrayList<DirectorKeyframe>()
        for (raw in keyframeList) {
            val entry = raw as? Map<*, *> ?: return null
            keyframes += parseKeyframe(entry) ?: return null
        }
        val track = DirectorTrack(name, keyframes, curve, evenSpeed, smoothStartEnd, format, lens, isolation)
        if (!track.isValid()) return null
        return track
    }

    private fun parseLens(raw: Map<*, *>?): DirectorLens? {
        if (raw == null) return DirectorLens()
        val aperture = (raw["aperture"] as? Number)?.toFloat()
        val focusMode = when ((raw["focus_mode"] as? String)?.lowercase()) {
            null, "lock_target" -> DirectorFocusMode.LOCK_TARGET
            "distance" -> DirectorFocusMode.DISTANCE
            else -> return null
        }
        val focusDistance = (raw["focus_distance"] as? Number)?.toFloat()
        return DirectorLens(aperture, focusMode, focusDistance)
    }

    private fun parseIsolation(raw: Map<*, *>?): DirectorIsolation? {
        if (raw == null) return DirectorIsolation()
        val mode = when ((raw["mode"] as? String)?.lowercase()) {
            null, "everything" -> DirectorIsolationMode.EVERYTHING
            "self_only" -> DirectorIsolationMode.SELF_ONLY
            "chosen" -> DirectorIsolationMode.CHOSEN
            else -> return null
        }
        val targets = ArrayList<Uuid>()
        for (t in (raw["targets"] as? List<*>) ?: emptyList<Any?>()) {
            val id = (t as? String)?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: return null
            targets += id
        }
        val background = when ((raw["background"] as? String)?.lowercase()) {
            null, "live" -> DirectorBackground.LIVE
            "flat" -> DirectorBackground.FLAT
            else -> return null
        }
        val keyColor = raw["key_color"] as? String ?: "#00FF00"
        return DirectorIsolation(mode, targets, background, keyColor)
    }

    private fun parseKeyframe(entry: Map<*, *>): DirectorKeyframe? {
        val id = entry["id"] as? String ?: Uuid.random().toString()
        val time = num(entry["time"]) ?: return null
        val position = (entry["position"] as? List<*>)?.let { vec3(it) } ?: return null
        val rotation = (entry["rotation"] as? List<*>)?.let { vec4(it) } ?: return null
        val fov = num(entry["fov"])?.toFloat() ?: CameraPreset.DEFAULT_FOV_RADIANS
        val duration = num(entry["duration"]) ?: DirectorKeyframe.DEFAULT_SEGMENT_SECONDS
        val stop = entry["stop"] as? Boolean ?: false
        val lock = when (val rawLock = entry["lock"]) {
            null -> null
            is Map<*, *> -> parseLock(rawLock) ?: return null
            else -> return null
        }
        return DirectorKeyframe(id, time, position, rotation, fov, duration, stop, lock)
    }

    private fun parseLock(raw: Map<*, *>): DirectorLockTarget? {
        val kind = when ((raw["kind"] as? String)?.lowercase()) {
            "avatar" -> DirectorLockTarget.Kind.AVATAR
            "object" -> DirectorLockTarget.Kind.OBJECT
            else -> return null
        }
        val id = (raw["id"] as? String)?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: return null
        val joint = when (val j = (raw["joint"] as? String)?.lowercase()) {
            null -> null
            else -> DirectorJoint.entries.firstOrNull { it.label == j } ?: return null
        }
        val target = DirectorLockTarget(kind, id, joint)
        return if (target.isWellFormed()) target else null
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
}

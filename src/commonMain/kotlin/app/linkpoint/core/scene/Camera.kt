package app.linkpoint.core.scene

import app.linkpoint.core.mode.CameraOffset
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Camera presets + camera state (U-61) — the CORE half.
 *
 * The official viewer's camera presets, modelled on the viewer's own
 * preset files (`indra/newview/app_settings/camera/{Front,Rear,Side}.xml`
 * at cf586871) plus Penny Patton's over-the-shoulder variants (Inara
 * tutorial table), and the LEAP-style read-out of the camera for scripts
 * and tools (see [LeapCameraApi]). The shells are follow-up — the native
 * shells read this state and drive the renderer; the core owns the
 * preset values, the resolve math, the settings format, and the reply
 * shape. No renderer, Filament, or platform code lives here.
 *
 * ## Convention
 *
 * Offsets are in the avatar's frame: **x = forward axis (negative =
 * behind the avatar), y = side (positive = left), z = up**. Verified
 * against the official files: Rear (-3, 0, 0.75) sits behind the avatar,
 * Front (2.2, 0, 0) in front of it, and the Rear file's own comment
 * says "x-axis is forward" for its focus offset (1, 0, 1). The base's
 * [CameraOffset] values already follow this convention verbatim
 * (Rear -3.0 = ViewerMode Extended `cameraOffsetRearView`).
 *
 * ## Resolve math (official viewer 26.5.1, `llagentcamera.cpp`,
 * `LLAgentCamera::calcCameraPositionTargetGlobal`)
 *
 * ```
 * local_camera_offset = mCameraZoomFraction * getCameraOffsetInitial() * camera_offset_scale
 * ```
 *
 * The camera offset is the preset's cameraOffset × zoomFraction ×
 * offsetScale, rotated into the avatar's facing frame; the focus is the
 * avatar root position + the preset's focus offset, rotated into the
 * facing frame, **unscaled** (no scale key exists for the focus offset).
 * The camera looks at the focus point. Known delta: the viewer's live
 * camera adds `mThirdPersonHeadOffset` to the frame centre; the core has
 * no avatar drawable, so [CameraPreset.resolve] starts from the avatar
 * root position and the shell refines with head height.
 *
 * ## What the preset files do NOT carry
 *
 * No near/far value (none invented); `CameraOffsetBuild` (-6, 0, 6) is a
 * global build-mode offset identical in all three files, not a per-preset
 * value; `AvatarSitRotation` is the identity quaternion in all three;
 * `TrackFocusObject` is 1 in all three. None of those are in
 * [CameraPreset]. The file-level `PresetCameraActive` value "Default" is
 * a leftover — the settings default is "Rear View" (per §14 U-61 and the
 * official settings default).
 *
 * ## Open gaps (not faked)
 *
 * Kokua's extra presets (Left, Right, Top, FPS, Nearer) are unpinned —
 * the Kokua dev tree has no `app_settings/camera` directory, no
 * `llfloatercamerapresets.cpp`, and zero "Nearer" code-search hits, so
 * their values are not in this chunk; a follow-up pins them from a
 * Kokua 6.4.2-era tree or RLV defaults. The orbit controller is
 * [OrbitController] (U-66). The LEAP transport (child process,
 * stdin/stdout LLSD pumps) does not exist in core — [LeapCameraApi] is
 * the compatibility read-out surface.
 */

/** Which camera mode the camera is in. Mouselook is a mode, not a preset (D56.4). */
enum class CameraMode {
    /** Third-person follow camera — the preset-resolvable mode. */
    ThirdPerson,
    /** First-person camera at the avatar's head. */
    Mouselook,
    /** Free-fly camera (not attached to the avatar). */
    Flycam,
    /** Orbit camera around a focus point — see [OrbitController] (U-66). */
    Orbit,
}

/**
 * The camera's state of record: position and focus in agent (region)
 * coordinates, orientation as a quaternion, vertical field of view in
 * radians, and the mode. The shell drives this for mouselook / flycam /
 * orbit; presets resolve into it for third person.
 *
 * `rotation` maps +X (the view forward axis, matching AgentUpdate's
 * "camera at the origin looking along +X") onto the focus direction —
 * see [CameraState.lookAt].
 */
data class CameraState(
    val position: Vec3,
    val rotation: Quat,
    val focus: Vec3,
    val fovRadians: Float,
    val mode: CameraMode,
) {
    companion object {
        /**
         * The quaternion rotating +X onto the [target] direction from
         * [eye], with +Z mapped onto the [up] component (up = (0,0,1)
         * unless the view is near-vertical, where (0,1,0) is used).
         * Degenerate (eye == target) returns identity. The convention is
         * verified numerically by the tests: `q.rotate(+X)` must equal
         * the normalized focus direction.
         */
        fun lookAt(eye: Vec3, target: Vec3, up: Vec3 = Vec3(0f, 0f, 1f)): Quat {
            val forward = target - eye
            if (forward.length() < 1e-6f) return Quat.IDENTITY
            val f = forward.normalized()
            val up0 = if (abs(f.z) > 0.999f) Vec3(0f, 1f, 0f) else up
            // Orthonormal basis: x = forward, z = up component, y = left.
            val z = (up0 - f * f.dot(up0)).normalized()
            val y = z.cross(f)
            // Rotation matrix with columns [f | y | z], Shepperd's method.
            val m00 = f.x; val m01 = y.x; val m02 = z.x
            val m10 = f.y; val m11 = y.y; val m12 = z.y
            val m20 = f.z; val m21 = y.z; val m22 = z.z
            val trace = m00 + m11 + m22
            return when {
                trace > 0f -> {
                    val s = sqrt(trace + 1f) * 2f
                    Quat((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
                }
                m00 > m11 && m00 > m22 -> {
                    val s = sqrt(1f + m00 - m11 - m22) * 2f
                    Quat(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
                }
                m11 > m22 -> {
                    val s = sqrt(1f + m11 - m00 - m22) * 2f
                    Quat((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
                }
                else -> {
                    val s = sqrt(1f + m22 - m00 - m11) * 2f
                    Quat((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
                }
            }
        }

        /**
         * The zero-roll look-at with [rollRadians] composed onto it
         * (U-66, F368.4 — Aurora's Director keyframes keep "the full
         * rotation with its roll"): a roll quaternion about the view
         * forward axis, applied after the look-at. Roll 0 reproduces
         * [lookAt] exactly. The roll never changes the forward
         * direction — it rotates the up around it.
         */
        fun lookAt(eye: Vec3, target: Vec3, rollRadians: Float): Quat {
            val base = lookAt(eye, target)
            if (rollRadians == 0f) return base
            val forward = base.rotate(Vec3(1f, 0f, 0f))
            return Quat.aroundAxis(forward, rollRadians) * base
        }
    }

    /**
     * Returns this state with [rollRadians] composed onto its rotation
     * (U-66): the view turns around its own forward axis; position,
     * focus and fov are unchanged.
     */
    fun withRoll(rollRadians: Float): CameraState {
        if (rollRadians == 0f) return this
        val forward = rotation.rotate(Vec3(1f, 0f, 0f))
        return copy(rotation = Quat.aroundAxis(forward, rollRadians) * rotation)
    }

    /** The state's roll around its view-forward axis, in radians (U-66; 0 for a zero-roll look-at). */
    fun rollRadians(): Float = rollOf(rotation)
}

/**
 * The roll of a camera rotation around its view-forward axis, in
 * radians (U-66, D66.15): the angle between the world-up projected
 * onto the plane perpendicular to the forward direction and the
 * rotation's own up projected the same way. Positive = right-hand
 * rotation about the forward axis. Round-trips
 * `CameraState.lookAt(eye, target, roll)` for non-vertical views.
 */
fun rollOf(rotation: Quat): Float {
    val forward = rotation.rotate(Vec3(1f, 0f, 0f)).normalized()
    val up = rotation.rotate(Vec3(0f, 0f, 1f))
    val worldUp = if (abs(forward.z) > 0.999f) Vec3(0f, 1f, 0f) else Vec3(0f, 0f, 1f)
    val ref = (worldUp - forward * forward.dot(worldUp)).normalized()
    val measured = (up - forward * forward.dot(up)).normalized()
    val cross = ref.cross(measured)
    return atan2(cross.dot(forward), ref.dot(measured))
}

/**
 * One camera preset: the values the official viewer's preset files carry.
 *
 * @param name the preset name as the viewer shows it ("Rear View", …);
 *   the active preset is stored by name in [CameraPresetSettings].
 * @param cameraOffset offset from the focus point, avatar frame, metres
 *   — x = forward (negative = behind), y = side, z = up.
 * @param focusOffset offset from the avatar root position, avatar frame,
 *   metres — same axes; unscaled by [offsetScale] and [zoomFraction].
 * @param fovRadians vertical field of view, radians — the official
 *   `CameraAngle`, 60° by default.
 * @param offsetScale `CameraOffsetScale` — scales the camera offset only.
 * @param zoomFraction `CameraZoomFraction` — the zoom fraction the preset
 *   was saved at; multiplies the camera offset with [offsetScale].
 */
data class CameraPreset(
    val name: String,
    val cameraOffset: CameraOffset,
    val focusOffset: CameraOffset,
    val fovRadians: Float = DEFAULT_FOV_RADIANS,
    val offsetScale: Float = DEFAULT_OFFSET_SCALE,
    val zoomFraction: Float = DEFAULT_ZOOM_FRACTION,
) {
    /**
     * Resolves the preset into a [CameraState] for an avatar at
     * [avatarPosition] facing [avatarRotation] — the viewer's
     * third-person math (see the file KDoc): focus = avatar position +
     * rotated focus offset; camera = focus + rotated camera offset ×
     * zoomFraction × offsetScale; the camera looks at the focus.
     */
    fun resolve(avatarPosition: Vec3, avatarRotation: Quat): CameraState {
        val focus = avatarPosition + avatarRotation.rotate(focusOffset.toVec3())
        val offset = avatarRotation.rotate(cameraOffset.toVec3() * (zoomFraction * offsetScale))
        val position = focus + offset
        return CameraState(
            position = position,
            rotation = CameraState.lookAt(position, focus),
            focus = focus,
            fovRadians = fovRadians,
            mode = CameraMode.ThirdPerson,
        )
    }

    private fun CameraOffset.toVec3() = Vec3(x, y, z)

    companion object {
        /** The official `CameraAngle` — 60° in radians (F32 value from the preset files). */
        const val DEFAULT_FOV_RADIANS: Float = 1.047197551f
        /** The official `CameraOffsetScale` default. */
        const val DEFAULT_OFFSET_SCALE: Float = 1.0f
        /** The official `CameraZoomFraction` from the preset files. */
        const val DEFAULT_ZOOM_FRACTION: Float = 0.90322577953338623f

        /** The default active preset — the official `PresetCameraActive` default. */
        const val DEFAULT_ACTIVE_NAME: String = "Rear View"

        /** Front View — official preset file `Front.xml` at cf586871. */
        val FRONT: CameraPreset = CameraPreset(
            name = "Front View",
            cameraOffset = CameraOffset(2.2f, 0.0f, 0.0f),
            focusOffset = CameraOffset(0.0f, 0.0f, 0.0f),
        )

        /** Rear View — official preset file `Rear.xml` at cf586871. */
        val REAR: CameraPreset = CameraPreset(
            name = "Rear View",
            cameraOffset = CameraOffset(-3.0f, 0.0f, 0.75f),
            focusOffset = CameraOffset(1.0f, 0.0f, 1.0f),
        )

        /** Side View — official preset file `Side.xml` at cf586871. */
        val SIDE: CameraPreset = CameraPreset(
            name = "Side View",
            cameraOffset = CameraOffset(-1.0f, 0.7f, 0.5f),
            focusOffset = CameraOffset(1.5f, 0.7f, 1.0f),
        )

        /** Over the shoulder, left — Penny Patton (Inara tutorial), scale 1.5. */
        val OVER_SHOULDER_LEFT: CameraPreset = CameraPreset(
            name = "Over the Shoulder — Left",
            cameraOffset = CameraOffset(-2.0f, 0.4f, -0.2f),
            focusOffset = CameraOffset(0.9f, 0.7f, 0.2f),
            offsetScale = 1.5f,
        )

        /** Over the shoulder, centre — Penny Patton (Inara tutorial), scale 1.5. */
        val OVER_SHOULDER_CENTRE: CameraPreset = CameraPreset(
            name = "Over the Shoulder — Centre",
            cameraOffset = CameraOffset(-2.0f, 0.0f, -0.2f),
            focusOffset = CameraOffset(0.9f, 0.0f, 0.2f),
            offsetScale = 1.5f,
        )

        /** Over the shoulder, right — Penny Patton (Inara tutorial), scale 1.5. */
        val OVER_SHOULDER_RIGHT: CameraPreset = CameraPreset(
            name = "Over the Shoulder — Right",
            cameraOffset = CameraOffset(-2.0f, -0.4f, -0.2f),
            focusOffset = CameraOffset(0.9f, -0.7f, 0.2f),
            offsetScale = 1.5f,
        )

        /** The six value-pinned built-ins (3 official + 3 Penny Patton). */
        val BUILT_INS: List<CameraPreset> = listOf(
            FRONT, REAR, SIDE,
            OVER_SHOULDER_LEFT, OVER_SHOULDER_CENTRE, OVER_SHOULDER_RIGHT,
        )

        /** Looks a built-in up by name (exact, then case-insensitive). */
        fun builtInByName(name: String): CameraPreset? =
            BUILT_INS.firstOrNull { it.name == name }
                ?: BUILT_INS.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
}

/**
 * The camera preset settings: the active preset name plus the user's
 * custom presets. Per-account; the shell owns the file, the core owns
 * the format (D56.5 pattern).
 *
 * A custom may share a built-in's name — that replaces the built-in
 * (the official Save floater permits it); [reset] restores the
 * built-ins and drops the customs. Built-ins cannot be deleted, only
 * replaced and reset.
 */
data class CameraPresetSettings(
    val activeName: String = CameraPreset.DEFAULT_ACTIVE_NAME,
    val customs: List<CameraPreset> = emptyList(),
) {
    /** The active preset: custom override first, then built-in, then Rear View. */
    fun activePreset(): CameraPreset =
        customs.firstOrNull { it.name == activeName }
            ?: CameraPreset.builtInByName(activeName)
            ?: CameraPreset.REAR

    /** Looks any preset up by name (custom override first, then built-in). */
    fun presetByName(name: String): CameraPreset? =
        customs.firstOrNull { it.name == name }
            ?: CameraPreset.builtInByName(name)

    /** Stores a custom preset (replaces a custom of the same name, or a built-in by name). */
    fun withCustom(preset: CameraPreset): CameraPresetSettings =
        copy(customs = customs.filterNot { it.name == preset.name } + preset)

    /** Drops a custom preset by name; built-ins are unaffected. */
    fun withoutCustom(name: String): CameraPresetSettings =
        copy(customs = customs.filterNot { it.name == name })

    /** Restores the defaults: Rear View active, no customs. */
    fun reset(): CameraPresetSettings = DEFAULT

    /** Resolves the active preset for an avatar at [avatarPosition] facing [avatarRotation]. */
    fun resolve(avatarPosition: Vec3, avatarRotation: Quat): CameraState =
        activePreset().resolve(avatarPosition, avatarRotation)

    /** Serializes to the shell's per-account file format. */
    fun serialize(): String = buildString {
        appendLine("# linkpoint-camera-presets v1")
        appendLine("active=$activeName")
        for (preset in customs) {
            appendLine("[preset \"${preset.name}\"]")
            appendLine("camera_offset=${preset.cameraOffset.x},${preset.cameraOffset.y},${preset.cameraOffset.z}")
            appendLine("focus_offset=${preset.focusOffset.x},${preset.focusOffset.y},${preset.focusOffset.z}")
            appendLine("fov=${preset.fovRadians}")
            appendLine("offset_scale=${preset.offsetScale}")
            appendLine("zoom_fraction=${preset.zoomFraction}")
        }
    }

    companion object {
        val DEFAULT = CameraPresetSettings()

        /** The default camera state: Rear View at the origin, facing +X. */
        val DEFAULT_STATE: CameraState = DEFAULT.resolve(Vec3.ZERO, Quat.IDENTITY)

        /**
         * Parses the per-account file format. Tolerant by design: blank
         * lines, `#` comments and unknown keys are ignored; a missing or
         * unparseable value fails safe to its default — an unknown active
         * name fails safe to "Rear View", a bad number fails safe to the
         * preset default. A custom block with a blank name is dropped.
         */
        fun parse(text: String): CameraPresetSettings {
            var activeName = DEFAULT.activeName
            val customs = mutableListOf<CameraPreset>()
            var current: MutablePreset? = null
            fun flush() {
                val p = current ?: return
                if (p.name.isNotBlank()) customs += p.build()
                current = null
            }
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                if (line.startsWith("[preset")) {
                    flush()
                    val name = line.substringAfter('"', "").substringBefore('"', "")
                    current = MutablePreset(name)
                    continue
                }
                val eq = line.indexOf('=')
                if (eq < 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                val p = current
                if (p == null) {
                    when (key) {
                        "active" -> if (value.isNotBlank()) activeName = value
                    }
                } else {
                    when (key) {
                        "camera_offset" -> parseVec3(value)?.let { p.cameraOffset = it }
                        "focus_offset" -> parseVec3(value)?.let { p.focusOffset = it }
                        "fov" -> value.toFloatOrNull()?.let { p.fov = it }
                        "offset_scale" -> value.toFloatOrNull()?.let { p.offsetScale = it }
                        "zoom_fraction" -> value.toFloatOrNull()?.let { p.zoomFraction = it }
                    }
                }
            }
            flush()
            return CameraPresetSettings(activeName, customs)
        }

        private fun parseVec3(value: String): CameraOffset? {
            val parts = value.split(',').map { it.trim().toFloatOrNull() ?: return null }
            if (parts.size != 3) return null
            return CameraOffset(parts[0], parts[1], parts[2])
        }

        private class MutablePreset(val name: String) {
            var cameraOffset: CameraOffset = CameraOffset(-3.0f, 0.0f, 0.75f)
            var focusOffset: CameraOffset = CameraOffset(1.0f, 0.0f, 1.0f)
            var fov: Float = CameraPreset.DEFAULT_FOV_RADIANS
            var offsetScale: Float = CameraPreset.DEFAULT_OFFSET_SCALE
            var zoomFraction: Float = CameraPreset.DEFAULT_ZOOM_FRACTION

            fun build() = CameraPreset(name, cameraOffset, focusOffset, fov, offsetScale, zoomFraction)
        }
    }
}

package app.linkpoint.core.mode

/**
 * Simplified / onboarding mode (U-56, Scenegate) — the CORE half.
 *
 * Scenegate's mechanism, pinned from its own source (Apple-loop session
 * 297 survey, `session297-u56-survey.md`, F297.1): one `Mode` setting
 * (`simplified` / `extended`, default `simplified`, Persist 1) selecting
 * a whole alternate XUI tree at startup (`llappviewer.cpp:832-836`).
 * The XUI selection itself is shell-side — a shell layout decision made
 * at launch, not a core toggle. The core contribution is this file: the
 * mode enum, the per-mode defaults bundle the shell consumes, and the
 * first-run flag with its clear-on-first-login transition. The one
 * core-side wire behaviour is the [ModeDefaults.drawDistanceMeters],
 * which flows through the `agentUpdate` far value (F297.6) — without
 * that the simulator keeps streaming the full set regardless of what
 * the shell renders.
 *
 * Two claims in the design doc do NOT survive the settings file
 * (F297.3, F297.4) and are corrected here, not carried forward:
 * `RenderFarClip` is 256.0 in Scenegate AND the official viewer @
 * cf586871, so no shorter draw distance is a Scenegate fact — the
 * simplified 64 m value is this chunk's own choice (D56.1); and no
 * mouselook-on-login setting exists anywhere, so the first-person
 * default camera mode is a U-61 dependency, not a default this chunk
 * can set — the bundle carries only the camera TUNING the shell
 * applies (D56.4).
 *
 * Persistence is shell-owned (the per-account file, U-51 blacklist
 * precedent); core holds the in-memory state plus this line format
 * (D56.5). The mode and first-run flag survive disconnect/relog — they
 * are a per-account preference, not per-login state.
 */
enum class ViewerMode {
    Simplified,
    Extended;

    /** The defaults bundle the shell applies for this mode. */
    val defaults: ModeDefaults
        get() = when (this) {
            Simplified -> ModeDefaults(
                drawDistanceMeters = SIMPLIFIED_DRAW_DISTANCE_METERS,
                firstPersonAvatarVisible = true,
                cameraOffsetRearView = CameraOffset(-2.0f, 0.0f, -0.4f),
                cameraOffsetScale = 1.3f,
            )
            Extended -> ModeDefaults(
                drawDistanceMeters = EXTENDED_DRAW_DISTANCE_METERS,
                firstPersonAvatarVisible = false,
                cameraOffsetRearView = CameraOffset(-3.0f, 0.0f, 0.75f),
                cameraOffsetScale = 1.0f,
            )
        }

    /** The stored name: `simplified` / `extended` (Scenegate's values). */
    val storedName: String get() = name.lowercase()

    companion object {
        /**
         * Parses a stored mode name. Fails OPEN to [Extended] (D56.2):
         * `simplified` (case-insensitive, trimmed) is the only value that
         * selects Simplified; anything else — null, empty, unknown — is
         * Extended, so a corrupt stored value never silently strips
         * features from a user who had the full UI. This is the parse
         * rule, NOT the fresh-install default: a store with no preference
         * at all starts at [DEFAULT_MODE] (Simplified).
         */
        fun parse(value: String?): ViewerMode =
            if (value?.trim()?.lowercase() == "simplified") Simplified else Extended

        /** Fresh-install default (Scenegate's default, and the point of onboarding). */
        val DEFAULT_MODE: ViewerMode get() = Simplified

        /**
         * Simplified draw distance, metres (D56.1 — this chunk's choice,
         not a Scenegate fact). Half the base's `agentUpdate` far default
         (128f), double the official auto-tune floor
         (`AutoTuneRenderFarClipMin` 32.0 @ cf586871): a real reduction in
         what the sim streams, without going below the floor the official
         viewer itself treats as the minimum.
         */
        const val SIMPLIFIED_DRAW_DISTANCE_METERS: Float = 64f

        /** Extended draw distance, metres — today's `agentUpdate` far default, unchanged. */
        const val EXTENDED_DRAW_DISTANCE_METERS: Float = 128f
    }
}

/**
 * A third-person camera offset (x = forward axis — negative = behind the
 * avatar, y = side — positive = left, z = up), in metres. The values are
 * the official viewer's, verbatim from its preset files: Rear View
 * (-3.0, 0, 0.75), Front View (2.2, 0, 0), Side View (-1.0, 0.7, 0.5).
 */
data class CameraOffset(val x: Float, val y: Float, val z: Float)

/**
 * The per-mode defaults bundle the shell consumes.
 *
 * @param drawDistanceMeters the interest-list distance the simulator
 *   streams against — flows through the `agentUpdate` far value.
 * @param firstPersonAvatarVisible show the avatar below the neck while
 *   in mouselook (`FirstPersonAvatarVisible`: 1 in Scenegate, 0 in the
 *   official viewer @ cf586871).
 * @param cameraOffsetRearView the third-person rear-view offset
 *   (`CameraOffsetRearView`: Scenegate (-2.0, 0.0, -0.4) vs official
 *   (-3.0, 0.0, 0.75)).
 * @param cameraOffsetScale the third-person offset scale
 *   (`CameraOffsetScale`: 1.3 in Scenegate vs 1.0 official).
 */
data class ModeDefaults(
    val drawDistanceMeters: Float,
    val firstPersonAvatarVisible: Boolean,
    val cameraOffsetRearView: CameraOffset,
    val cameraOffsetScale: Float,
)

/**
 * The mode store's state: the active mode plus the first-run flag.
 *
 * @param firstRun true until the first successful login clears it
 *   (D56.3 — mirrors the official viewer's `FirstLoginThisInstall`
 *   semantics; the mode itself is untouched by the transition, so a
 *   new user stays Simplified until they flip the preference).
 */
data class ViewerModeState(
    val mode: ViewerMode = ViewerMode.DEFAULT_MODE,
    val firstRun: Boolean = true,
) {
    /** The defaults bundle for the active mode. */
    val defaults: ModeDefaults get() = mode.defaults

    /**
     * Serializes this state to the shell's per-account file format
     * (D56.5 — the shell owns the file, core owns the format):
     * ```
     * # linkpoint-viewer-mode v1
     * mode=simplified
     * first_run=false
     * ```
     */
    fun serialize(): String = buildString {
        appendLine("# linkpoint-viewer-mode v1")
        appendLine("mode=${mode.storedName}")
        appendLine("first_run=$firstRun")
    }

    companion object {
        /** A fresh store: Simplified mode, first run pending. */
        fun fresh(): ViewerModeState = ViewerModeState()

        /**
         * Parses the per-account file format. Tolerant by design:
         * blank lines, `#` comments and unknown keys are ignored; an
         * unknown or missing `mode` line parses per [ViewerMode.parse]
         * (fail-open to Extended); an unparseable `first_run` value
         * fails safe to true — show onboarding once rather than skip
         * it forever on a corrupt file.
         */
        fun parse(text: String): ViewerModeState {
            var mode: ViewerMode? = null
            var firstRun = true
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val eq = line.indexOf('=')
                if (eq < 0) continue
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                when (key) {
                    "mode" -> mode = ViewerMode.parse(value)
                    "first_run" -> firstRun = when (value.lowercase()) {
                        "true", "1" -> true
                        "false", "0" -> false
                        else -> true
                    }
                }
            }
            return ViewerModeState(mode = mode ?: ViewerMode.Extended, firstRun = firstRun)
        }
    }
}

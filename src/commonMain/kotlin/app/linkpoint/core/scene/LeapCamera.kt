package app.linkpoint.core.scene

/**
 * The LEAP-style camera API read-out (U-61) — the CORE half.
 *
 * Official viewer 26.5.1, `indra/newview/llagentlistener.cpp`:
 * `LLEventAPI("LLAgent", …)` exposes the op **`getCamera`**, which
 * requires a `["reply"]` pump name and replies with the camera position,
 * rotation, vertical field of view, and focus position — so scripts and
 * tools can read the camera:
 *
 * ```
 * position       [x, y, z]     camera position in agent coordinates
 * rotation       [x, y, z, w]  camera rotation quaternion
 * fov            real           vertical field of view, radians
 * focus_position [x, y, z]     camera focus in agent coordinates
 * ```
 *
 * The op lives in LLAgentListener, not in `llleaplistener.cpp` (which has
 * zero camera ops at cf586871 and at 26.5.1). `getCamera` exists at
 * cf586871 too — 26.5's note announced it, it is not 26.5-new in code.
 *
 * This file is the compatibility read-out surface only: given the
 * session's current [CameraState] it builds the exact reply map, and
 * [dispatch] answers the LLAgent/getCamera request. The LEAP transport
 * itself (the child process, stdin/stdout LLSD pumps, the `reply` pump
 * name from the request) does NOT exist in core — that is transport
 * follow-up; the caller routes the reply to the request's `reply` pump.
 * The set side — `setCameraParams` / `removeCameraParams` (follow-cam,
 * LSL-like params, permission-gated in LSL terms) — is not in this chunk.
 *
 * The reply is a core-LLSD map (`Map<String, Any?>` / `List<Any?>`,
 * reals as Double) per `core/llsd/Llsd.kt`.
 */
object LeapCameraApi {
    /** The event-API name the official viewer registers the camera ops under. */
    const val API_NAME: String = "LLAgent"

    /** The op that reads the camera. */
    const val OP_GET_CAMERA: String = "getCamera"

    /**
     * Builds the exact `getCamera` reply map for [state]: `position`,
     * `rotation` ([x, y, z, w]), `fov` (radians), `focus_position` —
     * all in agent coordinates, reals as Double.
     */
    fun getCameraReply(state: CameraState): Map<String, Any?> = mapOf(
        "position" to listOf(
            state.position.x.toDouble(), state.position.y.toDouble(), state.position.z.toDouble(),
        ),
        "rotation" to listOf(
            state.rotation.x.toDouble(), state.rotation.y.toDouble(),
            state.rotation.z.toDouble(), state.rotation.w.toDouble(),
        ),
        "fov" to state.fovRadians.toDouble(),
        "focus_position" to listOf(
            state.focus.x.toDouble(), state.focus.y.toDouble(), state.focus.z.toDouble(),
        ),
    )

    /**
     * Dispatches a LEAP-style request: returns the `getCamera` reply map
     * for [state] when [api] is "LLAgent" and [op] is "getCamera",
     * `null` for any other API or op (the caller routes unknown ops
     * elsewhere).
     */
    fun dispatch(api: String, op: String, state: CameraState): Map<String, Any?>? =
        if (api == API_NAME && op == OP_GET_CAMERA) getCameraReply(state) else null
}

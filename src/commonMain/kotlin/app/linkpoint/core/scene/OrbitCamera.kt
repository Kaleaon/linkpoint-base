package app.linkpoint.core.scene

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The orbit controller (§14 U-66, [CameraMode.Orbit] — the mode value
 * becomes a controller here; F368.2). Pure core math: the shell drives
 * it through `updateCameraState` with its own input (drag orbits around
 * the current focus, wheel dollies along the view axis, right-drag pans
 * the focus — spec §3.4); sensitivities are M3 shell tuning, not core.
 * A keyframe captured from orbit is an ordinary keyframe.
 *
 * Convention (Camera.kt): x = forward, y = left, z = up. Azimuth is
 * measured around +Z from +X; elevation above the focus plane.
 */
data class OrbitState(
    val focus: Vec3,
    /** Azimuth around +Z, radians. */
    val azimuthRadians: Float,
    /** Elevation above the focus plane, radians, clamped to ±89°. */
    val elevationRadians: Float,
    /** Distance from the focus, metres, clamped to ≥ 0.1. */
    val distanceMeters: Float,
)

class OrbitController(initial: OrbitState) {
    var state: OrbitState = initial
        private set

    /** Drag: orbit around the focus (azimuth + elevation). */
    fun orbit(dAzimuthRadians: Float, dElevationRadians: Float) {
        state = state.copy(
            azimuthRadians = state.azimuthRadians + dAzimuthRadians,
            elevationRadians = (state.elevationRadians + dElevationRadians)
                .coerceIn(-MAX_ELEVATION_RADIANS, MAX_ELEVATION_RADIANS),
        )
    }

    /** Wheel: dolly along the view axis (positive = farther). */
    fun dolly(dDistanceMeters: Float) {
        state = state.copy(
            distanceMeters = (state.distanceMeters + dDistanceMeters).coerceAtLeast(MIN_DISTANCE_METRES),
        )
    }

    /**
     * Right-drag: pan the focus in the camera-right / camera-up plane.
     * Positive [dRight] moves the focus to the camera's right (-Y, the
     * convention's left is +Y); positive [dUp] moves it up.
     */
    fun pan(dRight: Float, dUp: Float) {
        val cam = cameraState()
        val right = cam.rotation.rotate(Vec3(0f, -1f, 0f))
        val up = cam.rotation.rotate(Vec3(0f, 0f, 1f))
        state = state.copy(focus = state.focus + right * dRight + up * dUp)
    }

    /** The camera state for the current orbit state (mode Orbit, roll 0). */
    fun cameraState(fovRadians: Float = CameraPreset.DEFAULT_FOV_RADIANS): CameraState {
        val s = state
        val position = s.focus + Vec3(
            cos(s.elevationRadians) * cos(s.azimuthRadians) * s.distanceMeters,
            cos(s.elevationRadians) * sin(s.azimuthRadians) * s.distanceMeters,
            sin(s.elevationRadians) * s.distanceMeters,
        )
        return CameraState(
            position = position,
            rotation = CameraState.lookAt(position, s.focus),
            focus = s.focus,
            fovRadians = fovRadians,
            mode = CameraMode.Orbit,
        )
    }

    companion object {
        /** Elevation clamp: ±89° (never exactly vertical — lookAt's near-vertical fallback). */
        const val MAX_ELEVATION_RADIANS: Float = (89.0 * PI / 180.0).toFloat()
        /** Minimum orbit distance, metres. */
        const val MIN_DISTANCE_METRES: Float = 0.1f

        /** Builds an orbit state from a camera state: the focus is kept, the offset becomes azimuth/elevation/distance. */
        fun fromCameraState(state: CameraState): OrbitState {
            val offset = state.position - state.focus
            val distance = offset.length()
            val elevation = if (distance > 1e-6f) kotlin.math.asin((offset.z / distance).coerceIn(-1f, 1f)) else 0f
            val azimuth = kotlin.math.atan2(offset.y, offset.x)
            return OrbitState(state.focus, azimuth, elevation, distance.coerceAtLeast(MIN_DISTANCE_METRES))
        }
    }
}

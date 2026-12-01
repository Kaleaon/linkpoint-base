package app.linkpoint.core.scene

import app.linkpoint.core.mode.CameraOffset
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * U-61 camera preset + LEAP read-out tests (pure, commonTest): the
 * official preset values, the viewer resolve math, the lookAt
 * convention, the settings format round-trip, and the exact
 * `getCamera` reply shape.
 */
class CameraTest {
    private fun assertVecEquals(expected: Vec3, actual: Vec3, eps: Float = 1e-4f) {
        assertTrue(abs(expected.x - actual.x) <= eps, "x: expected $expected, got $actual")
        assertTrue(abs(expected.y - actual.y) <= eps, "y: expected $expected, got $actual")
        assertTrue(abs(expected.z - actual.z) <= eps, "z: expected $expected, got $actual")
    }

    // ---- Built-in values: the official preset files at cf586871 ----

    @Test fun officialRearPresetValues() {
        assertEquals("Rear View", CameraPreset.REAR.name)
        assertEquals(CameraOffset(-3.0f, 0.0f, 0.75f), CameraPreset.REAR.cameraOffset)
        assertEquals(CameraOffset(1.0f, 0.0f, 1.0f), CameraPreset.REAR.focusOffset)
        assertEquals(1.047197551f, CameraPreset.REAR.fovRadians)
        assertEquals(1.0f, CameraPreset.REAR.offsetScale)
        assertEquals(0.90322577953338623f, CameraPreset.REAR.zoomFraction)
    }

    @Test fun officialFrontPresetValues() {
        assertEquals(CameraOffset(2.2f, 0.0f, 0.0f), CameraPreset.FRONT.cameraOffset)
        assertEquals(CameraOffset(0.0f, 0.0f, 0.0f), CameraPreset.FRONT.focusOffset)
    }

    @Test fun officialSidePresetValues() {
        assertEquals(CameraOffset(-1.0f, 0.7f, 0.5f), CameraPreset.SIDE.cameraOffset)
        assertEquals(CameraOffset(1.5f, 0.7f, 1.0f), CameraPreset.SIDE.focusOffset)
    }

    @Test fun pennyPattonOverTheShoulderValues() {
        assertEquals(1.5f, CameraPreset.OVER_SHOULDER_LEFT.offsetScale)
        assertEquals(CameraOffset(-2.0f, 0.4f, -0.2f), CameraPreset.OVER_SHOULDER_LEFT.cameraOffset)
        assertEquals(CameraOffset(0.9f, 0.7f, 0.2f), CameraPreset.OVER_SHOULDER_LEFT.focusOffset)
        assertEquals(CameraOffset(-2.0f, 0.0f, -0.2f), CameraPreset.OVER_SHOULDER_CENTRE.cameraOffset)
        assertEquals(CameraOffset(0.9f, 0.0f, 0.2f), CameraPreset.OVER_SHOULDER_CENTRE.focusOffset)
        assertEquals(CameraOffset(-2.0f, -0.4f, -0.2f), CameraPreset.OVER_SHOULDER_RIGHT.cameraOffset)
        assertEquals(CameraOffset(0.9f, -0.7f, 0.2f), CameraPreset.OVER_SHOULDER_RIGHT.focusOffset)
        // FoV/zoom are the official defaults — the tutorial pins offsets + scale only.
        assertEquals(CameraPreset.DEFAULT_FOV_RADIANS, CameraPreset.OVER_SHOULDER_CENTRE.fovRadians)
        assertEquals(CameraPreset.DEFAULT_ZOOM_FRACTION, CameraPreset.OVER_SHOULDER_CENTRE.zoomFraction)
    }

    @Test fun builtInsAreSixPinnedPresets() {
        assertEquals(6, CameraPreset.BUILT_INS.size)
        assertEquals("Rear View", CameraPreset.DEFAULT_ACTIVE_NAME)
    }

    // ---- Resolve math: llagentcamera.cpp calcCameraPositionTargetGlobal ----

    @Test fun rearViewResolvesBehindTheAvatar() {
        // Avatar at (128, 128, 30), facing +X (identity rotation).
        // focus = avatar + (1, 0, 1) = (129, 128, 31)
        // camera = focus + (-3, 0, 0.75) * 0.90322577953338623 * 1.0
        val state = CameraPreset.REAR.resolve(Vec3(128f, 128f, 30f), Quat.IDENTITY)
        assertVecEquals(Vec3(129f, 128f, 31f), state.focus)
        val z = 0.90322577953338623f
        assertVecEquals(Vec3(129f - 3f * z, 128f, 31f + 0.75f * z), state.position)
        assertEquals(CameraPreset.DEFAULT_FOV_RADIANS, state.fovRadians)
        assertEquals(CameraMode.ThirdPerson, state.mode)
    }

    @Test fun frontViewResolvesInFrontOfTheAvatar() {
        val state = CameraPreset.FRONT.resolve(Vec3(128f, 128f, 30f), Quat.IDENTITY)
        // focus = avatar + (0,0,0); camera = focus + (2.2, 0, 0) * zoom
        assertVecEquals(Vec3(128f, 128f, 30f), state.focus)
        assertVecEquals(Vec3(128f + 2.2f * 0.90322577953338623f, 128f, 30f), state.position)
    }

    @Test fun resolveRotatesWithTheAvatar() {
        // Avatar facing -X (180° about Z): Rear View's behind becomes +X.
        val yaw = Quat.aroundZ(kotlin.math.PI.toFloat())
        val state = CameraPreset.REAR.resolve(Vec3(128f, 128f, 30f), yaw)
        // focus = avatar + rotate((1,0,1), 180°) = (127, 128, 31)
        assertVecEquals(Vec3(127f, 128f, 31f), state.focus)
        // camera = focus + rotate((-3,0,0.75), 180°) * zoom = focus + (3, 0, 0.75) * zoom
        val z = 0.90322577953338623f
        assertVecEquals(Vec3(127f + 3f * z, 128f, 31f + 0.75f * z), state.position)
    }

    @Test fun offsetScaleScalesTheCameraOffsetOnly() {
        // Penny Patton Centre, scale 1.5: camera offset scaled, focus offset not.
        val state = CameraPreset.OVER_SHOULDER_CENTRE.resolve(Vec3.ZERO, Quat.IDENTITY)
        assertVecEquals(Vec3(0.9f, 0.0f, 0.2f), state.focus)
        val s = 0.90322577953338623f * 1.5f
        assertVecEquals(Vec3(0.9f - 2.0f * s, 0.0f, 0.2f - 0.2f * s), state.position)
    }

    // ---- lookAt convention: rotation maps +X onto the focus direction ----

    @Test fun lookAtMapsForwardOntoFocusDirection() {
        val cases = listOf(
            Vec3(128f, 128f, 30f) to Vec3(129f, 128f, 31f),
            Vec3(0f, 0f, 0f) to Vec3(-2f, 1f, 0.5f),
            Vec3(10f, -5f, 22f) to Vec3(10f, -4f, 22f),
        )
        for ((eye, target) in cases) {
            val q = CameraState.lookAt(eye, target)
            val expected = (target - eye).normalized()
            assertVecEquals(expected, q.rotate(Vec3(1f, 0f, 0f)), 1e-5f)
            // The rotation is a proper rotation: unit length, +Z stays up-ish.
            val n = sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w)
            assertTrue(abs(n - 1f) < 1e-5f, "quaternion not unit: $n")
            assertTrue(q.rotate(Vec3(0f, 0f, 1f)).z > 0f, "up flipped for $eye -> $target")
        }
    }

    @Test fun lookAtDegenerateReturnsIdentity() {
        assertEquals(Quat.IDENTITY, CameraState.lookAt(Vec3(1f, 2f, 3f), Vec3(1f, 2f, 3f)))
    }

    @Test fun resolvedStateLooksAtItsFocus() {
        for (preset in CameraPreset.BUILT_INS) {
            val state = preset.resolve(Vec3(128f, 128f, 30f), Quat.aroundZ(0.7f))
            val expected = (state.focus - state.position).normalized()
            assertVecEquals(expected, state.rotation.rotate(Vec3(1f, 0f, 0f)), 1e-5f)
        }
    }

    // ---- Settings format ----

    @Test fun defaultSettingsAreRearViewWithNoCustoms() {
        val settings = CameraPresetSettings.DEFAULT
        assertEquals("Rear View", settings.activeName)
        assertTrue(settings.customs.isEmpty())
        assertEquals(CameraPreset.REAR, settings.activePreset())
    }

    @Test fun settingsRoundTrip() {
        val custom = CameraPreset(
            name = "My View",
            cameraOffset = CameraOffset(-2.5f, 0.3f, 0.1f),
            focusOffset = CameraOffset(0.8f, 0.3f, 0.4f),
            fovRadians = 1.2f, offsetScale = 1.25f, zoomFraction = 0.5f,
        )
        val settings = CameraPresetSettings(activeName = "My View", customs = listOf(custom))
        val parsed = CameraPresetSettings.parse(settings.serialize())
        assertEquals(settings, parsed)
        assertEquals(custom, parsed.activePreset())
    }

    @Test fun parseIsTolerant() {
        val parsed = CameraPresetSettings.parse(
            "# linkpoint-camera-presets v1\n" +
                "active=No Such Preset\n" +
                "bogus_key=whatever\n" +
                "[preset \"Broken\"]\n" +
                "camera_offset=not,a,number\n" +
                "fov=banana\n" +
                "[preset \"\"]\n" +
                "camera_offset=1,2,3\n",
        )
        // Unknown active name fails safe to Rear View; the broken custom
        // keeps the preset defaults; the blank-named block is dropped.
        assertEquals(CameraPreset.REAR, parsed.activePreset())
        assertEquals(1, parsed.customs.size)
        assertEquals("Broken", parsed.customs[0].name)
        assertEquals(CameraOffset(-3.0f, 0.0f, 0.75f), parsed.customs[0].cameraOffset)
        assertEquals(CameraPreset.DEFAULT_FOV_RADIANS, parsed.customs[0].fovRadians)
    }

    @Test fun customOverridesBuiltInByNameAndResetRestoresIt() {
        val custom = CameraPreset.REAR.copy(cameraOffset = CameraOffset(-5.0f, 0.0f, 1.0f))
        val settings = CameraPresetSettings.DEFAULT.withCustom(custom)
        assertEquals(custom, settings.presetByName("Rear View"))
        assertEquals(custom, settings.activePreset())
        val reset = settings.reset()
        assertEquals(CameraPreset.REAR, reset.activePreset())
        assertTrue(reset.customs.isEmpty())
    }

    @Test fun withoutCustomLeavesBuiltInsAlone() {
        val custom = CameraPreset.REAR.copy(cameraOffset = CameraOffset(-5.0f, 0.0f, 1.0f))
        val settings = CameraPresetSettings.DEFAULT.withCustom(custom)
        // Dropping the Rear View override restores the built-in.
        assertEquals(CameraPreset.REAR, settings.withoutCustom("Rear View").presetByName("Rear View"))
        // Dropping a different custom leaves the Rear View override intact.
        assertEquals(custom, settings.withoutCustom("Front View").presetByName("Rear View"))
    }

    @Test fun defaultStateIsRearViewAtTheOrigin() {
        val state = CameraPresetSettings.DEFAULT_STATE
        assertVecEquals(Vec3(1f, 0f, 1f), state.focus)
        val z = 0.90322577953338623f
        assertVecEquals(Vec3(1f - 3f * z, 0f, 1f + 0.75f * z), state.position)
        assertEquals(CameraMode.ThirdPerson, state.mode)
    }

    // ---- LEAP getCamera reply ----

    @Test fun leapGetCameraReplyShape() {
        val state = CameraState(
            position = Vec3(1f, 2f, 3f),
            rotation = Quat(0f, 0f, 0f, 1f),
            focus = Vec3(4f, 5f, 6f),
            fovRadians = 1.047197551f,
            mode = CameraMode.ThirdPerson,
        )
        val reply = LeapCameraApi.getCameraReply(state)
        // Exact keys, in the official viewer's reply: position, rotation, fov, focus_position.
        assertEquals(setOf("position", "rotation", "fov", "focus_position"), reply.keys)
        assertEquals(listOf(1.0, 2.0, 3.0), reply["position"])
        assertEquals(listOf(0.0, 0.0, 0.0, 1.0), reply["rotation"])
        assertEquals(1.047197551f.toDouble(), reply["fov"])
        assertEquals(listOf(4.0, 5.0, 6.0), reply["focus_position"])
    }

    @Test fun leapDispatchAnswersOnlyLLAgentGetCamera() {
        val state = CameraPresetSettings.DEFAULT_STATE
        assertNotNull(LeapCameraApi.dispatch("LLAgent", "getCamera", state))
        assertNull(LeapCameraApi.dispatch("LLAgent", "setCameraParams", state))
        assertNull(LeapCameraApi.dispatch("LLLeap", "getCamera", state))
        assertNull(LeapCameraApi.dispatch("", "", state))
    }
}

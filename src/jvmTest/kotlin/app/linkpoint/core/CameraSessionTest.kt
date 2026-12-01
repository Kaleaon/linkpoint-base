package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.mode.CameraOffset
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.scene.CameraMode
import app.linkpoint.core.scene.CameraPreset
import app.linkpoint.core.scene.CameraPresetSettings
import app.linkpoint.core.scene.CameraState
import app.linkpoint.core.scene.LeapCameraApi
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.Vec3
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * U-61 session-level tests (scripted socket only — no live sockets,
 * Joe's rule): the camera preset verbs, the live-camera drive, and the
 * LEAP `getCamera` read-out over the session's camera state.
 */
class CameraSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54321
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        @Volatile private var closed = false

        fun enqueue(bytes: ByteArray) = queue.add(bytes)
        override fun connect(host: String, port: Int) = Unit
        override fun send(bytes: ByteArray): Boolean {
            if (closed) return false
            sent.add(bytes.copyOf())
            return true
        }
        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            if (closed) return null
            val next = queue.poll() ?: run {
                Thread.sleep(2)
                return null
            }
            next.copyInto(buffer, endIndex = minOf(next.size, buffer.size))
            return ReceivedDatagram(minOf(next.size, buffer.size), remoteHost, remotePort)
        }
        override fun close() {
            closed = true
        }
    }

    private fun await(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private class Harness {
        lateinit var session: ViewerSession
        lateinit var socket: ScriptedSocket
    }

    private fun newSession(scope: CoroutineScope): Harness {
        val socket = ScriptedSocket()
        val http = FakeHttp { url, _ ->
            when (url) {
                "http://test/seed" -> HttpResponse(200, Llsd.toXml(emptyMap<String, Any?>()).encodeToByteArray())
                else -> HttpResponse(200, ByteArray(0))
            }
        }
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        val session = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
        return Harness().also { it.session = session; it.socket = socket }
    }

    private suspend fun connect(h: Harness) {
        h.socket.enqueue(
            PacketCodec.encode(1, PacketFlags.RELIABLE, Msg.AgentMovementComplete,
                app.linkpoint.core.net.WireWriter().uuid(agent).uuid(sessionId)
                    .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        h.session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = "http://test/seed",
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = emptyList(),
                inventoryRootId = root.toString(), mfaHash = null, raw = emptyMap(),
                inventorySkeleton = listOf(InventoryFolder(root, null, "My Inventory", 8, 1)),
            ),
        )
        await("region settled") { h.session.region.value?.position != null }
    }

    private fun <T> runSession(connected: Boolean = true, block: suspend (Harness) -> T): T = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val h = newSession(scope)
            if (connected) connect(h)
            block(h)
        } finally {
            scope.cancel()
        }
    }

    private fun assertVecEquals(expected: Vec3, actual: Vec3, eps: Float = 1e-4f) {
        assertTrue("x: expected $expected, got $actual", kotlin.math.abs(expected.x - actual.x) <= eps)
        assertTrue("y: expected $expected, got $actual", kotlin.math.abs(expected.y - actual.y) <= eps)
        assertTrue("z: expected $expected, got $actual", kotlin.math.abs(expected.z - actual.z) <= eps)
    }

    @Test fun defaultCameraStateIsRearViewAtTheOrigin() = runSession(connected = false) { h ->
        val state = h.session.cameraState.value
        assertEquals(CameraMode.ThirdPerson, state.mode)
        assertVecEquals(Vec3(1f, 0f, 1f), state.focus)
        assertEquals("Rear View", h.session.cameraPresetSettings.value.activeName)
    }

    @Test fun applyPresetResolvesAtTheRegionPosition() = runSession { h ->
        assertTrue(h.session.applyCameraPreset("Rear View"))
        val state = h.session.cameraState.value
        // Region position after AgentMovementComplete: (128, 128, 30).
        assertVecEquals(Vec3(129f, 128f, 31f), state.focus)
        val z = 0.90322577953338623f
        assertVecEquals(Vec3(129f - 3f * z, 128f, 31f + 0.75f * z), state.position)
        assertEquals("Rear View", h.session.cameraPresetSettings.value.activeName)
    }

    @Test fun applyUnknownPresetFails() = runSession { h ->
        assertFalse(h.session.applyCameraPreset("No Such Preset"))
        // The camera state is untouched by a failed apply.
        assertEquals(CameraMode.ThirdPerson, h.session.cameraState.value.mode)
    }

    @Test fun saveApplyDeleteAndResetCustomPreset() = runSession { h ->
        val custom = CameraPreset(
            name = "My View",
            cameraOffset = CameraOffset(-2.5f, 0.3f, 0.1f),
            focusOffset = CameraOffset(0.8f, 0.3f, 0.4f),
        )
        assertTrue(h.session.saveCameraPreset(custom))
        assertTrue(h.session.applyCameraPreset("My View"))
        assertEquals("My View", h.session.cameraPresetSettings.value.activeName)
        assertVecEquals(Vec3(128.8f, 128.3f, 30.4f), h.session.cameraState.value.focus)

        assertTrue(h.session.deleteCameraPreset("My View"))
        // Deleting the active custom falls back to the Rear View default.
        assertEquals("Rear View", h.session.cameraPresetSettings.value.activeName)
        assertFalse(h.session.applyCameraPreset("My View"))
    }

    @Test fun deleteBuiltInPresetFails() = runSession { h ->
        assertFalse(h.session.deleteCameraPreset("Rear View"))
        assertTrue(h.session.applyCameraPreset("Rear View"))
    }

    @Test fun resetRestoresRearViewAndDropsCustoms() = runSession { h ->
        h.session.saveCameraPreset(CameraPreset.REAR.copy(cameraOffset = CameraOffset(-5.0f, 0.0f, 1.0f)))
        h.session.applyCameraPreset("Rear View")
        assertVecEquals(Vec3(129f, 128f, 31f), h.session.cameraState.value.focus)
        h.session.resetCameraPresets()
        assertTrue(h.session.cameraPresetSettings.value.customs.isEmpty())
        assertEquals("Rear View", h.session.cameraPresetSettings.value.activeName)
        // The replaced default is restored: focus back to the stock Rear View.
        assertVecEquals(Vec3(129f, 128f, 31f), h.session.cameraState.value.focus)
        val z = 0.90322577953338623f
        assertVecEquals(Vec3(129f - 3f * z, 128f, 31f + 0.75f * z), h.session.cameraState.value.position)
    }

    @Test fun settingsFileRoundTripsThroughTheSession() = runSession { h ->
        h.session.saveCameraPreset(CameraPreset(name = "My View", cameraOffset = CameraOffset(-2.5f, 0.3f, 0.1f), focusOffset = CameraOffset(0.8f, 0.3f, 0.4f)))
        val text = h.session.cameraPresetSettingsText()
        assertTrue(text.startsWith("# linkpoint-camera-presets v1"))
        h.session.loadCameraPresetSettings(text)
        assertEquals("My View", h.session.cameraPresetSettings.value.customs.single().name)
        h.session.loadCameraPresetSettings(null)
        assertEquals(CameraPresetSettings.DEFAULT, h.session.cameraPresetSettings.value)
    }

    @Test fun updateCameraStateDrivesTheLiveCamera() = runSession { h ->
        val mouselook = CameraState(
            position = Vec3(128f, 128f, 31.5f),
            rotation = Quat.IDENTITY,
            focus = Vec3(129f, 128f, 31.5f),
            fovRadians = 1.047197551f,
            mode = CameraMode.Mouselook,
        )
        h.session.updateCameraState(mouselook)
        assertEquals(mouselook, h.session.cameraState.value)
        // The LEAP read-out answers from the live state, not the preset.
        val reply = h.session.leapCameraReply()
        assertEquals(listOf(128.0, 128.0, 31.5), reply["position"])
        assertEquals(listOf(129.0, 128.0, 31.5), reply["focus_position"])
    }

    @Test fun leapDispatchOverTheSessionState() = runSession { h ->
        h.session.applyCameraPreset("Side View")
        val reply = h.session.dispatchLeapCamera("LLAgent", "getCamera")
            ?: error("dispatch returned null for LLAgent/getCamera")
        assertEquals(setOf("position", "rotation", "fov", "focus_position"), reply.keys)
        assertEquals(1.047197551f.toDouble(), reply["fov"])
        assertNull(h.session.dispatchLeapCamera("LLAgent", "setCameraParams"))
        assertNull(h.session.dispatchLeapCamera("LLLeap", "getCamera"))
        // The dispatch matches the direct reply builder.
        assertEquals(LeapCameraApi.getCameraReply(h.session.cameraState.value), reply)
    }
}

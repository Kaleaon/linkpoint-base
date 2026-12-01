package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.macro.EnforcementDecision
import app.linkpoint.core.macro.MacroEnforcement
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.CameraPreset
import app.linkpoint.core.scene.CameraState
import app.linkpoint.core.scene.DirectorJoint
import app.linkpoint.core.scene.DirectorKeyframe
import app.linkpoint.core.scene.DirectorLockTarget
import app.linkpoint.core.scene.DirectorPlaybackState
import app.linkpoint.core.scene.DirectorTrack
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
 * Director end-to-end at the session level (U-66): track publish +
 * validation, keyframe capture, playback moving the camera, stop /
 * teleport / region-crossing ending playback, scrub, the live lock,
 * the RLVa gate, and the AgentUpdate camera centre following the
 * playback camera on the wire. Scripted socket only — no live sockets
 * (Joe's rule). The live grid leg (sampler + playback machine against
 * the local OpenSim) is in DESIGN.md.
 */
class DirectorSessionTest {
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

    private fun packet(seq: Int, id: Int, body: ByteArray) =
        PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

    private fun skeleton() = listOf(
        InventoryFolder(root, null, "My Inventory", 8, 1),
    )

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket): ViewerSession {
        val caps = mapOf<String, Any?>(
            "FetchInventoryDescendents2" to "http://test/fetch",
        )
        val http = FakeHttp { url, _ ->
            when {
                url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                url == "http://test/fetch" -> HttpResponse(200, Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray())
                else -> HttpResponse(200, ByteArray(0))
            }
        }
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
    }

    private suspend fun connect(session: ViewerSession, socket: ScriptedSocket) {
        socket.enqueue(
            packet(1, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = "http://test/seed",
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = emptyList(),
                inventoryRootId = root.toString(), mfaHash = null, raw = emptyMap(),
                inventorySkeleton = skeleton(),
            ),
        )
    }

    private fun kf(time: Double, x: Float, y: Float, duration: Double = 3.0, stop: Boolean = false): DirectorKeyframe {
        val pos = Vec3(x, y, 0f)
        return DirectorKeyframe(
            timeSeconds = time,
            position = pos,
            rotation = CameraState.lookAt(pos, pos + Vec3(1f, 0f, 0f)),
            fovRadians = CameraPreset.DEFAULT_FOV_RADIANS,
            durationSeconds = duration,
            stop = stop,
        )
    }

    private fun track() = DirectorTrack(
        name = "Test",
        keyframes = listOf(kf(0.0, 0f, 0f), kf(3.0, 0f, 10f), kf(6.0, 10f, 10f), kf(9.0, 10f, 0f, duration = 0.0)),
    )

    /** The camera centre of a sent AgentUpdate body. */
    private fun agentUpdateCameraOf(body: ByteArray): Vec3 {
        val r = WireReader(body)
        r.uuid(); r.uuid()
        repeat(3) { r.f32() } // body rotation (x, y, z; w implied)
        repeat(3) { r.f32() } // head rotation
        r.u8() // state
        val c = r.vec3()
        return Vec3(c[0], c[1], c[2])
    }

    private fun sentAgentUpdateCameras(socket: ScriptedSocket) =
        socket.sent.map { PacketCodec.decode(it) }
            .filter { it.messageId == Msg.AgentUpdate }
            .map { agentUpdateCameraOf(it.body) }

    @Test fun setDirectorTrackValidates() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertFalse(session.setDirectorTrack(track().copy(name = "")))
            assertNull(session.directorTrack.value)
            assertTrue(session.setDirectorTrack(track()))
            assertEquals("Test", session.directorTrack.value?.name)
            assertEquals(DirectorPlaybackState.IDLE, session.directorState.value)
        } finally {
            scope.cancel()
        }
    }

    @Test fun captureDirectorKeyframeAppends() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertFalse(session.captureDirectorKeyframe(3.0))
            assertTrue(session.setDirectorTrack(track()))
            assertTrue(session.captureDirectorKeyframe(4.5))
            assertEquals(listOf(0.0, 3.0, 4.5, 6.0, 9.0), session.directorTrack.value?.keyframes?.map { it.timeSeconds })
        } finally {
            scope.cancel()
        }
    }

    @Test fun playbackMovesTheCameraAndStopReturnsIt() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertTrue(session.setDirectorTrack(track()))
            val before = session.cameraState.value
            assertTrue(session.playDirectorTrack(startDelayMs = 0L))
            await("playback to start") { session.directorState.value == DirectorPlaybackState.PLAYING }
            await("camera to move along the track") { session.cameraState.value.position.y > 1f }
            assertTrue(session.directorFrameIndexAt(System.currentTimeMillis(), 30) >= 0)
            session.stopDirectorPlayback()
            assertEquals(DirectorPlaybackState.IDLE, session.directorState.value)
            assertEquals(before.position.x, session.cameraState.value.position.x, 1e-4f)
            assertEquals(before.position.y, session.cameraState.value.position.y, 1e-4f)
            assertEquals(before.position.z, session.cameraState.value.position.z, 1e-4f)
            assertEquals(-1L, session.directorFrameIndexAt(System.currentTimeMillis(), 30))
        } finally {
            scope.cancel()
        }
    }

    @Test fun scrubPublishesTheSampledView() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertTrue(session.setDirectorTrack(track()))
            assertTrue(session.scrubDirectorTo(4.5))
            val pos = session.cameraState.value.position
            assertEquals(5f, pos.x, 1e-3f)
            assertEquals(11.25f, pos.y, 1e-3f)
            assertEquals(0f, pos.z, 1e-3f)
        } finally {
            scope.cancel()
        }
    }

    @Test fun teleportSessionEndsPlayback() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertTrue(session.setDirectorTrack(track()))
            assertTrue(session.playDirectorTrack(startDelayMs = 0L))
            await("playback to start") { session.directorState.value == DirectorPlaybackState.PLAYING }
            session.startTeleportSession("Linkpoint Test")
            assertEquals(DirectorPlaybackState.IDLE, session.directorState.value)
        } finally {
            scope.cancel()
        }
    }

    @Test fun regionCrossingEndsPlayback() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertTrue(session.setDirectorTrack(track()))
            assertTrue(session.playDirectorTrack(startDelayMs = 0L))
            await("playback to start") { session.directorState.value == DirectorPlaybackState.PLAYING }
            // A second AgentMovementComplete with a new region handle.
            socket.enqueue(
                packet(2, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                    .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0x0001000000000000L).toByteArray()),
            )
            await("playback to end on the region crossing") { session.directorState.value == DirectorPlaybackState.IDLE }
        } finally {
            scope.cancel()
        }
    }

    @Test fun agentUpdateCameraCentreFollowsPlaybackCamera() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertTrue(session.setDirectorTrack(track()))
            assertTrue(session.playDirectorTrack(startDelayMs = 0L))
            await("playback to start") { session.directorState.value == DirectorPlaybackState.PLAYING }
            // The agent-update loop fires every 1 s while idle; give it
            // two sends during playback (the track is 9 s long).
            await("an AgentUpdate with the playback camera centre") {
                sentAgentUpdateCameras(socket).any { it.y < 100f && it.x > -1f && it.x < 11f }
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun liveLockSteersTowardSelf() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertTrue(session.setDirectorTrack(track()))
            // Park the camera at the track start (facing +X from (0,0,0)).
            assertTrue(session.scrubDirectorTo(0.0))
            val target = DirectorLockTarget(DirectorLockTarget.Kind.AVATAR, agent, DirectorJoint.HEAD)
            assertTrue(session.setDirectorLiveLock(target))
            await("the live lock to steer the camera at the target") {
                val state = session.cameraState.value
                val forward = state.rotation.rotate(Vec3(1f, 0f, 0f))
                val toTarget = (Vec3(128f, 128f, 31f) - state.position).normalized()
                forward.dot(toTarget) > 0.95f
            }
            assertTrue(session.setDirectorLiveLock(null))
        } finally {
            scope.cancel()
        }
    }

    @Test fun rlvaGateBlocksPlaybackAndScrub() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertTrue(session.setDirectorTrack(track()))
            val denying = object : MacroEnforcement {
                override fun check(action: String): EnforcementDecision =
                    EnforcementDecision.Deny("RLVa restricts the camera")
            }
            session.setMacroEnforcement(denying)
            assertFalse(session.playDirectorTrack(startDelayMs = 0L))
            assertEquals(DirectorPlaybackState.IDLE, session.directorState.value)
            assertFalse(session.scrubDirectorTo(4.5))
        } finally {
            scope.cancel()
        }
    }
}

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.LoginResult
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
import app.linkpoint.core.scene.DepthOfFieldSettings
import app.linkpoint.core.scene.PhotoSettings
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.ShadowDistanceSettings
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * U-53 end to end over a scripted socket (no real sockets — the standing
 * sandbox rule): the poser verbs drive the session's poser, the legacy
 * pose animation goes out as batched AgentAnimation toggles on the wire,
 * and the photo settings flow updates. The poser itself sends no wire
 * traffic — only the legacy pose path does (Firestorm's `FSPose`).
 */
class PoserSessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val poseAnim = Uuid(2001L, 1L)
    private val poseAnim2 = Uuid(2002L, 1L)

    /** A scripted [UdpSocket]: datagrams are queued by the test, sends are recorded. */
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

    /** Every (animation, start) toggle the session sent, in send order. */
    private fun sentToggles(socket: ScriptedSocket): List<Pair<Uuid, Boolean>> {
        val out = mutableListOf<Pair<Uuid, Boolean>>()
        for (bytes in socket.sent) {
            val decoded = PacketCodec.decode(bytes)
            if (decoded.messageId != Msg.AgentAnimation) continue
            val r = WireReader(decoded.body)
            r.uuid(); r.uuid()
            val count = r.u8()
            repeat(count) { out += r.uuid() to r.bool() }
        }
        return out
    }

    /** The number of AgentAnimation messages the session sent. */
    private fun sentAnimationMessages(socket: ScriptedSocket): Int =
        socket.sent.count { PacketCodec.decode(it).messageId == Msg.AgentAnimation }

    private fun awaitToggle(what: String, socket: ScriptedSocket, toggle: Pair<Uuid, Boolean>) =
        await(what) { sentToggles(socket).contains(toggle) }

    private suspend fun connect(session: ViewerSession, socket: ScriptedSocket) {
        socket.enqueue(
            packet(1, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = "",
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = emptyList(),
                inventoryRootId = null, mfaHash = null, raw = emptyMap(),
            ),
        )
    }

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket): ViewerSession {
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope, circuitFactory = { _, _, _ -> circuit })
    }

    private fun rotZ(degrees: Float): Quat {
        val half = degrees * (3.14159265f / 180f) / 2f
        return Quat(0f, 0f, kotlin.math.sin(half), kotlin.math.cos(half))
    }

    private fun close(a: Quat, b: Quat, eps: Float = 1e-5f): Boolean =
        abs(a.x - b.x) < eps && abs(a.y - b.y) < eps && abs(a.z - b.z) < eps && abs(a.w - b.w) < eps

    @Test fun legacyPoseAnimationSendsBatchedToggles() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            // Set a pose animation: one START toggle, one message.
            session.setLegacyPoseAnimation(poseAnim)
            awaitToggle("START(poseAnim)", socket, poseAnim to true)
            assertEquals(1, sentAnimationMessages(socket))
            assertEquals(poseAnim, session.legacyPoseAnimation())
            // Setting the same pose again sends nothing.
            session.setLegacyPoseAnimation(poseAnim)
            Thread.sleep(100)
            assertEquals(1, sentAnimationMessages(socket))
            // Changing pose: STOP(old) + START(new) in ONE batched message (FSPose::setPose).
            session.setLegacyPoseAnimation(poseAnim2)
            awaitToggle("STOP(poseAnim) on change", socket, poseAnim to false)
            assertTrue(sentToggles(socket).contains(poseAnim2 to true))
            assertEquals(2, sentAnimationMessages(socket))
            // Clearing: one STOP, then nothing more.
            session.setLegacyPoseAnimation(null)
            awaitToggle("STOP(poseAnim2) on clear", socket, poseAnim2 to false)
            assertEquals(3, sentAnimationMessages(socket))
            assertEquals(null, session.legacyPoseAnimation())
        } finally {
            scope.cancel()
        }
    }

    @Test fun posedPoseThroughTheSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertTrue(session.posedPose(agent).isEmpty())
            assertFalse(session.isPosing(agent))
            session.startPosing(agent)
            assertTrue(session.isPosing(agent))
            assertTrue(session.setPoserJointRotation(agent, "mPelvis", rotZ(30f)))
            val posed = session.posedPose(agent)
            assertTrue(close(rotZ(30f), posed["mPelvis"]!!.rotation))
            // Unknown joints are refused at the session layer too.
            assertFalse(session.setPoserJointRotation(agent, "not-a-joint", rotZ(30f)))
            assertFalse(session.setPoserJointPosition(agent, "not-a-joint", null))
            // Undo through the session: the override is gone (the rendered
            // joint is still interpolating back — that is Firestorm's 0.25 s
            // decay, not a stuck override). Stop: the pose is the player's again.
            assertTrue(session.undoPoserChange(agent))
            assertTrue(session.poser.session(agent).overrides.isEmpty())
            session.stopPosing(agent)
            assertFalse(session.isPosing(agent))
            assertTrue(session.posedPose(agent).isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun saveLoadPoseThroughTheSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.startPosing(agent)
            session.setPoserJointRotation(agent, "mPelvis", rotZ(25f))
            val xml = session.savePose(agent)
            assertTrue(xml.contains("linkpoint-pose"))
            session.clearPoserJoints(agent)
            assertTrue(session.posedPose(agent)["mPelvis"] == null)
            assertTrue(session.loadPose(agent, xml))
            // The restored override drives the joint back toward 25 degrees
            // on Firestorm's 0.25 s decay — await the convergence.
            await("posed joint converges on loaded pose") {
                session.posedPose(agent)["mPelvis"]?.let { close(rotZ(25f), it.rotation) } ?: false
            }
            assertFalse(session.loadPose(agent, "not llsd at all"))
            assertFalse(session.loadPose(agent, """<?xml version="1.0" encoding="UTF-8"?><llsd><map><key>format</key><string>other</string></map></llsd>"""))
            // The failed loads left the good pose in place.
            await("loaded pose survives failed loads") {
                session.posedPose(agent)["mPelvis"]?.let { close(rotZ(25f), it.rotation) } ?: false
            }
        } finally {
            scope.cancel()
        }
    }

    @Test fun presetsRoundTripThroughTheSession() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.startPosing(agent)
            session.setPoserJointRotation(agent, "mChest", rotZ(12f))
            session.savePoserPreset("lean", agent)
            assertEquals(setOf("lean"), session.poserPresets())
            session.clearPoserJoints(agent)
            assertTrue(session.loadPoserPreset("lean", agent))
            assertTrue(close(rotZ(12f), session.posedPose(agent)["mChest"]!!.rotation))
            assertFalse(session.loadPoserPreset("missing", agent))
            assertTrue(session.deletePoserPreset("lean"))
            assertFalse(session.deletePoserPreset("lean"))
            assertTrue(session.poserPresets().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun photoSettingsFlowUpdates() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertEquals(PhotoSettings.DEFAULT, session.photoSettings.value)
            session.setPhotoSettings(
                PhotoSettings(
                    depthOfField = DepthOfFieldSettings(enabled = true, focusDistance = 3.5f),
                    shadowDistance = ShadowDistanceSettings(shadowFar = 200f, cascadeSplitPositions = listOf(0.05f, 0.15f, 0.4f)),
                ),
            )
            val updated = session.photoSettings.value
            assertTrue(updated.depthOfField.enabled)
            assertEquals(3.5f, updated.depthOfField.focusDistance)
            assertEquals(200f, updated.shadowDistance.shadowFar)
            session.updatePhotoSettings { it.copy(depthOfField = it.depthOfField.copy(enabled = false)) }
            assertFalse(session.photoSettings.value.depthOfField.enabled)
        } finally {
            scope.cancel()
        }
    }

    @Test fun boundsUnchangedWhileIdle() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            val before = session.avatarSpatialExtents(agent)
            session.startPosing(agent)
            // A posing session with no overrides changes nothing.
            assertEquals(before, session.avatarSpatialExtents(agent))
            session.stopPosing(agent)
            assertEquals(before, session.avatarSpatialExtents(agent))
        } finally {
            scope.cancel()
        }
    }

    @Test fun poseMotionStatesCaptureAndStart() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.startPosing(agent)
            // Nothing playing: capture is empty and starting sends nothing.
            session.capturePoseMotionStates(agent)
            assertTrue(session.poseMotionStates(agent).isEmpty())
            session.startPoseAnimations(agent)
            Thread.sleep(100)
            assertEquals(0, sentAnimationMessages(socket))
        } finally {
            scope.cancel()
        }
    }
}

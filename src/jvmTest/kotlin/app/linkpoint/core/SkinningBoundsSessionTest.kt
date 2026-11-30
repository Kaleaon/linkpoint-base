package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.mock.Wire
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.AttachmentPoint
import app.linkpoint.core.scene.LlMesh
import app.linkpoint.core.scene.Mat4
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.RigBinding
import app.linkpoint.core.scene.SkeletonPose
import app.linkpoint.core.scene.SkinningBounds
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
 * Pose-aware skinning bounds at the session level (U-31): the avatar's
 * spatial extents from a live (scripted-socket) login, and a rigged
 * attachment's exact bound once its mesh arrives and its rig resolves.
 * Scripted socket only — no live sockets (Joe's rule).
 */
class SkinningBoundsSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)
    private val objectId = Uuid.fromString("22222222-3333-4444-5555-666666666666")
    private val meshId = Uuid.fromString("33333333-4444-5555-6666-777777777777")
    private val itemId = Uuid.fromString("44444444-5555-6666-7777-888888888888")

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
        val caps = mapOf<String, Any?>("FetchInventoryDescendents2" to "http://test/fetch", "GetMesh" to "http://test/mesh")
        val http = FakeHttp { url, _ ->
            when {
                url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                url == "http://test/fetch" -> HttpResponse(200, Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray())
                url.startsWith("http://test/mesh") -> HttpResponse(200, Wire.riggedLimbMesh())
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
        await("capabilities settled") { session.capabilities.value.containsKey("FetchInventoryDescendents2") }
    }

    private suspend fun attachRiggedPrim(session: ViewerSession, socket: ScriptedSocket) {
        socket.enqueue(packet(2, Msg.ObjectUpdate, ObjectPackets.full(
            ObjectSpec(localId = 1, fullId = agent, pcode = PCode.AVATAR, position = Vec3(128f, 128f, 30f)),
        )))
        socket.enqueue(packet(3, Msg.ObjectUpdate, ObjectPackets.full(
            ObjectSpec(localId = 7, fullId = objectId, parent = 1, state = 6,
                sculpt = meshId to 5, position = Vec3(0f, 0f, 0f)),
        )))
        await("attachment recorded") { session.attachments.attachmentsFor(agent).isNotEmpty() }
    }

    @Test fun avatarSpatialExtentsRestPoseFromALiveLogin() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            // No animations running: the rest pose, padded 0.25 on all sides.
            val box = session.avatarSpatialExtents(agent)
            assertTrue(box.contains(Vec3(0f, 0f, 1.067f)))
            assertEquals(1.811f + 0.25f, box.max.z, 1e-3f)
            for (m in SkeletonPose.worldMatrices()) assertTrue(box.contains(Mat4.translation(m)))
        } finally {
            scope.cancel()
        }
    }

    @Test fun riggedAttachmentBoundsNullUntilRigResolvesThenExact() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            attachRiggedPrim(session, socket)
            // The mesh has not been fetched and the rig is unresolved: no
            // bound yet — the shell draws the attachment unculled until then.
            assertNull(session.riggedAttachmentBounds(agent, AttachmentPoint.RightHand))
            assertTrue(session.requestAttachmentRig(7))
            await("rig resolved") { session.attachments.attachment(agent, AttachmentPoint.RightHand)?.rigResolved == true }
            val bounds = session.riggedAttachmentBounds(agent, AttachmentPoint.RightHand)
            assertNotNull(bounds)
            // The session verb agrees with the pure functions on the same
            // fixture mesh, rig and (empty) pose — including the fixture's
            // own alt-inverse-bind position overrides and its 0.125 pelvis
            // offset, which the verb applies per the viewer (the fixture's
            // alt translations differ from the rest positions by far more
            // than the 0.1 mm threshold, so they override).
            val decoded = LlMesh.decode(Wire.riggedLimbMesh())!!
            val rig = RigBinding.resolve(decoded.skin)!!
            val world = SkeletonPose.worldMatrices(
                emptyMap(),
                SkeletonPose.jointPositionOverrides(decoded.skin!!),
                Vec3(0f, 0f, rig.pelvisOffset ?: 0f),
            )
            val matrices = SkinningBounds.skinMatrices(rig, world)
            val expected = SkinningBounds.skinnedBounds(decoded.faces, matrices)!!
            assertEquals(expected.min.x, bounds!!.min.x, 1e-3f)
            assertEquals(expected.min.y, bounds.min.y, 1e-3f)
            assertEquals(expected.min.z, bounds.min.z, 1e-3f)
            assertEquals(expected.max.x, bounds.max.x, 1e-3f)
            assertEquals(expected.max.y, bounds.max.y, 1e-3f)
            assertEquals(expected.max.z, bounds.max.z, 1e-3f)
        } finally {
            scope.cancel()
        }
    }

    @Test fun riggedAttachmentBoundsNullForUnriggedHudAttachment() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            val body = Messages.avatarAppearance(
                agent, false, ByteArray(0), emptyList(), 0, 0, null,
                listOf(objectId to 35),
            ).body
            socket.enqueue(packet(2, Msg.AvatarAppearance, body))
            await("HUD attachment recorded") { session.attachments.attachmentsFor(agent).isNotEmpty() }
            // A HUD attachment with no mesh and no rig has no skinned bound.
            assertNull(session.riggedAttachmentBounds(agent, AttachmentPoint.HudCenter))
            assertNotNull(session.avatarSpatialExtents(agent))
        } finally {
            scope.cancel()
        }
    }
}

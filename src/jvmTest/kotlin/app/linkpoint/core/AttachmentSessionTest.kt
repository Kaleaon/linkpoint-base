package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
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
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.AttachmentPoint
import app.linkpoint.core.scene.PCode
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
 * Avatar attachments end-to-end at the session level (U-30): an ObjectUpdate for
 * an object parented to our avatar lands in the attachment store with its point and
 * rigged flag; AvatarAppearance's worn list lands the same way; the rez/detach/
 * attach/drop verbs send the right packets; a KillObject drops the record.
 * Scripted socket only — no live sockets (Joe's rule).
 */
class AttachmentSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)
    private val objectId = Uuid.fromString("22222222-3333-4444-5555-666666666666")
    private val meshId = Uuid.fromString("33333333-4444-5555-6666-777777777777")
    private val itemId = Uuid.fromString("44444444-5555-6666-7777-888888888888")
    private val owner = Uuid.fromString("55555555-6666-7777-8888-999999999999")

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
                url.startsWith("http://test/mesh") -> HttpResponse(404, ByteArray(0))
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

    private fun sentBodies(socket: ScriptedSocket, id: Int) =
        socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }.map { it.body }

    @Test fun objectUpdateForAvatarChildLandsInAttachmentStore() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            // Our own avatar, then a mesh-sculpt prim parented to it on the right hand.
            socket.enqueue(packet(2, Msg.ObjectUpdate, ObjectPackets.full(
                ObjectSpec(localId = 1, fullId = agent, pcode = PCode.AVATAR, position = Vec3(128f, 128f, 30f)),
            )))
            socket.enqueue(packet(3, Msg.ObjectUpdate, ObjectPackets.full(
                ObjectSpec(localId = 7, fullId = objectId, parent = 1, state = 6,
                    sculpt = meshId to 5, position = Vec3(0f, 0f, 0f)),
            )))
            await("attachment recorded") { session.attachments.attachmentsFor(agent).isNotEmpty() }
            val a = session.attachments.attachment(agent, AttachmentPoint.RightHand)!!
            assertEquals(objectId, a.objectId)
            assertEquals(7L, a.objectLocalId)
            assertTrue(a.isRigged)
            assertEquals(meshId, a.meshAssetId)
            assertEquals(1, session.attachments.worldAttachments(agent).size)
            assertTrue(session.attachments.hudAttachments(agent).isEmpty())
            // The kill drops the record.
            socket.enqueue(packet(4, Msg.KillObject, WireWriter().u8(1).u32(7).toByteArray()))
            await("attachment removed") { session.attachments.attachmentsFor(agent).isEmpty() }
        } finally {

            scope.cancel()
        }
    }

    @Test fun appearanceWornListLandsInAttachmentStore() = runBlocking {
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
            val a = session.attachments.attachment(agent, AttachmentPoint.HudCenter)!!
            assertEquals(objectId, a.objectId)
            assertEquals(0L, a.objectLocalId) // no ObjectUpdate yet
            assertFalse(a.isRigged)
            assertEquals(1, session.attachments.hudAttachments(agent).size)
            assertTrue(session.attachments.worldAttachments(agent).isEmpty())
        } finally {

            scope.cancel()
        }
    }

    @Test fun rezDetachAttachAndDropVerbsSendTheRightPackets() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.rezAttachment(Messages.RezAttachment(itemId, owner, 6, name = "Hat"))
            session.rezAttachments(
                listOf(
                    Messages.RezAttachment(itemId, owner, 6),
                    Messages.RezAttachment(Uuid.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa"), owner, 2),
                ),
            )
            session.detachAttachment(itemId)
            session.attachObject(7, 6)
            session.detachObject(7)
            session.dropObject(7)
            await("all six sends out") {
                sentBodies(socket, Msg.RezSingleAttachmentFromInv).size == 1 &&
                    sentBodies(socket, Msg.RezMultipleAttachmentsFromInv).size == 1 &&
                    sentBodies(socket, Msg.DetachAttachmentIntoInv).size == 1 &&
                    sentBodies(socket, Msg.ObjectAttach).size == 1 &&
                    sentBodies(socket, Msg.ObjectDetach).size == 1 &&
                    sentBodies(socket, Msg.ObjectDrop).size == 1
            }
            val rez = WireReader(sentBodies(socket, Msg.RezSingleAttachmentFromInv).single())
            rez.uuid(); rez.uuid()
            assertEquals(itemId, rez.uuid()); assertEquals(owner, rez.uuid()); assertEquals(6, rez.u8())
            val multi = WireReader(sentBodies(socket, Msg.RezMultipleAttachmentsFromInv).single())
            multi.uuid(); multi.uuid()
            multi.uuid() // compound id
            assertEquals(2, multi.u8()) // total objects
            assertFalse(multi.bool()) // firstDetachAll
            assertEquals(2, multi.u8()) // count
            val detach = WireReader(sentBodies(socket, Msg.DetachAttachmentIntoInv).single())
            assertEquals(agent, detach.uuid()); assertEquals(itemId, detach.uuid())
            val attach = WireReader(sentBodies(socket, Msg.ObjectAttach).single())
            assertEquals(agent, attach.uuid()); assertEquals(sessionId, attach.uuid())
            assertEquals(6, attach.u8()); assertEquals(1, attach.u8()); assertEquals(7L, attach.u32())
            // The rez remembered the item id against the point: the appearance echo carries it.
            val body = Messages.avatarAppearance(
                agent, false, ByteArray(0), emptyList(), 0, 0, null,
                listOf(objectId to 6),
            ).body
            socket.enqueue(packet(2, Msg.AvatarAppearance, body))
            await("echo carries the item id") {
                session.attachments.attachment(agent, AttachmentPoint.RightHand)?.itemId == itemId
            }
        } finally {

            scope.cancel()
        }
    }

    @Test fun requestAttachmentRigNeedsAMeshSculpt() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            assertFalse(session.requestAttachmentRig(999)) // no such object
            socket.enqueue(packet(2, Msg.ObjectUpdate, ObjectPackets.full(
                ObjectSpec(localId = 7, fullId = objectId, parent = 0, position = Vec3(128f, 128f, 30f)),
            )))
            await("prim in scene") { session.scene.get(7) != null }
            assertFalse(session.requestAttachmentRig(7)) // a plain prim has no mesh sculpt
        } finally {

            scope.cancel()
        }
    }

    @Test fun requestAttachmentRigSettlesOnFailedFetchAndStopsAsking() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            socket.enqueue(packet(2, Msg.ObjectUpdate, ObjectPackets.full(
                ObjectSpec(localId = 1, fullId = agent, pcode = PCode.AVATAR, position = Vec3(128f, 128f, 30f)),
            )))
            socket.enqueue(packet(3, Msg.ObjectUpdate, ObjectPackets.full(
                ObjectSpec(localId = 7, fullId = objectId, parent = 1, state = 6,
                    sculpt = meshId to 5, position = Vec3(0f, 0f, 0f)),
            )))
            await("attachment recorded") { session.attachments.attachmentsFor(agent).isNotEmpty() }
            assertTrue(session.requestAttachmentRig(7)) // fetch starts; the GetMesh cap answers 404
            await("rig fetch settled") { session.attachments.attachment(agent, AttachmentPoint.RightHand)!!.rigResolved }
            val a = session.attachments.attachment(agent, AttachmentPoint.RightHand)!!
            assertNull(a.rig) // the 404 left no binding, but the record is settled
            assertFalse(session.requestAttachmentRig(7)) // already settled: no second fetch
        } finally {

            scope.cancel()
        }
    }
}

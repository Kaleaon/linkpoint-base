package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.mode.TextModeSettings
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
import app.linkpoint.core.scene.Vec3
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * U-60 session-level tests (scripted socket only — no live sockets,
 * Joe's rule): the touch/grab trio, the landmark verbs, the animation
 * verbs, gesture playback, and the no-asset-fetch option proving the
 * nearby/scene flow still works while downloads are gated off.
 */
class TextModeSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)
    private val landmarksId = Uuid(301L, 3L)
    private val meshId = Uuid.fromString("33333333-4444-5555-6666-777777777777")
    private val gestureItemId = Uuid.fromString("44444444-5555-6666-7777-888888888888")
    private val gestureAssetId = Uuid.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa")
    private val animId = Uuid.fromString("77777777-8888-9999-aaaa-bbbbbbbbbbbb")
    private val landmarkItemId = Uuid.fromString("88888888-9999-aaaa-bbbb-cccccccccccc")

    // One field per line, per Gesture.parse (LibreMetaverse AssetGesture):
    // version, trigger key, trigger key mask, trigger, replace-with,
    // step count, then per step a type line + the step's own lines.
    private val gestureBytes = listOf(
        "2", "0", "0", "", "",
        "2",
        "0", "Wave", animId.toString(), "0",
        "2", "Hello from gesture!", "0",
    ).joinToString("\n").encodeToByteArray()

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

    private fun skeleton(withLandmarks: Boolean = true) = buildList {
        add(InventoryFolder(root, null, "My Inventory", 8, 1))
        if (withLandmarks) add(InventoryFolder(landmarksId, root, "Landmarks", 3, 1))
    }

    private fun fetchReply(folderId: Uuid, items: List<Map<String, Any?>>) =
        Llsd.toXml(mapOf("folders" to listOf(mapOf(
            "folder_id" to folderId, "categories" to emptyList<Any>(), "items" to items,
        )))).encodeToByteArray()

    private fun landmarkItem() = mapOf<String, Any?>(
        "item_id" to landmarkItemId, "parent_id" to landmarksId, "name" to "Home Base",
        "type" to 3, "inv_type" to 3, "desc" to "my spot", "asset_id" to Uuid(400L, 4L),
    )

    private fun gestureItem() = mapOf<String, Any?>(
        "item_id" to gestureItemId, "parent_id" to root, "name" to "Wave",
        "type" to 21, "inv_type" to 21, "desc" to "a wave", "asset_id" to gestureAssetId,
    )

    private class Harness(val meshGets: AtomicInteger) {
        lateinit var session: ViewerSession
        lateinit var socket: ScriptedSocket
    }

    private fun newSession(scope: CoroutineScope): Harness {
        val meshGets = AtomicInteger(0)
        val socket = ScriptedSocket()
        val caps = mapOf<String, Any?>(
            "FetchInventoryDescendents2" to "http://test/fetch",
            "GetMesh" to "http://test/mesh",
            "GetMesh2" to "http://test/mesh2",
            "ViewerAsset" to "http://test/asset",
        )
        val http = FakeHttp { url, body ->
            when {
                url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                url == "http://test/fetch" -> HttpResponse(200, when {
                    body.contains(landmarksId.toString()) -> fetchReply(landmarksId, listOf(landmarkItem()))
                    body.contains(root.toString()) -> fetchReply(root, listOf(gestureItem()))
                    else -> fetchReply(root, emptyList())
                })
                url.startsWith("http://test/mesh") -> {
                    meshGets.incrementAndGet()
                    HttpResponse(404, ByteArray(0))
                }
                url.startsWith("http://test/asset") -> HttpResponse(200, gestureBytes)
                else -> HttpResponse(200, ByteArray(0))
            }
        }
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        val session = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
        return Harness(meshGets).also { it.session = session; it.socket = socket }
    }

    private suspend fun connect(h: Harness, withLandmarks: Boolean = true) {
        h.socket.enqueue(
            packet(1, Msg.AgentMovementComplete, app.linkpoint.core.net.WireWriter().uuid(agent).uuid(sessionId)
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
                inventorySkeleton = skeleton(withLandmarks),
            ),
        )
        await("capabilities settled") { h.session.capabilities.value.containsKey("FetchInventoryDescendents2") }
    }

    private fun sentBodies(socket: ScriptedSocket, id: Int) =
        socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }.map { it.body }

    private fun <T> runSession(withLandmarks: Boolean = true, block: suspend (Harness) -> T): T = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val h = newSession(scope)
            connect(h, withLandmarks)
            block(h)
        } finally {
            scope.cancel()
        }
    }

    @Test fun touchObjectSendsGrabThenDeGrab() = runSession { h ->
        h.session.touchObject(500L)
        await("ObjectGrab") { sentBodies(h.socket, Msg.ObjectGrab).isNotEmpty() }
        await("ObjectDeGrab") { sentBodies(h.socket, Msg.ObjectDeGrab).isNotEmpty() }
        val grab = WireReader(sentBodies(h.socket, Msg.ObjectGrab).single())
        assertEquals(agent, grab.uuid()); assertEquals(sessionId, grab.uuid())
        assertEquals(500L, grab.u32())
        val deGrab = WireReader(sentBodies(h.socket, Msg.ObjectDeGrab).single())
        assertEquals(agent, deGrab.uuid()); assertEquals(sessionId, deGrab.uuid())
        assertEquals(500L, deGrab.u32())
    }

    @Test fun grabMoveReleaseSendTheirMessages() = runSession { h ->
        val objectId = Uuid(55L, 66L)
        h.session.grabObject(501L)
        h.session.moveGrabbedObject(objectId, floatArrayOf(0f, 0f, 0f), floatArrayOf(129f, 128f, 30f), 42L)
        h.session.releaseGrab(501L)
        await("ObjectGrabUpdate") { sentBodies(h.socket, Msg.ObjectGrabUpdate).isNotEmpty() }
        val update = WireReader(sentBodies(h.socket, Msg.ObjectGrabUpdate).single())
        assertEquals(agent, update.uuid()); assertEquals(sessionId, update.uuid())
        assertEquals(objectId, update.uuid())
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), update.vec3(), 0.0001f)
        assertArrayEquals(floatArrayOf(129f, 128f, 30f), update.vec3(), 0.0001f)
        assertEquals(42L, update.u32())
        assertEquals(1, sentBodies(h.socket, Msg.ObjectGrab).size)
        assertEquals(1, sentBodies(h.socket, Msg.ObjectDeGrab).size)
    }

    @Test fun createLandmarkSendsCreateInventoryItem() = runSession { h ->
        assertTrue(h.session.createLandmark("Home Base", "my spot"))
        await("CreateInventoryItem") { sentBodies(h.socket, Msg.CreateInventoryItem).isNotEmpty() }
        val r = WireReader(sentBodies(h.socket, Msg.CreateInventoryItem).single())
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertEquals(0L, r.u32()) // CallbackID
        assertEquals(landmarksId, r.uuid())
        assertEquals(Uuid.ZERO, r.uuid()) // TransactionID — the sim builds the asset
        assertEquals(0x7FFFFFFFL, r.u32())
        assertEquals(3, r.u8()) // AT_LANDMARK
        assertEquals(3, r.u8()) // IT_LANDMARK
        assertEquals(0, r.u8()) // WearableType
        assertEquals("Home Base", r.str1())
        assertEquals("my spot", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun landmarksComeFromTheFetchedFolder() = runSession { h ->
        h.session.fetchInventoryFolder(landmarksId)
        await("landmarks filed") { h.session.landmarks().isNotEmpty() }
        val found = h.session.landmarks()
        assertEquals(1, found.size)
        assertEquals(landmarkItemId, found[0].id)
        assertEquals("Home Base", found[0].name)
    }

    @Test fun createLandmarkWithoutFolderReturnsFalse() = runSession(withLandmarks = false) { h ->
        assertFalse(h.session.createLandmark("Home Base"))
        Thread.sleep(200)
        assertTrue(sentBodies(h.socket, Msg.CreateInventoryItem).isEmpty())
    }

    @Test fun startStopStopAllAnimationsSendToggles() = runSession { h ->
        val a = Uuid(600L, 6L)
        val b = Uuid(601L, 6L)
        h.session.startAnimation(a)
        h.session.startAnimation(b)
        h.session.stopAnimation(a)
        await("AgentAnimation") { sentBodies(h.socket, Msg.AgentAnimation).size >= 3 }
        val stop = WireReader(sentBodies(h.socket, Msg.AgentAnimation)[2])
        assertEquals(agent, stop.uuid()); assertEquals(sessionId, stop.uuid())
        assertEquals(1, stop.u8())
        assertEquals(a, stop.uuid()); assertFalse(stop.bool())
        h.session.stopAllAnimations()
        await("stop-all AgentAnimation") { sentBodies(h.socket, Msg.AgentAnimation).size >= 4 }
        val all = WireReader(sentBodies(h.socket, Msg.AgentAnimation).last())
        assertEquals(agent, all.uuid()); assertEquals(sessionId, all.uuid())
        assertEquals(1, all.u8()) // only b is still running — a was stopped above
        assertEquals(b, all.uuid()); assertFalse(all.bool())
    }

    @Test fun playGesturePlaysAnimationAndChat() = runSession { h ->
        h.session.fetchInventoryFolder(root)
        await("gesture item filed") { h.session.inventory.value.items.values.flatten().any { it.id == gestureItemId } }
        assertTrue(h.session.playGesture(gestureItemId))
        await("gesture animation") { sentBodies(h.socket, Msg.AgentAnimation).isNotEmpty() }
        await("gesture chat") { sentBodies(h.socket, Msg.ChatFromViewer).isNotEmpty() }
        val anim = WireReader(sentBodies(h.socket, Msg.AgentAnimation).single())
        assertEquals(agent, anim.uuid()); assertEquals(sessionId, anim.uuid())
        assertEquals(1, anim.u8())
        assertEquals(animId, anim.uuid()); assertTrue(anim.bool())
        val chat = WireReader(sentBodies(h.socket, Msg.ChatFromViewer).single())
        assertEquals(agent, chat.uuid()); assertEquals(sessionId, chat.uuid())
        assertEquals("Hello from gesture!", chat.str2())
    }

    @Test fun playGestureUnknownItemReturnsFalse() = runSession { h ->
        assertFalse(h.session.playGesture(Uuid(999L, 9L)))
        Thread.sleep(200)
        assertTrue(sentBodies(h.socket, Msg.AgentAnimation).isEmpty())
    }

    @Test fun noAssetFetchBlocksDownloadsButNotScene() = runSession { h ->
        h.socket.enqueue(
            packet(2, Msg.ObjectUpdate, ObjectPackets.full(
                ObjectSpec(localId = 500L, sculpt = meshId to 5, position = Vec3(128f, 128f, 30f)),
            )),
        )
        await("mesh prim in scene") { h.session.scene.get(500L) != null }
        // Gate ON: the rig request is refused without touching the network.
        h.session.updateTextModeSettings(TextModeSettings(noAssetFetch = true))
        assertFalse(h.session.requestAttachmentRig(500L))
        Thread.sleep(300)
        assertEquals(0, h.meshGets.get())
        // The prim is still in the scene — the gate only stops downloads.
        assertTrue(h.session.scene.get(500L) != null)
        // Gate OFF: the same request fires the mesh GET.
        h.session.updateTextModeSettings(TextModeSettings(noAssetFetch = false))
        assertTrue(h.session.requestAttachmentRig(500L))
        await("mesh GET fired") { h.meshGets.get() >= 1 }
    }
}

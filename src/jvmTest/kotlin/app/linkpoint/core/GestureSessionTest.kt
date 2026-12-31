package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.net.Caps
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
import app.linkpoint.core.scene.Gesture
import app.linkpoint.core.scene.GestureStep
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class GestureSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val root = Uuid(2000L, 1L)
    private val gestureItemId = Uuid(2000L, 2L)
    private val gestureAssetId = Uuid(2000L, 3L)
    private val updatedAssetId = Uuid(2000L, 4L)
    private val createdItemId = Uuid(2000L, 5L)
    private val soundId = Uuid(2000L, 6L)
    private val animId = Uuid(2000L, 7L)

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54322
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9001
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()

        @Volatile private var closed = false

        fun enqueue(bytes: ByteArray) = queue.add(bytes)

        override fun connect(
            host: String,
            port: Int,
        ) = Unit

        override fun send(bytes: ByteArray): Boolean {
            if (closed) return false
            sent.add(bytes.copyOf())
            return true
        }

        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            val next = if (closed) null else queue.poll()
            if (next == null) {
                if (!closed) Thread.sleep(2)
                return null
            }
            val len = minOf(next.size, buffer.size)
            next.copyInto(buffer, endIndex = len)
            return ReceivedDatagram(len, remoteHost, remotePort)
        }

        override fun close() {
            closed = true
        }
    }

    private fun await(
        what: String,
        cond: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun packet(
        seq: Int,
        id: Int,
        body: ByteArray,
    ) = PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

    private fun sentPackets(
        socket: ScriptedSocket,
        id: Int,
    ) = socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

    private fun sampleGesture() =
        Gesture(
            triggerKey = 113,
            triggerKeyMask = 0L,
            trigger = "/wave",
            replaceWith = "*waves*",
            steps =
                listOf(
                    GestureStep.Animation(animId, "Wave", start = true),
                    GestureStep.Sound(soundId, "Chime"),
                    GestureStep.Chat("Hi!"),
                    GestureStep.Wait(0.5f, forTime = true, forAnimation = false),
                ),
        )

    private fun gestureItemMap(
        id: Uuid,
        name: String,
        desc: String,
        assetId: Uuid,
        createdAt: Int,
    ): Map<String, Any?> =
        mapOf(
            "item_id" to id,
            "parent_id" to root,
            "name" to name,
            "type" to 21,
            "inv_type" to 21,
            "desc" to desc,
            "asset_id" to assetId,
            "permissions" to
                mapOf(
                    "creator_id" to agent,
                    "owner_id" to agent,
                    "group_id" to Uuid.ZERO,
                    "base_mask" to 2147483647,
                    "owner_mask" to 2147483647,
                    "group_mask" to 0,
                    "everyone_mask" to 0,
                    "next_owner_mask" to 2147483647,
                    "is_owner_group" to false,
                ),
            "sale_info" to mapOf("sale_price" to 0, "sale_type" to 0),
            "flags" to 0,
            "created_at" to createdAt,
        )

    private fun descendentsXml(includeCreated: Boolean = false): ByteArray {
        val items =
            mutableListOf(
                gestureItemMap(gestureItemId, "Wave Hello", "wave gesture", gestureAssetId, 1700000000),
            )
        if (includeCreated) {
            items += gestureItemMap(createdItemId, "New Applause", "created", Uuid.ZERO, 1700000100)
        }
        return Llsd
            .toXml(
                mapOf(
                    "folders" to
                        listOf(
                            mapOf(
                                "folder_id" to root,
                                "owner_id" to agent,
                                "categories" to emptyList<Any>(),
                                "items" to items,
                            ),
                        ),
                ),
            ).encodeToByteArray()
    }

    private fun newSession(
        scope: CoroutineScope,
        socket: ScriptedSocket,
        withUpdateGestureCap: Boolean = true,
        onUploadBytes: ((ByteArray) -> Unit)? = null,
    ): ViewerSession {
        val caps =
            mutableMapOf<String, Any?>(
                "FetchInventoryDescendents2" to "http://test/fetch",
                "ViewerAsset" to "http://test/asset",
            )
        if (withUpdateGestureCap) {
            caps["UpdateGestureAgentInventory"] = "http://test/update-gesture"
        }
        val gestureBytes = Gesture.encode(sampleGesture())
        val http =
            FakeHttp { url, body ->
                when {
                    url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                    url == "http://test/fetch" -> HttpResponse(200, descendentsXml())
                    url.startsWith("http://test/asset") -> HttpResponse(200, gestureBytes)
                    url == "http://test/update-gesture" ->
                        HttpResponse(200, Llsd.toXml(mapOf("uploader" to "http://test/uploader")).encodeToByteArray())
                    url == "http://test/uploader" -> {
                        onUploadBytes?.invoke(body.encodeToByteArray())
                        HttpResponse(
                            200,
                            Llsd
                                .toXml(mapOf("state" to "complete", "new_asset" to updatedAssetId))
                                .encodeToByteArray(),
                        )
                    }
                    else -> HttpResponse(404, ByteArray(0))
                }
            }
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9001), socket)
        return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
    }

    private suspend fun connect(
        session: ViewerSession,
        socket: ScriptedSocket,
    ) {
        socket.enqueue(
            packet(
                1,
                Msg.AgentMovementComplete,
                WireWriter()
                    .uuid(agent)
                    .uuid(sessionId)
                    .vec3(64f, 96f, 25f)
                    .vec3(0f, 1f, 0f)
                    .u64(0x0000010000000200L)
                    .toByteArray(),
            ),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(),
                sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(),
                circuitCode = 4242,
                simIp = "127.0.0.1",
                simPort = 9001,
                seedCapability = "http://test/seed",
                firstName = "Linkpoint",
                lastName = "Tester",
                regionX = 0,
                regionY = 0,
                message = "",
                buddies = emptyList(),
                inventoryRootId = root.toString(),
                mfaHash = null,
                raw = emptyMap(),
            ),
        )
        await("capabilities settled") { session.capabilities.value.containsKey("FetchInventoryDescendents2") }
        session.fetchInventoryFolder(root)
    }

    @Test fun capsWantedIncludesUpdateGestureAgentInventory() {
        assertTrue(Caps.WANTED.contains("UpdateGestureAgentInventory"))
    }

    @Test fun messageBuildersEncodeExpectedWireFields() {
        val act = Messages.activateGestures(agent, sessionId, listOf(gestureItemId to gestureAssetId), flags = 7L)
        assertEquals(Msg.ActivateGestures, act.id)
        assertTrue(act.reliable)
        val rAct = WireReader(act.body)
        assertEquals(agent, rAct.uuid())
        assertEquals(sessionId, rAct.uuid())
        assertEquals(7L, rAct.u32())
        assertEquals(1, rAct.u8())
        assertEquals(gestureItemId, rAct.uuid())
        assertEquals(gestureAssetId, rAct.uuid())
        assertEquals(0L, rAct.u32())
        assertEquals(0, rAct.remaining)

        val deact = Messages.deactivateGestures(agent, sessionId, listOf(gestureItemId), flags = 3L)
        assertEquals(Msg.DeactivateGestures, deact.id)
        assertTrue(deact.reliable)
        val rDeact = WireReader(deact.body)
        assertEquals(agent, rDeact.uuid())
        assertEquals(sessionId, rDeact.uuid())
        assertEquals(3L, rDeact.u32())
        assertEquals(1, rDeact.u8())
        assertEquals(gestureItemId, rDeact.uuid())
        assertEquals(0L, rDeact.u32())
        assertEquals(0, rDeact.remaining)

        val snd =
            Messages.soundTrigger(
                soundId = soundId,
                ownerId = agent,
                objectId = agent,
                parentId = Uuid.ZERO,
                regionHandle = 0x1234L,
                position = floatArrayOf(10f, 20f, 30f),
                gain = 0.75f,
            )
        assertEquals(Msg.SoundTrigger, snd.id)
        assertFalse(snd.reliable)
        val rSnd = WireReader(snd.body)
        assertEquals(soundId, rSnd.uuid())
        assertEquals(agent, rSnd.uuid())
        assertEquals(agent, rSnd.uuid())
        assertEquals(Uuid.ZERO, rSnd.uuid())
        assertEquals(0x1234L, rSnd.u64())
        val pos = rSnd.vec3()
        assertEquals(10f, pos[0], 0.001f)
        assertEquals(20f, pos[1], 0.001f)
        assertEquals(30f, pos[2], 0.001f)
        assertEquals(0.75f, rSnd.f32(), 0.001f)
        assertEquals(0, rSnd.remaining)
    }

    @Test fun activateDeactivateRefreshAndDisconnectReset() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                // Disconnected sound trigger returns false safely
                assertFalse(session.sendSoundTrigger(soundId))

                connect(session, socket)

                // Missing item returns false
                assertFalse(session.setGestureActive(Uuid(999L, 999L), true))

                // Activate gesture sends ActivateGestures and caches trigger metadata
                assertTrue(session.setGestureActive(gestureItemId, true))
                assertTrue(gestureItemId in session.activeGestureIds.value)
                assertEquals(1, sentPackets(socket, Msg.ActivateGestures).size)
                await("gesture trigger metadata cached") {
                    session.activeGestureTriggers.value.any { it.itemId == gestureItemId && it.trigger == "/wave" }
                }
                assertEquals(
                    "*waves*",
                    session.activeGestureTriggers.value
                        .first { it.itemId == gestureItemId }
                        .replaceWith,
                )

                // Deactivate removes id and trigger
                assertTrue(session.setGestureActive(gestureItemId, false))
                assertFalse(gestureItemId in session.activeGestureIds.value)
                assertTrue(session.activeGestureTriggers.value.none { it.itemId == gestureItemId })
                assertEquals(1, sentPackets(socket, Msg.DeactivateGestures).size)

                // refreshActiveGestureTriggers repopulates from inventory
                session.refreshActiveGestureTriggers()
                await("refreshed gesture trigger") {
                    session.activeGestureTriggers.value.any { it.itemId == gestureItemId && it.trigger == "/wave" }
                }

                // sendSoundTrigger emits outbound Msg.SoundTrigger
                assertTrue(session.sendSoundTrigger(soundId, gain = 0.8f))
                val soundPackets = sentPackets(socket, Msg.SoundTrigger)
                assertEquals(1, soundPackets.size)
                val r = WireReader(soundPackets.single().body)
                assertEquals(soundId, r.uuid())
                assertEquals(agent, r.uuid())
                assertEquals(agent, r.uuid())

                // playGesture executes sound step -> sends outbound Msg.SoundTrigger as well
                assertTrue(session.playGesture(gestureItemId))
                await("playGesture sends outbound SoundTrigger") {
                    sentPackets(socket, Msg.SoundTrigger).size >= 2
                }

                // Re-activate then disconnect -> both flows must reset
                assertTrue(session.setGestureActive(gestureItemId, true))
                assertTrue(session.activeGestureIds.value.isNotEmpty())
                socket.enqueue(packet(2, Msg.LogoutReply, WireWriter().uuid(agent).uuid(sessionId).toByteArray()))
                session.logout()
                assertTrue(session.activeGestureIds.value.isEmpty())
                assertTrue(session.activeGestureTriggers.value.isEmpty())
            } finally {
                scope.cancel()
                socket.close()
            }
        }

    @Test fun saveGestureAndMissingCapabilityBehavior() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            var uploadedBytes: ByteArray? = null
            val session = newSession(scope, socket, withUpdateGestureCap = true) { uploadedBytes = it }
            try {
                connect(session, socket)
                val newAsset = session.saveGesture(gestureItemId, sampleGesture())
                assertEquals(updatedAssetId, newAsset)
                assertTrue(uploadedBytes != null)
                assertEquals(sampleGesture(), Gesture.parse(uploadedBytes!!))
                val localItem =
                    session.inventory.value.items[root]
                        ?.first { it.id == gestureItemId }
                assertEquals(updatedAssetId, localItem?.assetId)
            } finally {
                scope.cancel()
                socket.close()
            }

            // Missing capability throws IllegalStateException
            val scope2 = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket2 = ScriptedSocket()
            val sessionNoCap = newSession(scope2, socket2, withUpdateGestureCap = false)
            try {
                connect(sessionNoCap, socket2)
                try {
                    sessionNoCap.saveGesture(gestureItemId, sampleGesture())
                    fail("Expected saveGesture to fail when UpdateGestureAgentInventory cap is absent")
                } catch (e: IllegalStateException) {
                    assertTrue(e.message?.contains("UpdateGestureAgentInventory") == true)
                }
            } finally {
                scope2.cancel()
                socket2.close()
            }
        }

    private fun buildCreateGestureReply(
        folderId: Uuid,
        txId: Uuid,
    ): ByteArray =
        WireWriter()
            .uuid(agent)
            .bool(true)
            .uuid(txId)
            .u8(1)
            .uuid(createdItemId)
            .uuid(folderId)
            .u32(0L)
            .uuid(agent)
            .uuid(agent)
            .uuid(Uuid.ZERO)
            .u32(0x7FFFFFFFL)
            .u32(0x7FFFFFFFL)
            .u32(0L)
            .u32(0L)
            .u32(0x7FFFFFFFL)
            .bool(false)
            .uuid(Uuid.ZERO)
            .u8(21)
            .u8(21)
            .u32(0L)
            .u8(0)
            .s32(0)
            .str1("New Applause")
            .str1("created")
            .s32(1700000100)
            .u32(0L)
            .toByteArray()

    @Test fun createGestureAsyncCreatesAndUploads() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, withUpdateGestureCap = true)
            try {
                connect(session, socket)
                val watcher =
                    Thread {
                        await("CreateInventoryItem packet") {
                            sentPackets(socket, Msg.CreateInventoryItem).isNotEmpty()
                        }
                        val r = WireReader(sentPackets(socket, Msg.CreateInventoryItem).first().body)
                        r.uuid()
                        r.uuid()
                        r.u32()
                        val folderId = r.uuid()
                        val txId = r.uuid()
                        val reply = buildCreateGestureReply(folderId, txId)
                        socket.enqueue(packet(2, Msg.UpdateCreateInventoryItem, reply))
                    }
                watcher.start()
                val created =
                    session.createGestureAsync(
                        folderId = root,
                        name = "New Applause",
                        gesture = sampleGesture(),
                        description = "created",
                    )
                watcher.join(5_000)
                assertEquals(createdItemId, created.id)
                assertEquals(updatedAssetId, created.assetId)
                assertEquals(21, created.assetType)
            } finally {
                scope.cancel()
                socket.close()
            }
        }
}

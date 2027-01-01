package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class InventoryPurgeFolderTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val rootId = Uuid.fromString("10000000-0000-0000-0000-000000000001")
    private val trashId = Uuid.fromString("10000000-0000-0000-0000-000000000014")
    private val lostId = Uuid.fromString("10000000-0000-0000-0000-000000000016")
    private val clothingId = Uuid.fromString("10000000-0000-0000-0000-000000000005")
    private val trashSubId = Uuid.fromString("10000000-0000-0000-0000-000000000099")
    private val trashItemId = Uuid.fromString("20000000-0000-0000-0000-000000000001")
    private val trashSubItemId = Uuid.fromString("20000000-0000-0000-0000-000000000002")
    private val assetId = Uuid.fromString("30000000-0000-0000-0000-000000000001")

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54321
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()

        @Volatile
        private var closed = false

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
            next.copyInto(buffer, endIndex = minOf(next.size, buffer.size))
            return ReceivedDatagram(minOf(next.size, buffer.size), remoteHost, remotePort)
        }

        override fun close() {
            closed = true
        }
    }

    private fun sentPackets(
        socket: ScriptedSocket,
        id: Int,
    ) = socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

    private fun trashFetchXml(): ByteArray =
        Llsd
            .toXml(
                mapOf(
                    "folders" to
                        listOf(
                            mapOf(
                                "folder_id" to trashId,
                                "owner_id" to agent,
                                "categories" to
                                    listOf(
                                        mapOf(
                                            "category_id" to trashSubId,
                                            "parent_id" to trashId,
                                            "name" to "Old Subfolder",
                                            "type_default" to -1,
                                            "version" to 1,
                                        ),
                                    ),
                                "items" to
                                    listOf(
                                        mapOf(
                                            "item_id" to trashItemId,
                                            "parent_id" to trashId,
                                            "name" to "Discarded Lamp",
                                            "type" to 6,
                                            "inv_type" to 6,
                                            "desc" to "",
                                            "asset_id" to assetId,
                                        ),
                                    ),
                            ),
                            mapOf(
                                "folder_id" to trashSubId,
                                "owner_id" to agent,
                                "categories" to emptyList<Any>(),
                                "items" to
                                    listOf(
                                        mapOf(
                                            "item_id" to trashSubItemId,
                                            "parent_id" to trashSubId,
                                            "name" to "Nested Junk",
                                            "type" to 6,
                                            "inv_type" to 6,
                                            "desc" to "",
                                            "asset_id" to assetId,
                                        ),
                                    ),
                            ),
                        ),
                ),
            ).encodeToByteArray()

    private fun seedCapsXml(): ByteArray =
        Llsd
            .toXml(
                mapOf(
                    "FetchInventoryDescendents2" to "http://test/fetch",
                    "InventoryAPIv3" to "http://test/ais",
                ),
            ).encodeToByteArray()

    private fun createTestHttp(
        aisRequests: CopyOnWriteArrayList<Pair<String, String>>,
        aisStatusProvider: () -> Int,
    ): Http =
        object : Http {
            override suspend fun get(
                url: String,
                headers: Map<String, String>,
                timeoutMs: Int,
            ): HttpResponse = HttpResponse(200, ByteArray(0))

            override suspend fun post(
                url: String,
                body: ByteArray,
                contentType: String,
                headers: Map<String, String>,
                timeoutMs: Int,
            ): HttpResponse =
                when (url) {
                    "http://test/seed" -> HttpResponse(200, seedCapsXml())
                    "http://test/fetch" -> HttpResponse(200, trashFetchXml())
                    else -> HttpResponse(200, ByteArray(0))
                }

            override suspend fun request(
                method: String,
                url: String,
                body: ByteArray?,
                contentType: String?,
                headers: Map<String, String>,
                timeoutMs: Int,
            ): HttpResponse {
                aisRequests += method to url
                return HttpResponse(aisStatusProvider(), "<llsd><map></map></llsd>".encodeToByteArray())
            }
        }

    private suspend fun connectSession(
        scope: CoroutineScope,
        socket: ScriptedSocket,
        http: Http,
    ): Pair<ViewerSession, Circuit> {
        val skeleton =
            listOf(
                InventoryFolder(rootId, null, "My Inventory", 8, 1),
                InventoryFolder(clothingId, rootId, "Clothing", 5, 1),
                InventoryFolder(trashId, rootId, "Trash", 14, 1),
                InventoryFolder(lostId, rootId, "Lost And Found", 16, 1),
            )
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        val session = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
        val moveBody =
            WireWriter()
                .uuid(agent)
                .uuid(sessionId)
                .vec3(128f, 128f, 30f)
                .vec3(0f, 1f, 0f)
                .u64(0L)
                .toByteArray()
        socket.enqueue(PacketCodec.encode(1, PacketFlags.RELIABLE, Msg.AgentMovementComplete, moveBody))
        session.connect(
            LoginResult(
                agentId = agent.toString(),
                sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(),
                circuitCode = 4242,
                simIp = "127.0.0.1",
                simPort = 9000,
                seedCapability = "http://test/seed",
                firstName = "Linkpoint",
                lastName = "Tester",
                regionX = 0,
                regionY = 0,
                message = "",
                buddies = emptyList(),
                inventoryRootId = rootId.toString(),
                mfaHash = null,
                raw = emptyMap(),
                inventorySkeleton = skeleton,
            ),
        )
        val deadline = System.currentTimeMillis() + 10_000
        while (!session.capabilities.value.containsKey("InventoryAPIv3")) {
            assertTrue("timed out waiting for capabilities", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
        return session to circuit
    }

    @Test
    fun purgeInventoryDescendentsMessageEncodesAgentSessionAndFolderId() {
        val outgoing = Messages.purgeInventoryDescendents(agent, sessionId, trashId)
        assertEquals(Msg.PurgeInventoryDescendents, outgoing.id)
        assertTrue(outgoing.reliable)
        val r = WireReader(outgoing.body)
        assertEquals(agent, r.uuid())
        assertEquals(sessionId, r.uuid())
        assertEquals(trashId, r.uuid())
    }

    @Test
    fun purgeInventoryFolderRoutesAisFirstFallsBackToUdpAndGuardsSystemFolders() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val socket = ScriptedSocket()
            val aisRequests = CopyOnWriteArrayList<Pair<String, String>>()
            var aisStatusForPurge = 200
            val (session, circuit) = connectSession(scope, socket, createTestHttp(aisRequests) { aisStatusForPurge })

            try {
                session.fetchInventoryFolder(trashId)
                assertTrue(
                    session.inventory.value.folders
                        .containsKey(trashSubId),
                )
                assertEquals(
                    1,
                    session.inventory.value.items[trashId]
                        ?.size,
                )

                assertProtectedFolderRejected(session, clothingId)
                assertProtectedFolderRejected(session, rootId)

                session.purgeInventoryFolder(trashId)
                assertEquals(listOf("DELETE" to "http://test/ais/category/$trashId/children"), aisRequests)
                assertTrue(sentPackets(socket, Msg.PurgeInventoryDescendents).isEmpty())
                assertNotNull("Trash folder itself must remain intact", session.inventory.value.folders[trashId])
                assertFalse(
                    "Descendant subfolder must be removed",
                    session.inventory.value.folders
                        .containsKey(trashSubId),
                )
                assertEquals(emptyList<Any>(), session.inventory.value.items[trashId])
                assertFalse(
                    session.inventory.value.items
                        .containsKey(trashSubId),
                )

                aisStatusForPurge = 501
                session.purgeInventoryFolder(lostId)
                val udpPurges = sentPackets(socket, Msg.PurgeInventoryDescendents)
                assertEquals(1, udpPurges.size)
                val reader = WireReader(udpPurges.single().body)
                assertEquals(agent, reader.uuid())
                assertEquals(sessionId, reader.uuid())
                assertEquals(lostId, reader.uuid())
            } finally {
                circuit.close()
                scope.cancel()
            }
        }

    private suspend fun assertProtectedFolderRejected(
        session: ViewerSession,
        folderId: Uuid,
    ) {
        try {
            session.purgeInventoryFolder(folderId)
            fail("Expected IllegalArgumentException for protected folder $folderId")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}

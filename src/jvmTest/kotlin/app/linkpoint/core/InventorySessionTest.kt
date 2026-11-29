package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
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

/**
 * U-22 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): the session's inventory mutations ride
 * the UDP messages when the region offers no InventoryAPIv3 cap
 * (this grid's shape), the local model follows the semantics
 * recorded on ViewerSession, and an AIS cap whose verbs this
 * platform's Http cannot send (FakeHttp leaves `request` at its
 * default, which refuses PATCH) falls back to UDP exactly as the
 * policy requires.
 */
class InventorySessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val root = Uuid(1000L, 1L)
    private val sub = Uuid(1000L, 2L)
    private val sub2 = Uuid(1000L, 3L)
    private val item = Uuid(1000L, 4L)
    private val asset = Uuid(1000L, 5L)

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

    private fun sentPackets(socket: ScriptedSocket, id: Int) =
        socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

    /** The descendents answer for [root]: two subfolders and one fully-recorded item. */
    private fun descendentsXml(): ByteArray = Llsd.toXml(
        mapOf(
            "folders" to listOf(
                mapOf(
                    "folder_id" to root, "owner_id" to agent,
                    "categories" to listOf(
                        mapOf("category_id" to sub, "parent_id" to root, "name" to "Subfolder", "type_default" to -1, "version" to 1),
                        mapOf("category_id" to sub2, "parent_id" to root, "name" to "Other", "type_default" to -1, "version" to 1),
                    ),
                    "items" to listOf(
                        mapOf(
                            "item_id" to item, "parent_id" to root, "name" to "Thing", "type" to 6, "inv_type" to 6,
                            "desc" to "a thing", "asset_id" to asset,
                            "permissions" to mapOf(
                                "creator_id" to agent, "owner_id" to agent, "group_id" to Uuid.ZERO,
                                "base_mask" to 2147483647, "owner_mask" to 2147483647, "group_mask" to 0,
                                "everyone_mask" to 0, "next_owner_mask" to 2147483647, "is_owner_group" to false,
                            ),
                            "sale_info" to mapOf("sale_price" to 0, "sale_type" to 0),
                            "flags" to 0, "created_at" to 1700000000,
                        )
                    ),
                )
            )
        )
    ).encodeToByteArray()

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket, withAisCap: Boolean): ViewerSession {
        val caps = mutableMapOf<String, Any?>("FetchInventoryDescendents2" to "http://test/fetch")
        if (withAisCap) caps["InventoryAPIv3"] = "http://test/ais"
        val http = FakeHttp { url, _ ->
            when (url) {
                "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                "http://test/fetch" -> HttpResponse(200, descendentsXml())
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
            ),
        )
        await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
        // Caps land in their own job; wait for the fetch cap before using it.
        await("capabilities settled") { session.capabilities.value.containsKey("FetchInventoryDescendents2") }
        session.fetchInventoryFolder(root)
        assertEquals("Thing", session.inventory.value.items[root]?.single()?.name)
        assertEquals(agent, session.inventory.value.items[root]?.single()?.creatorId)
        socket.sent.clear()
    }

    @Test fun renameWithoutAisCapSendsUdpUpdateAndRenamesLocally() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, withAisCap = false)
        connect(session, socket)

        session.renameInventoryItem(item, "Renamed")
        val sent = sentPackets(socket, Msg.UpdateInventoryItem)
        assertEquals(1, sent.size)
        val r = WireReader(sent[0].body)
        r.uuid(); r.uuid(); r.uuid() // AgentData + message TransactionID
        assertEquals(1, r.u8())
        assertEquals(item, r.uuid())
        // Skip to the name: folder, callback, creator, owner, group, 5 masks, group-owned, txn id, type, inv type, flags, sale type, sale price.
        r.uuid(); r.u32(); r.uuid(); r.uuid(); r.uuid()
        repeat(5) { r.u32() }
        r.bool(); r.uuid(); r.u8(); r.u8(); r.u32(); r.u8(); r.s32()
        assertEquals("Renamed", r.str1())
        assertEquals("Renamed", session.inventory.value.items[root]?.single()?.name)
        scope.cancel()
    }

    @Test fun deleteItemSendsRemoveAndDropsLocalCopy() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, withAisCap = false)
        connect(session, socket)

        session.deleteInventoryItem(item)
        val sent = sentPackets(socket, Msg.RemoveInventoryItem)
        assertEquals(1, sent.size)
        val r = WireReader(sent[0].body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertEquals(1, r.u8()); assertEquals(item, r.uuid())
        assertTrue(session.inventory.value.items[root].isNullOrEmpty())
        scope.cancel()
    }

    @Test fun moveFolderSendsMoveAndReparentsLocally() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, withAisCap = false)
        connect(session, socket)

        session.moveInventoryFolder(sub, sub2)
        val sent = sentPackets(socket, Msg.MoveInventoryFolder)
        assertEquals(1, sent.size)
        val r = WireReader(sent[0].body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertFalse(r.bool()) // Stamp
        assertEquals(1, r.u8())
        assertEquals(sub, r.uuid()); assertEquals(sub2, r.uuid())
        assertEquals(sub2, session.inventory.value.folders[sub]?.parentId)
        scope.cancel()
    }

    @Test fun createFolderSendsCreateAndAddsLocally() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, withAisCap = false)
        connect(session, socket)

        val id = session.createInventoryFolder(root, "Fresh")
        val sent = sentPackets(socket, Msg.CreateInventoryFolder)
        assertEquals(1, sent.size)
        val r = WireReader(sent[0].body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertEquals(id, r.uuid()) // the returned id is the packet's client-generated FolderID
        assertEquals(root, r.uuid())
        assertEquals("Fresh", session.inventory.value.folders[id]?.name)
        assertEquals(root, session.inventory.value.folders[id]?.parentId)
        scope.cancel()
    }

    @Test fun renameWithAisCapButUnsendableVerbFallsBackToUdp() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, withAisCap = true)
        connect(session, socket)

        // FakeHttp leaves Http.request at its default, which refuses
        // PATCH: the verb is unavailable on this platform, which the
        // policy treats as "no AIS path" — the rename rides UDP.
        session.renameInventoryItem(item, "Renamed Anyway")
        val sent = sentPackets(socket, Msg.UpdateInventoryItem)
        assertEquals(1, sent.size)
        assertEquals("Renamed Anyway", session.inventory.value.items[root]?.single()?.name)
        scope.cancel()
    }
}

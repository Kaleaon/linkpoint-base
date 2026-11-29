package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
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
 * U-23 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): the login skeleton's orphaned folders
 * are re-filed by the viewer's rule and the grid is told with
 * MoveInventoryFolder; the login lost-items fetch (descendents
 * path, then the AIS `/orphans` path) recovers parentless items
 * into Lost and Found with MoveInventoryItem.
 */
class OrphanRecoverySessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val root = Uuid(1000L, 1L)
    private val lnf = Uuid(1000L, 2L)
    private val orphanFolder = Uuid(1000L, 3L)
    private val protectedOrphan = Uuid(1000L, 4L)
    private val missing = Uuid(1000L, 99L)
    private val lostItem = Uuid(1000L, 5L)
    private val asset = Uuid(1000L, 6L)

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

    /** Root + Lost and Found, one plain orphan (missing parent), one protected-type orphan (missing parent). */
    private fun skeleton() = listOf(
        InventoryFolder(root, null, "My Inventory", 8, 1),
        InventoryFolder(lnf, root, "Lost and Found", 16, 1),
        InventoryFolder(orphanFolder, missing, "Stranded", -1, 1),
        InventoryFolder(protectedOrphan, missing, "Stranded Trash", 14, 1),
    )

    /** The descendents answer to the null-folder request: one lost group holding one item. */
    private fun lostGroupXml(): ByteArray = Llsd.toXml(
        mapOf(
            "folders" to listOf(
                mapOf(
                    "folder_id" to Uuid.ZERO, "owner_id" to agent,
                    "categories" to emptyList<Any>(),
                    "items" to listOf(
                        mapOf(
                            "item_id" to lostItem, "name" to "Lost Thing", "type" to 6, "inv_type" to 6,
                            "desc" to "", "asset_id" to asset,
                        )
                    ),
                )
            )
        )
    ).encodeToByteArray()

    private fun emptyFetchXml(): ByteArray = Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray()

    /** The AIS `/orphans` answer: an `_embedded` items map holding one parentless item. */
    private fun orphansXml(): ByteArray = Llsd.toXml(
        mapOf(
            "_embedded" to mapOf(
                "items" to mapOf(
                    lostItem.toString() to mapOf(
                        "item_id" to lostItem, "name" to "Lost Thing", "type" to 6, "inv_type" to 6,
                        "desc" to "", "asset_id" to asset,
                    )
                )
            )
        )
    ).encodeToByteArray()

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket, withAisCap: Boolean): ViewerSession {
        val caps = mutableMapOf<String, Any?>("FetchInventoryDescendents2" to "http://test/fetch")
        if (withAisCap) caps["InventoryAPIv3"] = "http://test/ais"
        val http = FakeHttp { url, body ->
            when {
                url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                url == "http://test/ais/orphans" -> HttpResponse(200, orphansXml())
                url == "http://test/fetch" && body.contains(Uuid.ZERO.toString()) ->
                    HttpResponse(200, lostGroupXml())
                url == "http://test/fetch" -> HttpResponse(200, emptyFetchXml())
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

    /** All (folder, new parent) pairs the session has sent in MoveInventoryFolder packets so far. */
    private fun folderMoves(socket: ScriptedSocket): List<Pair<Uuid, Uuid>> =
        sentPackets(socket, Msg.MoveInventoryFolder).flatMap { p ->
            val r = WireReader(p.body)
            r.uuid(); r.uuid(); r.bool()
            val count = r.u8()
            (0 until count).map { r.uuid() to r.uuid() }
        }

    /** All (item, folder) pairs the session has sent in MoveInventoryItem packets so far. */
    private fun itemMoves(socket: ScriptedSocket): List<Pair<Uuid, Uuid>> =
        sentPackets(socket, Msg.MoveInventoryItem).flatMap { p ->
            val r = WireReader(p.body)
            r.uuid(); r.uuid(); r.bool()
            val count = r.u8()
            (0 until count).map { val itemId = r.uuid(); val folderId = r.uuid(); r.str1(); itemId to folderId }
        }

    @Test fun loginRecoveryRefilesSkeletonOrphansAndFetchesLostItems() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, withAisCap = false)
        connect(session, socket)

        // The login pass: skeleton orphans re-filed (plain -> Lost
        // and Found, protected type -> root), grid told per folder.
        await("skeleton orphan recovery") { session.orphanedFolders.value.size == 2 }
        // The record lands a breath before the packets do (same
        // call stack, another thread): wait for the wire, too.
        await("folder moves sent") { folderMoves(socket).size == 2 }
        val moves = folderMoves(socket)
        assertTrue("plain orphan moves to Lost and Found: $moves", moves.contains(orphanFolder to lnf))
        assertTrue("protected orphan moves to the root: $moves", moves.contains(protectedOrphan to root))
        assertEquals(lnf, session.inventory.value.folders[orphanFolder]?.parentId)
        assertEquals(root, session.inventory.value.folders[protectedOrphan]?.parentId)
        assertEquals(setOf(orphanFolder, protectedOrphan), session.orphanedFolders.value.map { it.id }.toSet())
        // The records keep the broken parent they arrived with.
        assertTrue(session.orphanedFolders.value.all { it.parentId == missing })

        // The lost-items fetch: the null-folder group lands in Lost
        // and Found, grid told, item recorded.
        await("lost item recovery") { session.orphanedItems.value.size == 1 }
        await("item move sent") { itemMoves(socket).size == 1 }
        assertEquals(lostItem to lnf, itemMoves(socket).single())
        val filed = session.inventory.value.items[lnf]?.single()
        assertEquals(lostItem, filed?.id)
        assertEquals(lnf, filed?.parentId)
        // The recorded orphan keeps the parent it arrived with: none.
        assertEquals(Uuid.ZERO, session.orphanedItems.value.single().parentId)

        // A second explicit fetch against a service that keeps
        // reporting the item parentless does not double-record it.
        val again = session.fetchLostItems()
        assertEquals(0, again)
        assertEquals(1, session.orphanedItems.value.size)
        scope.cancel()
    }

    @Test fun aisOrphansFetchRecoversIntoLostAndFound() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, withAisCap = true)
        connect(session, socket)

        await("AIS lost item recovery") { session.orphanedItems.value.size == 1 }
        await("AIS item move sent") { itemMoves(socket).size == 1 }
        assertEquals(lostItem to lnf, itemMoves(socket).single())
        assertEquals(lostItem, session.inventory.value.items[lnf]?.single()?.id)
        // The same login pass recovered the skeleton's orphan folders.
        assertEquals(2, session.orphanedFolders.value.size)
        scope.cancel()
    }
}

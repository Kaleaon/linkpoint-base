package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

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
            if (closed) return null
            val next =
                queue.poll() ?: run {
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

    /** The descendents answer for [root]: two subfolders and one fully-recorded item. */
    private fun descendentsXml(): ByteArray =
        Llsd
            .toXml(
                mapOf(
                    "folders" to
                        listOf(
                            mapOf(
                                "folder_id" to root,
                                "owner_id" to agent,
                                "categories" to
                                    listOf(
                                        mapOf(
                                            "category_id" to sub,
                                            "parent_id" to root,
                                            "name" to "Subfolder",
                                            "type_default" to -1,
                                            "version" to 1,
                                        ),
                                        mapOf(
                                            "category_id" to sub2,
                                            "parent_id" to root,
                                            "name" to "Other",
                                            "type_default" to -1,
                                            "version" to 1,
                                        ),
                                    ),
                                "items" to
                                    listOf(
                                        mapOf(
                                            "item_id" to item,
                                            "parent_id" to root,
                                            "name" to "Thing",
                                            "type" to 6,
                                            "inv_type" to 6,
                                            "desc" to "a thing",
                                            "asset_id" to asset,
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
                                            "created_at" to 1700000000,
                                        ),
                                    ),
                            ),
                        ),
                ),
            ).encodeToByteArray()

    private fun newSession(
        scope: CoroutineScope,
        socket: ScriptedSocket,
        withAisCap: Boolean,
    ): ViewerSession {
        val caps = mutableMapOf<String, Any?>("FetchInventoryDescendents2" to "http://test/fetch")
        if (withAisCap) caps["InventoryAPIv3"] = "http://test/ais"
        val http =
            FakeHttp { url, _ ->
                when (url) {
                    "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                    "http://test/fetch" -> HttpResponse(200, descendentsXml())
                    else -> HttpResponse(200, ByteArray(0))
                }
            }
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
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
                    .vec3(128f, 128f, 30f)
                    .vec3(0f, 1f, 0f)
                    .u64(0L)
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
                simPort = 9000,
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
        await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
        // Caps land in their own job; wait for the fetch cap before using it.
        await("capabilities settled") { session.capabilities.value.containsKey("FetchInventoryDescendents2") }
        session.fetchInventoryFolder(root)
        assertEquals(
            "Thing",
            session.inventory.value.items[root]
                ?.single()
                ?.name,
        )
        assertEquals(
            agent,
            session.inventory.value.items[root]
                ?.single()
                ?.creatorId,
        )
        socket.sent.clear()
    }

    @Test fun renameWithoutAisCapSendsUdpUpdateAndRenamesLocally() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, withAisCap = false)
            connect(session, socket)

            session.renameInventoryItem(item, "Renamed")
            val sent = sentPackets(socket, Msg.UpdateInventoryItem)
            assertEquals(1, sent.size)
            val r = WireReader(sent[0].body)
            r.uuid()
            r.uuid()
            r.uuid() // AgentData + message TransactionID
            assertEquals(1, r.u8())
            assertEquals(item, r.uuid())
            // Skip to the name: folder, callback, creator, owner, group, 5 masks, group-owned, txn id, type, inv type, flags, sale type, sale price.
            r.uuid()
            r.u32()
            r.uuid()
            r.uuid()
            r.uuid()
            repeat(5) { r.u32() }
            r.bool()
            r.uuid()
            r.u8()
            r.u8()
            r.u32()
            r.u8()
            r.s32()
            assertEquals("Renamed", r.str1())
            assertEquals(
                "Renamed",
                session.inventory.value.items[root]
                    ?.single()
                    ?.name,
            )
            scope.cancel()
        }

    @Test fun deleteItemSendsRemoveAndDropsLocalCopy() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, withAisCap = false)
            connect(session, socket)

            session.deleteInventoryItem(item)
            val sent = sentPackets(socket, Msg.RemoveInventoryItem)
            assertEquals(1, sent.size)
            val r = WireReader(sent[0].body)
            assertEquals(agent, r.uuid())
            assertEquals(sessionId, r.uuid())
            assertEquals(1, r.u8())
            assertEquals(item, r.uuid())
            assertTrue(
                session.inventory.value.items[root]
                    .isNullOrEmpty(),
            )
            scope.cancel()
        }

    @Test fun moveFolderSendsMoveAndReparentsLocally() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, withAisCap = false)
            connect(session, socket)

            session.moveInventoryFolder(sub, sub2)
            val sent = sentPackets(socket, Msg.MoveInventoryFolder)
            assertEquals(1, sent.size)
            val r = WireReader(sent[0].body)
            assertEquals(agent, r.uuid())
            assertEquals(sessionId, r.uuid())
            assertFalse(r.bool()) // Stamp
            assertEquals(1, r.u8())
            assertEquals(sub, r.uuid())
            assertEquals(sub2, r.uuid())
            assertEquals(
                sub2,
                session.inventory.value.folders[sub]
                    ?.parentId,
            )
            scope.cancel()
        }

    @Test fun createFolderSendsCreateAndAddsLocally() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, withAisCap = false)
            connect(session, socket)

            val id = session.createInventoryFolder(root, "Fresh")
            val sent = sentPackets(socket, Msg.CreateInventoryFolder)
            assertEquals(1, sent.size)
            val r = WireReader(sent[0].body)
            assertEquals(agent, r.uuid())
            assertEquals(sessionId, r.uuid())
            assertEquals(id, r.uuid()) // the returned id is the packet's client-generated FolderID
            assertEquals(root, r.uuid())
            assertEquals(
                "Fresh",
                session.inventory.value.folders[id]
                    ?.name,
            )
            assertEquals(
                root,
                session.inventory.value.folders[id]
                    ?.parentId,
            )
            scope.cancel()
        }

    @Test fun renameWithAisCapButUnsendableVerbFallsBackToUdp() =
        runBlocking {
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
            assertEquals(
                "Renamed Anyway",
                session.inventory.value.items[root]
                    ?.single()
                    ?.name,
            )
            scope.cancel()
        }

    @Test fun largeFolderFetchAndChildrenLookupBenchmark() =
        runBlocking {
            val folderCount = 4_000
            val itemCount = 5_000
            val lnf = Uuid(2000L, 1L)
            val targetFolder = Uuid(2000L, 2L)
            val carriedOk = Uuid(2000L, 3L)
            val carriedOrphan = Uuid(2000L, 4L)
            val missingParent = Uuid(2000L, 999_999L)
            val lostOnlyFolder = Uuid(2000L, 5L)

            // Build a large login skeleton with nested folders under root.
            val skeleton = ArrayList<app.linkpoint.core.model.InventoryFolder>(folderCount + 3)
            skeleton.add(
                app.linkpoint.core.model
                    .InventoryFolder(root, null, "My Inventory", 8, 1),
            )
            skeleton.add(
                app.linkpoint.core.model
                    .InventoryFolder(lnf, root, "Lost and Found", 16, 1),
            )
            skeleton.add(
                app.linkpoint.core.model
                    .InventoryFolder(targetFolder, root, "Big Folder", -1, 1),
            )
            for (i in 0 until folderCount) {
                val id = Uuid(3000L, i.toLong() + 1L)
                val parent = if (i < 100) root else Uuid(3000L, (i % 100).toLong() + 1L)
                skeleton.add(
                    app.linkpoint.core.model
                        .InventoryFolder(id, parent, "Folder_${folderCount - i}", -1, 1),
                )
            }

            // Build a large descendents reply with thousands of items, duplicate carried category (latest wins),
            // one orphaned carried category, and a folder containing only a lost item (must not be marked loaded).
            val largeItems =
                (0 until itemCount).map { i ->
                    mapOf(
                        "item_id" to Uuid(4000L, i.toLong() + 1L),
                        "parent_id" to targetFolder,
                        "name" to "Item_${(itemCount - i).toString().padStart(5, '0')}",
                        "type" to 6,
                        "inv_type" to 6,
                        "desc" to "",
                        "asset_id" to asset,
                    )
                }
            val largeReplyXml =
                Llsd
                    .toXml(
                        mapOf(
                            "folders" to
                                listOf(
                                    mapOf(
                                        "folder_id" to targetFolder,
                                        "owner_id" to agent,
                                        "categories" to
                                            listOf(
                                                // First copy has a missing parent; second copy has a valid parent
                                                // (latest must win).
                                                mapOf(
                                                    "category_id" to carriedOk,
                                                    "parent_id" to missingParent,
                                                    "name" to "DupOld",
                                                    "type_default" to -1,
                                                    "version" to 1,
                                                ),
                                                mapOf(
                                                    "category_id" to carriedOk,
                                                    "parent_id" to targetFolder,
                                                    "name" to "DupLatest",
                                                    "type_default" to -1,
                                                    "version" to 2,
                                                ),
                                                mapOf(
                                                    "category_id" to carriedOrphan,
                                                    "parent_id" to missingParent,
                                                    "name" to "CarriedOrphan",
                                                    "type_default" to -1,
                                                    "version" to 1,
                                                ),
                                            ),
                                        "items" to largeItems,
                                    ),
                                    mapOf(
                                        "folder_id" to lostOnlyFolder,
                                        "owner_id" to agent,
                                        "categories" to emptyList<Any>(),
                                        "items" to
                                            listOf(
                                                mapOf(
                                                    "item_id" to Uuid(4000L, 999_999L),
                                                    "parent_id" to Uuid.ZERO,
                                                    "name" to "StrayItem",
                                                    "type" to 6,
                                                    "inv_type" to 6,
                                                    "desc" to "",
                                                    "asset_id" to asset,
                                                ),
                                            ),
                                    ),
                                ),
                        ),
                    ).encodeToByteArray()

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val caps = mapOf<String, Any?>("FetchInventoryDescendents2" to "http://test/fetch")
            val http =
                FakeHttp { url, body ->
                    when {
                        url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                        url == "http://test/fetch" && body.contains(Uuid.ZERO.toString()) ->
                            HttpResponse(200, Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray())
                        url == "http://test/fetch" -> HttpResponse(200, largeReplyXml)
                        else -> HttpResponse(200, ByteArray(0))
                    }
                }
            val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
            val session = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })

            socket.enqueue(
                packet(
                    1,
                    Msg.AgentMovementComplete,
                    WireWriter()
                        .uuid(agent)
                        .uuid(sessionId)
                        .vec3(128f, 128f, 30f)
                        .vec3(0f, 1f, 0f)
                        .u64(0L)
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
                    simPort = 9000,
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
                    inventorySkeleton = skeleton,
                ),
            )
            await("capabilities settled") { session.capabilities.value.containsKey("FetchInventoryDescendents2") }

            val fetchStartNs = System.nanoTime()
            session.fetchInventoryFolder(targetFolder)
            val fetchElapsedMs = (System.nanoTime() - fetchStartNs) / 1_000_000.0

            val state = session.inventory.value
            assertEquals(itemCount, state.items[targetFolder]?.size)
            assertEquals("Item_00001", state.items[targetFolder]?.first()?.name)
            assertEquals("Item_05000", state.items[targetFolder]?.last()?.name)
            assertTrue(targetFolder in state.loaded)
            assertFalse(lostOnlyFolder in state.loaded)
            assertEquals("DupLatest", state.folders[carriedOk]?.name)
            assertEquals(targetFolder, state.folders[carriedOk]?.parentId)
            assertEquals(lnf, state.folders[carriedOrphan]?.parentId)
            assertEquals(listOf(carriedOrphan), session.orphanedFolders.value.map { it.id })

            val lookupStartNs = System.nanoTime()
            var totalChildren = 0
            repeat(20) {
                totalChildren += state.children(root).size
                for (i in 0 until 100) {
                    totalChildren += state.children(Uuid(3000L, i.toLong() + 1L)).size
                }
            }
            val lookupElapsedMs = (System.nanoTime() - lookupStartNs) / 1_000_000.0
            assertTrue(totalChildren > 0)
            println(
                "BENCHMARK largeFolderFetchAndChildrenLookup: fetch=${"%.2f".format(fetchElapsedMs)}ms, " +
                    "childrenLookups(2020)=${"%.2f".format(lookupElapsedMs)}ms",
            )
            scope.cancel()
        }

    @Test fun fetchEmptyFolderMarksLoadedWithEmptyItems() =
        runBlocking {
            runFetchEmptyFolderTest(SessionIds(agent, sessionId, root, item, asset), ScriptedSocket())
        }

    @Test fun refetchEmptiedFolderClearsCachedItems() =
        runBlocking {
            runRefetchEmptiedFolderTest(SessionIds(agent, sessionId, root, item, asset), ScriptedSocket())
        }

    @Test fun refetchFolderPrunesDeletedSubfoldersAndDescendants() =
        runBlocking {
            runPruneDeletedSubfoldersTest(SessionIds(agent, sessionId, root, item, asset), ScriptedSocket())
        }

    @Test fun copyInventoryItemIntoOpenedEmptyFolderTriggersRefetch() =
        runBlocking {
            val socket = ScriptedSocket()
            runCopyIntoEmptyFolderTest(
                SessionIds(agent, sessionId, root, item, asset),
                socket,
                clearSent = { socket.sent.clear() },
                sentCopyCount = { sentPackets(socket, Msg.CopyInventoryItem).size },
            )
        }
}

private data class SessionIds(
    val agent: Uuid,
    val sessionId: Uuid,
    val root: Uuid,
    val item: Uuid,
    val asset: Uuid,
)

private suspend fun runFetchEmptyFolderTest(
    ids: SessionIds,
    socket: UdpSocket,
) {
    val emptyFolder = Uuid(5000L, 1L)
    val omittedFolder = Uuid(5000L, 2L)
    val skeleton =
        listOf(
            InventoryFolder(ids.root, null, "My Inventory", 8, 1),
            InventoryFolder(emptyFolder, ids.root, "Empty", -1, 1),
            InventoryFolder(omittedFolder, ids.root, "Omitted", -1, 1),
        )
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val session =
        connectSkeletonSession(scope, socket, ids, skeleton) { body ->
            if (body.contains(emptyFolder.toString())) folderReplyXml(ids.agent, emptyFolder) else emptyFoldersXml()
        }
    session.fetchInventoryFolder(emptyFolder)
    session.fetchInventoryFolder(omittedFolder)
    val state = session.inventory.value
    assertTrue(emptyFolder in state.loaded)
    assertEquals(emptyList<InventoryItem>(), state.items[emptyFolder])
    assertTrue(omittedFolder in state.loaded)
    assertEquals(emptyList<InventoryItem>(), state.items[omittedFolder])
    scope.cancel()
}

private suspend fun runRefetchEmptiedFolderTest(
    ids: SessionIds,
    socket: UdpSocket,
) {
    val targetFolder = Uuid(5100L, 1L)
    val skeleton =
        listOf(
            InventoryFolder(ids.root, null, "My Inventory", 8, 1),
            InventoryFolder(targetFolder, ids.root, "Target", -1, 1),
        )
    var emptied = false
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val session =
        connectSkeletonSession(scope, socket, ids, skeleton) { body ->
            when {
                !body.contains(targetFolder.toString()) -> emptyFoldersXml()
                emptied -> folderReplyXml(ids.agent, targetFolder)
                else ->
                    folderReplyXml(
                        ids.agent,
                        targetFolder,
                        items = listOf(itemEntry(ids.item, targetFolder, "Thing", ids.asset)),
                    )
            }
        }
    session.fetchInventoryFolder(targetFolder)
    assertEquals(
        listOf(ids.item),
        session.inventory.value.items[targetFolder]
            ?.map { it.id },
    )
    emptied = true
    session.fetchInventoryFolder(targetFolder)
    assertTrue(targetFolder in session.inventory.value.loaded)
    assertEquals(emptyList<InventoryItem>(), session.inventory.value.items[targetFolder])
    scope.cancel()
}

private data class PruneFixture(
    val skeleton: List<InventoryFolder>,
    val replies: Map<String, ByteArray>,
    val parentFolder: Uuid = Uuid(5200L, 2L),
    val keptChild: Uuid = Uuid(5200L, 3L),
    val deletedChild: Uuid = Uuid(5200L, 4L),
    val grandchild: Uuid = Uuid(5200L, 5L),
    val siblingFolder: Uuid = Uuid(5200L, 6L),
    val siblingItem: Uuid = Uuid(5200L, 12L),
)

private fun buildPruneFixture(ids: SessionIds): PruneFixture {
    val lnf = Uuid(5200L, 1L)
    val parentFolder = Uuid(5200L, 2L)
    val keptChild = Uuid(5200L, 3L)
    val deletedChild = Uuid(5200L, 4L)
    val grandchild = Uuid(5200L, 5L)
    val siblingFolder = Uuid(5200L, 6L)
    val deletedItem = Uuid(5200L, 10L)
    val grandchildItem = Uuid(5200L, 11L)
    val siblingItem = Uuid(5200L, 12L)
    val skeleton =
        listOf(
            InventoryFolder(ids.root, null, "My Inventory", 8, 1),
            InventoryFolder(lnf, ids.root, "Lost and Found", 16, 1),
            InventoryFolder(parentFolder, ids.root, "Parent", -1, 1),
            InventoryFolder(siblingFolder, ids.root, "Sibling", -1, 1),
            InventoryFolder(keptChild, parentFolder, "Kept", -1, 1),
            InventoryFolder(deletedChild, parentFolder, "Deleted", -1, 1),
            InventoryFolder(grandchild, deletedChild, "Grandchild", -1, 1),
        )
    val replies =
        mapOf(
            deletedChild.toString() to
                folderReplyXml(
                    ids.agent,
                    deletedChild,
                    categories = listOf(categoryEntry(grandchild, deletedChild, "Grandchild", 1)),
                    items = listOf(itemEntry(deletedItem, deletedChild, "DelItem", ids.asset)),
                ),
            grandchild.toString() to
                folderReplyXml(
                    ids.agent,
                    grandchild,
                    items = listOf(itemEntry(grandchildItem, grandchild, "GcItem", ids.asset)),
                ),
            siblingFolder.toString() to
                folderReplyXml(
                    ids.agent,
                    siblingFolder,
                    items = listOf(itemEntry(siblingItem, siblingFolder, "SibItem", ids.asset)),
                ),
            parentFolder.toString() to
                folderReplyXml(
                    ids.agent,
                    parentFolder,
                    categories = listOf(categoryEntry(keptChild, parentFolder, "Kept", 2)),
                ),
        )
    return PruneFixture(skeleton, replies)
}

private suspend fun runPruneDeletedSubfoldersTest(
    ids: SessionIds,
    socket: UdpSocket,
) {
    val fx = buildPruneFixture(ids)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val session =
        connectSkeletonSession(scope, socket, ids, fx.skeleton) { body ->
            fx.replies.entries
                .firstOrNull { (k, _) -> body.contains(k) }
                ?.value ?: emptyFoldersXml()
        }
    session.fetchInventoryFolder(fx.deletedChild)
    session.fetchInventoryFolder(fx.grandchild)
    session.fetchInventoryFolder(fx.siblingFolder)
    session.fetchInventoryFolder(fx.parentFolder)
    val after = session.inventory.value
    assertTrue(fx.parentFolder in after.loaded)
    assertEquals(emptyList<InventoryItem>(), after.items[fx.parentFolder])
    assertFalse(fx.deletedChild in after.folders || fx.grandchild in after.folders)
    assertFalse(fx.deletedChild in after.items || fx.grandchild in after.items)
    assertFalse(fx.deletedChild in after.loaded || fx.grandchild in after.loaded)
    assertTrue(ids.root in after.folders && fx.keptChild in after.folders && fx.siblingFolder in after.folders)
    assertEquals(listOf(fx.siblingItem), after.items[fx.siblingFolder]?.map { it.id })
    assertTrue(session.orphanedFolders.value.isEmpty())
    scope.cancel()
}

private suspend fun runCopyIntoEmptyFolderTest(
    ids: SessionIds,
    socket: UdpSocket,
    clearSent: () -> Unit,
    sentCopyCount: () -> Int,
) {
    val emptyFolder = Uuid(5300L, 1L)
    val copiedItem = Uuid(5300L, 2L)
    val skeleton =
        listOf(
            InventoryFolder(ids.root, null, "My Inventory", 8, 1),
            InventoryFolder(emptyFolder, ids.root, "Empty Target", -1, 1),
        )
    var fetches = 0
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val session =
        connectSkeletonSession(scope, socket, ids, skeleton) { body ->
            when {
                !body.contains(emptyFolder.toString()) -> emptyFoldersXml()
                ++fetches == 1 -> folderReplyXml(ids.agent, emptyFolder)
                else ->
                    folderReplyXml(
                        ids.agent,
                        emptyFolder,
                        items = listOf(itemEntry(copiedItem, emptyFolder, "Copied Thing", ids.asset)),
                    )
            }
        }
    session.fetchInventoryFolder(emptyFolder)
    assertTrue(emptyFolder in session.inventory.value.loaded)
    clearSent()
    session.copyInventoryItem(ids.item, emptyFolder, "Copied Thing")
    assertEquals(1, sentCopyCount())
    assertEquals(2, fetches)
    assertEquals(
        listOf(copiedItem),
        session.inventory.value.items[emptyFolder]
            ?.map { it.id },
    )
    scope.cancel()
}

private fun emptyFoldersXml(): ByteArray = Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray()

private fun categoryEntry(
    id: Uuid,
    parentId: Uuid,
    name: String,
    version: Int,
): Map<String, Any?> =
    mapOf(
        "category_id" to id,
        "parent_id" to parentId,
        "name" to name,
        "type_default" to -1,
        "version" to version,
    )

private fun itemEntry(
    id: Uuid,
    parentId: Uuid,
    name: String,
    assetId: Uuid,
): Map<String, Any?> =
    mapOf(
        "item_id" to id,
        "parent_id" to parentId,
        "name" to name,
        "type" to 6,
        "inv_type" to 6,
        "desc" to "",
        "asset_id" to assetId,
    )

private fun folderReplyXml(
    ownerId: Uuid,
    folderId: Uuid,
    categories: List<Map<String, Any?>> = emptyList(),
    items: List<Map<String, Any?>> = emptyList(),
): ByteArray =
    Llsd
        .toXml(
            mapOf(
                "folders" to
                    listOf(
                        mapOf(
                            "folder_id" to folderId,
                            "owner_id" to ownerId,
                            "categories" to categories,
                            "items" to items,
                        ),
                    ),
            ),
        ).encodeToByteArray()

private suspend fun connectSkeletonSession(
    scope: CoroutineScope,
    socket: UdpSocket,
    ids: SessionIds,
    skeleton: List<InventoryFolder>,
    onFetch: (String) -> ByteArray,
): ViewerSession {
    val caps = mapOf<String, Any?>("FetchInventoryDescendents2" to "http://test/fetch")
    val http =
        FakeHttp { url, body ->
            when (url) {
                "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                "http://test/fetch" -> HttpResponse(200, onFetch(body))
                else -> HttpResponse(200, ByteArray(0))
            }
        }
    val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
    val session = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
    val moveBody =
        WireWriter()
            .uuid(ids.agent)
            .uuid(ids.sessionId)
            .vec3(128f, 128f, 30f)
            .vec3(0f, 1f, 0f)
            .u64(0L)
            .toByteArray()
    val movePacket = PacketCodec.encode(1, PacketFlags.RELIABLE, Msg.AgentMovementComplete, moveBody)
    socket.javaClass.getMethod("enqueue", ByteArray::class.java).invoke(socket, movePacket)
    session.connect(
        LoginResult(
            agentId = ids.agent.toString(),
            sessionId = ids.sessionId.toString(),
            secureSessionId = ids.sessionId.toString(),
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
            inventoryRootId = ids.root.toString(),
            mfaHash = null,
            raw = emptyMap(),
            inventorySkeleton = skeleton,
        ),
    )
    val deadline = System.currentTimeMillis() + 10_000
    while (!session.capabilities.value.containsKey("FetchInventoryDescendents2")) {
        assertTrue("timed out waiting for capabilities", System.currentTimeMillis() < deadline)
        Thread.sleep(10)
    }
    return session
}

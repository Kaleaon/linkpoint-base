package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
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

    private fun testHttp(withAisCap: Boolean): FakeHttp {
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
        return http
    }

    private suspend fun connectReady(
        session: ViewerSession,
        socket: ScriptedSocket,
    ) {
        connect(
            session,
            socket,
            agent,
            sessionId,
            ConnectOptions(seedCapability = "http://test/seed", inventoryRootId = root),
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
            val session = newSession(scope, socket, testHttp(withAisCap = false))
            connectReady(session, socket)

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
            val session = newSession(scope, socket, testHttp(withAisCap = false))
            connectReady(session, socket)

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
            val session = newSession(scope, socket, testHttp(withAisCap = false))
            connectReady(session, socket)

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
            val session = newSession(scope, socket, testHttp(withAisCap = false))
            connectReady(session, socket)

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
            val session = newSession(scope, socket, testHttp(withAisCap = true))
            connectReady(session, socket)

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
                                                // First copy has a missing parent; second copy
                                                // has a valid parent (latest must win).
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
}

package app.linkpoint.core.inventory

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Outgoing
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * U-22: the repository's fallback policy (Lumiya's, design §8),
 * exercised op by op — AIS first, UDP when there is provably no
 * AIS path, UDP re-issue only for idempotent field sets, moves
 * always UDP, category copy AIS-only.
 */
class InventoryRepositoryTest {
    private val agent = Uuid(11L, 22L)
    private val session = Uuid(33L, 44L)
    private val parent = Uuid.fromString("11111111-1111-1111-1111-111111111111")
    private val folderId = Uuid.fromString("22222222-2222-2222-2222-222222222222")
    private val itemId = Uuid.fromString("33333333-3333-3333-3333-333333333333")
    private val createdId = Uuid.fromString("44444444-4444-4444-4444-444444444444")
    private val linkId = Uuid.fromString("55555555-5555-5555-5555-555555555555")

    private lateinit var sent: MutableList<Outgoing>
    private lateinit var udp: UdpInventoryDataSource

    @Before
    fun setUp() {
        sent = mutableListOf()
        udp = UdpInventoryDataSource(send = { sent += it }, agentId = { agent }, sessionId = { session })
    }

    /** An AIS fake: records calls, optionally fails every call with [failure]. */
    private class FakeAis(
        var failure: AisHttpException? = null,
    ) : AisOperations {
        val calls = mutableListOf<String>()
        var lastUpdates: Map<String, Any?>? = null

        private fun gate(op: String) {
            calls += op
            failure?.let { throw it }
        }

        override suspend fun copyCategory(
            folderId: String,
            targetFolderId: String,
        ): String {
            gate("copyCategory")
            return "44444444-4444-4444-4444-444444444444"
        }

        override suspend fun createFolder(
            parentId: String,
            name: String,
            folderType: Int,
        ): String {
            gate("createFolder")
            return "44444444-4444-4444-4444-444444444444"
        }

        override suspend fun deleteFolder(folderId: String): Boolean {
            gate("deleteFolder")
            return true
        }

        override suspend fun purgeDescendents(folderId: String): Boolean {
            gate("purgeDescendents")
            return true
        }

        override suspend fun deleteItem(itemId: String): Boolean {
            gate("deleteItem")
            return true
        }

        override suspend fun createLink(
            destFolderId: String,
            linkedId: String,
            type: Int,
            invType: Int,
            name: String,
            desc: String,
        ): String {
            gate("createLink")
            return "55555555-5555-5555-5555-555555555555"
        }

        override suspend fun updateItem(
            itemId: String,
            updates: Map<String, Any?>,
        ): Boolean {
            gate("updateItem")
            lastUpdates = updates
            return true
        }

        override suspend fun updateCategory(
            categoryId: String,
            updates: Map<String, Any?>,
        ): Boolean {
            gate("updateCategory")
            lastUpdates = updates
            return true
        }

        override suspend fun postInventory(
            folderId: String,
            jsonPayload: String,
        ): String = "ais-posted"
    }

    private fun itemRecord() =
        InventoryItem(
            itemId,
            parent,
            "Old Name",
            6,
            6,
            "old desc",
            null,
            creatorId = agent,
            ownerId = agent,
            baseMask = 0x7FFFFFFF,
            ownerMask = 0x7FFFFFFF,
            nextOwnerMask = 0x7FFFFFFF,
            creationDate = 1700000000,
        )

    private fun folderRecord() = InventoryFolder(folderId, parent, "Old Folder", -1, 3)

    @Test
    fun aisPathUsedWhenAvailable() =
        runBlocking {
            val ais = FakeAis()
            val repository = InventoryRepository(ais, udp)

            assertEquals(createdId, repository.createFolder(parent, "Subfolder", 0))
            assertTrue(repository.deleteFolder(folderId))
            assertTrue(repository.purgeFolder(folderId))
            assertTrue(repository.deleteItem(itemId))
            assertEquals(createdId, repository.copyCategory(folderId, parent))
            assertEquals(linkId, repository.createLink(parent, itemId, 24, 6, "Link", ""))
            assertTrue(repository.renameItem(itemRecord(), "New Name"))
            assertEquals(mapOf("name" to "New Name"), ais.lastUpdates)
            assertTrue(repository.renameFolder(folderRecord(), "New Folder"))
            assertEquals(mapOf("name" to "New Folder"), ais.lastUpdates)

            assertTrue("no UDP packet may be sent on the AIS path", sent.isEmpty())
            assertTrue(udp.operationLog.isEmpty())
        }

    @Test
    fun udpOnlyWhenNoAisClient() =
        runBlocking {
            val repository = InventoryRepository(null, udp)

            val newFolder = repository.createFolder(parent, "NewDir", -1)
            assertEquals(Msg.CreateInventoryFolder, sent.last().id)
            assertTrue(newFolder != Uuid.ZERO && newFolder != parent)

            assertTrue(repository.deleteFolder(folderId))
            assertEquals(Msg.RemoveInventoryFolder, sent.last().id)
            assertTrue(repository.purgeFolder(folderId))
            assertEquals(Msg.PurgeInventoryDescendents, sent.last().id)
            assertTrue(repository.deleteItem(itemId))
            assertEquals(Msg.RemoveInventoryItem, sent.last().id)

            // A UDP link create carries no id for the new link.
            assertEquals(null, repository.createLink(parent, itemId, 24, 6, "Link", ""))
            assertEquals(Msg.LinkInventoryItem, sent.last().id)

            assertTrue(repository.renameItem(itemRecord(), "New Name"))
            assertEquals(Msg.UpdateInventoryItem, sent.last().id)
            assertTrue(repository.renameFolder(folderRecord(), "New Folder"))
            assertEquals(Msg.UpdateInventoryFolder, sent.last().id)
        }

    @Test
    fun copyCategoryWithoutAisThrowsInsteadOfInventingAUdpCopy() =
        runBlocking {
            val repository = InventoryRepository(null, udp)
            try {
                repository.copyCategory(folderId, parent)
                fail("Expected AisCapabilityUnavailableException — no UDP category copy exists")
            } catch (e: AisCapabilityUnavailableException) {
                assertEquals(501, e.statusCode)
            }
            assertTrue(sent.isEmpty())
        }

    @Test
    fun capabilityUnavailableFallsBackToUdpForEveryOp() =
        runBlocking {
            val repository =
                InventoryRepository(
                    FakeAis(AisCapabilityUnavailableException(405, "Method Not Allowed")),
                    udp,
                )

            repository.createFolder(parent, "NewDir", -1)
            assertEquals(Msg.CreateInventoryFolder, sent.last().id)
            assertTrue(repository.deleteFolder(folderId))
            assertEquals(Msg.RemoveInventoryFolder, sent.last().id)
            assertTrue(repository.purgeFolder(folderId))
            assertEquals(Msg.PurgeInventoryDescendents, sent.last().id)
            assertTrue(repository.deleteItem(itemId))
            assertEquals(Msg.RemoveInventoryItem, sent.last().id)
            assertEquals(null, repository.createLink(parent, itemId, 24, 6, "Link", ""))
            assertEquals(Msg.LinkInventoryItem, sent.last().id)
            assertTrue(repository.renameItem(itemRecord(), "New Name"))
            assertEquals(Msg.UpdateInventoryItem, sent.last().id)
        }

    @Test
    fun genericAisFailureDoesNotFallBackForNonIdempotentOps() =
        runBlocking {
            val repository = InventoryRepository(FakeAis(AisHttpException(500, "Internal Server Error")), udp)

            try {
                repository.createFolder(parent, "NewDir", -1)
                fail("Expected the AIS failure to propagate")
            } catch (e: AisHttpException) {
                assertEquals(500, e.statusCode)
            }
            try {
                repository.deleteItem(itemId)
                fail("Expected the AIS failure to propagate")
            } catch (e: AisHttpException) {
                assertEquals(500, e.statusCode)
            }
            try {
                repository.createLink(parent, itemId, 24, 6, "Link", "")
                fail("Expected the AIS failure to propagate")
            } catch (e: AisHttpException) {
                assertEquals(500, e.statusCode)
            }
            try {
                repository.purgeFolder(folderId)
                fail("Expected the AIS failure to propagate")
            } catch (e: AisHttpException) {
                assertEquals(500, e.statusCode)
            }
            assertTrue("a failed non-idempotent op must not be re-issued over UDP", sent.isEmpty())
        }

    @Test
    fun genericAisFailureFallsBackForIdempotentFieldSets() =
        runBlocking {
            val repository = InventoryRepository(FakeAis(AisHttpException(500, "Internal Server Error")), udp)

            assertTrue(repository.renameItem(itemRecord(), "New Name"))
            assertEquals(Msg.UpdateInventoryItem, sent.last().id)
            assertTrue(repository.renameFolder(folderRecord(), "New Folder"))
            assertEquals(Msg.UpdateInventoryFolder, sent.last().id)
            assertTrue(repository.updateItem(itemRecord(), mapOf("name" to "N2", "desc" to "d2")))
            assertEquals(Msg.UpdateInventoryItem, sent.last().id)
            assertTrue(repository.updateFolder(folderRecord(), mapOf("name" to "F2")))
            assertEquals(Msg.UpdateInventoryFolder, sent.last().id)
        }

    @Test
    fun alreadyGonePropagatesWithoutUdpFallback() =
        runBlocking {
            val repository = InventoryRepository(FakeAis(AisAlreadyGoneException("already gone")), udp)
            try {
                repository.deleteItem(itemId)
                fail("Expected AisAlreadyGoneException")
            } catch (e: AisAlreadyGoneException) {
                assertEquals(410, e.statusCode)
            }
            assertTrue(sent.isEmpty())
        }

    @Test
    fun movesAlwaysRideUdpEvenWithWorkingAis() =
        runBlocking {
            val ais = FakeAis()
            val repository = InventoryRepository(ais, udp)

            assertEquals(itemId, repository.moveItem(itemId, folderId))
            assertEquals(Msg.MoveInventoryItem, sent.last().id)
            assertEquals(folderId, repository.moveFolder(folderId, parent))
            assertEquals(Msg.MoveInventoryFolder, sent.last().id)
            repository.copyItem(itemId, folderId)
            assertEquals(Msg.CopyInventoryItem, sent.last().id)
            assertTrue("moves and item copies never touch AIS", ais.calls.isEmpty())
        }
}

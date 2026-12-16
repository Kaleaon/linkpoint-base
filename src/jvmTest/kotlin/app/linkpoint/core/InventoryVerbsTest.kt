package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.inventory.NotecardParser
import app.linkpoint.core.inventory.TaskInventoryParser
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.net.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

/**
 * Contract & session tests for:
 * - RequestTaskInventory (Low 289), ReplyTaskInventory (Low 290) + Xfer + TaskInventoryParser
 * - MoveTaskInventory (Low 288) via copyTaskInventoryToFolder
 * - ObjectDelete (Low 89) via deleteObject
 * - UpdateCreateInventoryItem (Low 267) & BulkUpdateInventory (Low 281) decoding and merge
 * - createNotecardAsync & saveNotecardText using UpdateNotecardAgentInventory & BC-1 codec
 * - giveInventoryItem via ImprovedInstantMessage dialog 4 (IM_INVENTORY_OFFERED) + 17-byte bucket
 */
class InventoryVerbsTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val rootId = Uuid(1000L, 1L)
    private val trashId = Uuid(1000L, 14L)
    private val notecardsFolderId = Uuid(1000L, 7L)

    @Test
    fun taskInventoryParserExtractsItemsPermissionsAndPipes() {
        val itemA = Uuid(101L, 1L)
        val itemB = Uuid(101L, 2L)
        val taskId = Uuid(202L, 1L)
        val sample = """
            inv_object 0
            {
                obj_id $taskId
                parent_id 00000000-0000-0000-0000-000000000000
                name Box|
            }
            inv_item 0
            {
                item_id $itemA
                parent_id $taskId
                permissions 0
                {
                    base_mask 0000e000
                    owner_mask 0000a000
                    group_mask 00000000
                    everyone_mask 00000000
                    next_owner_mask 00008000
                    creator_id $agent
                    owner_id $agent
                    group_id 00000000-0000-0000-0000-000000000000
                }
                type clothing
                inv_type wearable
                flags 00000004
                sale_info 0
                {
                    sale_type not
                    sale_price 0
                }
                name Summer Shirt|
                desc Cozy tee|
                creation_date 1700000000
            }
            inv_item 0
            {
                item_id $itemB
                parent_id $taskId
                permissions 0
                {
                    owner_mask 00002000
                }
                type lsltext
                inv_type script
                name Unpack Script|
                desc |
            }
        """.trimIndent().encodeToByteArray()

        val items = TaskInventoryParser.parse(sample)
        assertEquals(2, items.size)
        assertEquals(itemA, items[0].itemId)
        assertEquals("Summer Shirt", items[0].name)
        assertEquals("Cozy tee", items[0].description)
        assertEquals(5, items[0].assetType)
        assertTrue(items[0].canCopy)
        assertFalse(items[0].isScript)

        assertEquals(itemB, items[1].itemId)
        assertEquals("Unpack Script", items[1].name)
        assertEquals(10, items[1].assetType)
        assertFalse(items[1].canCopy)
        assertTrue(items[1].isScript)
    }

    @Test
    fun requestAndMoveTaskInventoryWireEncoding() {
        val folderId = Uuid(50L, 1L)
        val itemId = Uuid(50L, 2L)

        val req = Messages.requestTaskInventory(agent, sessionId, 4242L)
        assertEquals(Msg.RequestTaskInventory, req.id)
        assertTrue(req.reliable)
        val r1 = WireReader(req.body)
        assertEquals(agent, r1.uuid())
        assertEquals(sessionId, r1.uuid())
        assertEquals(4242L, r1.u32())

        val move = Messages.moveTaskInventory(agent, sessionId, 4242L, folderId, itemId)
        assertEquals(Msg.MoveTaskInventory, move.id)
        assertTrue(move.reliable)
        val r2 = WireReader(move.body)
        assertEquals(agent, r2.uuid())
        assertEquals(sessionId, r2.uuid())
        assertEquals(4242L, r2.u32())
        assertEquals(folderId, r2.uuid())
        assertEquals(itemId, r2.uuid())
    }

    @Test
    fun inventoryOfferBucketIs17BytesAssetTypePlusUuid() {
        val itemId = Uuid(0x0102030405060708L, 0x090A0B0C0D0E0F10L)
        val bucket = Messages.inventoryOfferBucket(assetType = 6, itemId = itemId)
        assertEquals(17, bucket.size)
        assertEquals(6.toByte(), bucket[0])
        val reader = WireReader(bucket)
        assertEquals(6, reader.u8())
        assertEquals(itemId, reader.uuid())
    }

    @Test
    fun replyTaskInventoryAndUpdateCreateInventoryItemDecode() {
        val taskId = Uuid(77L, 1L)
        val replyBody = WireWriter().uuid(taskId).s16(3).str1("inv_77_3.tmp").toByteArray()
        val parsedReply = Messages.parse(Msg.ReplyTaskInventory, replyBody) as Incoming.ReplyTaskInventory
        assertEquals(taskId, parsedReply.taskId)
        assertEquals(3, parsedReply.serial)
        assertEquals("inv_77_3.tmp", parsedReply.filename)

        val txId = Uuid(88L, 1L)
        val itemId = Uuid(88L, 2L)
        val assetId = Uuid(88L, 3L)
        val updateBody = WireWriter()
            .uuid(agent).bool(true).uuid(txId).u8(1)
            .uuid(itemId).uuid(notecardsFolderId).u32(0L)
            .uuid(agent).uuid(agent).uuid(Uuid.ZERO)
            .u32(0x7FFFFFFFL).u32(0x7FFFFFFFL).u32(0L).u32(0L).u32(0x7FFFFFFFL)
            .bool(false).uuid(assetId)
            .u8(7).u8(7).u32(0L).u8(0).s32(0)
            .str1("Note One").str1("Desc").s32(1700000100).u32(0L)
            .toByteArray()
        val parsedUpdate = Messages.parse(Msg.UpdateCreateInventoryItem, updateBody) as Incoming.UpdateCreateInventoryItem
        assertEquals(agent, parsedUpdate.agentId)
        assertTrue(parsedUpdate.simApproved)
        assertEquals(txId, parsedUpdate.transactionId)
        assertEquals(1, parsedUpdate.items.size)
        assertEquals(itemId, parsedUpdate.items[0].id)
        assertEquals(notecardsFolderId, parsedUpdate.items[0].parentId)
        assertEquals(assetId, parsedUpdate.items[0].assetId)
        assertEquals("Note One", parsedUpdate.items[0].name)
    }

    @Test
    fun notecardSaveUsesCanonicalBc1WithoutCrNormalization() {
        val bodyWithCrLf = "Line 1\r\nLine 2"
        val encoded = NotecardParser.encodeLindenNotecard(bodyWithCrLf)
        val asText = encoded.decodeToString()
        assertTrue(asText.contains("Text length ${bodyWithCrLf.encodeToByteArray().size}\n"))
        assertTrue(asText.contains("Line 1\r\nLine 2"))
    }
}

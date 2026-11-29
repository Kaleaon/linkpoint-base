package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.net.InvFolderRecord
import app.linkpoint.core.net.InvItemMove
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-22 inventory-mutation codecs: field orders are
 * message_template.msg's, cross-checked against LibreMetaverse's
 * InventoryManager senders and Lumiya's UDP fallbacks. Builders
 * are read back field by field; the UpdateInventoryItem CRC is
 * pinned to a golden value computed from LibreMetaverse's
 * ItemCRC algorithm (UUID.CRC = the sum of the UUID's four
 * big-endian U32 words).
 */
class InventoryMessagesTest {

    private val agent = Uuid(11L, 22L)
    private val session = Uuid(33L, 44L)
    private val folderA = Uuid.fromString("00112233-4455-6677-8899-aabbccddeeff")
    private val folderB = Uuid.fromString("22222222-2222-2222-2222-222222222222")
    private val itemA = Uuid.fromString("12345678-9abc-def0-1234-56789abcdef0")
    private val itemB = Uuid.fromString("33333333-3333-3333-3333-333333333333")

    /** The golden-CRC fixture: every field ItemCRC reads is pinned. */
    private fun goldenItem() = InventoryItem(
        id = itemA, parentId = folderA, name = "Golden Item",
        assetType = 5, invType = 18, description = "golden desc",
        assetId = Uuid.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"),
        creatorId = Uuid.fromString("11111111-2222-3333-4444-555555555555"),
        ownerId = Uuid.fromString("66666666-7777-8888-9999-000000000000"),
        groupId = Uuid.ZERO,
        baseMask = 0x7FFFFFFF, ownerMask = 0x7FFFFFFF, groupMask = 0, everyoneMask = 0, nextOwnerMask = 0x7FFF,
        groupOwned = false, flags = 0x30000, saleType = 1, salePrice = 10, creationDate = 1700000000,
    )

    @Test fun itemCrcMatchesLibreMetaverseGolden() {
        // Computed independently from InventoryManager.ItemCRC +
        // UUID.CRC for the fixture above.
        assertEquals(1469473303L, Messages.itemCrc(goldenItem()))
    }

    @Test fun updateInventoryItemCarriesFullRecordAndCrc() {
        val out = Messages.updateInventoryItem(agent, session, listOf(goldenItem()))
        assertEquals(Msg.UpdateInventoryItem, out.id)
        assertTrue(out.reliable)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(Uuid.ZERO, r.uuid()) // message TransactionID: Lumiya's fresh-random-or-null slot; the core sends null
        assertEquals(1, r.u8()) // one InventoryData block
        assertEquals(itemA, r.uuid())
        assertEquals(folderA, r.uuid())
        assertEquals(0L, r.u32()) // CallbackID
        assertEquals(goldenItem().creatorId, r.uuid())
        assertEquals(goldenItem().ownerId, r.uuid())
        assertEquals(Uuid.ZERO, r.uuid()) // GroupID
        assertEquals(0x7FFFFFFFL, r.u32()) // BaseMask
        assertEquals(0x7FFFFFFFL, r.u32()) // OwnerMask
        assertEquals(0L, r.u32()) // GroupMask
        assertEquals(0L, r.u32()) // EveryoneMask
        assertEquals(0x7FFFL, r.u32()) // NextOwnerMask
        assertFalse(r.bool()) // GroupOwned
        assertEquals(Uuid.ZERO, r.uuid()) // per-item TransactionID (no upload transaction in the model)
        assertEquals(5, r.u8()) // Type (asset type, S8)
        assertEquals(18, r.u8()) // InvType (S8)
        assertEquals(0x30000L, r.u32()) // Flags
        assertEquals(1, r.u8()) // SaleType
        assertEquals(10, r.s32()) // SalePrice
        assertEquals("Golden Item", r.str1())
        assertEquals("golden desc", r.str1())
        assertEquals(1700000000, r.s32()) // CreationDate
        assertEquals(1469473303L, r.u32()) // CRC
        assertEquals(0, r.remaining)
    }

    @Test fun moveInventoryItemCarriesStampFalseAndBlocks() {
        val out = Messages.moveInventoryItem(
            agent, session,
            listOf(InvItemMove(itemA, folderB), InvItemMove(itemB, folderB, "Renamed")),
        )
        assertEquals(Msg.MoveInventoryItem, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertFalse(r.bool()) // Stamp: both reference senders send false
        assertEquals(2, r.u8())
        assertEquals(itemA, r.uuid()); assertEquals(folderB, r.uuid()); assertEquals("", r.str1())
        assertEquals(itemB, r.uuid()); assertEquals(folderB, r.uuid()); assertEquals("Renamed", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun moveInventoryFolderCarriesStampFalseAndPairs() {
        val out = Messages.moveInventoryFolder(agent, session, listOf(folderA to folderB))
        assertEquals(Msg.MoveInventoryFolder, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertFalse(r.bool()) // Stamp
        assertEquals(1, r.u8())
        assertEquals(folderA, r.uuid()); assertEquals(folderB, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun createInventoryFolderCarriesClientIdAndType() {
        val out = Messages.createInventoryFolder(agent, session, folderA, folderB, 6, "Objects")
        assertEquals(Msg.CreateInventoryFolder, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(folderA, r.uuid()); assertEquals(folderB, r.uuid())
        assertEquals(6, r.u8()) // Type (S8)
        assertEquals("Objects", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun updateInventoryFolderCarriesRecords() {
        val out = Messages.updateInventoryFolder(agent, session, listOf(InvFolderRecord(folderA, folderB, -1, "Renamed")))
        assertEquals(Msg.UpdateInventoryFolder, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(1, r.u8())
        assertEquals(folderA, r.uuid()); assertEquals(folderB, r.uuid())
        assertEquals(0xFF, r.u8()) // Type -1 as an S8 byte
        assertEquals("Renamed", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun removeInventoryItemAndFolderCarryIdLists() {
        val items = Messages.removeInventoryItem(agent, session, listOf(itemA, itemB))
        assertEquals(Msg.RemoveInventoryItem, items.id)
        var r = WireReader(items.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(2, r.u8())
        assertEquals(itemA, r.uuid()); assertEquals(itemB, r.uuid())
        assertEquals(0, r.remaining)

        val folders = Messages.removeInventoryFolder(agent, session, listOf(folderA))
        assertEquals(Msg.RemoveInventoryFolder, folders.id)
        r = WireReader(folders.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(1, r.u8())
        assertEquals(folderA, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun removeInventoryObjectsPutsFoldersBeforeItems() {
        val out = Messages.removeInventoryObjects(agent, session, listOf(folderA), listOf(itemA, itemB))
        assertEquals(Msg.RemoveInventoryObjects, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(1, r.u8()); assertEquals(folderA, r.uuid())
        assertEquals(2, r.u8()); assertEquals(itemA, r.uuid()); assertEquals(itemB, r.uuid())
        assertEquals(0, r.remaining)
    }

    @Test fun copyInventoryItemCarriesOldAndNew() {
        val out = Messages.copyInventoryItem(agent, session, agent, itemA, folderB, "Copy of")
        assertEquals(Msg.CopyInventoryItem, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(1, r.u8()) // InventoryData is a Variable block: one entry
        assertEquals(0L, r.u32()) // CallbackID
        assertEquals(agent, r.uuid()) // OldAgentID
        assertEquals(itemA, r.uuid()) // OldItemID
        assertEquals(folderB, r.uuid()) // NewFolderID
        assertEquals("Copy of", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun createInventoryItemCarriesTransactionAndTypes() {
        val tid = Uuid(777L, 888L)
        val out = Messages.createInventoryItem(agent, session, folderA, tid, 0x7FFFFFFF, 6, 6, 0, "New Object", "made")
        assertEquals(Msg.CreateInventoryItem, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(0L, r.u32()) // CallbackID
        assertEquals(folderA, r.uuid())
        assertEquals(tid, r.uuid()) // TransactionID
        assertEquals(0x7FFFFFFFL, r.u32()) // NextOwnerMask
        assertEquals(6, r.u8()) // Type
        assertEquals(6, r.u8()) // InvType
        assertEquals(0, r.u8()) // WearableType
        assertEquals("New Object", r.str1())
        assertEquals("made", r.str1())
        assertEquals(0, r.remaining)
    }

    @Test fun linkInventoryItemCarriesTargetAndLinkTypes() {
        val tid = Uuid(777L, 888L)
        // A folder link: type 25 (AT_LINK_FOLDER), inv_type 8 (IT_CATEGORY).
        val out = Messages.linkInventoryItem(agent, session, folderA, tid, folderB, 25, 8, "Folder Link", "")
        assertEquals(Msg.LinkInventoryItem, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid())
        assertEquals(0L, r.u32()) // CallbackID
        assertEquals(folderA, r.uuid()) // FolderID (the link's home)
        assertEquals(tid, r.uuid()) // TransactionID
        assertEquals(folderB, r.uuid()) // OldItemID = the link target
        assertEquals(25, r.u8())
        assertEquals(8, r.u8())
        assertEquals("Folder Link", r.str1())
        assertEquals("", r.str1())
        assertEquals(0, r.remaining)
    }
}

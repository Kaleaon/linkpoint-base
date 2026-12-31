@file:Suppress("LongParameterList", "TooManyFunctions")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem

internal object InventoryMessageCodec {
    private const val U32_MASK = 0xFFFFFFFFL
    private const val BYTE_MASK = 0xFF
    private const val WORD_SHIFT = 32
    private const val SALE_TYPE_CRC_MULTIPLIER = 0x07073096L

    private fun agentData(
        agentId: Uuid,
        sessionId: Uuid,
    ) = WireWriter().uuid(agentId).uuid(sessionId)

    fun uuidCrc(u: Uuid): Long {
        fun w(v: Long) = v and U32_MASK
        return (
            w(u.mostSignificantBits ushr WORD_SHIFT) +
                w(u.mostSignificantBits) +
                w(u.leastSignificantBits ushr WORD_SHIFT) +
                w(u.leastSignificantBits)
        ) and U32_MASK
    }

    fun itemCrc(item: InventoryItem): Long {
        fun u(v: Int) = v.toLong() and U32_MASK
        val crc =
            uuidCrc(item.assetId ?: Uuid.ZERO) +
                uuidCrc(item.parentId) +
                uuidCrc(item.id) +
                uuidCrc(item.creatorId) +
                uuidCrc(item.ownerId) +
                uuidCrc(item.groupId) +
                u(item.ownerMask) +
                u(item.nextOwnerMask) +
                u(item.everyoneMask) +
                u(item.groupMask) +
                u(item.flags) +
                u(item.invType) +
                u(item.assetType) +
                u(item.creationDate) +
                u(item.salePrice) +
                ((item.saleType.toLong() and BYTE_MASK.toLong()) * SALE_TYPE_CRC_MULTIPLIER)
        return crc and U32_MASK
    }

    fun updateInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        items: List<InventoryItem>,
        transactionId: Uuid,
    ): Outgoing {
        val w = agentData(agentId, sessionId).uuid(transactionId).u8(items.size)
        for (item in items) {
            w
                .uuid(item.id)
                .uuid(item.parentId)
                .u32(0)
                .uuid(item.creatorId)
                .uuid(item.ownerId)
                .uuid(item.groupId)
                .u32(item.baseMask.toLong() and U32_MASK)
                .u32(item.ownerMask.toLong() and U32_MASK)
                .u32(item.groupMask.toLong() and U32_MASK)
                .u32(item.everyoneMask.toLong() and U32_MASK)
                .u32(item.nextOwnerMask.toLong() and U32_MASK)
                .bool(item.groupOwned)
                .uuid(Uuid.ZERO)
                .u8(item.assetType)
                .u8(item.invType)
                .u32(item.flags.toLong() and U32_MASK)
                .u8(item.saleType)
                .s32(item.salePrice)
                .str1(item.name)
                .str1(item.description)
                .s32(item.creationDate)
                .u32(itemCrc(item))
        }
        return Outgoing(Msg.UpdateInventoryItem, w.toByteArray(), true)
    }

    fun moveInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        moves: List<InvItemMove>,
    ): Outgoing {
        val w = agentData(agentId, sessionId).bool(false).u8(moves.size)
        for (m in moves) w.uuid(m.itemId).uuid(m.folderId).str1(m.newName)
        return Outgoing(Msg.MoveInventoryItem, w.toByteArray(), true)
    }

    fun copyInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        oldAgentId: Uuid,
        oldItemId: Uuid,
        newFolderId: Uuid,
        newName: String,
    ): Outgoing =
        Outgoing(
            Msg.CopyInventoryItem,
            agentData(agentId, sessionId)
                .u8(1)
                .u32(0)
                .uuid(oldAgentId)
                .uuid(oldItemId)
                .uuid(newFolderId)
                .str1(newName)
                .toByteArray(),
            true,
        )

    fun removeInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        itemIds: List<Uuid>,
    ): Outgoing {
        val w = agentData(agentId, sessionId).u8(itemIds.size)
        for (id in itemIds) w.uuid(id)
        return Outgoing(Msg.RemoveInventoryItem, w.toByteArray(), true)
    }

    fun createInventoryFolder(
        agentId: Uuid,
        sessionId: Uuid,
        folderId: Uuid,
        parentId: Uuid,
        type: Int,
        name: String,
    ): Outgoing =
        Outgoing(
            Msg.CreateInventoryFolder,
            agentData(agentId, sessionId)
                .uuid(folderId)
                .uuid(parentId)
                .u8(type)
                .str1(name)
                .toByteArray(),
            true,
        )

    fun updateInventoryFolder(
        agentId: Uuid,
        sessionId: Uuid,
        folders: List<InvFolderRecord>,
    ): Outgoing {
        val w = agentData(agentId, sessionId).u8(folders.size)
        for (f in folders) {
            w
                .uuid(f.folderId)
                .uuid(f.parentId)
                .u8(f.type)
                .str1(f.name)
        }
        return Outgoing(Msg.UpdateInventoryFolder, w.toByteArray(), true)
    }

    fun moveInventoryFolder(
        agentId: Uuid,
        sessionId: Uuid,
        moves: List<Pair<Uuid, Uuid>>,
    ): Outgoing {
        val w = agentData(agentId, sessionId).bool(false).u8(moves.size)
        for ((folderId, parentId) in moves) w.uuid(folderId).uuid(parentId)
        return Outgoing(Msg.MoveInventoryFolder, w.toByteArray(), true)
    }

    fun removeInventoryFolder(
        agentId: Uuid,
        sessionId: Uuid,
        folderIds: List<Uuid>,
    ): Outgoing {
        val w = agentData(agentId, sessionId).u8(folderIds.size)
        for (id in folderIds) w.uuid(id)
        return Outgoing(Msg.RemoveInventoryFolder, w.toByteArray(), true)
    }

    fun removeInventoryObjects(
        agentId: Uuid,
        sessionId: Uuid,
        folderIds: List<Uuid>,
        itemIds: List<Uuid>,
    ): Outgoing {
        val w = agentData(agentId, sessionId).u8(folderIds.size)
        for (id in folderIds) w.uuid(id)
        w.u8(itemIds.size)
        for (id in itemIds) w.uuid(id)
        return Outgoing(Msg.RemoveInventoryObjects, w.toByteArray(), true)
    }

    /**
     * PurgeInventoryDescendents (Low 285, zerocoded in the template):
     * remove all child folders and items inside [folderId] (e.g. Empty Trash).
     */
    fun purgeInventoryDescendents(
        agentId: Uuid,
        sessionId: Uuid,
        folderId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.PurgeInventoryDescendents,
            agentData(agentId, sessionId).uuid(folderId).toByteArray(),
            true,
        )

    fun requestTaskInventory(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
    ): Outgoing =
        Outgoing(
            Msg.RequestTaskInventory,
            agentData(agentId, sessionId).u32(localId).toByteArray(),
            true,
        )

    fun moveTaskInventory(
        agentId: Uuid,
        sessionId: Uuid,
        localId: Long,
        folderId: Uuid,
        itemId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.MoveTaskInventory,
            agentData(agentId, sessionId)
                .u32(localId)
                .uuid(folderId)
                .uuid(itemId)
                .toByteArray(),
            true,
        )

    fun inventoryOfferBucket(
        assetType: Int,
        itemId: Uuid,
    ): ByteArray = WireWriter().u8(assetType and BYTE_MASK).uuid(itemId).toByteArray()

    fun createInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        folderId: Uuid,
        transactionId: Uuid,
        nextOwnerMask: Int,
        type: Int,
        invType: Int,
        wearableType: Int,
        name: String,
        description: String,
    ): Outgoing =
        Outgoing(
            Msg.CreateInventoryItem,
            agentData(agentId, sessionId)
                .u32(0)
                .uuid(folderId)
                .uuid(transactionId)
                .u32(nextOwnerMask.toLong() and U32_MASK)
                .u8(type)
                .u8(invType)
                .u8(wearableType)
                .str1(name)
                .str1(description)
                .toByteArray(),
            true,
        )

    fun linkInventoryItem(
        agentId: Uuid,
        sessionId: Uuid,
        folderId: Uuid,
        transactionId: Uuid,
        oldItemId: Uuid,
        type: Int,
        invType: Int,
        name: String,
        description: String,
    ): Outgoing =
        Outgoing(
            Msg.LinkInventoryItem,
            agentData(agentId, sessionId)
                .u32(0)
                .uuid(folderId)
                .uuid(transactionId)
                .uuid(oldItemId)
                .u8(type)
                .u8(invType)
                .str1(name)
                .str1(description)
                .toByteArray(),
            true,
        )

    fun parseOrNull(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.ReplyTaskInventory -> Incoming.ReplyTaskInventory(r.uuid(), r.s16(), r.str1())
            Msg.UpdateCreateInventoryItem -> {
                val agentId = r.uuid()
                val simApproved = r.bool()
                val transactionId = r.uuid()
                val count = r.u8()
                val items = List(count) { readInventoryItemBlock(r, bulkOrder = false) }
                Incoming.UpdateCreateInventoryItem(agentId, simApproved, transactionId, items)
            }
            Msg.BulkUpdateInventory -> {
                val agentId = r.uuid()
                val transactionId = r.uuid()
                val folderCount = r.u8()
                val folders =
                    List(folderCount) {
                        val folderId = r.uuid()
                        val parentRaw = r.uuid()
                        val typeDefault = r.u8().toByte().toInt()
                        val name = r.str1()
                        InventoryFolder(folderId, if (parentRaw == Uuid.ZERO) null else parentRaw, name, typeDefault, 0)
                    }
                val itemCount = r.u8()
                val items = List(itemCount) { readInventoryItemBlock(r, bulkOrder = true) }
                Incoming.BulkUpdateInventory(agentId, transactionId, folders, items)
            }
            else -> null
        }

    private fun readInventoryItemBlock(
        r: WireReader,
        bulkOrder: Boolean,
    ): InventoryItem {
        val itemId = r.uuid()
        val folderId =
            if (bulkOrder) {
                r.u32() // CallbackID
                r.uuid()
            } else {
                val f = r.uuid()
                r.u32() // CallbackID
                f
            }
        val creatorId = r.uuid()
        val ownerId = r.uuid()
        val groupId = r.uuid()
        val baseMask = r.u32().toInt()
        val ownerMask = r.u32().toInt()
        val groupMask = r.u32().toInt()
        val everyoneMask = r.u32().toInt()
        val nextOwnerMask = r.u32().toInt()
        val groupOwned = r.bool()
        val assetRaw = r.uuid()
        val assetType = r.u8().toByte().toInt()
        val invType = r.u8().toByte().toInt()
        val flags = r.u32().toInt()
        val saleType = r.u8()
        val salePrice = r.s32()
        val name = r.str1()
        val description = r.str1()
        val creationDate = r.s32()
        r.u32() // CRC
        return InventoryItem(
            id = itemId,
            parentId = folderId,
            name = name,
            assetType = assetType,
            invType = invType,
            description = description,
            assetId = if (assetRaw == Uuid.ZERO) null else assetRaw,
            creatorId = creatorId,
            ownerId = ownerId,
            groupId = groupId,
            baseMask = baseMask,
            ownerMask = ownerMask,
            groupMask = groupMask,
            everyoneMask = everyoneMask,
            nextOwnerMask = nextOwnerMask,
            groupOwned = groupOwned,
            flags = flags,
            saleType = saleType,
            salePrice = salePrice,
            creationDate = creationDate,
        )
    }
}

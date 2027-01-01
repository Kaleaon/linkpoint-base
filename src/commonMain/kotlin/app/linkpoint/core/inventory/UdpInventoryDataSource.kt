package app.linkpoint.core.inventory

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.net.InvFolderRecord
import app.linkpoint.core.net.InvItemMove
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Outgoing

/**
 * The UDP inventory-mutation path: real packets over the
 * session's circuit. Until U-22 this class was a log-only stub
 * (design §14) — it recorded the *names* of the messages a
 * mutation would have sent and returned invented ids. It now
 * builds the production [Messages] packets and hands them to
 * [send]; the log is kept as the record of what went out (tests
 * and diagnostics read it), but the ids it returns are the real
 * client-generated ones the wire carries.
 *
 * The one operation the stub pretended to have — copying a
 * *category* over UDP — does not exist: no UDP message copies a
 * folder (the viewer's category copy is the AIS3 COPY verb, and
 * its item copy is CopyInventoryItem, which is here). Callers
 * route category copy through [AisOperations] or not at all.
 *
 * [send] / [agentId] / [sessionId] are lambdas so the session can
 * bind the *current* circuit and ids at call time (a reconnect
 * replaces both); tests bind fixed values.
 */
class UdpInventoryDataSource(
    private val send: (Outgoing) -> Unit = {},
    private val agentId: () -> Uuid = { Uuid.ZERO },
    private val sessionId: () -> Uuid = { Uuid.ZERO },
) {
    /** The mutations sent through this source, in order. */
    val operationLog = mutableListOf<String>()

    private fun dispatch(
        outgoing: Outgoing,
        logLine: String,
    ) {
        operationLog.add(logLine)
        send(outgoing)
    }

    /**
     * Create a folder with a client-generated id — the UDP path's
     * contract (AIS3 assigns the id server-side instead).
     * Returns the new folder's id.
     */
    fun createFolder(
        parentId: Uuid,
        name: String,
        folderType: Int = -1,
    ): Uuid {
        val id = Uuid.random()
        dispatch(
            Messages.createInventoryFolder(agentId(), sessionId(), id, parentId, folderType, name),
            "UDP:CreateInventoryFolder(folderId=$id, parentId=$parentId, name=$name, type=$folderType)",
        )
        return id
    }

    fun deleteFolder(folderId: Uuid): Boolean {
        dispatch(
            Messages.removeInventoryFolder(agentId(), sessionId(), listOf(folderId)),
            "UDP:RemoveInventoryFolder(folderId=$folderId)",
        )
        return true
    }

    fun purgeFolder(folderId: Uuid): Boolean {
        dispatch(
            Messages.purgeInventoryDescendents(agentId(), sessionId(), folderId),
            "UDP:PurgeInventoryDescendents(folderId=$folderId)",
        )
        return true
    }

    fun deleteItem(itemId: Uuid): Boolean {
        dispatch(
            Messages.removeInventoryItem(agentId(), sessionId(), listOf(itemId)),
            "UDP:RemoveInventoryItem(itemId=$itemId)",
        )
        return true
    }

    fun moveFolder(
        folderId: Uuid,
        targetFolderId: Uuid,
    ): Uuid {
        dispatch(
            Messages.moveInventoryFolder(agentId(), sessionId(), listOf(folderId to targetFolderId)),
            "UDP:MoveInventoryFolder(folderId=$folderId, targetFolderId=$targetFolderId)",
        )
        return folderId
    }

    fun moveItem(
        itemId: Uuid,
        targetFolderId: Uuid,
        newName: String = "",
    ): Uuid {
        dispatch(
            Messages.moveInventoryItem(agentId(), sessionId(), listOf(InvItemMove(itemId, targetFolderId, newName))),
            "UDP:MoveInventoryItem(itemId=$itemId, targetFolderId=$targetFolderId)",
        )
        return itemId
    }

    /** Copy an item into another folder (CopyInventoryItem); the copy itself arrives with the folder's next fetch. */
    fun copyItem(
        itemId: Uuid,
        targetFolderId: Uuid,
        newName: String = "",
    ) {
        dispatch(
            Messages.copyInventoryItem(agentId(), sessionId(), agentId(), itemId, targetFolderId, newName),
            "UDP:CopyInventoryItem(itemId=$itemId, targetFolderId=$targetFolderId)",
        )
    }

    /**
     * Ask the simulator to create an item from an asset
     * transaction (CreateInventoryItem). Returns the transaction
     * id used: the created item's own id is simulator-assigned
     * and arrives in UpdateCreateInventoryItem / the folder's
     * next fetch, so — unlike the stub this class replaces — no
     * item id is invented here.
     */
    fun createItem(
        folderId: Uuid,
        name: String,
        description: String,
        assetType: Int,
        invType: Int,
        nextOwnerMask: Int,
        wearableType: Int = 0,
    ): Uuid {
        val transactionId = Uuid.random()
        dispatch(
            Messages.createInventoryItem(
                agentId(),
                sessionId(),
                folderId,
                transactionId,
                nextOwnerMask,
                assetType,
                invType,
                wearableType,
                name,
                description,
            ),
            "UDP:CreateInventoryItem(folderId=$folderId, name=$name, transactionId=$transactionId)",
        )
        return transactionId
    }

    /** Write an item's full record (UpdateInventoryItem) — the UDP form of an item update/rename. */
    fun updateItem(item: InventoryItem): Boolean {
        dispatch(
            Messages.updateInventoryItem(agentId(), sessionId(), listOf(item)),
            "UDP:UpdateInventoryItem(itemId=${item.id})",
        )
        return true
    }

    /** Write a folder's full record (UpdateInventoryFolder) — the UDP form of a folder update/rename. */
    fun updateFolder(folder: InventoryFolder): Boolean {
        dispatch(
            Messages.updateInventoryFolder(
                agentId(),
                sessionId(),
                listOf(InvFolderRecord(folder.id, folder.parentId ?: Uuid.ZERO, folder.typeDefault, folder.name)),
            ),
            "UDP:UpdateInventoryFolder(folderId=${folder.id})",
        )
        return true
    }

    /** Create a link (LinkInventoryItem) — the UDP form of link creation. */
    fun createLink(
        destFolderId: Uuid,
        targetId: Uuid,
        type: Int,
        invType: Int,
        name: String,
        desc: String,
    ): Boolean {
        dispatch(
            Messages.linkInventoryItem(
                agentId(),
                sessionId(),
                destFolderId,
                Uuid.random(),
                targetId,
                type,
                invType,
                name,
                desc,
            ),
            "UDP:LinkInventoryItem(destFolderId=$destFolderId, targetId=$targetId)",
        )
        return true
    }
}

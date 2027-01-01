package app.linkpoint.core.inventory

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem

/**
 * The inventory-mutation router: AIS3 first where the grid
 * offers it, UDP where it does not — under the fallback policy
 * proven in the Lumiya P2 work (design §8;
 * lumiya-repair/AIS3-DESIGN.md §6). The policy is deliberately
 * more forgiving than the official viewer's (the viewer never
 * falls back; this core must keep working on grids whose cap
 * sets differ — OpenSim offers no InventoryAPIv3 at all):
 *
 * 1. **Cap absent** (this repository was built with no AIS
 *    client) → every routed operation uses its UDP message.
 * 2. **Cap present, the AIS request is refused as unavailable**
 *    ([AisCapabilityUnavailableException] — the endpoint answered
 *    405/501, or this platform's Http cannot send the verb) →
 *    the request provably never ran, so the operation uses UDP
 *    exactly as in rule 1.
 * 3. **Cap present, the AIS request fails otherwise** (transport
 *    error, another error status, a 2xx with no usable answer)
 *    → depends on the operation. *Idempotent field-set*
 *    operations (rename, update) are re-issued over UDP:
 *    applying the same field values twice is harmless.
 *    *Non-idempotent* operations (folder create, link create,
 *    deletes, category copy) are NOT re-issued — the service
 *    may already have applied them, and a blind retry could
 *    duplicate or double-delete; the failure propagates and the
 *    caller refreshes the affected folders instead.
 * 4. **Moves are never routed**: no reference implementation
 *    moves inventory over AIS3 (the viewer's moves are the UDP
 *    Move messages; LibreMetaverse's PATCH-parent extension is
 *    not adopted — the viewer wins disagreements), so moves
 *    always ride UDP. Item creation and item copy are likewise
 *    the viewer's UDP paths.
 *
 * Ids cross this boundary as [Uuid]; the AIS client below is a
 * stringly HTTP client and converts at its own edge.
 */
class InventoryRepository(
    private val aisClient: AisOperations?,
    private val udpDataSource: UdpInventoryDataSource,
) {
    /** Rules 1–3 for a non-idempotent operation: AIS, with UDP only when there is provably no AIS path. */
    private suspend fun <T> routed(
        aisOp: suspend (AisOperations) -> T,
        udpOp: () -> T,
    ): T {
        val client = aisClient ?: return udpOp()
        return try {
            aisOp(client)
        } catch (e: AisCapabilityUnavailableException) {
            udpOp()
        }
    }

    /** Rules 1–3 for an idempotent field-set operation: any AIS failure re-issues over UDP. */
    private suspend fun <T> routedIdempotent(
        aisOp: suspend (AisOperations) -> T,
        udpOp: () -> T,
    ): T {
        val client = aisClient ?: return udpOp()
        return try {
            aisOp(client)
        } catch (e: AisHttpException) {
            udpOp()
        }
    }

    /**
     * Create a folder; returns its id — server-assigned over
     * AIS3, client-generated over UDP. Non-idempotent (rule 3):
     * an AIS failure other than unavailability propagates.
     */
    suspend fun createFolder(
        parentId: Uuid,
        name: String,
        folderType: Int = -1,
    ): Uuid =
        routed(
            { Uuid.fromString(it.createFolder(parentId.toString(), name, folderType)) },
            { udpDataSource.createFolder(parentId, name, folderType) },
        )

    /**
     * Delete a folder. Non-idempotent (rule 3). A 410 answer
     * surfaces as [AisAlreadyGoneException] for the caller to
     * reconcile (refetch the parent; the local copy goes only
     * when the refetch drops it — the viewer's rule).
     */
    suspend fun deleteFolder(folderId: Uuid): Boolean =
        routed({ it.deleteFolder(folderId.toString()) }, { udpDataSource.deleteFolder(folderId) })

    /**
     * Purge all descendants of [folderId] (e.g. Empty Trash): AIS3
     * `DELETE /category/{id}/children`, falling back to UDP
     * `PurgeInventoryDescendents` only when AIS3 is absent or
     * unavailable. Non-idempotent (rule 3).
     */
    suspend fun purgeFolder(folderId: Uuid): Boolean =
        routed({ it.purgeDescendents(folderId.toString()) }, { udpDataSource.purgeFolder(folderId) })

    /**
     * Delete an item. Non-idempotent (rule 3). A 410 answer
     * surfaces as [AisAlreadyGoneException] (reconcile: delete
     * the local copy and refetch the parent — the viewer's rule).
     */
    suspend fun deleteItem(itemId: Uuid): Boolean =
        routed({ it.deleteItem(itemId.toString()) }, { udpDataSource.deleteItem(itemId) })

    /**
     * Create a link in [destFolderId] pointing at [targetId];
     * returns the new link's id over AIS3, or null over UDP (the
     * link's id arrives with the destination's next fetch — the
     * UDP message carries no id for it). [type] is the link's
     * asset type (24 = link to an item, 25 = link to a folder)
     * and [invType] the target's inventory type. Non-idempotent
     * (rule 3).
     */
    suspend fun createLink(
        destFolderId: Uuid,
        targetId: Uuid,
        type: Int,
        invType: Int,
        name: String,
        desc: String,
    ): Uuid? =
        routed(
            { Uuid.fromString(it.createLink(destFolderId.toString(), targetId.toString(), type, invType, name, desc)) },
            {
                udpDataSource.createLink(destFolderId, targetId, type, invType, name, desc)
                null
            },
        )

    /**
     * Rename an item (an idempotent field set, rule 3): an AIS3
     * PATCH of just the name, falling back to the full-record
     * UDP UpdateInventoryItem built from [item] with the new name.
     */
    suspend fun renameItem(
        item: InventoryItem,
        newName: String,
    ): Boolean =
        routedIdempotent(
            { it.updateItem(item.id.toString(), mapOf("name" to newName)) },
            { udpDataSource.updateItem(item.copy(name = newName)) },
        )

    /** Rename a folder: an AIS3 PATCH of just the name, falling back to UpdateInventoryFolder with the full record. */
    suspend fun renameFolder(
        folder: InventoryFolder,
        newName: String,
    ): Boolean =
        routedIdempotent(
            { it.updateCategory(folder.id.toString(), mapOf("name" to newName)) },
            { udpDataSource.updateFolder(folder.copy(name = newName)) },
        )

    /**
     * Apply a partial update to an item. [updates] keys are the
     * AIS3 LLSD keys ("name", "desc", "permissions", …) and the
     * AIS3 path sends the map exactly. The UDP fallback can only
     * write the fields the local record carries, so it sends
     * [item] with the map's "name"/"desc" applied — an update
     * touching only other keys rewrites the unchanged record,
     * which is a no-op write, never a wrong one.
     */
    suspend fun updateItem(
        item: InventoryItem,
        updates: Map<String, Any?>,
    ): Boolean =
        routedIdempotent(
            { it.updateItem(item.id.toString(), updates) },
            {
                udpDataSource.updateItem(
                    item.copy(
                        name = (updates["name"] as? String) ?: item.name,
                        description = (updates["desc"] as? String) ?: item.description,
                    ),
                )
            },
        )

    /**
     * Apply a partial update to a folder ("name" / "type" keys
     * on the AIS3 path — the category asLLSD spellings); the UDP
     * fallback writes the full record with both applied.
     */
    suspend fun updateFolder(
        folder: InventoryFolder,
        updates: Map<String, Any?>,
    ): Boolean =
        routedIdempotent(
            { it.updateCategory(folder.id.toString(), updates) },
            {
                udpDataSource.updateFolder(
                    folder.copy(
                        name = (updates["name"] as? String) ?: folder.name,
                        typeDefault = (updates["type"] as? Number)?.toInt() ?: folder.typeDefault,
                    ),
                )
            },
        )

    /**
     * PATCH an item by id, without a local record: AIS3 only.
     * The UDP update writes the item's full record, so without a
     * record there is nothing honest to fall back to — with no
     * AIS path this throws [AisCapabilityUnavailableException],
     * and an AIS failure propagates (rule 3 has no UDP re-issue
     * to offer here).
     */
    suspend fun updateItemById(
        itemId: Uuid,
        updates: Map<String, Any?>,
    ): Boolean {
        val client =
            aisClient ?: throw AisCapabilityUnavailableException(
                501,
                "Updating an item that was never fetched needs the AIS3 service; the UDP update writes the full record",
            )
        return client.updateItem(itemId.toString(), updates)
    }

    /** PATCH a category by id, without a local record: AIS3 only, as [updateItemById]. */
    suspend fun updateCategoryById(
        categoryId: Uuid,
        updates: Map<String, Any?>,
    ): Boolean {
        val client =
            aisClient ?: throw AisCapabilityUnavailableException(
                501,
                "Updating a folder that was never fetched needs the AIS3 service; " +
                    "the UDP update writes the full record",
            )
        return client.updateCategory(categoryId.toString(), updates)
    }

    /** Move an item (rule 4: always UDP). A non-empty [newName] renames it in the same message. */
    fun moveItem(
        itemId: Uuid,
        targetFolderId: Uuid,
        newName: String = "",
    ): Uuid = udpDataSource.moveItem(itemId, targetFolderId, newName)

    /** Move a folder (rule 4: always UDP). */
    fun moveFolder(
        folderId: Uuid,
        targetFolderId: Uuid,
    ): Uuid = udpDataSource.moveFolder(folderId, targetFolderId)

    /** Copy an item into another folder (always UDP CopyInventoryItem — the viewer's path). */
    fun copyItem(
        itemId: Uuid,
        targetFolderId: Uuid,
        newName: String = "",
    ) = udpDataSource.copyItem(itemId, targetFolderId, newName)

    /**
     * Create an item from an asset transaction (always UDP
     * CreateInventoryItem — the viewer's path; the AIS3 "items"
     * create body exists only in a disabled viewer experiment).
     * Returns the transaction id used; the item's own id is
     * simulator-assigned and arrives separately.
     */
    fun createItem(
        folderId: Uuid,
        name: String,
        description: String,
        assetType: Int,
        invType: Int,
        nextOwnerMask: Int,
        wearableType: Int = 0,
    ): Uuid = udpDataSource.createItem(folderId, name, description, assetType, invType, nextOwnerMask, wearableType)

    /**
     * Copy a whole category (the AIS3 COPY verb — in the viewer
     * this is the LibraryAPIv3 operation; the client here is
     * bound to whichever cap URL it was built with). There is no
     * UDP category copy, so without an AIS path this throws
     * [AisCapabilityUnavailableException] rather than inventing
     * one. Non-idempotent (rule 3): AIS failures propagate.
     * Returns the new category's id when the service reports
     * one, else the source id.
     */
    suspend fun copyCategory(
        folderId: Uuid,
        targetFolderId: Uuid,
    ): Uuid {
        val client =
            aisClient ?: throw AisCapabilityUnavailableException(
                501,
                "Category copy needs the AIS3 service; no UDP message copies a category",
            )
        return Uuid.fromString(client.copyCategory(folderId.toString(), targetFolderId.toString()))
    }
}

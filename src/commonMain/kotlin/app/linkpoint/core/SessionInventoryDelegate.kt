@file:Suppress(
    "ktlint:standard:max-line-length",
    "ComplexCondition",
    "CyclomaticComplexMethod",
    "LargeClass",
    "LongMethod",
    "LongParameterList",
    "LoopWithTooManyJumpStatements",
    "MagicNumber",
    "MaxLineLength",
    "NestedBlockDepth",
    "ReturnCount",
    "SwallowedException",
    "TooGenericExceptionCaught",
    "TooManyFunctions",
    "WildcardImport",
)

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.inventory.AisAlreadyGoneException
import app.linkpoint.core.inventory.AisClient
import app.linkpoint.core.inventory.AisHttpException
import app.linkpoint.core.inventory.HttpAisTransport
import app.linkpoint.core.inventory.InventoryOrphans
import app.linkpoint.core.inventory.InventoryRepository
import app.linkpoint.core.inventory.NotecardParser
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.model.AvatarProfile
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.model.InventoryState
import app.linkpoint.core.model.TaskInventoryItem
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.scene.Gesture
import app.linkpoint.core.scene.Quat
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal class SessionInventoryDelegate(
    private val ctx: SessionContext,
) {
    fun taskInventoryFor(taskId: Uuid): List<TaskInventoryItem>? =
        with(ctx) {
            _taskInventories.value[taskId]
        }

    fun resolveFaceMaterial(
        localId: Long,
        face: Int,
    ): app.linkpoint.core.scene.ResolvedPbr {
        return with(ctx) {
            val obj = scene.get(localId)
            val override = scene.overridesFor(localId)?.get(face)
            val baseId = obj?.materialIds?.get(face)?.takeIf { it != Uuid.ZERO }
            val base = baseId?.let { materialFetcher.peek(it) }
            return app.linkpoint.core.scene.ResolvedPbr
                .resolve(base, override)
        }
    }

    fun requestFaceMaterial(
        localId: Long,
        face: Int,
    ) {
        with(ctx) {
            val id =
                scene
                    .get(localId)
                    ?.materialIds
                    ?.get(face)
                    ?.takeIf { it != Uuid.ZERO } ?: return
            materialFetcher.request(id)
        }
    }

    fun queueFaceMaterialModify(
        objectId: Uuid,
        side: Int,
        material: app.linkpoint.core.scene.GltfMaterial,
    ): Boolean {
        return with(ctx) {
            val ok = materialWriter.queueModify(objectId, side, material.toGltfJson())
            if (ok) publishMaterialPending()
            return ok
        }
    }

    fun queueFaceMaterialClear(
        objectId: Uuid,
        side: Int,
    ): Boolean {
        return with(ctx) {
            val ok = materialWriter.queueModify(objectId, side, "")
            if (ok) publishMaterialPending()
            return ok
        }
    }

    fun queueFaceMaterialApply(
        objectId: Uuid,
        side: Int,
        assetId: Uuid,
    ): Boolean {
        return with(ctx) {
            val ok = materialWriter.queueApply(objectId, side, assetId)
            if (ok) publishMaterialPending()
            return ok
        }
    }

    suspend fun flushMaterialUpdates(): Boolean {
        return with(ctx) {
            val ok = materialWriter.flush()
            publishMaterialPending()
            return ok
        }
    }

    internal fun publishMaterialPending() {
        with(ctx) {
            _materialUpdatesPending.value = materialWriter.pendingCount
            _materialFlushNeeded.value = materialWriter.flushNeeded
        }
    }

    fun rezAttachment(item: Messages.RezAttachment) {
        with(ctx) {
            requireConnected()
            attachments.noteRezzed(item.point, item.itemId)
            circuit!!.send(Messages.rezSingleAttachmentFromInv(agentId, sessionId, item))
        }
    }

    fun rezAttachments(
        items: List<Messages.RezAttachment>,
        firstDetachAll: Boolean = false,
    ) {
        with(ctx) {
            requireConnected()
            require(items.isNotEmpty()) { "at least one attachment to rez" }
            val compoundId = Uuid.random()
            for (chunk in items.chunked(4)) {
                chunk.forEach { attachments.noteRezzed(it.point, it.itemId) }
                circuit!!.send(
                    Messages.rezMultipleAttachmentsFromInv(
                        agentId,
                        sessionId,
                        compoundId,
                        items.size,
                        firstDetachAll,
                        chunk,
                    ),
                )
            }
        }
    }

    fun detachAttachment(itemId: Uuid) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.detachAttachmentIntoInv(agentId, itemId))
        }
    }

    fun attachObject(
        localId: Long,
        point: Int,
        rotation: app.linkpoint.core.scene.Quat = app.linkpoint.core.scene.Quat.IDENTITY,
    ) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.objectAttach(agentId, sessionId, point, listOf(localId), rotation))
        }
    }

    fun detachObject(localId: Long) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.objectDetach(agentId, sessionId, listOf(localId)))
        }
    }

    fun dropObject(localId: Long) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.objectDrop(agentId, sessionId, listOf(localId)))
        }
    }

    fun createNewOutfitAttachments(
        newFolderId: Uuid,
        items: List<Pair<Uuid, Uuid>>,
    ) {
        with(ctx) {
            requireConnected()
            require(items.isNotEmpty()) { "at least one attachment to copy" }
            for (chunk in items.chunked(255)) {
                circuit!!.send(Messages.createNewOutfitAttachments(agentId, sessionId, newFolderId, chunk))
            }
        }
    }

    fun requestAttachmentRig(localId: Long): Boolean {
        return with(ctx) {
            val obj = scene.get(localId) ?: return false
            val meshId =
                obj.sculpt?.takeIf { it.kind == app.linkpoint.core.scene.SculptKind.MESH }?.assetId ?: return false
            val objectId = obj.fullId ?: return false
            if (attachments.attachmentByObjectId(objectId)?.rigResolved == true) return false
            return launchRigResolution(
                meshId = meshId,
                onUnresolved = { attachments.markRigResolved(objectId) },
                onResolved = { rig ->
                    val currentId = scene.get(localId)?.fullId ?: return@launchRigResolution
                    attachments.setRig(currentId, rig)
                },
            )
        }
    }

    internal fun launchRigResolution(
        meshId: Uuid,
        onUnresolved: () -> Unit,
        onResolved: (app.linkpoint.core.scene.RigBinding) -> Unit,
    ): Boolean {
        return with(ctx) {
            val deferred = meshFetcher.request(meshId) ?: return false
            scope.launch {
                val decoded = runCatching { deferred.await().getOrNull() }.getOrNull()
                val rig =
                    decoded?.let {
                        app.linkpoint.core.scene.RigBinding
                            .resolve(it.skin)
                    }
                if (rig == null) {
                    onUnresolved()
                } else {
                    onResolved(rig)
                }
            }
            return true
        }
    }

    internal fun animationNow(): Double =
        with(ctx) {
            animationOrigin.elapsedNow().inWholeNanoseconds / 1e9
        }

    fun avatarSpatialExtents(
        agentId: Uuid,
        now: Double = animationNow(),
        staticAttachmentBoxes: List<app.linkpoint.core.scene.Aabb> = emptyList(),
    ): app.linkpoint.core.scene.Aabb {
        return with(ctx) {
            val world =
                app.linkpoint.core.scene.SkeletonPose
                    .worldMatrices(directorPoser.posedPose(agentId, now))
            return app.linkpoint.core.scene.SkinningBounds
                .avatarSpatialExtents(world, staticAttachmentBoxes)
        }
    }

    fun riggedAttachmentBounds(
        agentId: Uuid,
        point: app.linkpoint.core.scene.AttachmentPoint,
        now: Double = animationNow(),
    ): app.linkpoint.core.scene.Aabb? {
        return with(ctx) {
            val record = attachments.attachment(agentId, point) ?: return null
            val rig = record.rig ?: return null
            val meshId = record.meshAssetId ?: return null
            return computeSkinnedBounds(agentId, meshId, rig, now)
        }
    }

    internal fun computeSkinnedBounds(
        subjectId: Uuid,
        meshId: Uuid,
        rig: app.linkpoint.core.scene.RigBinding,
        now: Double,
    ): app.linkpoint.core.scene.Aabb? {
        return with(ctx) {
            val decoded = meshFetcher.peek(meshId) ?: return null
            val skin = decoded.skin ?: return null
            val world =
                app.linkpoint.core.scene.SkeletonPose.worldMatrices(
                    directorPoser.posedPose(subjectId, now),
                    app.linkpoint.core.scene.SkeletonPose
                        .jointPositionOverrides(skin),
                    app.linkpoint.core.scene
                        .Vec3(0f, 0f, rig.pelvisOffset ?: 0f),
                )
            val matrices =
                app.linkpoint.core.scene.SkinningBounds
                    .skinMatrices(rig, world)
            return app.linkpoint.core.scene.SkinningBounds
                .skinnedBounds(decoded.faces, matrices)
        }
    }

    suspend fun fetchInventoryFolder(folderId: Uuid) {
        with(ctx) {
            requireConnected()
            val cap =
                _capabilities.value["FetchInventoryDescendents2"]
                    ?: throw HttpException("This region does not offer inventory fetching")
            val request =
                Llsd.toXml(
                    mapOf(
                        "folders" to
                            listOf(
                                mapOf(
                                    "folder_id" to folderId,
                                    "owner_id" to agentId,
                                    "fetch_folders" to true,
                                    "fetch_items" to true,
                                    "sort_order" to 1,
                                ),
                            ),
                    ),
                )
            val r =
                http.post(
                    cap,
                    request.encodeToByteArray(),
                    "application/llsd+xml",
                    mapOf(
                        "Accept" to "application/llsd+xml",
                    ),
                    60_000,
                )
            if (!r.ok) throw HttpException("Inventory service answered HTTP ${r.status}", r.status)
            applyFetchReply(
                parseFetchGroups(Llsd.parseXml(r.body)),
                lostOnly = false,
                requestedFolderIds = setOf(folderId),
                reconcileSubfolders = true,
            )
        }
    }

    internal fun parseFetchGroups(root: Any?): List<SessionContext.FetchedFolderGroup> {
        return with(ctx) {
            val folders =
                root
                    .asLlsdMap()
                    ?.get("folders")
                    .asLlsdList()
                    .orEmpty()
            return folders.mapNotNull { f ->
                val fm = f.asLlsdMap() ?: return@mapNotNull null
                val fid = (fm["folder_id"] as? Uuid) ?: return@mapNotNull null
                val categories =
                    fm["categories"].asLlsdList().orEmpty().mapNotNull { c ->
                        val cm = c.asLlsdMap() ?: return@mapNotNull null
                        InventoryFolder(
                            cm["category_id"] as? Uuid ?: return@mapNotNull null,
                            (cm["parent_id"] as? Uuid) ?: fid,
                            cm["name"]?.toString() ?: "",
                            (cm["type_default"] as? Number)?.toInt() ?: -1,
                            (cm["version"] as? Number)?.toInt() ?: 0,
                        )
                    }
                val items =
                    fm["items"]
                        .asLlsdList()
                        .orEmpty()
                        .mapNotNull { i ->
                            val im = i.asLlsdMap() ?: return@mapNotNull null
                            parseFetchedItem(im, fid)
                        }.sortedBy { it.name.lowercase() }
                SessionContext.FetchedFolderGroup(fid, categories, items)
            }
        }
    }

    internal fun parseFetchedItem(
        im: Map<String, Any?>,
        fallbackParent: Uuid,
    ): InventoryItem? {
        return with(ctx) {
            val perms = im["permissions"].asLlsdMap()
            val sale = im["sale_info"].asLlsdMap()
            return InventoryItem(
                (im["item_id"] as? Uuid) ?: return null,
                (im["parent_id"] as? Uuid) ?: fallbackParent,
                im["name"]?.toString() ?: "",
                (im["type"] as? Number)?.toInt() ?: -1,
                (im["inv_type"] as? Number)?.toInt() ?: -1,
                im["desc"]?.toString() ?: "",
                (im["asset_id"] as? Uuid)?.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L },
                creatorId = (perms?.get("creator_id") as? Uuid) ?: Uuid.ZERO,
                ownerId = (perms?.get("owner_id") as? Uuid) ?: Uuid.ZERO,
                groupId = (perms?.get("group_id") as? Uuid) ?: Uuid.ZERO,
                baseMask = (perms?.get("base_mask") as? Number)?.toInt() ?: 0,
                ownerMask = (perms?.get("owner_mask") as? Number)?.toInt() ?: 0,
                groupMask = (perms?.get("group_mask") as? Number)?.toInt() ?: 0,
                everyoneMask = (perms?.get("everyone_mask") as? Number)?.toInt() ?: 0,
                nextOwnerMask = (perms?.get("next_owner_mask") as? Number)?.toInt() ?: 0,
                groupOwned = (perms?.get("is_owner_group") as? Boolean) ?: false,
                flags =
                    when (val f = im["flags"]) {
                        is Number -> f.toInt()
                        is ByteArray -> f.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
                        else -> 0
                    },
                saleType =
                    when (val s = sale?.get("sale_type")) {
                        is Number -> s.toInt()
                        is String -> SALE_TYPE_NAMES.indexOf(s).takeIf { it >= 0 } ?: 0
                        else -> 0
                    },
                salePrice = (sale?.get("sale_price") as? Number)?.toInt() ?: 0,
                creationDate = (im["created_at"] as? Number)?.toInt() ?: 0,
            )
        }
    }

    internal fun applyFetchReply(
        groups: List<SessionContext.FetchedFolderGroup>,
        lostOnly: Boolean,
        requestedFolderIds: Set<Uuid> = emptySet(),
        reconcileSubfolders: Boolean = false,
    ) {
        with(ctx) {
            val before = _inventory.value
            val carriedCategories = groups.flatMap { it.categories }
            val mergedCategories = carriedCategories.associateBy { it.id }
            val requestedNonZero =
                if (lostOnly) {
                    emptySet()
                } else {
                    requestedFolderIds.filterTo(HashSet()) { it != Uuid.ZERO }
                }
            // The folder set the reply's parents are judged against:
            // the model so far, the categories this reply carries,
            // and the root (which counts as known even before its
            // own folder record lands).
            val replyFolderIds = HashSet<Uuid>(carriedCategories.size + groups.size)
            for (c in carriedCategories) replyFolderIds.add(c.id)
            for (g in groups) {
                if (g.folderId != Uuid.ZERO) replyFolderIds.add(g.folderId)
            }
            val lostItems = mutableListOf<InventoryItem>()
            val filedItems = HashMap<Uuid, MutableList<InventoryItem>>()
            if (!lostOnly) {
                for (fid in requestedNonZero) {
                    filedItems[fid] = ArrayList()
                }
            }
            for (g in groups) {
                if (g.folderId == Uuid.ZERO) {
                    lostItems += g.items
                    continue
                }
                for (item in g.items) {
                    val parentId = item.parentId
                    if (parentId == Uuid.ZERO ||
                        (
                            parentId != g.folderId &&
                                parentId !in before.folders &&
                                parentId != before.rootId &&
                                parentId !in replyFolderIds
                        )
                    ) {
                        lostItems += item
                    } else if (!lostOnly) {
                        filedItems.getOrPut(g.folderId) { ArrayList() }.add(item)
                    }
                }
            }
            val lostAndFoundId =
                before.folders.values
                    .firstOrNull { it.typeDefault == InventoryOrphans.FT_LOST_AND_FOUND }
                    ?.id
                    ?: carriedCategories.firstOrNull { it.typeDefault == InventoryOrphans.FT_LOST_AND_FOUND }?.id
            val filingTarget = lostAndFoundId ?: before.rootId
            _inventory.update { st ->
                val prunedIds =
                    if (!lostOnly && reconcileSubfolders) {
                        computePrunedSubfolderIds(st, requestedNonZero, mergedCategories.keys)
                    } else {
                        emptySet()
                    }
                var folders = if (prunedIds.isEmpty()) st.folders else st.folders - prunedIds
                if (mergedCategories.isNotEmpty()) folders = folders + mergedCategories
                var items = if (prunedIds.isEmpty()) st.items else st.items - prunedIds
                if (!lostOnly) items = items + filedItems
                if (lostItems.isNotEmpty() && filingTarget != null) {
                    val lostIds = lostItems.map { it.id }.toSet()
                    items =
                        items.mapValues { (key, list) ->
                            if (key == filingTarget) list else list.filterNot { it.id in lostIds }
                        }
                    val recovered = lostItems.map { it.copy(parentId = filingTarget) }
                    items = items + (
                        filingTarget to
                            (items[filingTarget].orEmpty() + recovered)
                                .distinctBy { it.id }
                                .sortedBy { it.name.lowercase() }
                    )
                }
                val loaded =
                    if (lostOnly) {
                        st.loaded
                    } else {
                        (if (prunedIds.isEmpty()) st.loaded else st.loaded - prunedIds) + filedItems.keys
                    }
                st.copy(
                    folders = folders,
                    items = items,
                    loaded = loaded,
                )
            }
            if (lostItems.isNotEmpty()) {
                _orphanedItems.update { (it + lostItems).distinctBy { d -> d.id } }
                if (filingTarget != null) {
                    // The wire half of the move only: the state filing
                    // above already placed the records under the
                    // target, and the session's moveInventoryItem
                    // would file them a second time (its local update
                    // assumes the item still sits under its old parent).
                    val repo = inventoryRepository()
                    for (item in lostItems) repo.moveItem(item.id, filingTarget)
                }
            }
            if (carriedCategories.isNotEmpty()) {
                val now = _inventory.value
                val seenIds = HashSet<Uuid>(carriedCategories.size)
                val candidates = ArrayList<InventoryFolder>(carriedCategories.size)
                for (c in carriedCategories) {
                    if (seenIds.add(c.id)) {
                        now.folders[c.id]?.let { candidates.add(it) }
                    }
                }
                val orphans = InventoryOrphans.findOrphanedFolders(now.folders, now.rootId, candidates)
                applyFolderRecovery(orphans)
            }
        }
    }

    private fun computePrunedSubfolderIds(
        state: InventoryState,
        requestedFolderIds: Set<Uuid>,
        replyCategoryIds: Set<Uuid>,
    ): Set<Uuid> {
        if (requestedFolderIds.isEmpty()) return emptySet()
        val pruned = HashSet<Uuid>()
        for (folder in state.folders.values) {
            val parentId = folder.parentId ?: continue
            if (parentId !in requestedFolderIds) continue
            if (folder.id == state.rootId || folder.id in requestedFolderIds) continue
            if (folder.id in replyCategoryIds || folder.id in pruned) continue
            for (descendantId in state.subtreeFolderIds(folder.id)) {
                if (descendantId != state.rootId &&
                    descendantId !in requestedFolderIds &&
                    descendantId !in replyCategoryIds
                ) {
                    pruned.add(descendantId)
                }
            }
        }
        return pruned
    }

    internal fun applyFolderRecovery(orphans: List<InventoryFolder>) {
        with(ctx) {
            if (orphans.isEmpty()) return
            val st = _inventory.value
            val lostAndFoundId =
                st.folders.values
                    .firstOrNull { it.typeDefault == InventoryOrphans.FT_LOST_AND_FOUND }
                    ?.id
            _orphanedFolders.update { (it + orphans).distinctBy { d -> d.id } }
            for (folder in orphans) {
                when (val filing = InventoryOrphans.filingFor(folder, lostAndFoundId, st.rootId)) {
                    is InventoryOrphans.Filing.MoveTo -> moveInventoryFolder(folder.id, filing.parentId)
                    InventoryOrphans.Filing.NullParent ->
                        _inventory.update { s ->
                            s.copy(
                                folders =
                                    s.folders + (folder.id to folder.copy(parentId = null)),
                            )
                        }
                    null -> Unit
                }
            }
        }
    }

    internal suspend fun recoverOrphansAtLogin() {
        with(ctx) {
            if (orphanRecoveryDone) return
            orphanRecoveryDone = true
            // Bounded wait, as in retrieveOfflineMessages: a region
            // whose capability fetch never settles still gets its
            // skeleton pass rather than none.
            withTimeoutOrNull(20_000) { capsSettled.await() }
            if (_state.value != ConnectionState.CONNECTED) return
            try {
                val st = _inventory.value
                applyFolderRecovery(InventoryOrphans.findOrphanedFolders(st.folders, st.rootId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The skeleton pass is best-effort; see the KDoc.
            }
            try {
                fetchLostItems()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The lost-items fetch is best-effort; see the KDoc.
            }
        }
    }

    suspend fun fetchLostItems(): Int {
        return with(ctx) {
            requireConnected()
            val caps = _capabilities.value
            val aisCap = caps["InventoryAPIv3"]
            if (aisCap != null) {
                val r = http.get("$aisCap/orphans", mapOf("Accept" to "application/llsd+xml"), 60_000)
                if (!r.ok) throw HttpException("Orphan service answered HTTP ${r.status}", r.status)
                val embedded =
                    Llsd
                        .parseXml(r.body)
                        .asLlsdMap()
                        ?.get("_embedded")
                        .asLlsdMap() ?: return 0
                val categories =
                    embeddedEntries(embedded["categories"]).mapNotNull { cm ->
                        val id = (cm["category_id"] as? Uuid) ?: (cm["id"] as? Uuid) ?: return@mapNotNull null
                        InventoryFolder(
                            id,
                            (cm["parent_id"] as? Uuid) ?: Uuid.ZERO,
                            cm["name"]?.toString() ?: "",
                            (cm["type_default"] as? Number)?.toInt() ?: -1,
                            (cm["version"] as? Number)?.toInt() ?: 0,
                        )
                    }
                val items =
                    embeddedEntries(embedded["items"]).mapNotNull { im ->
                        val item = parseFetchedItem(im, Uuid.ZERO) ?: return@mapNotNull null
                        // An AIS link's target rides in linked_id rather
                        // than asset_id; the record's asset id is its target.
                        val linked = (im["linked_id"] as? Uuid)
                        if (item.assetId == null && linked != null) item.copy(assetId = linked) else item
                    }
                // The orphans answer is the service's parentless set:
                // judge each item against the known tree (the
                // viewer's AIS parse files the null-parent ones as
                // lost and routes the rest through the normal add
                // path, which lostOnly deliberately does not merge),
                // and hand the lost ones over as the null group.
                val knownNow =
                    _inventory.value.folders.keys + categories.map { it.id } +
                        listOfNotNull(_inventory.value.rootId)
                val lost = items.filter { it.parentId == Uuid.ZERO || it.parentId !in knownNow }
                val beforeCount = _orphanedItems.value.size
                applyFetchReply(listOf(SessionContext.FetchedFolderGroup(Uuid.ZERO, categories, lost)), lostOnly = true)
                return _orphanedItems.value.size - beforeCount
            }
            val cap = caps["FetchInventoryDescendents2"] ?: return 0
            val request =
                Llsd.toXml(
                    mapOf(
                        "folders" to
                            listOf(
                                mapOf(
                                    "folder_id" to Uuid.ZERO,
                                    "owner_id" to agentId,
                                    "fetch_folders" to false,
                                    "fetch_items" to true,
                                    "sort_order" to 1,
                                ),
                            ),
                    ),
                )
            val r =
                http.post(
                    cap,
                    request.encodeToByteArray(),
                    "application/llsd+xml",
                    mapOf(
                        "Accept" to "application/llsd+xml",
                    ),
                    60_000,
                )
            if (!r.ok) throw HttpException("Inventory service answered HTTP ${r.status}", r.status)
            val beforeCount = _orphanedItems.value.size
            applyFetchReply(parseFetchGroups(Llsd.parseXml(r.body)), lostOnly = true)
            return _orphanedItems.value.size - beforeCount
        }
    }

    internal fun embeddedEntries(value: Any?): List<Map<String, Any?>> =
        with(ctx) {
            when (value) {
                is Map<*, *> -> value.values.mapNotNull { it.asLlsdMap() }
                is List<*> -> value.mapNotNull { it.asLlsdMap() }
                else -> emptyList()
            }
        }

    fun requestTaskInventory(localId: Long): Boolean {
        return with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            c.send(Messages.requestTaskInventory(agentId, sessionId, localId))
            return true
        }
    }

    fun copyTaskInventoryToFolder(
        localId: Long,
        itemId: Uuid,
        folderId: Uuid,
    ): Boolean {
        return with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            c.send(Messages.moveTaskInventory(agentId, sessionId, localId, folderId, itemId))
            return true
        }
    }

    fun deleteObject(
        localId: Long,
        force: Boolean = false,
    ): Boolean {
        return with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            c.send(Messages.objectDelete(agentId, sessionId, listOf(localId), force))
            return true
        }
    }

    suspend fun saveNotecardText(
        itemId: Uuid,
        bodyText: String,
    ): Uuid {
        return with(ctx) {
            requireConnected()
            val cap =
                _capabilities.value["UpdateNotecardAgentInventory"]
                    ?: error("This region does not offer the UpdateNotecardAgentInventory capability.")
            val encoded = NotecardParser.encodeLindenNotecard(bodyText)
            val initBody = Llsd.toXml(mapOf("item_id" to itemId)).encodeToByteArray()
            val initResp =
                http.post(
                    cap,
                    initBody,
                    "application/llsd+xml",
                    mapOf("Accept" to "application/llsd+xml"),
                    30_000,
                )
            check(initResp.ok) { "UpdateNotecardAgentInventory request failed (HTTP ${initResp.status})." }
            val initMap =
                Llsd.parseXml(initResp.body).asLlsdMap()
                    ?: error("UpdateNotecardAgentInventory returned an unreadable response.")
            val uploaderUrl =
                (initMap["uploader"] as? String)?.takeIf { it.isNotBlank() }
                    ?: error(
                        (initMap["message"] as? String)?.takeIf { it.isNotBlank() }
                            ?: "UpdateNotecardAgentInventory did not provide an uploader URL.",
                    )
            val uploadResp =
                http.post(
                    uploaderUrl,
                    encoded,
                    "application/octet-stream",
                    mapOf(
                        "Accept" to "application/llsd+xml",
                    ),
                    60_000,
                )
            check(uploadResp.ok) { "Notecard upload failed (HTTP ${uploadResp.status})." }
            val uploadMap =
                Llsd.parseXml(uploadResp.body).asLlsdMap()
                    ?: error("Notecard upload returned an unreadable response.")
            val state = uploadMap["state"] as? String
            if (state != null && state != "complete") {
                val errMsg =
                    (uploadMap["message"] as? String)?.takeIf { it.isNotBlank() }
                        ?: "Notecard upload failed ($state)."
                error(errMsg)
            }
            val newAssetId =
                (uploadMap["new_asset"] as? Uuid)
                    ?: (uploadMap["new_asset"] as? String)?.let { runCatching { Uuid.fromString(it) }.getOrNull() }
                    ?: Uuid.ZERO
            if (newAssetId != Uuid.ZERO) {
                findItem(itemId)?.let { existing ->
                    replaceLocalItem(existing.copy(assetId = newAssetId))
                }
            }
            return newAssetId
        }
    }

    suspend fun createNotecardAsync(
        folderId: Uuid,
        name: String,
        bodyText: String,
        description: String = "",
    ): InventoryItem {
        return with(ctx) {
            requireConnected()
            val trimmed = name.trim()
            val cleanedName = (if (trimmed.isEmpty()) "New Note" else trimmed).take(63)
            val c = circuit ?: error("Not connected to a simulator.")
            val txId = Uuid.random()
            val waiter = CompletableDeferred<InventoryItem>()
            createItemWaiters[txId] = waiter
            try {
                c.send(
                    Messages.createInventoryItem(
                        agentId = agentId,
                        sessionId = sessionId,
                        folderId = folderId,
                        transactionId = txId,
                        nextOwnerMask = 0x7FFFFFFF,
                        type = 7, // AT_NOTECARD
                        invType = 7, // IT_NOTECARD
                        wearableType = 0,
                        name = cleanedName,
                        description = description,
                    ),
                )
                val created =
                    withTimeoutOrNull(15_000L) { waiter.await() }
                        ?: run {
                            fetchInventoryFolder(folderId)
                            _inventory.value.items[folderId]
                                ?.filter { it.assetType == 7 && it.name == cleanedName }
                                ?.maxByOrNull { it.creationDate }
                        }
                        ?: error("Simulator did not confirm creation of \"$cleanedName\".")
                val newAssetId = saveNotecardText(created.id, bodyText)
                val finalItem = if (newAssetId != Uuid.ZERO) created.copy(assetId = newAssetId) else created
                replaceLocalItem(finalItem)
                return finalItem
            } finally {
                createItemWaiters.remove(txId)
            }
        }
    }

    suspend fun saveGesture(
        itemId: Uuid,
        gesture: Gesture,
    ): Uuid = saveGestureData(itemId, Gesture.encode(gesture))

    suspend fun saveGestureData(
        itemId: Uuid,
        encoded: ByteArray,
    ): Uuid {
        return with(ctx) {
            requireConnected()
            val cap =
                _capabilities.value["UpdateGestureAgentInventory"]
                    ?: error("This region does not offer the UpdateGestureAgentInventory capability.")
            val initBody = Llsd.toXml(mapOf("item_id" to itemId)).encodeToByteArray()
            val initResp =
                http.post(
                    cap,
                    initBody,
                    "application/llsd+xml",
                    mapOf("Accept" to "application/llsd+xml"),
                    30_000,
                )
            check(initResp.ok) { "UpdateGestureAgentInventory request failed (HTTP ${initResp.status})." }
            val initMap =
                Llsd.parseXml(initResp.body).asLlsdMap()
                    ?: error("UpdateGestureAgentInventory returned an unreadable response.")
            val uploaderUrl =
                (initMap["uploader"] as? String)?.takeIf { it.isNotBlank() }
                    ?: error(
                        (initMap["message"] as? String)?.takeIf { it.isNotBlank() }
                            ?: "UpdateGestureAgentInventory did not provide an uploader URL.",
                    )
            val uploadResp =
                http.post(
                    uploaderUrl,
                    encoded,
                    "application/octet-stream",
                    mapOf(
                        "Accept" to "application/llsd+xml",
                    ),
                    60_000,
                )
            check(uploadResp.ok) { "Gesture upload failed (HTTP ${uploadResp.status})." }
            val uploadMap =
                Llsd.parseXml(uploadResp.body).asLlsdMap()
                    ?: error("Gesture upload returned an unreadable response.")
            val state = uploadMap["state"] as? String
            if (state != null && state != "complete") {
                val errMsg =
                    (uploadMap["message"] as? String)?.takeIf { it.isNotBlank() }
                        ?: "Gesture upload failed ($state)."
                error(errMsg)
            }
            val newAssetId =
                (uploadMap["new_asset"] as? Uuid)
                    ?: (uploadMap["new_asset"] as? String)?.let { runCatching { Uuid.fromString(it) }.getOrNull() }
                    ?: Uuid.ZERO
            if (newAssetId != Uuid.ZERO) {
                findItem(itemId)?.let { existing ->
                    replaceLocalItem(existing.copy(assetId = newAssetId))
                }
            }
            return newAssetId
        }
    }

    suspend fun createGestureAsync(
        folderId: Uuid,
        name: String,
        gesture: Gesture = Gesture(0, 0L, "", "", emptyList()),
        description: String = "",
    ): InventoryItem {
        return with(ctx) {
            requireConnected()
            val trimmed = name.trim()
            val cleanedName = (if (trimmed.isEmpty()) "New Gesture" else trimmed).take(63)
            val c = circuit ?: error("Not connected to a simulator.")
            val txId = Uuid.random()
            val waiter = CompletableDeferred<InventoryItem>()
            createItemWaiters[txId] = waiter
            try {
                c.send(
                    Messages.createInventoryItem(
                        agentId = agentId,
                        sessionId = sessionId,
                        folderId = folderId,
                        transactionId = txId,
                        nextOwnerMask = 0x7FFFFFFF,
                        type = 21, // AT_GESTURE
                        invType = 21, // IT_GESTURE
                        wearableType = 0,
                        name = cleanedName,
                        description = description,
                    ),
                )
                val created =
                    withTimeoutOrNull(15_000L) { waiter.await() }
                        ?: run {
                            fetchInventoryFolder(folderId)
                            _inventory.value.items[folderId]
                                ?.filter { it.assetType == 21 && it.name == cleanedName }
                                ?.maxByOrNull { it.creationDate }
                        }
                        ?: error("Simulator did not confirm creation of \"$cleanedName\".")
                val newAssetId = saveGesture(created.id, gesture)
                val finalItem = if (newAssetId != Uuid.ZERO) created.copy(assetId = newAssetId) else created
                replaceLocalItem(finalItem)
                return finalItem
            } finally {
                createItemWaiters.remove(txId)
            }
        }
    }

    fun giveInventoryItem(
        itemId: Uuid,
        recipientId: Uuid,
    ): Boolean {
        return with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return false
            val c = circuit ?: return false
            if (recipientId == Uuid.ZERO || recipientId == agentId) return false
            val inv = _inventory.value
            val item = inv.findItem(itemId) ?: return false
            if (item.isLink) return false
            val canTransfer = (item.ownerMask and 0x2000) != 0
            if (!canTransfer) return false
            val trashId = inv.trashFolderId()
            if (trashId != null && item.parentId in inv.subtreeFolderIds(trashId)) return false
            val bucket = Messages.inventoryOfferBucket(item.assetType, item.id)
            val fromName = login?.fullName ?: ""
            c.send(
                Messages.instantMessage(
                    agentId = agentId,
                    sessionId = sessionId,
                    fromName = fromName,
                    toId = recipientId,
                    text = item.name,
                    dialog = ImDialog.INVENTORY_OFFERED,
                    sessionIdForIm = item.id,
                    fromGroup = false,
                    binaryBucket = bucket,
                ),
            )
            val isNoCopy = (item.ownerMask and 0x8000) == 0
            if (isNoCopy) {
                removeLocalItem(item.id)
            }
            return true
        }
    }

    internal fun mergeLiveInventoryUpdate(
        folders: List<InventoryFolder>,
        items: List<InventoryItem>,
    ) {
        with(ctx) {
            if (folders.isEmpty() && items.isEmpty()) return
            _inventory.update { st ->
                var nextFolders = st.folders
                for (folder in folders) {
                    if (folder.id == Uuid.ZERO) continue
                    val prior = nextFolders[folder.id]
                    val merged =
                        if (prior != null) {
                            InventoryFolder(
                                id = folder.id,
                                parentId = folder.parentId ?: prior.parentId,
                                name = folder.name.ifBlank { prior.name },
                                typeDefault = if (folder.typeDefault == -1) prior.typeDefault else folder.typeDefault,
                                version = if (folder.version == 0) prior.version else folder.version,
                            )
                        } else {
                            folder
                        }
                    nextFolders = nextFolders + (folder.id to merged)
                }
                var nextItems = st.items
                for (item in items) {
                    if (item.id == Uuid.ZERO || item.parentId == Uuid.ZERO) continue
                    // Remove prior occurrence from any folder if item moved or updated.
                    val cleaned = nextItems.mapValues { (_, list) -> list.filterNot { it.id == item.id } }
                    val destList = (cleaned[item.parentId] ?: emptyList()) + item
                    nextItems = cleaned + (item.parentId to destList)
                }
                st.copy(folders = nextFolders, items = nextItems)
            }
        }
    }

    internal fun inventoryRepository(): InventoryRepository {
        return with(ctx) {
            val capUrl = _capabilities.value["InventoryAPIv3"]
            return InventoryRepository(
                if (capUrl != null) AisClient(HttpAisTransport(http), capUrl) else null,
                udpInventory,
            )
        }
    }

    internal fun findItem(itemId: Uuid): InventoryItem? =
        with(ctx) {
            _inventory.value.items.values
                .firstNotNullOfOrNull { list -> list.firstOrNull { it.id == itemId } }
        }

    internal suspend fun refetchIfKnown(folderId: Uuid?) {
        with(ctx) {
            if (folderId != null && _inventory.value.folders.containsKey(folderId)) fetchInventoryFolder(folderId)
        }
    }

    internal fun removeLocalItem(itemId: Uuid) {
        with(ctx) {
            _inventory.update { st ->
                val parent =
                    st.items.entries
                        .firstOrNull { (_, list) -> list.any { it.id == itemId } }
                        ?.key ?: return@update st
                st.copy(items = st.items + (parent to st.items.getValue(parent).filterNot { it.id == itemId }))
            }
        }
    }

    internal fun replaceLocalItem(item: InventoryItem) {
        with(ctx) {
            _inventory.update { st ->
                val parent =
                    st.items.entries
                        .firstOrNull { (_, list) -> list.any { it.id == item.id } }
                        ?.key ?: return@update st
                st.copy(
                    items =
                        st.items + (parent to st.items.getValue(parent).map { if (it.id == item.id) item else it }),
                )
            }
        }
    }

    internal fun replaceLocalFolder(folder: InventoryFolder) {
        with(ctx) {
            _inventory.update { st ->
                if (st.folders.containsKey(folder.id)) st.copy(folders = st.folders + (folder.id to folder)) else st
            }
        }
    }

    internal fun removeLocalFolderTree(folderId: Uuid) {
        with(ctx) {
            _inventory.update { st ->
                val doomed = mutableSetOf(folderId)
                var grew = true
                while (grew) {
                    grew = false
                    for ((id, f) in st.folders) {
                        if (f.parentId != null && f.parentId in doomed && doomed.add(id)) grew = true
                    }
                }
                st.copy(folders = st.folders - doomed, items = st.items - doomed, loaded = st.loaded - doomed)
            }
        }
    }

    internal fun clearLocalFolderDescendants(folderId: Uuid) {
        with(ctx) {
            _inventory.update { st ->
                val subtree = mutableSetOf(folderId)
                var grew = true
                while (grew) {
                    grew = false
                    for ((id, f) in st.folders) {
                        if (f.parentId != null && f.parentId in subtree && subtree.add(id)) grew = true
                    }
                }
                val descendants = subtree - folderId
                st.copy(
                    folders = st.folders - descendants,
                    items = (st.items - descendants) + (folderId to emptyList()),
                    loaded = st.loaded - descendants,
                )
            }
        }
    }

    suspend fun createInventoryFolder(
        parentId: Uuid,
        name: String,
        typeDefault: Int = -1,
    ): Uuid {
        return with(ctx) {
            requireConnected()
            val id =
                try {
                    inventoryRepository().createFolder(parentId, name, typeDefault)
                } catch (e: AisHttpException) {
                    refetchIfKnown(parentId)
                    throw e
                }
            _inventory.update { st ->
                st.copy(
                    folders =
                        st.folders + (id to InventoryFolder(id, parentId, name, typeDefault, 1)),
                )
            }
            return id
        }
    }

    suspend fun deleteInventoryItem(itemId: Uuid) {
        with(ctx) {
            requireConnected()
            val parentId = findItem(itemId)?.parentId
            try {
                inventoryRepository().deleteItem(itemId)
            } catch (e: AisAlreadyGoneException) {
                removeLocalItem(itemId)
                refetchIfKnown(parentId)
                return
            } catch (e: AisHttpException) {
                refetchIfKnown(parentId)
                throw e
            }
            removeLocalItem(itemId)
        }
    }

    suspend fun deleteInventoryFolder(folderId: Uuid) {
        with(ctx) {
            requireConnected()
            val parentId = _inventory.value.folders[folderId]?.parentId
            try {
                inventoryRepository().deleteFolder(folderId)
            } catch (e: AisAlreadyGoneException) {
                removeLocalFolderTree(folderId)
                refetchIfKnown(parentId)
                return
            } catch (e: AisHttpException) {
                refetchIfKnown(parentId)
                throw e
            }
            removeLocalFolderTree(folderId)
        }
    }

    /**
     * Purge all descendants of [folderId] (AIS3 `DELETE /category/{id}/children`
     * with UDP `PurgeInventoryDescendents` fallback). Protected system folders
     * cannot be purged except Trash (`typeDefault == 14`) and Lost and Found
     * (`typeDefault == 16`). The folder itself remains intact while all child
     * folders and items are removed from the local inventory model.
     */
    suspend fun purgeInventoryFolder(folderId: Uuid) {
        with(ctx) {
            requireConnected()
            val inv = _inventory.value
            val folder = inv.folders[folderId]
            val isProtectedSystemFolder =
                folderId == inv.rootId ||
                    (
                        folder != null &&
                            folder.typeDefault != -1 &&
                            folder.typeDefault != TRASH_FOLDER_TYPE &&
                            folder.typeDefault != LOST_AND_FOUND_FOLDER_TYPE
                    )
            require(!isProtectedSystemFolder) {
                "Cannot purge protected system folder $folderId"
            }
            try {
                inventoryRepository().purgeFolder(folderId)
            } catch (e: AisAlreadyGoneException) {
                clearLocalFolderDescendants(folderId)
                refetchIfKnown(folderId)
                return
            } catch (e: AisHttpException) {
                refetchIfKnown(folderId)
                throw e
            }
            clearLocalFolderDescendants(folderId)
        }
    }

    suspend fun renameInventoryItem(
        itemId: Uuid,
        newName: String,
    ) {
        with(ctx) {
            requireConnected()
            val known = findItem(itemId)
            val repo = inventoryRepository()
            if (known != null) {
                repo.renameItem(known, newName)
                replaceLocalItem(known.copy(name = newName))
            } else if (_capabilities.value.containsKey("InventoryAPIv3")) {
                repo.updateItemById(itemId, mapOf("name" to newName))
            } else {
                require(false) {
                    "Item $itemId is not in the local inventory model — fetch its folder before renaming it"
                }
            }
        }
    }

    suspend fun renameInventoryFolder(
        folderId: Uuid,
        newName: String,
    ) {
        with(ctx) {
            requireConnected()
            val known = _inventory.value.folders[folderId]
            val repo = inventoryRepository()
            if (known != null) {
                repo.renameFolder(known, newName)
                replaceLocalFolder(known.copy(name = newName))
            } else if (_capabilities.value.containsKey("InventoryAPIv3")) {
                repo.updateCategoryById(folderId, mapOf("name" to newName))
            } else {
                require(false) {
                    "Folder $folderId is not in the local inventory model — fetch its parent before renaming it"
                }
            }
        }
    }

    suspend fun updateInventoryItem(
        itemId: Uuid,
        name: String? = null,
        description: String? = null,
    ) {
        with(ctx) {
            requireConnected()
            val updates = mutableMapOf<String, Any?>()
            if (name != null) updates["name"] = name
            if (description != null) updates["desc"] = description
            if (updates.isEmpty()) return
            val known = findItem(itemId)
            val repo = inventoryRepository()
            if (known != null) {
                repo.updateItem(known, updates)
                replaceLocalItem(known.copy(name = name ?: known.name, description = description ?: known.description))
            } else if (_capabilities.value.containsKey("InventoryAPIv3")) {
                repo.updateItemById(itemId, updates)
            } else {
                require(false) {
                    "Item $itemId is not in the local inventory model — fetch its folder before updating it"
                }
            }
        }
    }

    suspend fun updateInventoryFolder(
        folderId: Uuid,
        name: String? = null,
        typeDefault: Int? = null,
    ) {
        with(ctx) {
            requireConnected()
            val updates = mutableMapOf<String, Any?>()
            if (name != null) updates["name"] = name
            if (typeDefault != null) updates["type"] = typeDefault
            if (updates.isEmpty()) return
            val known = _inventory.value.folders[folderId]
            val repo = inventoryRepository()
            if (known != null) {
                repo.updateFolder(known, updates)
                replaceLocalFolder(
                    known.copy(name = name ?: known.name, typeDefault = typeDefault ?: known.typeDefault),
                )
            } else if (_capabilities.value.containsKey("InventoryAPIv3")) {
                repo.updateCategoryById(folderId, updates)
            } else {
                require(false) {
                    "Folder $folderId is not in the local inventory model — fetch its parent before updating it"
                }
            }
        }
    }

    fun moveInventoryItem(
        itemId: Uuid,
        targetFolderId: Uuid,
        newName: String = "",
    ) {
        with(ctx) {
            requireConnected()
            inventoryRepository().moveItem(itemId, targetFolderId, newName)
            val known = findItem(itemId) ?: return
            val moved = known.copy(parentId = targetFolderId, name = if (newName.isNotEmpty()) newName else known.name)
            _inventory.update { st ->
                val from = st.items[known.parentId].orEmpty().filterNot { it.id == itemId }
                val into = (st.items[targetFolderId].orEmpty() + moved).sortedBy { it.name.lowercase() }
                st.copy(items = st.items + (known.parentId to from) + (targetFolderId to into))
            }
        }
    }

    fun moveInventoryFolder(
        folderId: Uuid,
        targetParentId: Uuid,
    ) {
        with(ctx) {
            requireConnected()
            inventoryRepository().moveFolder(folderId, targetParentId)
            val known = _inventory.value.folders[folderId] ?: return
            replaceLocalFolder(known.copy(parentId = targetParentId))
        }
    }

    suspend fun createInventoryLink(
        destFolderId: Uuid,
        targetId: Uuid,
        isFolderTarget: Boolean,
        targetInvType: Int = -1,
        name: String,
        description: String = "",
    ): Uuid? {
        return with(ctx) {
            requireConnected()
            val type = if (isFolderTarget) 25 else 24
            val invType = if (isFolderTarget) 8 else targetInvType
            val id =
                try {
                    inventoryRepository().createLink(destFolderId, targetId, type, invType, name, description)
                } catch (e: AisHttpException) {
                    refetchIfKnown(destFolderId)
                    throw e
                }
            if (id != null) {
                val link = InventoryItem(id, destFolderId, name, type, invType, description, targetId)
                _inventory.update { st ->
                    st.copy(
                        items =
                            st.items +
                                (
                                    destFolderId to
                                        (st.items[destFolderId].orEmpty() + link).sortedBy { it.name.lowercase() }
                                ),
                    )
                }
            }
            return id
        }
    }

    suspend fun copyInventoryItem(
        itemId: Uuid,
        targetFolderId: Uuid,
        newName: String = "",
    ) {
        with(ctx) {
            requireConnected()
            inventoryRepository().copyItem(itemId, targetFolderId, newName)
            if (_inventory.value.loaded.contains(targetFolderId)) fetchInventoryFolder(targetFolderId)
        }
    }

    fun createInventoryItem(
        folderId: Uuid,
        name: String,
        description: String,
        assetType: Int,
        invType: Int,
        nextOwnerMask: Int = 0x7FFFFFFF,
        wearableType: Int = 0,
    ): Uuid {
        return with(ctx) {
            requireConnected()
            return inventoryRepository().createItem(
                folderId,
                name,
                description,
                assetType,
                invType,
                nextOwnerMask,
                wearableType,
            )
        }
    }

    internal fun profilePropertiesOf(p: Incoming.AvatarProperties): AvatarProfile =
        with(ctx) {
            AvatarProfile(
                p.avatarId,
                p.aboutText,
                p.bornOn,
                p.partnerId.takeIf { it != Uuid.ZERO },
                p.profileUrl,
                p.flags,
                p.imageId,
                p.flImageId,
                p.flAboutText,
                p.captionIndex,
                p.captionText,
            )
        }

    private companion object {
        const val TRASH_FOLDER_TYPE = 14
        const val LOST_AND_FOUND_FOLDER_TYPE = 16
    }
}

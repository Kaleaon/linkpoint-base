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
import app.linkpoint.core.filter.MessageHaystack
import app.linkpoint.core.filter.MessageSourceType
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.im.parseAgentOfferBucket
import app.linkpoint.core.im.parseGotoUrlBucket
import app.linkpoint.core.im.parseGroupInviteBucket
import app.linkpoint.core.im.parseTaskOfferBucket
import app.linkpoint.core.im.validateLoadUrl
import app.linkpoint.core.inventory.TaskInventoryParser
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.Friend
import app.linkpoint.core.model.FriendRights
import app.linkpoint.core.model.MediaPlayback
import app.linkpoint.core.model.MediaState
import app.linkpoint.core.model.ObjectPayPriceInfo
import app.linkpoint.core.model.ParcelInfo
import app.linkpoint.core.model.ParcelMedia
import app.linkpoint.core.model.PendingOffer
import app.linkpoint.core.model.RegionInfo
import app.linkpoint.core.model.TerrainInfo
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Received
import app.linkpoint.core.net.SimEvent
import app.linkpoint.core.scene.ObjectDecoder
import app.linkpoint.core.scene.SimObject
import app.linkpoint.core.scene.Vec3
import app.linkpoint.core.terrain.TerrainDecoder
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class SessionDispatchDelegate(
    private val ctx: SessionContext,
) {
    internal suspend fun onEvent(e: SimEvent) {
        with(ctx) {
            when (e.message) {
                "DirLandReply" -> {
                    val queryBlock =
                        (e.body["QueryData"] as? List<*>)?.firstOrNull() as? Map<*, *>
                            ?: (e.body["QueryData"] as? Map<*, *>)
                    val queryId =
                        when (val raw = queryBlock?.get("QueryID")) {
                            is Uuid -> raw
                            is String -> Uuid.parse(raw)
                            else -> null
                        } ?: return
                    val replyRows =
                        (e.body["QueryReplies"] as? List<*>).orEmpty().mapNotNull { entry ->
                            val row = entry as? Map<*, *> ?: return@mapNotNull null
                            val parcelId =
                                when (val raw = row["ParcelID"]) {
                                    is Uuid -> raw
                                    is String -> Uuid.parse(raw)
                                    else -> null
                                } ?: return@mapNotNull null
                            val name = row["Name"]?.toString() ?: ""
                            val auction = (row["Auction"] as? Boolean) ?: ((row["Auction"] as? Number)?.toInt() != 0)
                            val forSale = (row["ForSale"] as? Boolean) ?: ((row["ForSale"] as? Number)?.toInt() != 0)
                            val salePrice = (row["SalePrice"] as? Number)?.toInt() ?: 0
                            val actualArea = (row["ActualArea"] as? Number)?.toInt() ?: 0
                            app.linkpoint.core.directory.LandHit(
                                parcelId = parcelId,
                                name = name,
                                auction = auction,
                                forSale = forSale,
                                salePrice = salePrice,
                                actualArea = actualArea,
                            )
                        }
                    landWaits.remove(queryId)?.complete(replyRows)
                }
                "TeleportFinish" -> {
                    val info =
                        (e.body["Info"] as? List<*>)?.firstOrNull() as? Map<*, *> ?: (e.body["Info"] as? Map<*, *>)
                            ?: return
                    val ip =
                        when (val raw = info["SimIP"]) {
                            is ByteArray -> raw.joinToString(".") { (it.toInt() and 0xFF).toString() }
                            is String -> raw
                            else -> return
                        }
                    val port = (info["SimPort"] as? Number)?.toInt() ?: return
                    val seed = info["SeedCapability"]?.toString() ?: ""
                    val code = (info["CircuitCode"] as? Number)?.toInt() ?: login!!.circuitCode
                    teleport.onTeleportFinish(ip, port, seed, code)
                }
                // Event bodies are LLSD values: since seam #4 their uuid entries are the
                // common Uuid, used directly.
                "AgentGroupDataUpdate" -> {
                    // The dataserver sends the whole membership set every time:
                    // replace unconditionally, so leaving the last group empties
                    // the list (the old non-empty guard stranded it).
                    _groups.value =
                        app.linkpoint.core.groups
                            .groupInfosFromEvent(e.body)
                }
                "ChatterBoxSessionStartReply" -> {
                    groupStore.applySessionStartReply(e.body)
                }
                "ChatterBoxSessionEventReply" -> {
                    // A failed session event means the simulator dropped the
                    // session; LibreMetaverse re-joins. Only for sessions we
                    // still track as group chats.
                    val failed = groupStore.applySessionEventReply(e.body)
                    if (failed != null && failed in groupStore.chats.value && _groups.value.any { it.id == failed }) {
                        circuit?.send(group.groupChatIm(failed, "", ImDialog.SESSION_GROUP_START, ByteArray(0)))
                        groupStore.markChatJoined(failed, false)
                    }
                }
                "ChatterBoxInvitation" -> {
                    app.linkpoint.core.groups.parseInvitation(e.body)?.let { invite ->
                        if (
                            !muteStore.isMutedAny(invite.fromId, invite.fromName) &&
                            !muteStore.isMutedAny(invite.sessionId, null)
                        ) {
                            groupStore.applyInvitation(invite)
                            system(t(StringKeys.CHAT_SESSION_INVITED, mapOf("name" to invite.fromName)))
                        }
                    }
                }
                "ForceCloseChatterBoxSession" -> {
                    val sessionId = e.body["session_id"] as? Uuid
                    if (sessionId != null) {
                        groupStore.forgetSession(sessionId)
                        conversationStore.clearTyping(sessionId)
                        val reason = e.body["reason"]?.toString().orEmpty()
                        system(
                            if (reason.isBlank()) {
                                t(StringKeys.CHAT_SESSION_CLOSED)
                            } else {
                                t(
                                    StringKeys.CHAT_SESSION_CLOSED_REASON,
                                    mapOf(
                                        "reason" to reason,
                                    ),
                                )
                            },
                        )
                    }
                }
                "ParcelProperties" -> {
                    val d =
                        e.body["ParcelData"]
                            .asLlsdList()
                            ?.firstOrNull()
                            .asLlsdMap() ?: return

                    fun int(k: String) = (d[k] as? Number)?.toInt()

                    fun bool(k: String) =
                        when (val v = d[k]) {
                            is Boolean -> v
                            is Number -> v.toInt() != 0
                            else -> false
                        }
                    _parcel.value =
                        ParcelInfo(
                            int("LocalID") ?: -1,
                            d["Name"]?.toString() ?: "",
                            d["Desc"]?.toString() ?: "",
                            int("Area") ?: 0,
                            (d["OwnerID"] as? Uuid)?.takeIf {
                                it.mostSignificantBits != 0L ||
                                    it.leastSignificantBits != 0L
                            },
                            int("MaxPrims"),
                            int("TotalPrims"),
                            d["MusicURL"]?.toString()?.let(::validateLoadUrl).orEmpty(),
                            d["MediaURL"]?.toString()?.let(::validateLoadUrl).orEmpty(),
                            media =
                                parcelMediaOf(
                                    d,
                                    e.body["MediaData"]
                                        .asLlsdList()
                                        ?.firstOrNull()
                                        .asLlsdMap(),
                                ),
                            parcelFlags = int("ParcelFlags"),
                            groupId =
                                (d["GroupID"] as? Uuid)?.takeIf {
                                    it.mostSignificantBits != 0L ||
                                        it.leastSignificantBits != 0L
                                },
                            isGroupOwned = bool("IsGroupOwned"),
                            salePrice = (int("SalePrice") ?: 0).coerceAtLeast(0),
                            authBuyerId =
                                (d["AuthBuyerID"] as? Uuid)?.takeIf {
                                    it.mostSignificantBits != 0L ||
                                        it.leastSignificantBits != 0L
                                },
                            passPrice = (int("PassPrice") ?: 0).coerceAtLeast(0),
                            passHours = ((d["PassHours"] as? Number)?.toFloat() ?: 0f).coerceAtLeast(0f),
                        ).also { info ->
                            val old = _parcelMedia.value
                            _parcelMedia.value = info.media
                            if (info.media == null || old?.url != info.media.url) _mediaPlayback.value = MediaPlayback()
                        }
                }
                "EnableSimulator" -> {
                    for (info in e.body["SimulatorInfo"].asLlsdList().orEmpty()) {
                        val m = info.asLlsdMap() ?: continue
                        val ip =
                            (m["IP"] as? ByteArray)?.takeIf { it.size == 4 }?.joinToString(
                                ".",
                            ) { (it.toInt() and 0xFF).toString() }
                                ?: continue
                        val port = (m["Port"] as? Number)?.toInt() ?: continue
                        val code = (m["CircuitCode"] as? Number)?.toInt() ?: login!!.circuitCode
                        if (_state.value != ConnectionState.DISCONNECTED) connection.enableChild(ip, port, code)
                    }
                }
                "CrossedRegion" -> {
                    val rd =
                        (e.body["RegionData"] as? List<*>)?.firstOrNull() as? Map<*, *>
                            ?: (e.body["RegionData"] as? Map<*, *>)
                            ?: return
                    val ip =
                        when (val raw = rd["SimIP"]) {
                            is ByteArray -> raw.joinToString(".") { (it.toInt() and 0xFF).toString() }
                            is String -> raw
                            else -> return
                        }
                    val port = (rd["SimPort"] as? Number)?.toInt() ?: return
                    val posList = rd["Position"] as? List<*>
                    val pos =
                        if (posList != null && posList.size >= 3) {
                            floatArrayOf(
                                (posList[0] as? Number)?.toFloat() ?: 128f,
                                (posList[1] as? Number)?.toFloat() ?: 128f,
                                (posList[2] as? Number)?.toFloat() ?: 30f,
                            )
                        } else {
                            null
                        }
                    try {
                        connection.enterSimulator(
                            ip,
                            port,
                            rd["SeedCapability"]?.toString() ?: "",
                            initialPosition = pos,
                        )
                    } catch (
                        ex: Exception,
                    ) {
                        _notices.tryEmit(
                            ViewerNotice.Error(
                                t(
                                    StringKeys.SESSION_TELEPORT_REGION_CROSS_FAILED,
                                    mapOf(
                                        "reason" to (ex.message ?: ""),
                                    ),
                                ),
                            ),
                        )
                    }
                }
            }
        }
    }

    internal fun parcelMediaOf(
        d: Map<*, *>,
        extra: Map<*, *>?,
    ): ParcelMedia? {
        return with(ctx) {
            fun str(k: String) = (extra?.get(k) ?: d[k])?.toString().orEmpty()

            fun int(k: String) = ((extra?.get(k) ?: d[k]) as? Number)?.toInt() ?: 0

            fun bool(k: String) =
                when (
                    val v =
                        extra?.get(k) ?: d[k]
                ) {
                    is Boolean -> v
                    is Number -> v.toInt() != 0
                    else -> false
                }
            val url = d["MediaURL"]?.toString()?.let(::validateLoadUrl).orEmpty()
            val id = (d["MediaID"] as? Uuid)?.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L }
            if (url.isBlank() && id == null) return null
            return ParcelMedia(
                url,
                id,
                bool("MediaAutoScale"),
                mediaType(str("MediaType")),
                str("MediaDesc"),
                int("MediaWidth"),
                int("MediaHeight"),
                bool("MediaLoop"),
            )
        }
    }

    internal fun mediaType(raw: String) =
        with(ctx) {
            raw.takeUnless { it.equals("none/none", ignoreCase = true) }.orEmpty()
        }

    internal fun applyMediaCommand(c: Incoming.ParcelMediaCommand) {
        with(ctx) {
            _mediaPlayback.update { cur ->
                when (c.command) {
                    0L -> MediaPlayback(MediaState.STOPPED, 0f, cur.loop) // STOP
                    1L -> cur.copy(state = MediaState.PAUSED) // PAUSE
                    2L -> cur.copy(state = MediaState.PLAYING) // PLAY
                    3L -> MediaPlayback(MediaState.PLAYING, cur.timeSeconds, true) // LOOP
                    6L -> cur.copy(timeSeconds = c.time.coerceAtLeast(0f)) // TIME: seek
                    8L -> MediaPlayback() // UNLOAD
                    13L -> cur.copy(loop = c.time != 0f) // LOOP_SET
                    else -> cur // texture/url/agent/align/type/size/desc arrive as a ParcelMediaUpdate
                }
            }
            if (c.command == 8L) _parcelMedia.value = null
        }
    }

    internal fun onMessage(rx: Received) {
        with(ctx) {
            _raw.tryEmit(rx)
            if (rx.id in ObjectDecoder.MESSAGE_IDS) {
                // Objects announced by id only (we keep no cache) must be requested in full.
                val result = scene.applyAndReport(rx)
                for (chunk in result.need.chunked(
                    255,
                )) {
                    circuit?.send(Messages.requestMultipleObjects(agentId, sessionId, chunk))
                }
                // Attachment bookkeeping (U-30): a full object parented to an avatar is a worn
                // attachment (its State byte is the point); a killed one stops being worn.
                // Animesh detection (U-58): the linkset root's 0x70 flag is re-evaluated on
                // every Full object (root or child, whichever arrives last fixes the record).
                // An animesh part is NOT also an attachment (the viewer skips the attachment
                // path for animeshes), so it is kept out of the attachment store.
                var animeshChanged = false
                var attachmentUpdates: MutableList<Pair<SimObject, Uuid>>? = null
                for (obj in result.full) {
                    if (animesh.noteObject(obj, scene)) animeshChanged = true
                    if (animesh.isAnimeshPart(obj, scene)) continue
                    val parentAgent =
                        if (obj.parentId !=
                            0L
                        ) {
                            scene.get(obj.parentId)?.takeIf { it.isAvatar }?.fullId
                        } else {
                            null
                        }
                    if (parentAgent != null) {
                        val list =
                            attachmentUpdates ?: ArrayList<Pair<SimObject, Uuid>>().also {
                                attachmentUpdates = it
                            }
                        list.add(obj to parentAgent)
                    }
                }
                for (localId in result.killed) {
                    if (animesh.removeObject(localId)) {
                        animeshChanged =
                            true
                    }
                }
                if (attachmentUpdates != null || result.killed.isNotEmpty()) {
                    attachments.applyPacketBatch(
                        updates = attachmentUpdates ?: emptyList(),
                        killedLocalIds = result.killed,
                    )
                }
                // U-57: an avatar or attachment-tree object arriving in full
                // changes the ARC inputs (appearance, attachments, scale,
                // sculpt, faces) — schedule a debounced complexity refresh.
                // U-58: an animesh root/child arriving, or a record flipping,
                // changes the control-avatar costs too. Ordinary world linkset
                // child prims are ignored.
                if (animeshChanged ||
                    result.full.any {
                        it.isAvatar ||
                            (it.parentId != 0L && scene.root(it)?.isAvatar == true) ||
                            animesh.isAnimeshPart(it, scene)
                    }
                ) {
                    economyRender.scheduleComplexityRecompute()
                }
                return
            }
            when (val m = Messages.parse(rx.id, rx.body)) {
                is Incoming.ChatFromSimulator ->
                    if (m.message.isNotBlank() && !chatMuted(m)) {
                        // Omnifilter (U-65): the replace-or-drop hook runs
                        // before delivery — a dropped line never reaches chat
                        // history, _chat, or macro callbacks (D65.3).
                        val kind = if (m.sourceType == 2) ChatKind.OBJECT_IM else ChatKind.LOCAL
                        val owner = if (m.sourceType == 2) m.ownerId else m.sourceId
                        val entry =
                            ChatEntry(
                                nextId(),
                                kind,
                                m.sourceId,
                                m.fromName,
                                m.message,
                                m.chatType,
                                null,
                                false,
                                clock(),
                                ownerId = m.ownerId.takeIf { it != Uuid.ZERO },
                            )
                        val type =
                            if (m.sourceType ==
                                2
                            ) {
                                MessageSourceType.OBJECT_CHAT
                            } else {
                                MessageSourceType.LOCAL_CHAT
                            }
                        automation
                            .filterInboundChat(
                                entry,
                                MessageHaystack(m.fromName, m.message, _region.value?.name, owner, type),
                            )?.let {
                                addChat(it)
                            }
                    }
                is Incoming.GenericStreaming -> onGenericStreaming(m)
                is Incoming.InstantMessage -> onInstantMessage(m)
                is Incoming.ScriptDialog -> onScriptDialog(m)
                is Incoming.ScriptQuestion -> onScriptQuestion(m)
                is Incoming.LoadUrl -> onLoadUrl(m)
                is Incoming.PayPriceReply -> {
                    val info = ObjectPayPriceInfo(m.objectId, m.defaultPayPrice, m.buttons)
                    objectPayPrices[m.objectId] = info
                    payPriceWaits.remove(m.objectId)?.complete(info)
                }
                is Incoming.RegionHandshake -> {
                    circuit?.send(Messages.regionHandshakeReply(agentId, sessionId))
                    circuit?.send(
                        Messages.agentThrottle(agentId, sessionId, login!!.circuitCode, automation.throttleList()),
                    )
                    _region.update {
                        val t =
                            if (m.terrainStartHeights != null &&
                                m.terrainHeightRanges != null &&
                                m.terrainDetail.size == 4
                            ) {
                                TerrainInfo(m.terrainDetail, m.terrainStartHeights, m.terrainHeightRanges)
                            } else {
                                null
                            }
                        RegionInfo(
                            m.regionName,
                            m.simAccess,
                            it?.handle ?: 0,
                            it?.position,
                            m.waterHeight,
                            t,
                            m.simOwner,
                            m.isEstateManager,
                        )
                    }
                }
                is Incoming.AgentMovementComplete -> {
                    val oldHandle = _region.value?.handle ?: 0L
                    _region.update {
                        RegionInfo(
                            it?.name,
                            it?.access,
                            m.regionHandle,
                            m.position,
                            it?.waterHeight,
                            it?.terrain,
                            it?.simOwner,
                            it?.isEstateManager ?: false,
                        )
                    }
                    // U-66 (D66.1): a region crossing ends Director playback.
                    // The initial login (old handle 0) also lands here, when
                    // nothing plays — the call is a no-op then.
                    if (m.regionHandle != 0L && m.regionHandle != oldHandle) directorPoser.endDirectorPlayback()
                    movementDone?.complete(Unit)
                    connection.sendAgentUpdate()
                    teleport.completeTeleportSession(_region.value?.name)
                }
                is Incoming.OnlineStatus ->
                    _friends.update { list ->
                        list.map { f -> if (f.id in m.ids) f.copy(online = m.online) else f }
                    }
                is Incoming.FriendshipTerminated -> {
                    val ex = _friends.value.firstOrNull { it.id == m.otherId }
                    _friends.update { list -> list.filterNot { it.id == m.otherId } }
                    if (ex != null) {
                        system(
                            t(
                                StringKeys.FRIENDS_REMOVED_YOU,
                                mapOf(
                                    "name" to (ex.name ?: t(StringKeys.FRIENDS_UNKNOWN_FRIEND)),
                                ),
                            ),
                        )
                    }
                }
                is Incoming.FriendRightsChanged -> applyFriendRights(m)
                is Incoming.UuidNames -> {
                    for ((id, first, last) in m.names) {
                        nameStore.put(
                            app.linkpoint.core.names
                                .AgentName(id, first, last),
                        )
                    }
                    social.refreshFriendNames()
                    coarse?.let { social.applyCoarse(it) }
                }
                is Incoming.PeopleSearchResults -> {
                    for (h in m.hits) {
                        nameStore.put(
                            app.linkpoint.core.names
                                .AgentName(h.id, h.firstName, h.lastName),
                        )
                    }
                    social.refreshFriendNames()
                    peopleWaits.remove(m.queryId)?.complete(m.hits)
                }
                is Incoming.PlacesSearchResults -> {
                    // Query correlation is the wait map: a reply whose
                    // query id has no wait outstanding is stale (the
                    // search timed out, or a later page superseded it)
                    // and drops here, exactly as the viewer drops a
                    // reply whose query id names no live search.
                    placesWaits.remove(m.queryId)?.complete(m.hits to m.status)
                }
                is Incoming.EventsSearchResults -> {
                    eventsWaits.remove(m.queryId)?.complete(m.hits to m.status)
                }
                is Incoming.GroupsSearchResults -> {
                    groupsWaits.remove(m.queryId)?.complete(m.hits)
                }
                is Incoming.ClassifiedsSearchResults -> {
                    directoryClassifiedsWaits.remove(m.queryId)?.complete(m.hits to m.status)
                }
                is Incoming.LandSearchResults -> {
                    landWaits.remove(m.queryId)?.complete(m.hits)
                }
                is Incoming.ParcelInfoReply -> {
                    parcelInfoWaits.remove(m.info.parcelId)?.complete(m.info)
                }
                is Incoming.EventInfoReply -> {
                    eventInfoWaits.remove(m.info.eventId)?.complete(m.info)
                }
                is Incoming.ObjectPropertiesFamily -> {
                    // The reply lands in the store whether or not a
                    // request is still outstanding for it — a late answer
                    // after a timeout is still an answer — and completes
                    // the wait of the call that asked, if any.
                    val props = m.properties
                    propertiesStore.put(props)
                    _objectProperties.value = _objectProperties.value + (props.fullId to props)
                    propertiesWaits.remove(props.fullId)?.complete(props)
                }
                is Incoming.ReplyTaskInventory -> {
                    if (m.filename.isEmpty()) {
                        _taskInventories.value = _taskInventories.value + (m.taskId to emptyList())
                    } else {
                        xfer.download(m.filename) { bytes ->
                            if (bytes != null) {
                                val parsed = TaskInventoryParser.parse(bytes)
                                _taskInventories.value = _taskInventories.value + (m.taskId to parsed)
                            }
                        }
                    }
                }
                is Incoming.UpdateCreateInventoryItem -> {
                    if (m.simApproved && m.items.isNotEmpty()) {
                        inventoryDelegate.mergeLiveInventoryUpdate(emptyList(), m.items)
                        createItemWaiters.remove(m.transactionId)?.complete(m.items.first())
                    }
                }
                is Incoming.BulkUpdateInventory -> {
                    inventoryDelegate.mergeLiveInventoryUpdate(m.folders, m.items)
                    if (m.items.isNotEmpty()) {
                        createItemWaiters.remove(m.transactionId)?.complete(m.items.first())
                    }
                }
                is Incoming.CoarseLocations -> {
                    coarse = m
                    social.applyCoarse(m)
                }
                is Incoming.MoneyBalance -> {
                    if (m.success) _balance.value = m.balance
                    // A reply carrying a real transaction (not a pure
                    // balance update) is the confirmation of a payment —
                    // ours or one made to us; surface it as it arrived,
                    // and record it in the history ledger (U-21) with the
                    // balance this reply leaves us at (the new balance on
                    // success, the unchanged one on a refusal).
                    m.transaction?.let {
                        if (!it.isPureBalanceUpdate) {
                            _moneyTransactions.tryEmit(it)
                            transactionHistory.record(it, agentId, _balance.value, clock())
                        }
                    }
                }
                is Incoming.TeleportStart -> teleport.onTeleportStart()
                is Incoming.TeleportProgress -> teleport.onTeleportProgress(m.message)
                is Incoming.TeleportFailed -> teleport.onTeleportFailed(m.reason)
                is Incoming.TeleportLocal -> teleport.onTeleportLocal(m.position)
                is Incoming.CrossedRegion -> {
                    scope.launch {
                        try {
                            connection.enterSimulator(m.ip, m.port, m.seedCap, initialPosition = m.position)
                        } catch (
                            ex: Exception,
                        ) {
                            _notices.tryEmit(
                                ViewerNotice.Error(
                                    t(
                                        StringKeys.SESSION_TELEPORT_REGION_CROSS_FAILED,
                                        mapOf(
                                            "reason" to (ex.message ?: ""),
                                        ),
                                    ),
                                ),
                            )
                        }
                    }
                }
                is Incoming.MapBlocks -> teleport.onMapBlocks(m.blocks)
                is Incoming.EstateCovenantReply -> economyRender.onEstateCovenantReply(m)
                is Incoming.KickUser -> {
                    _notices.tryEmit(
                        ViewerNotice.Disconnected(m.reason.ifBlank { t(StringKeys.SESSION_DISCONNECTED_BY_SIMULATOR) }),
                    )
                    scope.launch { connection.teardown() }
                }
                Incoming.LogoutReply -> logoutDone?.complete(Unit)
                is Incoming.TerrainLayer ->
                    try {
                        TerrainDecoder.decode(m.data).patches.forEach(heightmap::put)
                    } catch (_: IllegalArgumentException) {
                        // a damaged layer packet: keep what we have
                    }
                is Incoming.AvatarProperties -> {
                    profileStore.putProperties(inventoryDelegate.profilePropertiesOf(m))
                    profileWaits.remove(m.avatarId)?.complete(m)
                }
                is Incoming.AvatarInterests -> {
                    profileStore.putInterests(
                        m.avatarId,
                        app.linkpoint.core.profile.AvatarInterests(
                            m.wantToMask,
                            m.wantToText,
                            m.skillsMask,
                            m.skillsText,
                            m.languagesText,
                        ),
                    )
                    interestsWaits.remove(m.avatarId)?.complete(m)
                }
                is Incoming.AvatarGroups -> {
                    profileStore.putGroups(
                        m.avatarId,
                        m.groups.map {
                            app.linkpoint.core.profile.AvatarGroupMembership(
                                it.groupId,
                                it.groupName,
                                it.groupTitle,
                                it.groupPowers,
                                it.acceptNotices,
                                it.groupInsigniaId,
                            )
                        },
                    )
                    profileGroupsWaits.remove(m.avatarId)?.complete(m)
                }
                is Incoming.AvatarPicks -> {
                    profileStore.putPicks(
                        m.targetId,
                        m.picks.map {
                            app.linkpoint.core.profile
                                .ProfilePick(it.pickId, it.pickName)
                        },
                    )
                    picksWaits.remove(m.targetId)?.complete(m)
                }
                is Incoming.PickInfo -> pickInfoWaits.remove(m.pickId)?.complete(m)
                is Incoming.AvatarClassifieds -> {
                    profileStore.putClassifieds(
                        m.targetId,
                        m.classifieds.map {
                            app.linkpoint.core.profile
                                .ClassifiedSummary(it.classifiedId, it.name)
                        },
                    )
                    classifiedsWaits.remove(m.targetId)?.complete(m)
                }
                is Incoming.ClassifiedInfo -> classifiedInfoWaits.remove(m.classifiedId)?.complete(m)
                is Incoming.AvatarNotes -> {
                    profileStore.putNotes(m.targetId, m.notes)
                    notesWaits.remove(m.targetId)?.complete(m)
                }
                is Incoming.SoundTrigger ->
                    if (!soundMuted(
                            m.objectId,
                            m.ownerId,
                        )
                    ) {
                        _soundEvents.tryEmit(
                            app.linkpoint.core.audio.SoundEvent.Trigger(
                                m.soundId,
                                m.objectId,
                                m.ownerId,
                                app.linkpoint.core.scene
                                    .Vec3(m.position[0], m.position[1], m.position[2]),
                                m.gain.coerceIn(0f, 1f),
                            ),
                        )
                    }
                is Incoming.AttachedSound ->
                    if (!soundMuted(
                            m.objectId,
                            m.ownerId,
                        )
                    ) {
                        _soundEvents.tryEmit(
                            app.linkpoint.core.audio.SoundEvent.Attached(
                                m.soundId,
                                m.objectId,
                                m.gain.coerceIn(0f, 1f),
                                m.flags,
                            ),
                        )
                    }
                is Incoming.AttachedSoundGainChange ->
                    if (!muteStore.isMuted(
                            m.objectId,
                            null,
                            app.linkpoint.core.mute.MuteFlags.OBJECT_SOUNDS,
                        )
                    ) {
                        _soundEvents.tryEmit(
                            app.linkpoint.core.audio.SoundEvent
                                .GainChange(m.objectId, m.gain.coerceIn(0f, 1f)),
                        )
                    }
                is Incoming.PreloadSound ->
                    _soundEvents
                        .tryEmit(
                            app.linkpoint.core.audio.SoundEvent.Preload(
                                m.entries
                                    .filterNot {
                                        soundMuted(it.first, it.second)
                                    }.map { it.third }
                                    .distinct(),
                            ),
                        )
                is Incoming.ParcelMediaUpdate -> {
                    val url = validateLoadUrl(m.url).orEmpty()
                    val id = m.mediaId.takeIf { it.mostSignificantBits != 0L || it.leastSignificantBits != 0L }
                    _parcelMedia.value =
                        if (url.isBlank() &&
                            id == null
                        ) {
                            null
                        } else {
                            ParcelMedia(
                                url,
                                id,
                                m.autoScale,
                                mediaType(m.type),
                                m.description,
                                m.width,
                                m.height,
                                m.loop,
                            )
                        }
                }
                is Incoming.ParcelMediaCommand -> applyMediaCommand(m)
                is Incoming.AvatarAppearance -> {
                    appearances.apply(m)
                    attachments.applyAppearance(m.agentId, m.attachments)
                    // U-57: a new appearance changes the body-parts cost and
                    // the worn-attachment list — schedule a debounced recompute.
                    economyRender.scheduleComplexityRecompute()
                }
                is Incoming.AgentWearablesUpdate -> ownAppearance.applyWearablesUpdate(m)
                is Incoming.AvatarAnimation -> {
                    appearances.apply(m)
                    if (m.agentId == agentId) {
                        areaSearch.applyOwnAnimations(m)
                    } else {
                        animationPlayer.setAnimations(
                            m.agentId,
                            m.animations.map {
                                app.linkpoint.core.scene.AnimationPlayer
                                    .Request(it.animId, it.sequenceId)
                            },
                        )
                    }
                }
                is Incoming.ObjectAnimation -> {
                    // Animesh pose feed (U-58): the same subject-generic player as
                    // avatars, keyed by the object's full id. Detection is the 0x70
                    // flag, never this message — an animation for an unknown object
                    // still feeds the player; the pose is only meaningful once the
                    // rig resolves.
                    animationPlayer.setAnimations(
                        m.objectId,
                        m.animations.map {
                            app.linkpoint.core.scene.AnimationPlayer
                                .Request(it.animId, it.sequenceId)
                        },
                    )
                }
                is Incoming.GroupNoticesList -> groupStore.applyNoticesList(m.groupId, m.entries)
                is Incoming.GroupProfileReply -> {
                    groupStore.applyProfile(m.profile)
                    groupProfileWaits.remove(m.profile.id)?.complete(m.profile)
                }
                is Incoming.GroupCreated ->
                    system(
                        if (m.success) {
                            (m.message.ifBlank { t(StringKeys.GROUPS_CREATED) })
                        } else if (m.message.isNotBlank()) {
                            t(StringKeys.GROUPS_CREATE_FAILED_REASON, mapOf("reason" to m.message))
                        } else {
                            t(StringKeys.GROUPS_CREATE_FAILED)
                        },
                    )
                is Incoming.GroupJoined -> {
                    joinGroupWaits.remove(m.groupId)?.complete(m.success)
                    if (m.success) {
                        system(t(StringKeys.GROUPS_JOINED))
                    } else {
                        system(t(StringKeys.GROUPS_JOIN_REFUSED))
                    }
                }
                is Incoming.GroupMemberEjected ->
                    system(
                        t(if (m.success) StringKeys.GROUPS_MEMBER_EJECTED else StringKeys.GROUPS_EJECT_REFUSED),
                    )
                is Incoming.GroupLeft ->
                    if (m.success) {
                        _groups.update { list -> list.filterNot { it.id == m.groupId } }
                        groupStore.forgetSession(m.groupId)
                        system(t(StringKeys.GROUPS_LEFT))
                    } else {
                        system(t(StringKeys.GROUPS_LEAVE_REFUSED))
                    }
                is Incoming.GroupInviteResponse -> system(t(StringKeys.GROUPS_INVITE_SENT))
                is Incoming.GroupMembersData -> groupStore.applyMembers(m.groupId, m.members)
                is Incoming.GroupRolesData -> groupStore.applyRoles(m.groupId, m.roles)
                is Incoming.GroupTitlesData -> groupStore.applyTitleChoices(m.groupId, m.titles)
                is Incoming.GroupTitlesUpdate -> groupStore.applyTitlesUpdate(m.entries, selfId)
                is Incoming.AgentGroupsData ->
                    if (m.agentId == selfId) {
                        // The UDP form of the membership feed (Low 389): a full
                        // replacement like the caps event, but it carries no
                        // ListInProfile — keep the value the caps feed gave us.
                        val previous = _groups.value.associateBy { it.id }
                        _groups.value =
                            m.groups
                                .map { g ->
                                    if (g.listInProfile ==
                                        null
                                    ) {
                                        g.copy(listInProfile = previous[g.id]?.listInProfile)
                                    } else {
                                        g
                                    }
                                }.sortedBy { it.name.lowercase() }
                    }
                is Incoming.MuteListUpdate ->
                    if (m.agentId == selfId) {
                        // The list itself is a file: pull it down over Xfer, then
                        // replace the store with what the grid actually holds.
                        xfer.download(m.filename) { bytes ->
                            if (bytes != null) {
                                resetMuteListRetryState()
                                muteStore.replaceAll(
                                    app.linkpoint.core.mute
                                        .parseMuteListFile(bytes),
                                )
                                social.purgeMutedOffers()
                            } else {
                                onMuteListXferFailed()
                            }
                        }
                    }
                is Incoming.UseCachedMuteList ->
                    if (m.agentId == selfId) {
                        resetMuteListRetryState()
                        muteStore.markLoaded()
                    }
                is Incoming.GenericMessage ->
                    if (m.method == "emptymutelist") {
                        // OpenSim's answer to a list request when the list is
                        // empty: a real answer, not missing data.
                        resetMuteListRetryState()
                        muteStore.replaceAll(emptyList())
                    }
                is Incoming.XferPacket -> xfer.onPacket(m)
                is Incoming.XferAborted -> xfer.onAbort(m.id)
                is Incoming.Unhandled -> Unit
            }
        }
    }

    internal fun chatMuted(m: Incoming.ChatFromSimulator): Boolean =
        with(ctx) {
            when (m.sourceType) {
                1 -> muteStore.isMuted(m.sourceId, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
                2 ->
                    muteStore.isMuted(m.sourceId, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT) ||
                        muteStore.isMuted(m.ownerId, null, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
                else -> false
            }
        }

    internal fun soundMuted(
        objectId: Uuid,
        ownerId: Uuid,
    ): Boolean =
        with(ctx) {
            muteStore.isMuted(objectId, null, app.linkpoint.core.mute.MuteFlags.OBJECT_SOUNDS) ||
                muteStore.isMuted(ownerId, null, app.linkpoint.core.mute.MuteFlags.OBJECT_SOUNDS)
        }

    internal fun imTimestampMs(m: Incoming.InstantMessage): Long =
        with(ctx) {
            if (m.offline != 0 && m.timestamp > 0) m.timestamp * 1000 else clock()
        }

    internal fun onInstantMessage(m: Incoming.InstantMessage) {
        with(ctx) {
            val from = m.fromAgentId
            val text = m.message
            // Cross-device history activity (U-54): a 1:1 message with a
            // persisted dialog from someone else — muted senders excluded,
            // as in the viewer — queues that conversation for a quiet
            // refresh (the live capture itself is recorded in the
            // dialog-0 arm below, where the chat line is added).
            if (!m.fromGroup &&
                from != selfId &&
                m.dialog in app.linkpoint.core.im.PERSISTED_DIRECT_DIALOGS &&
                !muteStore.isMuted(from, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
            ) {
                social.noteChatHistoryActivity(from)
            }
            when (m.dialog) {
                // A plain message flagged FromGroup is group traffic (the
                // simulator redistributes group chat this way too); an unflagged
                // one is a one-to-one IM.
                0 ->
                    if (m.fromGroup) {
                        if (!imMuted(m)) {
                            groupStore.noteSession(
                                m.sessionId,
                                _groups.value.firstOrNull { it.id == m.sessionId }?.name,
                            )
                            val entry =
                                ChatEntry(
                                    nextId(),
                                    ChatKind.IM,
                                    from,
                                    m.fromName,
                                    text,
                                    1,
                                    m.sessionId,
                                    false,
                                    imTimestampMs(m),
                                    offline =
                                        m.offline != 0,
                                )
                            automation
                                .filterInboundChat(
                                    entry,
                                    MessageHaystack(
                                        m.fromName,
                                        text,
                                        _region.value?.name,
                                        from,
                                        MessageSourceType.GROUP_CHAT,
                                    ),
                                )?.let {
                                    addChat(it)
                                    noteConversationInbound(m)
                                }
                        }
                    } else {
                        val isMuted =
                            muteStore.isMuted(from, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
                        if (!isMuted) {
                            val entry =
                                ChatEntry(
                                    nextId(),
                                    ChatKind.IM,
                                    from,
                                    m.fromName,
                                    text,
                                    1,
                                    m.sessionId,
                                    false,
                                    imTimestampMs(m),
                                    offline =
                                        m.offline != 0,
                                )
                            automation
                                .filterInboundChat(
                                    entry,
                                    MessageHaystack(
                                        m.fromName,
                                        text,
                                        _region.value?.name,
                                        from,
                                        MessageSourceType.INSTANT_MESSAGE,
                                    ),
                                )?.let {
                                    addChat(it)
                                    noteConversationInbound(m)
                                    social.noteChatHistoryLiveInbound(m)
                                }
                        }
                        maybeSendPresenceAutoResponse(m, isMuted = isMuted)
                    }
                ImDialog.BUSY_AUTO_RESPONSE ->
                    if (!m.fromGroup &&
                        !muteStore.isMuted(from, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
                    ) {
                        val entry =
                            ChatEntry(
                                nextId(),
                                ChatKind.IM,
                                from,
                                m.fromName,
                                text,
                                1,
                                m.sessionId,
                                false,
                                imTimestampMs(m),
                                offline =
                                    m.offline != 0,
                            )
                        automation
                            .filterInboundChat(
                                entry,
                                MessageHaystack(
                                    m.fromName,
                                    text,
                                    _region.value?.name,
                                    from,
                                    MessageSourceType.INSTANT_MESSAGE,
                                ),
                            )?.let {
                                addChat(it)
                                noteConversationInbound(m)
                                social.noteChatHistoryLiveInbound(m)
                            }
                    }
                19 ->
                    if (!muteStore.isMuted(from, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)) {
                        val entry =
                            ChatEntry(
                                nextId(),
                                ChatKind.OBJECT_IM,
                                m.fromAgentId,
                                m.fromName,
                                text,
                                1,
                                null,
                                false,
                                imTimestampMs(m),
                                offline =
                                    m.offline != 0,
                            )
                        automation
                            .filterInboundChat(
                                entry,
                                MessageHaystack(
                                    m.fromName,
                                    text,
                                    _region.value?.name,
                                    null,
                                    MessageSourceType.OBJECT_IM,
                                ),
                            )?.let {
                                addChat(it)
                            }
                    }
                // Inventory offers (4 = from an agent, 9 = from a task/object):
                // a muted sender's offers are not surfaced at all — the
                // protocol has no offers flag; the entry's existence is the
                // block (see MuteFlags). A well-formed offer also becomes a
                // pending offer the shell can accept or decline (U-24). A
                // malformed agent-offer bucket (not the 17-byte shape) is
                // dropped whole: the official viewer and LibreMetaverse
                // both discard it without surfacing anything.
                4, 9 ->
                    if (!muteStore.isMutedAny(from, m.fromName)) {
                        val offer =
                            if (m.dialog == ImDialog.INVENTORY_OFFERED) {
                                parseAgentOfferBucket(m.binaryBucket)?.let { parsed ->
                                    PendingOffer.Inventory(
                                        m.sessionId,
                                        from,
                                        m.fromName,
                                        text,
                                        parsed.assetType,
                                        parsed.objectId,
                                        fromTask = false,
                                    )
                                }
                            } else {
                                PendingOffer.Inventory(
                                    m.sessionId,
                                    from,
                                    m.fromName,
                                    text,
                                    parseTaskOfferBucket(m.binaryBucket),
                                    null,
                                    fromTask = true,
                                )
                            }
                        if (offer != null) {
                            // Omnifilter (U-65): a matching rule answers the
                            // offer silently and it never surfaces.
                            val haystack =
                                MessageHaystack(
                                    m.fromName,
                                    text,
                                    MessageHaystack.parseOfferRegion(text),
                                    from,
                                    MessageSourceType.OFFER,
                                )
                            if (!automation.maybeAutoAnswerOffer(offer, haystack)) {
                                val header = t(StringKeys.INVENTORY_OFFER_RECEIVED, mapOf("name" to m.fromName))
                                system(if (text.isNotBlank()) "$header: $text" else header)
                                _offers.update { it + offer }
                            }
                        }
                    }
                // A group invitation (3): the bucket carries the fee and
                // the role; a malformed bucket is dropped, as the viewer
                // drops it. An invitation the grid stored while we were
                // offline arrives with no transaction id (the session id
                // is null) — its answer goes by capability, not IM (U-24).
                3 ->
                    if (!muteStore.isMutedAny(from, m.fromName)) {
                        parseGroupInviteBucket(m.binaryBucket)?.let { bucket ->
                            val transactionId = m.sessionId.takeIf { it != Uuid.ZERO }
                            val offer =
                                PendingOffer.GroupInvite(
                                    transactionId ?: from,
                                    from,
                                    m.fromName,
                                    text,
                                    bucket.fee,
                                    bucket.roleId,
                                    transactionId,
                                    offline = transactionId == null && m.offline != 0,
                                )
                            // Omnifilter (U-65): a matching rule answers the
                            // invite silently and it never surfaces.
                            val haystack =
                                MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.INVITE)
                            if (!automation.maybeAutoAnswerOffer(offer, haystack)) {
                                _offers.update { it + offer }
                                system(
                                    t(
                                        StringKeys.GROUPS_INVITE_RECEIVED,
                                        mapOf(
                                            "name" to m.fromName,
                                            "message" to text,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                // A system offer to open a web page (28): the URL rides
                // NUL-terminated in the bucket. No protocol reply exists —
                // accepting just hands the URL to the shell (U-24).
                // Omnifilter (U-65): a matching rule suppresses it outright.
                28 ->
                    if (!muteStore.isMutedAny(from, m.fromName)) {
                        parseGotoUrlBucket(m.binaryBucket)?.let { url ->
                            val offer =
                                PendingOffer.LoadUrl(
                                    Uuid.random(),
                                    from,
                                    m.fromName,
                                    text,
                                    url,
                                    null,
                                    ownerIsGroup = false,
                                )
                            val haystack =
                                MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.LOAD_URL)
                            if (!automation.maybeAutoAnswerLoadUrl(haystack)) {
                                _offers.update { it + offer }
                                system(
                                    t(
                                        StringKeys.NOTICES_WEB_PAGE_OFFER_RECEIVED,
                                        mapOf(
                                            "name" to m.fromName,
                                            "message" to text,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                // A message box (1) is display-only — the protocol has no
                // answer for it — so it reaches the chat model as a system
                // line and nothing more.
                1 -> system(text)
                // GroupVote (7) is a proposal/vote notification from a group —
                // not a group notice (those are dialogs 32/37, below).
                7 ->
                    if (!muteStore.isMutedAny(from, m.fromName)) {
                        system(t(StringKeys.GROUPS_VOTE_RECEIVED, mapOf("name" to m.fromName, "message" to text)))
                    }
                // A group session start (15): the session id is the group id.
                // A cardless/conference start (16) registers its session the
                // same way; neither carries chat text of its own.
                15 -> groupStore.noteSession(m.sessionId, _groups.value.firstOrNull { it.id == m.sessionId }?.name)
                16 -> groupStore.noteSession(m.sessionId)
                // Session traffic (17): group and conference chat text, keyed
                // by the session id (for a group, the group id).
                17 ->
                    if (!imMuted(m)) {
                        groupStore.noteSession(m.sessionId, _groups.value.firstOrNull { it.id == m.sessionId }?.name)
                        val entry =
                            ChatEntry(
                                nextId(),
                                ChatKind.IM,
                                from,
                                m.fromName,
                                text,
                                1,
                                m.sessionId,
                                false,
                                imTimestampMs(m),
                                offline =
                                    m.offline != 0,
                            )
                        automation
                            .filterInboundChat(
                                entry,
                                MessageHaystack(
                                    m.fromName,
                                    text,
                                    _region.value?.name,
                                    from,
                                    MessageSourceType.GROUP_CHAT,
                                ),
                            )?.let {
                                addChat(it)
                                noteConversationInbound(m)
                            }
                    }
                // A session drop (18) about ourselves ends our side of it;
                // nobody is typing in a session we have left.
                18 ->
                    if (from == selfId) {
                        groupStore.forgetSession(m.sessionId)
                        conversationStore.clearTyping(m.sessionId)
                    }
                22 ->
                    if (!muteStore.isMutedAny(from, m.fromName)) {
                        val offer = PendingOffer.Lure(m.sessionId, from, m.fromName, text)
                        // Omnifilter (U-65): a matching rule answers the lure
                        // silently and it never surfaces.
                        val haystack =
                            MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.TP_LURE)
                        if (!automation.maybeAutoAnswerOffer(offer, haystack)) {
                            val header = t(StringKeys.TELEPORT_OFFER_RECEIVED, mapOf("name" to m.fromName))
                            system(if (text.isNotBlank()) "$header: $text" else header)
                            _offers.update { it + offer }
                        }
                    }
                // Group notices: 32 is a fresh push (announce it), 37 answers
                // our GroupNoticeRequest. Both feed the one notice store.
                // Omnifilter (U-65, D65.6): a matching rule auto-answers a
                // notice's attachment only — the notice always lands.
                32 ->
                    if (!muteStore.isMutedAny(from, m.fromName)) {
                        app.linkpoint.core.groups.groupNoticeFromIm(m)?.let { notice ->
                            groupStore.applyNotice(notice)
                            val groupName = _groups.value.firstOrNull { it.id == notice.groupId }?.name ?: m.fromName
                            system(
                                t(
                                    StringKeys.GROUPS_NOTICE_RECEIVED,
                                    mapOf(
                                        "name" to groupName,
                                        "subject" to notice.subject,
                                    ),
                                ),
                            )
                            automation.maybeAutoAnswerGroupNotice(notice, groupName)
                        }
                    }
                37 ->
                    app.linkpoint.core.groups
                        .groupNoticeFromIm(m)
                        ?.let { groupStore.applyNotice(it) }
                39 -> {
                    system(t(StringKeys.FRIENDS_OFFER_ACCEPTED, mapOf("name" to m.fromName)))
                    // A fresh friendship starts with see-online granted both
                    // ways and the friend online (LibreMetaverse's accept arm;
                    // OpenSim stores CanSeeOnline both ways at creation).
                    _friends.update { list ->
                        if (list.any { it.id == from }) {
                            list.map { f ->
                                if (f.id ==
                                    from
                                ) {
                                    f.copy(
                                        name = m.fromName,
                                        online = true,
                                        rightsGiven = FriendRights.SEE_ONLINE,
                                        rightsHas = FriendRights.SEE_ONLINE,
                                    )
                                } else {
                                    f
                                }
                            }
                        } else {
                            list + Friend(from, m.fromName, true, FriendRights.SEE_ONLINE, FriendRights.SEE_ONLINE)
                        }
                    }
                    nameStore.put(
                        app.linkpoint.core.names.AgentName
                            .fromFullName(from, m.fromName),
                    )
                }
                40 -> system(t(StringKeys.FRIENDS_OFFER_DECLINED, mapOf("name" to m.fromName)))
                38 ->
                    if (!muteStore.isMutedAny(from, m.fromName)) {
                        val transactionId = m.sessionId.takeIf { it != Uuid.ZERO }
                        val offer =
                            PendingOffer.Friend(
                                id = transactionId ?: from,
                                fromId = from,
                                fromName = m.fromName,
                                text = text,
                                transactionId = transactionId,
                                offline = transactionId == null && m.offline != 0,
                            )
                        // Omnifilter (U-65): a matching rule answers the
                        // friendship offer silently and it never surfaces.
                        val haystack =
                            MessageHaystack(m.fromName, text, _region.value?.name, from, MessageSourceType.FRIENDSHIP)
                        if (!automation.maybeAutoAnswerOffer(offer, haystack)) {
                            system(t(StringKeys.FRIENDS_OFFER_RECEIVED, mapOf("name" to m.fromName, "message" to text)))
                            _offers.update { it + offer }
                        }
                    }
                // Typing indications (41 start / 42 stop, U-18): state for
                // the conversation store, never chat text. (Dialog 41 was
                // previously grouped with the friendship offer above —
                // LibreMetaverse's InstantMessageDialog pins 41 as
                // StartTyping and 38 alone as FriendshipOffered.) Our own
                // indications, echoed back inside group sessions, are not
                // shown either.
                41, 42 ->
                    if (from != selfId) {
                        conversationStore.noteTyping(m.sessionId, from, m.dialog == ImDialog.START_TYPING, clock())
                    }
                else -> Unit // the notice-attachment receipts (33/34) and unhandled dialogs are not shown
            }
        }
    }

    internal fun onScriptDialog(m: Incoming.ScriptDialog) {
        with(ctx) {
            if (muteStore.isMutedAny(m.objectId, m.objectName)) return
            if (m.ownerId != null && muteStore.isMutedAny(m.ownerId, null)) return
            val offer =
                PendingOffer.ScriptDialog(
                    Uuid.random(),
                    m.ownerId ?: m.objectId,
                    m.objectName,
                    m.message,
                    m.objectId,
                    m.ownerId,
                    m.chatChannel,
                    m.buttons,
                )
            if (!automation.maybeAutoAnswerScriptDialog(offer)) {
                _offers.update { it + offer }
            }
        }
    }

    internal fun onScriptQuestion(m: Incoming.ScriptQuestion) {
        with(ctx) {
            if (muteStore.isMutedAny(m.taskId, m.objectName)) return
            _offers.update {
                it +
                    PendingOffer.ScriptPermissions(
                        Uuid.random(),
                        m.taskId,
                        m.objectName,
                        m.objectOwner,
                        m.taskId,
                        m.itemId,
                        m.questions,
                        m.experienceId,
                    )
            }
        }
    }

    internal fun onLoadUrl(m: Incoming.LoadUrl) {
        with(ctx) {
            val url = validateLoadUrl(m.url) ?: return
            if (muteStore.isMutedAny(m.objectId, m.objectName)) return
            if (muteStore.isMutedAny(m.ownerId, null)) return
            val offer =
                PendingOffer.LoadUrl(
                    Uuid.random(),
                    m.ownerId,
                    m.objectName,
                    m.message,
                    url,
                    m.objectId,
                    m.ownerIsGroup,
                )
            val haystack =
                MessageHaystack(m.objectName, m.message, _region.value?.name, m.ownerId, MessageSourceType.LOAD_URL)
            if (automation.maybeAutoAnswerLoadUrl(haystack)) return
            _offers.update { it + offer }
        }
    }

    internal fun onGenericStreaming(m: Incoming.GenericStreaming) {
        with(ctx) {
            if (m.method != 0x4175) {
                unknownStreamingMethodsSeen++
                return
            }
            val payload =
                runCatching {
                    app.linkpoint.core.scene
                        .parseOverridePayload(m.data)
                }.getOrNull() ?: return
            scene.applyOverride(payload.localId.toLong(), payload.faces)
        }
    }

    internal fun resetMuteListRetryState() {
        with(ctx) {
            muteListRetryJob?.cancel()
            muteListRetryJob = null
            muteListXferRetries = 0
        }
    }

    internal fun onMuteListXferFailed() {
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return
            if (muteListXferRetries < MUTE_LIST_XFER_MAX_RETRIES) {
                val attempt = ++muteListXferRetries
                val backoffMs = muteListRetryInitialBackoffMs * (1L shl (attempt - 1))
                muteListRetryJob?.cancel()
                muteListRetryJob =
                    scope.launch {
                        delay(backoffMs)
                        if (_state.value == ConnectionState.CONNECTED) {
                            circuit?.send(Messages.muteListRequest(agentId, sessionId))
                        }
                    }
            } else {
                muteListRetryJob?.cancel()
                muteListRetryJob = null
                system(
                    "Could not load your mute list after $MUTE_LIST_XFER_MAX_RETRIES attempts. " +
                        "Mute protection is incomplete until you reconnect.",
                )
            }
        }
    }

    internal fun imMuted(m: Incoming.InstantMessage): Boolean =
        with(ctx) {
            muteStore.isMuted(m.sessionId, null, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT) ||
                muteStore.isMuted(m.fromAgentId, m.fromName, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)
        }

    internal fun noteConversationInbound(m: Incoming.InstantMessage) {
        with(ctx) {
            if (m.fromAgentId == selfId) return
            conversationStore.noteInbound(m.sessionId, m.fromAgentId, m.sessionId == _activeConversation.value, clock())
        }
    }

    internal fun maybeSendPresenceAutoResponse(
        m: Incoming.InstantMessage,
        isMuted: Boolean,
    ) {
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return
            val from = m.fromAgentId
            val isFriend = _friends.value.any { it.id == from }
            val decision =
                presenceAutoResponsePolicy.evaluateReply(
                    status = _presenceStatus.value,
                    config = _presenceAutoResponseConfig.value,
                    senderId = from,
                    selfId = selfId,
                    dialog = m.dialog,
                    fromGroup = m.fromGroup,
                    offline = m.offline,
                    nowMs = clock(),
                    isFriend = isFriend,
                    isMuted = isMuted,
                ) ?: return
            social.sendBusyAutoResponse(from, decision.message, m.sessionId)
        }
    }

    internal fun applyFriendRights(m: Incoming.FriendRightsChanged) {
        with(ctx) {
            for ((related, rights) in m.changes) {
                if (related == agentId) {
                    _friends.update { list ->
                        list.map { f ->
                            if (f.id ==
                                m.granterId
                            ) {
                                f.copy(rightsHas = rights)
                            } else {
                                f
                            }
                        }
                    }
                } else {
                    _friends.update { list ->
                        list.map { f ->
                            if (f.id ==
                                related
                            ) {
                                f.copy(rightsGiven = rights)
                            } else {
                                f
                            }
                        }
                    }
                }
            }
        }
    }
}

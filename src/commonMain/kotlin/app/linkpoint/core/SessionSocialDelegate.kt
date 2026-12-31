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
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.im.ScriptPermission
import app.linkpoint.core.im.destinationFolderId
import app.linkpoint.core.im.offerResponseDialog
import app.linkpoint.core.im.toRawBytes
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.model.AvatarProfile
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.Friend
import app.linkpoint.core.model.FriendRights
import app.linkpoint.core.model.GroupNotice
import app.linkpoint.core.model.NearbyAvatar
import app.linkpoint.core.model.PendingOffer
import app.linkpoint.core.model.RadarPresenceEvent
import app.linkpoint.core.model.RadarPresenceTransition
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.pow
import kotlin.math.sqrt

internal class SessionSocialDelegate(
    private val ctx: SessionContext,
) {
    fun sendFriendRequest(
        toId: Uuid,
        message: String = "Would you like to be my friend?",
    ) {
        with(ctx) {
            requireConnected()
            require(toId != agentId) { t(StringKeys.FRIENDS_CANNOT_BEFRIEND_SELF) }
            // The transaction id of a friendship offer is carried in the IM session id field.
            circuit!!.send(
                Messages.instantMessage(
                    agentId,
                    sessionId,
                    login!!.fullName,
                    toId,
                    message.trim(),
                    dialog = 38,
                    sessionIdForIm = Uuid.random(),
                ),
            )
            system(t(StringKeys.FRIENDS_REQUEST_SENT))
        }
    }

    fun removeFriend(friendId: Uuid) {
        with(ctx) {
            requireConnected()
            if (_friends.value.none { it.id == friendId }) return
            val ex = _friends.value.first { it.id == friendId }
            _friends.update { list -> list.filterNot { it.id == friendId } }
            circuit!!.send(Messages.terminateFriendship(agentId, sessionId, friendId))
            system(t(StringKeys.FRIENDS_YOU_REMOVED, mapOf("name" to (ex.name ?: t(StringKeys.FRIENDS_A_FRIEND)))))
        }
    }

    fun setFriendRights(
        friendId: Uuid,
        rights: Int,
    ) {
        with(ctx) {
            requireConnected()
            require(rights and FriendRights.ALL.inv() == 0) { "unknown friend-rights bits in $rights" }
            circuit!!.send(Messages.grantUserRights(agentId, sessionId, friendId, rights))
        }
    }

    fun nameOf(id: Uuid): String? =
        with(ctx) {
            nameStore.nameOf(id)
        }

    suspend fun resolveNames(ids: Collection<Uuid>): Map<Uuid, app.linkpoint.core.names.AgentName> {
        return with(ctx) {
            val missing = ids.distinct().filter { nameStore.agentName(it) == null }
            if (missing.isNotEmpty()) {
                val cap = _capabilities.value["GetDisplayNames"]
                val fresh = missing.filter { requestedNames.add(it) }
                if (cap != null && fresh.isNotEmpty()) {
                    val answered =
                        try {
                            fetchDisplayNames(cap, fresh)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            false
                        }
                    if (!answered) sendUdpNameRequests(fresh)
                } else if (cap == null) {
                    sendUdpNameRequests(fresh)
                }
            }
            return ids.mapNotNull { id -> nameStore.agentName(id)?.let { id to it } }.toMap()
        }
    }

    suspend fun searchPeople(
        text: String,
        queryStart: Int = 0,
    ): List<app.linkpoint.core.names.PeopleHit>? {
        return with(ctx) {
            requireConnected()
            val q = text.trim()
            require(q.isNotEmpty()) { "Search text is empty" }
            val queryId = Uuid.random()
            val wait =
                peopleWaits[queryId] ?: run {
                    val d = CompletableDeferred<List<app.linkpoint.core.names.PeopleHit>>()
                    peopleWaits.putIfAbsent(queryId, d) ?: d
                }
            circuit!!.send(
                Messages.dirFindQuery(
                    agentId,
                    sessionId,
                    queryId,
                    q,
                    app.linkpoint.core.names.DirFindFlags.PEOPLE,
                    queryStart,
                ),
            )
            val hits =
                withTimeoutOrNull(15_000) { wait.await() } ?: run {
                    peopleWaits.remove(queryId)
                    return null
                }
            // The page joins the directory store (U-25) so shells can
            // render every search kind from one surface; people replies
            // carry no StatusData, so the status is 0.
            directoryStore.recordPeople(
                app.linkpoint.core.directory
                    .DirectoryPage(queryId, queryStart, hits, 0),
            )
            return hits
        }
    }

    suspend fun searchPlaces(
        text: String,
        queryStart: Int = 0,
        category: Int = app.linkpoint.core.directory.ParcelCategory.ANY,
        flags: Int =
            app.linkpoint.core.names.DirFindFlags.DWELL_SORT or
                app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.PlaceHit>? {
        return with(ctx) {
            requireConnected()
            val queryId = Uuid.random()
            val wait =
                placesWaits[queryId] ?: run {
                    val d = CompletableDeferred<Pair<List<app.linkpoint.core.directory.PlaceHit>, Int>>()
                    placesWaits.putIfAbsent(queryId, d) ?: d
                }
            circuit!!.send(
                Messages.dirPlacesQuery(agentId, sessionId, queryId, text.trim(), flags, category, "", queryStart),
            )
            val (hits, status) =
                withTimeoutOrNull(15_000) { wait.await() }
                    ?: run {
                        placesWaits.remove(queryId)
                        return null
                    }
            val page =
                app.linkpoint.core.directory
                    .DirectoryPage(queryId, queryStart, hits, status)
            directoryStore.recordPlaces(page)
            return page
        }
    }

    suspend fun searchEvents(
        text: String,
        queryStart: Int = 0,
        day: String = "u",
        category: Int = app.linkpoint.core.directory.EventCategory.ALL,
        flags: Int =
            app.linkpoint.core.names.DirFindFlags.DATE_EVENTS or
                app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.EventHit>? {
        return with(ctx) {
            requireConnected()
            val queryId = Uuid.random()
            val wait =
                eventsWaits[queryId] ?: run {
                    val d = CompletableDeferred<Pair<List<app.linkpoint.core.directory.EventHit>, Int>>()
                    eventsWaits.putIfAbsent(queryId, d) ?: d
                }
            val packed = "$day|$category|${text.trim()}"
            circuit!!.send(Messages.dirFindQuery(agentId, sessionId, queryId, packed, flags, queryStart))
            val (hits, status) =
                withTimeoutOrNull(15_000) { wait.await() }
                    ?: run {
                        eventsWaits.remove(queryId)
                        return null
                    }
            val page =
                app.linkpoint.core.directory
                    .DirectoryPage(queryId, queryStart, hits, status)
            directoryStore.recordEvents(page)
            return page
        }
    }

    suspend fun searchGroups(
        text: String,
        queryStart: Int = 0,
        flags: Int =
            app.linkpoint.core.names.DirFindFlags.GROUPS or
                app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.GroupHit>? {
        return with(ctx) {
            requireConnected()
            val queryId = Uuid.random()
            val wait = CompletableDeferred<List<app.linkpoint.core.directory.GroupHit>>()
            groupsWaits[queryId]?.cancel()
            groupsWaits[queryId] = wait
            circuit!!.send(Messages.dirFindQuery(agentId, sessionId, queryId, text.trim(), flags, queryStart))
            val hits =
                try {
                    withTimeoutOrNull(directoryTimeoutMs) { wait.await() }
                } finally {
                    if (groupsWaits[queryId] === wait) groupsWaits.remove(queryId)
                } ?: return null
            val page =
                app.linkpoint.core.directory
                    .DirectoryPage(queryId, queryStart, hits, 0)
            directoryStore.recordGroups(page)
            return page
        }
    }

    suspend fun searchClassifieds(
        text: String,
        queryStart: Int = 0,
        category: Int = app.linkpoint.core.directory.ClassifiedCategory.ANY,
        flags: Int = app.linkpoint.core.directory.ClassifiedQueryFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.ClassifiedHit>? {
        return with(ctx) {
            requireConnected()
            val queryId = Uuid.random()
            val wait = CompletableDeferred<Pair<List<app.linkpoint.core.directory.ClassifiedHit>, Int>>()
            directoryClassifiedsWaits[queryId]?.cancel()
            directoryClassifiedsWaits[queryId] = wait
            circuit!!.send(
                Messages.dirClassifiedQuery(agentId, sessionId, queryId, text.trim(), flags, category, queryStart),
            )
            val (hits, status) =
                try {
                    withTimeoutOrNull(directoryTimeoutMs) { wait.await() }
                } finally {
                    if (directoryClassifiedsWaits[queryId] === wait) directoryClassifiedsWaits.remove(queryId)
                } ?: return null
            val page =
                app.linkpoint.core.directory
                    .DirectoryPage(queryId, queryStart, hits, status)
            directoryStore.recordClassifieds(page)
            return page
        }
    }

    suspend fun searchLand(
        queryStart: Int = 0,
        searchType: Int = app.linkpoint.core.directory.LandSearchType.ALL,
        price: Int = 0,
        area: Int = 0,
        flags: Int =
            app.linkpoint.core.names.DirFindFlags.PRICES_SORT or
                app.linkpoint.core.names.DirFindFlags.SORT_ASC or
                app.linkpoint.core.names.DirFindFlags.INCLUDE_ALL_MATURITIES,
    ): app.linkpoint.core.directory.DirectoryPage<app.linkpoint.core.directory.LandHit>? {
        return with(ctx) {
            requireConnected()
            val queryId = Uuid.random()
            val wait = CompletableDeferred<List<app.linkpoint.core.directory.LandHit>>()
            landWaits[queryId]?.cancel()
            landWaits[queryId] = wait
            circuit!!.send(
                Messages.dirLandQuery(agentId, sessionId, queryId, flags, searchType, price, area, queryStart),
            )
            val hits =
                try {
                    withTimeoutOrNull(directoryTimeoutMs) { wait.await() }
                } finally {
                    if (landWaits[queryId] === wait) landWaits.remove(queryId)
                } ?: return null
            val page =
                app.linkpoint.core.directory
                    .DirectoryPage(queryId, queryStart, hits, 0)
            directoryStore.recordLand(page)
            return page
        }
    }

    suspend fun requestParcelInfo(parcelId: Uuid): app.linkpoint.core.directory.DirectoryParcelInfo? {
        return with(ctx) {
            requireConnected()
            val wait = CompletableDeferred<app.linkpoint.core.directory.DirectoryParcelInfo>()
            parcelInfoWaits[parcelId]?.cancel()
            parcelInfoWaits[parcelId] = wait
            circuit!!.send(Messages.parcelInfoRequest(agentId, sessionId, parcelId))
            return try {
                withTimeoutOrNull(directoryTimeoutMs) { wait.await() }
            } finally {
                if (parcelInfoWaits[parcelId] === wait) parcelInfoWaits.remove(parcelId)
            }
        }
    }

    suspend fun requestEventInfo(eventId: Long): app.linkpoint.core.directory.DirectoryEventInfo? {
        return with(ctx) {
            requireConnected()
            val wait = CompletableDeferred<app.linkpoint.core.directory.DirectoryEventInfo>()
            eventInfoWaits[eventId]?.cancel()
            eventInfoWaits[eventId] = wait
            circuit!!.send(Messages.eventInfoRequest(agentId, sessionId, eventId))
            return try {
                withTimeoutOrNull(directoryTimeoutMs) { wait.await() }
            } finally {
                if (eventInfoWaits[eventId] === wait) eventInfoWaits.remove(eventId)
            }
        }
    }

    suspend fun sendFriendRequestByName(
        fullName: String,
        message: String = "Would you like to be my friend?",
    ): Boolean {
        return with(ctx) {
            val id = directorPoser.findUuidByName(fullName) ?: return false
            sendFriendRequest(id, message)
            return true
        }
    }

    fun offerTeleport(
        toId: Uuid,
        message: String = "Join me",
    ) {
        with(ctx) {
            offerTeleportInternal(toId, message, report = true)
        }
    }

    fun requestTeleport(
        toId: Uuid,
        message: String = "Please teleport me",
    ) {
        with(ctx) {
            requireConnected()
            require(toId != agentId) { "You cannot request a teleport from yourself" }
            circuit!!.send(
                Messages.instantMessage(
                    agentId,
                    sessionId,
                    login!!.fullName,
                    toId,
                    message.trim(),
                    dialog = ImDialog.REQUEST_LURE,
                ),
            )
            system("Teleport request sent")
        }
    }

    internal fun resetNearbyPresence() {
        with(ctx) {
            nearbyFirstSeenMs.clear()
            nearbyPresenceSeeded = false
            _nearby.value = emptyList()
        }
    }

    internal fun offerTeleportInternal(
        toId: Uuid,
        message: String,
        report: Boolean,
    ) {
        with(ctx) {
            requireConnected()
            require(toId != agentId) { t(StringKeys.TELEPORT_CANNOT_OFFER_SELF) }
            circuit!!.send(Messages.startLure(agentId, sessionId, toId, message.trim()))
            if (report) system(t(StringKeys.TELEPORT_OFFER_SENT))
        }
    }

    internal fun applyCoarse(c: Incoming.CoarseLocations) {
        with(ctx) {
            val nowMs = clock()
            val previousById = _nearby.value.associateBy { it.id }
            val me = c.locations.getOrNull(c.youIndex)
            val missing = ArrayList<Uuid>()
            val out = ArrayList<NearbyAvatar>()
            val presentIds = HashSet<Uuid>()
            // AgentData is parallel to Location and includes our own slot (verified against a live OpenSim 0.9.3; the
            // official viewer also reads the two lists by the same index). A location without an id is skipped.
            for ((i, loc) in c.locations.withIndex()) {
                if (i == c.youIndex) continue
                val id = c.ids.getOrNull(i) ?: continue
                if (id == agentId) continue
                if (!presentIds.add(id)) continue
                val z = loc[2] * 4
                val dist =
                    me?.let {
                        sqrt(
                            (loc[0] - it[0]).toDouble().pow(2.0) + (loc[1] - it[1]).toDouble().pow(2.0) +
                                (z - it[2] * 4).toDouble().pow(2.0),
                        )
                    }
                val firstSeen = nearbyFirstSeenMs.getOrPut(id) { nowMs }
                val signaledAnims =
                    appearances
                        .animation(id)
                        ?.signaled
                        ?.keys
                        .orEmpty()
                val isTyping = app.linkpoint.core.scene.BuiltInAnimations.TYPE in signaledAnims
                val seatedOnPrim = (scene.findByFullId(id)?.parentId ?: 0L) != 0L
                val isSitting =
                    seatedOnPrim ||
                        app.linkpoint.core.scene.BuiltInAnimations.SIT in signaledAnims ||
                        signaledAnims.any { it in app.linkpoint.core.scene.BuiltInAnimations.SIT_VARIANTS }
                out +=
                    NearbyAvatar(
                        id = id,
                        name = nameStore.nameOf(id),
                        x = loc[0],
                        y = loc[1],
                        z = z,
                        distance = dist,
                        firstSeenAtMs = firstSeen,
                        isTyping = isTyping,
                        isSitting = isSitting,
                    )
                if (nameStore.agentName(id) == null) missing += id
            }
            val sorted = out.sortedBy { it.distance ?: Double.MAX_VALUE }
            val departedIds = nearbyFirstSeenMs.keys.filter { it !in presentIds }
            for (departed in departedIds) {
                nearbyFirstSeenMs.remove(departed)
            }
            if (nearbyPresenceSeeded) {
                for (avatar in sorted) {
                    if (avatar.id !in previousById) {
                        _radarPresenceEvents.tryEmit(
                            RadarPresenceEvent(
                                avatarId = avatar.id,
                                displayName = avatar.name,
                                transition = RadarPresenceTransition.ENTER,
                                distance = avatar.distance,
                                timestampMs = nowMs,
                            ),
                        )
                    }
                }
                for ((prevId, prevAvatar) in previousById) {
                    if (prevId !in presentIds) {
                        _radarPresenceEvents.tryEmit(
                            RadarPresenceEvent(
                                avatarId = prevId,
                                displayName = nameStore.nameOf(prevId) ?: prevAvatar.name,
                                transition = RadarPresenceTransition.LEAVE,
                                distance = prevAvatar.distance,
                                timestampMs = nowMs,
                            ),
                        )
                    }
                }
            } else {
                nearbyPresenceSeeded = true
            }
            _nearby.value = sorted
            requestNames(missing)
        }
    }

    internal fun refreshFriendNames() {
        with(ctx) {
            _friends.update { list -> list.map { f -> nameStore.nameOf(f.id)?.let { f.copy(name = it) } ?: f } }
        }
    }

    internal fun requestNames(wanted: List<Uuid>) {
        with(ctx) {
            val fresh = wanted.filter { nameStore.agentName(it) == null && requestedNames.add(it) }
            if (fresh.isEmpty()) return
            val cap = _capabilities.value["GetDisplayNames"]
            if (cap == null) {
                sendUdpNameRequests(fresh)
                return
            }
            scope.launch {
                val answered =
                    try {
                        fetchDisplayNames(cap, fresh)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        false
                    }
                if (!answered) sendUdpNameRequests(fresh)
            }
        }
    }

    internal fun sendUdpNameRequests(ids: List<Uuid>) {
        with(ctx) {
            for (chunk in ids.chunked(50)) circuit?.send(Messages.uuidNameRequest(chunk))
        }
    }

    internal suspend fun fetchDisplayNames(
        capUrl: String,
        ids: List<Uuid>,
        maxConcurrent: Int = 4,
    ): Boolean {
        return with(ctx) {
            val chunks = ids.chunked(90)
            if (chunks.isEmpty()) return true
            val gate = Semaphore(maxConcurrent)
            val results =
                coroutineScope {
                    chunks
                        .map { chunk ->
                            async {
                                gate.withPermit {
                                    try {
                                        val r =
                                            http.get(
                                                app.linkpoint.core.names.DisplayNamesProtocol
                                                    .url(capUrl, chunk),
                                                mapOf("Accept" to "application/llsd+xml"),
                                                30_000,
                                            )
                                        if (!r.ok) return@withPermit false
                                        val parsed =
                                            app.linkpoint.core.names.DisplayNamesProtocol
                                                .parseResponse(Llsd.parseXml(r.body))
                                                ?: return@withPermit false
                                        if (parsed.names.isNotEmpty()) {
                                            nameStore.putAll(parsed.names)
                                            refreshFriendNames()
                                        }
                                        true
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        false
                                    }
                                }
                            }
                        }.awaitAll()
                }
            return results.all { it }
        }
    }

    fun sendChat(
        text: String,
        chatType: Int = 1,
        channel: Int = 0,
    ) {
        with(ctx) {
            requireConnected()
            val t = text.trim()
            if (t.isEmpty()) return
            circuit!!.send(Messages.chatFromViewer(agentId, sessionId, t, chatType, channel))
        }
    }

    fun sendInstantMessage(
        toId: Uuid,
        text: String,
    ) {
        with(ctx) {
            requireConnected()
            val t = text.trim()
            if (t.isEmpty()) return
            val sid = Messages.imSessionId(agentId, toId)
            circuit!!.send(Messages.instantMessage(agentId, sessionId, login!!.fullName, toId, t))
            addChat(ChatEntry(nextId(), ChatKind.IM, toId, login!!.fullName, t, 1, sid, true, clock()))
            conversationStore.noteOutbound(sid, clock())
            // Cross-device history (U-54): the send is activity, and the
            // live capture carries the latest service key known when the
            // message went out — service rows at or below that key cannot
            // be this message's echo (the viewer's after-key rule).
            noteChatHistoryActivity(toId)
            recordChatHistoryLive(
                toId,
                app.linkpoint.core.im.LiveOccurrence(
                    text = t,
                    originalText = t,
                    fromId = agentId,
                    fromName = login!!.fullName,
                    timestampSec = clock() / 1000,
                    timeSource = app.linkpoint.core.im.LiveTimeSource.LOCAL,
                    afterKey = chatHistoryStore.latestServiceKey(toId),
                ),
            )
        }
    }

    fun sendBusyAutoResponse(
        toId: Uuid,
        text: String,
        sessionIdForIm: Uuid? = null,
    ) {
        with(ctx) {
            requireConnected()
            val t = text.trim()
            if (t.isEmpty()) return
            val sid = sessionIdForIm ?: Messages.imSessionId(agentId, toId)
            circuit!!.send(
                Messages.instantMessage(
                    agentId = agentId,
                    sessionId = sessionId,
                    fromName = login!!.fullName,
                    toId = toId,
                    text = t,
                    dialog = ImDialog.BUSY_AUTO_RESPONSE,
                    sessionIdForIm = sid,
                ),
            )
            addChat(ChatEntry(nextId(), ChatKind.IM, toId, login!!.fullName, t, 1, sid, true, clock()))
            conversationStore.noteOutbound(sid, clock())
        }
    }

    internal suspend fun retrieveOfflineMessages() {
        with(ctx) {
            if (offlineMessagesRequested) return
            offlineMessagesRequested = true
            // Bounded wait: a region whose capability fetch never settles
            // still gets its legacy retrieval rather than none.
            withTimeoutOrNull(20_000) { capsSettled.await() }
            withTimeoutOrNull(muteListLoadTimeoutMs) { muteStore.loaded.first { it } }
            val caps = _capabilities.value
            val capUrl = caps["ReadOfflineMsgs"]
            if (capUrl != null && caps.containsKey("AcceptFriendship") && caps.containsKey("AcceptGroupInvite")) {
                val response =
                    try {
                        http.get(capUrl, emptyMap(), 30_000)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                if (response != null && response.ok) {
                    val parsed =
                        app.linkpoint.core.im.OfflineMessagesProtocol
                            .parseResponseResult(response.body)
                    if (parsed != null) {
                        parsed.messages.forEach { dispatch.onInstantMessage(it) }
                        if (parsed.skippedCount > 0) {
                            _notices.tryEmit(
                                ViewerNotice.Error(
                                    t(
                                        StringKeys.OFFLINE_MESSAGES_SKIPPED,
                                        mapOf("count" to parsed.skippedCount.toString()),
                                    ),
                                ),
                            )
                        }
                    } else {
                        _notices.tryEmit(ViewerNotice.Error(t(StringKeys.OFFLINE_MESSAGES_UNDECODABLE)))
                    }
                    return
                }
            }
            circuit?.send(Messages.retrieveInstantMessages(agentId, sessionId))
        }
    }

    internal fun noteChatHistoryActivity(residentId: Uuid) {
        with(ctx) {
            if (!chatHistoryStore.historyAllowed()) return
            chatHistoryStore.noteActivity(residentId, clock())
            chatHistoryRefreshJobs[residentId]?.cancel()
            chatHistoryRefreshJobs[residentId] =
                scope.launch {
                    delay(app.linkpoint.core.im.CHAT_HISTORY_ACTIVITY_REFRESH_DELAY_MS)
                    syncChatHistoryResident(residentId)
                }
        }
    }

    internal fun noteChatHistoryLiveInbound(m: Incoming.InstantMessage) {
        with(ctx) {
            if (!chatHistoryStore.historyAllowed()) return
            val timestampSec = if (m.timestamp > 0) m.timestamp else clock() / 1000
            recordChatHistoryLive(
                m.fromAgentId,
                app.linkpoint.core.im.LiveOccurrence(
                    text = m.message,
                    originalText = m.message,
                    fromId = m.fromAgentId,
                    fromName = m.fromName,
                    timestampSec = timestampSec,
                    timeSource =
                        if (m.offline !=
                            0
                        ) {
                            app.linkpoint.core.im.LiveTimeSource.SENT
                        } else {
                            app.linkpoint.core.im.LiveTimeSource.RECEIPT
                        },
                ),
            )
        }
    }

    internal fun recordChatHistoryLive(
        residentId: Uuid,
        occurrence: app.linkpoint.core.im.LiveOccurrence,
    ) {
        with(ctx) {
            chatHistoryStore.recordLive(residentId, occurrence, clock())
        }
    }

    internal fun chatHistoryCapsAvailable(): Boolean =
        with(ctx) {
            _capabilities.value.containsKey(app.linkpoint.core.im.ChatHistoryProtocol.LIST_CAP) &&
                _capabilities.value.containsKey(app.linkpoint.core.im.ChatHistoryProtocol.HISTORY_CAP)
        }

    internal suspend fun syncChatHistoryAtLogin(maxConcurrent: Int = 4) {
        with(ctx) {
            if (chatHistoryRequested) return
            chatHistoryRequested = true
            withTimeoutOrNull(20_000) { capsSettled.await() }
            withTimeoutOrNull(20_000) { muteStore.loaded.first { it } }
            while (_state.value == ConnectionState.CONNECTED) {
                if (chatHistoryCapsAvailable() && chatHistoryStore.historyAllowed() && muteStore.loaded.value) {
                    val fetch =
                        try {
                            chatHistoryClient.fetchList(agentId)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    if (fetch != null) {
                        chatHistoryStore.updateList(fetch.entries, clock())
                        val pending =
                            fetch.entries
                                .map { it.residentId }
                                .distinct()
                                .filter { chatHistoryStore.needsSync(it) }
                        if (pending.isNotEmpty()) {
                            val gate = Semaphore(maxConcurrent)
                            coroutineScope {
                                pending.forEach { residentId ->
                                    launch {
                                        gate.withPermit {
                                            if (_state.value == ConnectionState.CONNECTED) {
                                                syncChatHistoryResident(residentId)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                delay(app.linkpoint.core.im.CHAT_HISTORY_LIST_INTERVAL_MS)
            }
        }
    }

    internal suspend fun syncChatHistoryResident(residentId: Uuid) {
        with(ctx) {
            if (_state.value != ConnectionState.CONNECTED) return
            if (!chatHistoryStore.historyAllowed()) return
            if (!chatHistoryCapsAvailable()) return
            if (!muteStore.loaded.value) return
            if (muteStore.isMuted(residentId, null, app.linkpoint.core.mute.MuteFlags.TEXT_CHAT)) return
            val advertisedAtPassStart = chatHistoryStore.historyFor(residentId)?.advertisedToken
            chatHistoryStore.beginSync(residentId, clock())
            val stagedRows = ArrayList<app.linkpoint.core.im.ServiceChatRow>()
            var firstPageApplied = false
            var terminal = false
            var terminalApplied = false

            fun flushStaged(isTerminal: Boolean) {
                if (stagedRows.isEmpty() && (!isTerminal || terminalApplied)) return
                chatHistoryStore.applyPage(residentId, stagedRows, isTerminal, advertisedAtPassStart, clock())
                stagedRows.clear()
                if (isTerminal) terminalApplied = true
            }
            try {
                var cursor: String? = null
                var rowsStaged = 0
                var bytesStaged = 0L
                while (!terminal && _state.value == ConnectionState.CONNECTED) {
                    val fetch =
                        chatHistoryClient.fetchPage(
                            agentId,
                            residentId,
                            cursor,
                            chatHistoryStore.deletedBeforeTicks,
                        ) ?: break
                    bytesStaged += fetch.responseBytes
                    if (bytesStaged > app.linkpoint.core.im.CHAT_HISTORY_MAX_PASS_BYTES) break
                    rowsStaged += fetch.page.rows.size
                    if (rowsStaged > app.linkpoint.core.im.CHAT_HISTORY_MAX_PASS_ROWS) break
                    if (!firstPageApplied) {
                        chatHistoryStore.applyPage(
                            residentId,
                            fetch.page.rows,
                            fetch.page.terminal,
                            advertisedAtPassStart,
                            clock(),
                        )
                        firstPageApplied = true
                        if (fetch.page.terminal) terminalApplied = true
                    } else {
                        stagedRows.addAll(fetch.page.rows)
                    }
                    terminal = fetch.page.terminal
                    cursor = fetch.page.nextCursor
                    if (cursor == null) break
                }
                flushStaged(terminal)
                if (!terminal) chatHistoryStore.endSync(residentId, clock())
            } catch (e: CancellationException) {
                flushStaged(false)
                chatHistoryStore.endSync(residentId, clock())
                throw e
            } catch (e: Exception) {
                flushStaged(false)
                chatHistoryStore.endSync(residentId, clock())
            }
        }
    }

    fun requestChatHistory(residentId: Uuid) {
        with(ctx) {
            requireConnected()
            if (!chatHistoryCapsAvailable() || !chatHistoryStore.historyAllowed()) return
            scope.launch { syncChatHistoryResident(residentId) }
        }
    }

    fun chatHistoryEntries(
        residentId: Uuid,
        limit: Int = 200,
    ): List<ChatEntry> {
        return with(ctx) {
            val self = selfId ?: return emptyList()
            val sid = Messages.imSessionId(self, residentId)
            val liveEntries =
                _chat.value
                    .filter { it.kind == ChatKind.IM && it.sessionId == sid && !it.history }
                    .sortedBy { it.timestampMs }
            val history = chatHistoryStore.historyFor(residentId) ?: return liveEntries.takeLast(limit)
            val unmatched =
                app.linkpoint.core.im
                    .filterDuplicates(history.rows, history.live)
            val composed =
                app.linkpoint.core.im.interleaveHistory(unmatched, liveEntries) { row ->
                    ChatEntry(
                        nextId(),
                        ChatKind.IM,
                        row.fromId,
                        row.fromName,
                        row.message,
                        1,
                        sid,
                        row.fromId == self,
                        row.createdAtUnix * 1000,
                        history = true,
                    )
                }
            return composed.takeLast(limit)
        }
    }

    fun unreadCount(conversationKey: Uuid): Int =
        with(ctx) {
            conversationStore.unreadIn(conversationKey)
        }

    fun setActiveConversation(key: Uuid?) {
        with(ctx) {
            _activeConversation.value = key
            if (key != null) conversationStore.markRead(key)
        }
    }

    fun markConversationRead(key: Uuid) =
        with(ctx) {
            conversationStore.markRead(key)
        }

    fun sendTyping(
        toId: Uuid,
        typing: Boolean,
    ) {
        with(ctx) {
            requireConnected()
            val dialog = if (typing) ImDialog.START_TYPING else ImDialog.STOP_TYPING
            circuit!!.send(
                Messages.instantMessage(agentId, sessionId, login!!.fullName, toId, "typing", dialog = dialog),
            )
        }
    }

    fun sendSessionTyping(
        sessionKey: Uuid,
        typing: Boolean,
    ) {
        with(ctx) {
            requireConnected()
            val dialog = if (typing) ImDialog.START_TYPING else ImDialog.STOP_TYPING
            circuit!!.send(group.groupChatIm(sessionKey, "typing", dialog, ByteArray(0)))
        }
    }

    fun requestMuteList() {
        with(ctx) {
            requireConnected()
            dispatch.resetMuteListRetryState()
            circuit!!.send(Messages.muteListRequest(agentId, sessionId))
        }
    }

    fun addMute(
        type: app.linkpoint.core.mute.MuteType,
        id: Uuid,
        name: String,
        flags: Int = app.linkpoint.core.mute.MuteFlags.ALL,
    ) {
        with(ctx) {
            requireConnected()
            val entry =
                app.linkpoint.core.mute
                    .MuteEntry(type, id, name, flags)
            muteStore.addOrUpdate(entry)
            purgeMutedOffers()
            circuit!!.send(Messages.updateMuteListEntry(agentId, sessionId, entry))
        }
    }

    internal fun isOfferMuted(offer: PendingOffer): Boolean =
        with(ctx) {
            if (muteStore.isMutedAny(offer.fromId, offer.fromName)) return true
            when (offer) {
                is PendingOffer.Lure,
                is PendingOffer.Friend,
                is PendingOffer.GroupInvite,
                -> false
                is PendingOffer.Inventory ->
                    offer.objectId != null && muteStore.isMutedAny(offer.objectId, null)
                is PendingOffer.ScriptDialog ->
                    muteStore.isMutedAny(offer.objectId, null) ||
                        (offer.ownerId != null && muteStore.isMutedAny(offer.ownerId, null))
                is PendingOffer.ScriptPermissions ->
                    muteStore.isMutedAny(offer.taskId, null)
                is PendingOffer.LoadUrl ->
                    offer.objectId != null && muteStore.isMutedAny(offer.objectId, null)
            }
        }

    internal fun purgeMutedOffers() {
        with(ctx) {
            _offers.update { list -> list.filterNot { isOfferMuted(it) } }
            groupStore.removeInvitesMatching { invite ->
                muteStore.isMutedAny(invite.fromId, invite.fromName) ||
                    muteStore.isMutedAny(invite.sessionId, null)
            }
        }
    }

    fun setMuteFlags(
        id: Uuid,
        name: String,
        flags: Int,
    ) {
        with(ctx) {
            requireConnected()
            val current = muteStore.entry(id, name) ?: return
            val entry = current.copy(flags = flags)
            muteStore.addOrUpdate(entry)
            circuit!!.send(Messages.updateMuteListEntry(agentId, sessionId, entry))
        }
    }

    fun removeMute(
        id: Uuid,
        name: String,
    ) {
        with(ctx) {
            requireConnected()
            muteStore.remove(id, name)
            circuit!!.send(Messages.removeMuteListEntry(agentId, sessionId, id, name))
        }
    }

    suspend fun requestProfile(avatarId: Uuid): AvatarProfile? {
        return with(ctx) {
            requireConnected()
            val cap = _capabilities.value["AgentProfile"]
            if (cap != null) {
                val fetched = fetchAgentProfile(cap, avatarId)
                if (fetched != null) {
                    val groupNames =
                        fetched.groups
                            .orEmpty()
                            .map { it.groupName.trim().ifEmpty { it.groupId.toString() } }
                            .filter { it.isNotEmpty() }
                    return fetched.properties?.copy(groups = groupNames)
                }
            }
            return requestProfileUdp(avatarId)
        }
    }

    internal suspend fun fetchAgentProfile(
        capUrl: String,
        avatarId: Uuid,
    ): app.linkpoint.core.profile.AgentProfile? {
        return with(ctx) {
            val r =
                try {
                    http.get(capUrl.trimEnd('/') + "/" + avatarId, mapOf("Accept" to "application/llsd+xml"), 30_000)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    return null
                }
            if (!r.ok) return null
            val parsed =
                app.linkpoint.core.profile.ProfileProtocol
                    .parseAgentProfile(Llsd.parseXml(r.body), avatarId) ?: return null
            profileStore.put(parsed)
            return parsed
        }
    }

    internal suspend fun requestProfileUdp(avatarId: Uuid): AvatarProfile? {
        return with(ctx) {
            val propsWait =
                profileWaits[avatarId] ?: run {
                    val d = CompletableDeferred<Incoming.AvatarProperties>()
                    profileWaits.putIfAbsent(avatarId, d) ?: d
                }
            val interestsWait =
                interestsWaits[avatarId] ?: run {
                    val d = CompletableDeferred<Incoming.AvatarInterests>()
                    interestsWaits.putIfAbsent(avatarId, d) ?: d
                }
            val groupsWait =
                profileGroupsWaits[avatarId] ?: run {
                    val d = CompletableDeferred<Incoming.AvatarGroups>()
                    profileGroupsWaits.putIfAbsent(avatarId, d) ?: d
                }
            circuit!!.send(Messages.avatarPropertiesRequest(agentId, sessionId, avatarId))
            val p =
                withTimeoutOrNull(15_000) { propsWait.await() } ?: run {
                    profileWaits.remove(avatarId)
                    interestsWaits.remove(avatarId)
                    profileGroupsWaits.remove(avatarId)
                    return null
                }
            // Interests and groups are sent in the same burst (OpenSim
            // and the dataserver both answer all three back to back);
            // give them a short grace rather than failing the profile
            // when a grid sends properties alone. Their sections land
            // in the store from the dispatch arms either way.
            withTimeoutOrNull(1_000L) { interestsWait.await() }
            val groupsReply = withTimeoutOrNull(1_000L) { groupsWait.await() }
            interestsWaits.remove(avatarId)
            profileGroupsWaits.remove(avatarId)
            val groupNames =
                (
                    groupsReply?.groups?.map { it.groupName.trim().ifEmpty { it.groupId.toString() } }
                        ?: profileStore.profileOf(avatarId)?.groups?.map {
                            it.groupName.trim().ifEmpty { it.groupId.toString() }
                        }
                ).orEmpty().filter { it.isNotEmpty() }
            return inventoryDelegate.profilePropertiesOf(p).copy(groups = groupNames)
        }
    }

    suspend fun requestInterests(avatarId: Uuid): app.linkpoint.core.profile.AvatarInterests? {
        return with(ctx) {
            requireConnected()
            profileStore.profileOf(avatarId)?.interests?.let { return it }
            if (_capabilities.value["AgentProfile"] != null) return null
            requestProfile(avatarId)
            return profileStore.profileOf(avatarId)?.interests
        }
    }

    suspend fun requestPicks(avatarId: Uuid): List<app.linkpoint.core.profile.ProfilePick>? {
        return with(ctx) {
            requireConnected()
            val cap = _capabilities.value["AgentProfile"]
            if (cap != null) {
                profileStore.profileOf(avatarId)?.picks?.let { return it }
                fetchAgentProfile(cap, avatarId) ?: return null
                return profileStore.profileOf(avatarId)?.picks
            }
            val wait =
                picksWaits[avatarId] ?: run {
                    val d = CompletableDeferred<Incoming.AvatarPicks>()
                    picksWaits.putIfAbsent(avatarId, d) ?: d
                }
            circuit!!.send(Messages.avatarPicksRequest(agentId, sessionId, avatarId))
            val reply =
                withTimeoutOrNull(15_000) { wait.await() } ?: run {
                    picksWaits.remove(avatarId)
                    return null
                }
            return reply.picks.map {
                app.linkpoint.core.profile
                    .ProfilePick(it.pickId, it.pickName)
            }
        }
    }

    suspend fun requestPickDetail(
        creatorId: Uuid,
        pickId: Uuid,
    ): app.linkpoint.core.profile.ProfilePickDetail? {
        return with(ctx) {
            requireConnected()
            val wait =
                pickInfoWaits[pickId] ?: run {
                    val d = CompletableDeferred<Incoming.PickInfo>()
                    pickInfoWaits.putIfAbsent(pickId, d) ?: d
                }
            circuit!!.send(Messages.pickInfoRequest(agentId, sessionId, creatorId, pickId))
            val m =
                withTimeoutOrNull(15_000) { wait.await() } ?: run {
                    pickInfoWaits.remove(pickId)
                    return null
                }
            return app.linkpoint.core.profile.ProfilePickDetail(
                m.pickId,
                m.creatorId,
                m.topPick,
                m.parcelId,
                m.name,
                m.desc,
                m.snapshotId,
                m.userName,
                m.originalName,
                m.simName,
                app.linkpoint.core.profile
                    .Vec3d(m.posGlobal[0], m.posGlobal[1], m.posGlobal[2]),
                m.sortOrder,
                m.enabled,
            )
        }
    }

    suspend fun requestClassifieds(avatarId: Uuid): List<app.linkpoint.core.profile.ClassifiedSummary>? {
        return with(ctx) {
            requireConnected()
            val wait =
                classifiedsWaits[avatarId] ?: run {
                    val d = CompletableDeferred<Incoming.AvatarClassifieds>()
                    classifiedsWaits.putIfAbsent(avatarId, d) ?: d
                }
            circuit!!.send(Messages.avatarClassifiedsRequest(agentId, sessionId, avatarId))
            val reply =
                withTimeoutOrNull(15_000) { wait.await() } ?: run {
                    classifiedsWaits.remove(avatarId)
                    return null
                }
            return reply.classifieds.map {
                app.linkpoint.core.profile
                    .ClassifiedSummary(it.classifiedId, it.name)
            }
        }
    }

    suspend fun requestClassifiedDetail(classifiedId: Uuid): app.linkpoint.core.profile.ClassifiedDetail? {
        return with(ctx) {
            requireConnected()
            val wait =
                classifiedInfoWaits[classifiedId] ?: run {
                    val d = CompletableDeferred<Incoming.ClassifiedInfo>()
                    classifiedInfoWaits.putIfAbsent(classifiedId, d) ?: d
                }
            circuit!!.send(Messages.classifiedInfoRequest(agentId, sessionId, classifiedId))
            val m =
                withTimeoutOrNull(15_000) { wait.await() } ?: run {
                    classifiedInfoWaits.remove(classifiedId)
                    return null
                }
            return app.linkpoint.core.profile.ClassifiedDetail(
                m.classifiedId,
                m.creatorId,
                m.creationDate,
                m.expirationDate,
                m.category,
                m.name,
                m.desc,
                m.parcelId,
                m.parentEstate,
                m.snapshotId,
                m.simName,
                app.linkpoint.core.profile
                    .Vec3d(m.posGlobal[0], m.posGlobal[1], m.posGlobal[2]),
                m.parcelName,
                m.classifiedFlags,
                m.priceForListing,
            )
        }
    }

    suspend fun requestNotes(avatarId: Uuid): String? {
        return with(ctx) {
            requireConnected()
            val cap = _capabilities.value["AgentProfile"]
            if (cap != null) {
                profileStore.profileOf(avatarId)?.notes?.let { return it }
                fetchAgentProfile(cap, avatarId) ?: return null
                return profileStore.profileOf(avatarId)?.notes
            }
            val wait =
                notesWaits[avatarId] ?: run {
                    val d = CompletableDeferred<Incoming.AvatarNotes>()
                    notesWaits.putIfAbsent(avatarId, d) ?: d
                }
            circuit!!.send(Messages.avatarNotesRequest(agentId, sessionId, avatarId))
            val reply =
                withTimeoutOrNull(15_000) { wait.await() } ?: run {
                    notesWaits.remove(avatarId)
                    return null
                }
            return reply.notes
        }
    }

    fun updateNotes(
        avatarId: Uuid,
        notes: String,
    ) {
        with(ctx) {
            requireConnected()
            circuit!!.send(Messages.avatarNotesUpdate(agentId, sessionId, avatarId, notes))
            profileStore.putNotes(avatarId, notes.take(65534))
        }
    }

    fun acceptOffer(offer: PendingOffer) {
        with(ctx) {
            requireConnected()
            when (offer) {
                is PendingOffer.Lure -> {
                    teleport.teleportToLure(offer.id, offer.fromName)
                }
                is PendingOffer.Friend -> respondToFriendOffer(offer, accept = true)
                is PendingOffer.Inventory -> acceptInventoryOffer(offer)
                is PendingOffer.GroupInvite -> respondToGroupInvite(offer, accept = true)
                is PendingOffer.ScriptDialog -> respondToScriptDialog(offer, 0)
                is PendingOffer.ScriptPermissions ->
                    circuit!!.send(
                        Messages.scriptAnswerYes(agentId, sessionId, offer.taskId, offer.itemId, offer.questions),
                    )
                is PendingOffer.LoadUrl -> Unit // no wire reply exists; the shell opens the URL
            }
            _offers.update { list -> list.filterNot { it.id == offer.id } }
        }
    }

    fun declineOffer(offer: PendingOffer) {
        with(ctx) {
            requireConnected()
            when (offer) {
                is PendingOffer.Friend -> respondToFriendOffer(offer, accept = false)
                is PendingOffer.Lure ->
                    circuit!!.send(
                        Messages.instantMessage(
                            agentId,
                            sessionId,
                            login!!.fullName,
                            offer.fromId,
                            "",
                            dialog = ImDialog.DENY_TELEPORT,
                            sessionIdForIm = offer.id,
                        ),
                    )
                is PendingOffer.Inventory ->
                    sendInventoryOfferResponse(
                        offer,
                        accept = false,
                        destinationFolderId = null,
                    )
                is PendingOffer.GroupInvite -> respondToGroupInvite(offer, accept = false)
                is PendingOffer.ScriptPermissions ->
                    circuit!!.send(
                        Messages.scriptAnswerYes(agentId, sessionId, offer.taskId, offer.itemId, ScriptPermission.NONE),
                    )
                is PendingOffer.ScriptDialog -> Unit // dismissing a dialog sends nothing (the viewer's ignore path)
                is PendingOffer.LoadUrl -> Unit
            }
            _offers.update { list -> list.filterNot { it.id == offer.id } }
        }
    }

    fun respondToScriptDialog(
        offer: PendingOffer.ScriptDialog,
        buttonIndex: Int,
    ) {
        with(ctx) {
            requireConnected()
            val label = offer.buttons.getOrNull(buttonIndex) ?: return
            circuit!!.send(
                Messages.scriptDialogReply(agentId, sessionId, offer.objectId, offer.chatChannel, buttonIndex, label),
            )
            _offers.update { list -> list.filterNot { it.id == offer.id } }
        }
    }

    fun respondToGroupNoticeAttachment(
        notice: GroupNotice,
        accept: Boolean,
    ) {
        with(ctx) {
            requireConnected()
            val attachment = notice.attachment ?: return
            val destination = if (accept) destinationFolderId(_inventory.value, attachment.assetType) else null
            val bucket = if (accept && destination != null) destination.toRawBytes() else ByteArray(0)
            circuit!!.send(
                Messages.instantMessage(
                    agentId,
                    sessionId,
                    login!!.fullName,
                    notice.groupId,
                    "",
                    dialog = offerResponseDialog(ImDialog.GROUP_NOTICE, accept),
                    sessionIdForIm = notice.id,
                    binaryBucket = bucket,
                ),
            )
            if (accept && destination != null && destination != Uuid.ZERO) {
                scope.launch { runCatching { inventoryDelegate.fetchInventoryFolder(destination) } }
            }
        }
    }

    internal fun acceptInventoryOffer(offer: PendingOffer.Inventory) {
        with(ctx) {
            val destination = destinationFolderId(_inventory.value, offer.assetType) ?: Uuid.ZERO
            sendInventoryOfferResponse(offer, accept = true, destinationFolderId = destination)
            if (destination !=
                Uuid.ZERO
            ) {
                scope.launch { runCatching { inventoryDelegate.fetchInventoryFolder(destination) } }
            }
        }
    }

    internal fun sendInventoryOfferResponse(
        offer: PendingOffer.Inventory,
        accept: Boolean,
        destinationFolderId: Uuid?,
    ) {
        with(ctx) {
            val offerDialog = if (offer.fromTask) ImDialog.TASK_INVENTORY_OFFERED else ImDialog.INVENTORY_OFFERED
            val bucket = if (accept && destinationFolderId != null) destinationFolderId.toRawBytes() else ByteArray(0)
            circuit!!.send(
                Messages.instantMessage(
                    agentId,
                    sessionId,
                    login!!.fullName,
                    offer.fromId,
                    "",
                    dialog = offerResponseDialog(offerDialog, accept),
                    sessionIdForIm = offer.id,
                    binaryBucket = bucket,
                ),
            )
        }
    }

    internal fun respondToFriendOffer(
        offer: PendingOffer.Friend,
        accept: Boolean,
    ) {
        with(ctx) {
            val cards =
                if (accept) {
                    val inv = _inventory.value
                    inv.folders.values
                        .firstOrNull { it.typeDefault == 2 }
                        ?.id ?: inv.rootId ?: Uuid.ZERO
                } else {
                    Uuid.ZERO
                }
            val transactionId = offer.transactionId
            if (transactionId != null || !offer.offline) {
                val txId = transactionId ?: offer.id
                if (accept) {
                    circuit!!.send(Messages.acceptFriendship(agentId, sessionId, txId, cards))
                } else {
                    circuit!!.send(Messages.declineFriendship(agentId, sessionId, txId))
                }
                return
            }
            val cap = _capabilities.value[if (accept) "AcceptFriendship" else "DeclineFriendship"]
            if (cap == null) {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.FRIEND_OFFER_NO_CAP)))
                return
            }
            scope.launch {
                try {
                    val payload =
                        if (accept) {
                            mapOf("agent" to offer.fromId, "folder" to cards)
                        } else {
                            mapOf("agent" to offer.fromId)
                        }
                    val body = Llsd.toXml(payload)
                    val r =
                        http.post(
                            cap,
                            body.encodeToByteArray(),
                            "application/llsd+xml",
                            mapOf(
                                "Accept" to "application/llsd+xml",
                            ),
                            30_000,
                        )
                    val result = if (r.ok) runCatching { Llsd.parseXml(r.body) as? Map<*, *> }.getOrNull() else null
                    if (!r.ok || result?.get("success") == false) {
                        _notices.tryEmit(
                            ViewerNotice.Error(
                                t(
                                    StringKeys.FRIEND_OFFER_REFUSED,
                                    mapOf(
                                        "status" to r.status.toString(),
                                    ),
                                ),
                            ),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _notices.tryEmit(
                        ViewerNotice.Error(
                            t(
                                StringKeys.FRIEND_OFFER_FAILED,
                                mapOf(
                                    "reason" to (e.message ?: ""),
                                ),
                            ),
                        ),
                    )
                }
            }
        }
    }

    internal fun respondToGroupInvite(
        offer: PendingOffer.GroupInvite,
        accept: Boolean,
    ) {
        with(ctx) {
            val transactionId = offer.transactionId
            if (transactionId != null || !offer.offline) {
                circuit!!.send(
                    Messages.instantMessage(
                        agentId,
                        sessionId,
                        "name",
                        offer.fromId,
                        "message",
                        dialog = if (accept) ImDialog.GROUP_INVITATION_ACCEPT else ImDialog.GROUP_INVITATION_DECLINE,
                        sessionIdForIm = transactionId ?: Uuid.ZERO,
                    ),
                )
                return
            }
            val cap = _capabilities.value[if (accept) "AcceptGroupInvite" else "DeclineGroupInvite"]
            if (cap == null) {
                _notices.tryEmit(ViewerNotice.Error(t(StringKeys.GROUP_INVITE_NO_CAP)))
                return
            }
            scope.launch {
                try {
                    val body = Llsd.toXml(mapOf("group" to offer.fromId))
                    val r =
                        http.post(
                            cap,
                            body.encodeToByteArray(),
                            "application/llsd+xml",
                            mapOf(
                                "Accept" to "application/llsd+xml",
                            ),
                            30_000,
                        )
                    val result = if (r.ok) runCatching { Llsd.parseXml(r.body) as? Map<*, *> }.getOrNull() else null
                    if (!r.ok || result?.get("success") == false) {
                        _notices.tryEmit(
                            ViewerNotice.Error(
                                t(
                                    StringKeys.GROUP_INVITE_REFUSED,
                                    mapOf(
                                        "status" to r.status.toString(),
                                    ),
                                ),
                            ),
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _notices.tryEmit(
                        ViewerNotice.Error(
                            t(
                                StringKeys.GROUP_INVITE_FAILED,
                                mapOf(
                                    "reason" to (e.message ?: ""),
                                ),
                            ),
                        ),
                    )
                }
            }
        }
    }
}

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.im.ChatHistoryProtocol
import app.linkpoint.core.im.directConversationId
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.model.GroupChatInvite
import app.linkpoint.core.model.PendingOffer
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.mute.MuteType
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.SimEvent
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies mute enforcement across IM dialogs (28, 7, 22, 32, 38 while preserving 37),
 * ChatterBoxInvitation events, offline message retrieval sequencing, addMute offer/invite
 * purging, and bounded MuteListUpdate Xfer retries.
 */
class MuteEnforcementSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val mutedUser = Uuid(55L, 66L)
    private val mutedGroup = Uuid(77L, 88L)
    private val mutedObject = Uuid(99L, 100L)
    private val mutedOwner = Uuid(101L, 102L)
    private val mutedTask = Uuid(103L, 104L)
    private val unmutedUser = Uuid(201L, 202L)
    private val unmutedGroup = Uuid(203L, 204L)

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54321
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = ConcurrentLinkedQueue<ByteArray>()

        @Volatile private var closed = false

        fun enqueue(bytes: ByteArray) = queue.add(bytes)

        override fun connect(
            host: String,
            port: Int,
        ) = Unit

        override fun send(bytes: ByteArray): Boolean {
            if (closed) return false
            sent.add(bytes.copyOf())
            return true
        }

        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            if (closed) return null
            val next = queue.poll()
            return if (next == null) {
                Thread.sleep(2)
                null
            } else {
                val len = minOf(next.size, buffer.size)
                next.copyInto(buffer, endIndex = len)
                ReceivedDatagram(len, remoteHost, remotePort)
            }
        }

        override fun close() {
            closed = true
        }
    }

    private fun await(
        what: String,
        timeoutMs: Long = 10_000,
        cond: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun packet(
        seq: Int,
        id: Int,
        body: ByteArray,
    ) = PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

    private fun sentPackets(
        socket: ScriptedSocket,
        id: Int,
    ) = socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

    private fun newSession(
        scope: CoroutineScope,
        socket: ScriptedSocket,
        http: FakeHttp = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
    ): ViewerSession {
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
    }

    private suspend fun connect(
        session: ViewerSession,
        socket: ScriptedSocket,
        seed: String = "",
        muteLoaded: Boolean = true,
    ): Int {
        var seq = 0
        socket.enqueue(
            packet(
                ++seq,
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
        if (muteLoaded) {
            socket.enqueue(packet(++seq, Msg.UseCachedMuteList, WireWriter().uuid(agent).toByteArray()))
        }
        session.connect(
            LoginResult(
                agentId = agent.toString(),
                sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(),
                circuitCode = 4242,
                simIp = "127.0.0.1",
                simPort = 9000,
                seedCapability = seed,
                firstName = "Linkpoint",
                lastName = "Tester",
                regionX = 0,
                regionY = 0,
                message = "",
                buddies = emptyList(),
                inventoryRootId = null,
                mfaHash = null,
                raw = emptyMap(),
            ),
        )
        if (muteLoaded) {
            await("mute list loaded") { session.muteStore.loaded.value }
        }
        return seq
    }

    private fun im(
        dialog: Int,
        from: Uuid,
        fromName: String,
        text: String,
        bucket: ByteArray = ByteArray(0),
    ) = Incoming.InstantMessage(
        fromGroup = dialog == 7 || dialog == 32 || dialog == 37,
        fromAgentId = from,
        toAgentId = agent,
        regionId = Uuid.ZERO,
        position = floatArrayOf(0f, 0f, 0f),
        offline = 0,
        dialog = dialog,
        sessionId = Uuid.random(),
        timestamp = 1_700_000_000L,
        fromName = fromName,
        message = text,
        binaryBucket = bucket,
    )

    private fun imInviteEvent(
        fromId: Uuid,
        fromName: String,
        chatSessionId: Uuid,
    ) = SimEvent(
        "ChatterBoxInvitation",
        mapOf(
            "instantmessage" to
                mapOf(
                    "message_params" to
                        mapOf(
                            "from_id" to fromId,
                            "from_name" to fromName,
                            "id" to chatSessionId,
                            "message" to "Join chat",
                        ),
                ),
        ),
    )

    private fun offlineMsgMap(
        from: Uuid,
        fromName: String,
        text: String,
    ): Map<String, Any?> =
        mapOf(
            "from_agent_id" to from,
            "from_agent_name" to fromName,
            "to_agent_id" to agent,
            "region_id" to Uuid.ZERO,
            "dialog" to ImDialog.MESSAGE_FROM_AGENT,
            "transaction-id" to Messages.imSessionId(agent, from),
            "timestamp" to 1_700_000_000,
            "message" to text,
            "local_x" to 0.0,
            "local_y" to 0.0,
            "local_z" to 0.0,
        )

    private fun chatHistoryHttp(): FakeHttp {
        val conversation = directConversationId(agent, unmutedUser)
        val seedXml =
            Llsd
                .toXml(
                    mapOf(
                        "EventQueueGet" to "http://eq",
                        ChatHistoryProtocol.LIST_CAP to "http://conversations",
                        ChatHistoryProtocol.HISTORY_CAP to "http://history",
                    ),
                ).encodeToByteArray()
        val convXml =
            Llsd
                .toXml(
                    listOf(
                        mapOf(
                            "conversation_type" to "direct",
                            "conversation_id" to conversation,
                            "other_participant_id" to unmutedUser.toString(),
                            "last_msg_id" to "b3062000-ebbf-11f1-8000-000000000001",
                        ),
                    ),
                ).encodeToByteArray()
        return FakeHttp { url, _ ->
            when (url) {
                "http://seed" -> HttpResponse(200, seedXml)
                "http://conversations" -> HttpResponse(200, convXml)
                else -> HttpResponse(200, ByteArray(0))
            }
        }
    }

    @Test
    fun onInstantMessageDropsMutedDialogs28_7_22_32_38AndKeepsDialog37() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)

            session.muteStore.replaceAll(
                listOf(
                    MuteEntry(MuteType.RESIDENT, mutedUser, "Muted User", 0),
                    MuteEntry(MuteType.GROUP, mutedGroup, "Muted Group", 0),
                ),
            )
            val urlBucket = "https://example.com/offer\u0000".encodeToByteArray()
            val d = session.ctx.dispatch
            d.onInstantMessage(im(28, mutedUser, "Muted User", "Visit", urlBucket))
            d.onInstantMessage(im(7, mutedGroup, "Muted Group", "Vote"))
            d.onInstantMessage(im(22, mutedUser, "Muted User", "Come here"))
            d.onInstantMessage(im(32, mutedGroup, "Poster", "Muted Subject|Muted Body"))
            d.onInstantMessage(im(38, mutedUser, "Muted User", "Be my friend"))

            assertTrue("muted dialogs must not queue offers", session.offers.value.isEmpty())
            assertTrue(
                "muted notice must not enter groupStore",
                session.groupStore.notices.value
                    .isEmpty(),
            )
            assertTrue("muted dialogs must not emit system lines", session.chat.value.isEmpty())

            // Dialog 37 (explicit GroupNoticeRequest reply) must not be suppressed.
            val reqNotice = im(37, mutedGroup, "Poster", "Stored Subject|Stored Body")
            d.onInstantMessage(reqNotice)
            assertTrue(
                session.groupStore.notices.value
                    .containsKey(reqNotice.sessionId),
            )

            scope.cancel()
        }

    @Test
    fun onInstantMessageDeliversUnmutedDialogs28_7_22_32_38() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)

            val urlBucket = "https://example.com/offer\u0000".encodeToByteArray()
            val d = session.ctx.dispatch
            d.onInstantMessage(im(28, unmutedUser, "Nice User", "Check this out", urlBucket))
            d.onInstantMessage(im(7, unmutedGroup, "Nice Group", "Open vote"))
            d.onInstantMessage(im(22, unmutedUser, "Nice User", "Join me"))
            val noticeIm = im(32, unmutedGroup, "Poster", "Nice Subject|Nice Body")
            d.onInstantMessage(noticeIm)
            d.onInstantMessage(im(38, unmutedUser, "Nice User", "Add me"))

            assertEquals(3, session.offers.value.size)
            assertTrue(session.offers.value.any { it is PendingOffer.LoadUrl && it.fromId == unmutedUser })
            assertTrue(session.offers.value.any { it is PendingOffer.Lure && it.fromId == unmutedUser })
            assertTrue(session.offers.value.any { it is PendingOffer.Friend && it.fromId == unmutedUser })
            assertTrue(
                session.groupStore.notices.value
                    .containsKey(noticeIm.sessionId),
            )
            assertEquals(5, session.chat.value.count { it.kind == ChatKind.SYSTEM })

            scope.cancel()
        }

    @Test
    fun chatterBoxInvitationDropsMutedSendersAndGroupsBeforeMutatingGroupStore() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)

            session.muteStore.replaceAll(
                listOf(
                    MuteEntry(MuteType.RESIDENT, mutedUser, "Muted User", 0),
                    MuteEntry(MuteType.BY_NAME, Uuid.ZERO, "Name Muted", 0),
                    MuteEntry(MuteType.GROUP, mutedGroup, "Muted Group", 0),
                ),
            )

            val d = session.ctx.dispatch
            d.onEvent(imInviteEvent(mutedUser, "Muted User", unmutedGroup))
            d.onEvent(imInviteEvent(unmutedUser, "Name Muted", unmutedGroup))
            d.onEvent(imInviteEvent(unmutedUser, "Nice User", mutedGroup))
            assertTrue(
                "muted invitations must not enter invites",
                session.groupStore.invites.value
                    .isEmpty(),
            )
            assertTrue("muted invitations must not emit system lines", session.chat.value.isEmpty())

            d.onEvent(imInviteEvent(unmutedUser, "Nice User", unmutedGroup))
            assertEquals(1, session.groupStore.invites.value.size)
            assertEquals(
                unmutedGroup,
                session.groupStore.invites.value
                    .first()
                    .sessionId,
            )
            assertEquals(1, session.chat.value.count { it.kind == ChatKind.SYSTEM })

            scope.cancel()
        }

    @Test
    fun retrieveOfflineMessagesWaitsForMuteListBeforeCallingReadOfflineMsgs() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val backlog =
                Llsd
                    .toXml(
                        listOf(
                            listOf(
                                offlineMsgMap(mutedUser, "Muted User", "muted offline msg"),
                                offlineMsgMap(unmutedUser, "Nice User", "legit offline msg"),
                            ),
                        ),
                    ).encodeToByteArray()
            val seedXml =
                Llsd
                    .toXml(
                        mapOf(
                            "EventQueueGet" to "http://eq",
                            "ReadOfflineMsgs" to "http://offline",
                            "AcceptFriendship" to "http://af",
                            "AcceptGroupInvite" to "http://agi",
                        ),
                    ).encodeToByteArray()
            val http =
                FakeHttp { url, _ ->
                    when (url) {
                        "http://seed" -> HttpResponse(200, seedXml)
                        "http://offline" -> HttpResponse(200, backlog)
                        else -> HttpResponse(200, ByteArray(0))
                    }
                }
            val session = newSession(scope, socket, http)
            assertEquals(20_000L, session.ctx.muteListLoadTimeoutMs)
            connect(session, socket, seed = "http://seed", muteLoaded = false)

            await("caps settled") { session.capabilities.value.containsKey("ReadOfflineMsgs") }
            Thread.sleep(200)
            assertFalse(http.requests.any { it.first == "http://offline" })
            assertTrue(sentPackets(socket, Msg.RetrieveInstantMessages).isEmpty())

            session.muteStore.replaceAll(listOf(MuteEntry(MuteType.RESIDENT, mutedUser, "Muted User", 0)))
            await("legit offline msg delivered") { session.chat.value.any { it.text == "legit offline msg" } }
            assertTrue(session.chat.value.none { it.text == "muted offline msg" })

            scope.cancel()
        }

    @Test
    fun retrieveOfflineMessagesFallsBackAfterTimeoutWhenMuteListNeverLoads() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            session.ctx.muteListLoadTimeoutMs = 150L
            connect(session, socket, seed = "", muteLoaded = false)

            await("legacy retrieval sent after mute wait timeout") {
                sentPackets(socket, Msg.RetrieveInstantMessages).isNotEmpty()
            }
            scope.cancel()
        }

    private fun sampleMutedOffers(): List<PendingOffer> =
        listOf(
            PendingOffer.Lure(Uuid.random(), mutedUser, "Muted User", "lure"),
            PendingOffer.Friend(Uuid.random(), mutedUser, "Muted User", "friend"),
            PendingOffer.Inventory(Uuid.random(), mutedUser, "Muted User", "item", 0, Uuid.random(), false),
            PendingOffer.Inventory(Uuid.random(), unmutedUser, "Nice User", "obj", 0, mutedObject, false),
            PendingOffer.GroupInvite(Uuid.random(), mutedGroup, "Inviter", "join", 0, Uuid.random(), null, false),
            PendingOffer.ScriptDialog(
                Uuid.random(),
                unmutedUser,
                "Noisy Box",
                "dialog",
                mutedObject,
                unmutedUser,
                1,
                listOf("OK"),
            ),
            PendingOffer.ScriptDialog(
                Uuid.random(),
                unmutedUser,
                "Owner Box",
                "dialog",
                Uuid.random(),
                mutedOwner,
                1,
                listOf("OK"),
            ),
            PendingOffer.ScriptPermissions(
                Uuid.random(),
                unmutedUser,
                "Perm Script",
                "owner",
                mutedTask,
                Uuid.random(),
                1,
                Uuid.ZERO,
            ),
            PendingOffer.LoadUrl(
                Uuid.random(),
                unmutedUser,
                "Url Box",
                "open",
                "https://example.com",
                mutedObject,
                false,
            ),
            PendingOffer.LoadUrl(
                Uuid.random(),
                unmutedUser,
                "Spam By Name",
                "open",
                "https://example.com",
                null,
                false,
            ),
        )

    @Test
    fun addMutePurgesAllMatchingPendingOffersAndGroupChatInvites() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)

            val keepLure = PendingOffer.Lure(Uuid.random(), unmutedUser, "Nice User", "come over")
            session.ctx._offers.update { listOf(keepLure) + sampleMutedOffers() }

            val keepInvite = GroupChatInvite(unmutedGroup, unmutedUser, "Nice User", "chat")
            session.groupStore.applyInvitation(keepInvite)
            session.groupStore.applyInvitation(GroupChatInvite(Uuid.random(), mutedUser, "Muted User", "chat"))
            session.groupStore.applyInvitation(GroupChatInvite(Uuid.random(), unmutedUser, "Spam By Name", "chat"))
            session.groupStore.applyInvitation(GroupChatInvite(mutedGroup, unmutedUser, "Nice User", "chat"))

            session.addMute(MuteType.RESIDENT, mutedUser, "Muted User")
            session.addMute(MuteType.GROUP, mutedGroup, "Muted Group")
            session.addMute(MuteType.OBJECT, mutedObject, "Noisy Box")
            session.addMute(MuteType.RESIDENT, mutedOwner, "Muted Owner")
            session.addMute(MuteType.OBJECT, mutedTask, "Perm Script")
            session.addMute(MuteType.BY_NAME, Uuid.ZERO, "Spam By Name")

            assertEquals(listOf(keepLure), session.offers.value)
            assertEquals(listOf(keepInvite), session.groupStore.invites.value)
            scope.cancel()
        }

    @Test
    fun muteListXferAbortAndTruncatedPacketRetryAndMarkLoadedOnSuccess() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            session.ctx.muteListRetryInitialBackoffMs = 20L
            var seq = connect(session, socket, muteLoaded = false)

            await("initial MuteListRequest") { sentPackets(socket, Msg.MuteListRequest).size == 1 }

            // Attempt 1: XferAborted.
            socket.enqueue(packet(++seq, Msg.MuteListUpdate, WireWriter().uuid(agent).str1("mutes1").toByteArray()))
            await("first RequestXfer") { sentPackets(socket, Msg.RequestXfer).size == 1 }
            val xferId1 = WireReader(sentPackets(socket, Msg.RequestXfer)[0].body).u64().toULong()
            socket.enqueue(packet(++seq, Msg.AbortXfer, WireWriter().u64(xferId1.toLong()).u32(1).toByteArray()))
            await("retry 1 MuteListRequest") { sentPackets(socket, Msg.MuteListRequest).size == 2 }
            assertFalse(session.muteStore.loaded.value)

            // Attempt 2: truncated packet 0 (< 4 bytes).
            socket.enqueue(packet(++seq, Msg.MuteListUpdate, WireWriter().uuid(agent).str1("mutes2").toByteArray()))
            await("second RequestXfer") { sentPackets(socket, Msg.RequestXfer).size == 2 }
            val xferId2 = WireReader(sentPackets(socket, Msg.RequestXfer)[1].body).u64().toULong()
            socket.enqueue(
                packet(
                    ++seq,
                    Msg.SendXferPacket,
                    WireWriter()
                        .u64(xferId2.toLong())
                        .u32(0x80000000L)
                        .bin2(byteArrayOf(1, 2))
                        .toByteArray(),
                ),
            )
            await("retry 2 MuteListRequest") { sentPackets(socket, Msg.MuteListRequest).size == 3 }
            assertFalse(session.muteStore.loaded.value)

            // Attempt 3 succeeds.
            socket.enqueue(packet(++seq, Msg.MuteListUpdate, WireWriter().uuid(agent).str1("mutes3").toByteArray()))
            await("third RequestXfer") { sentPackets(socket, Msg.RequestXfer).size == 3 }
            val xferId3 = WireReader(sentPackets(socket, Msg.RequestXfer)[2].body).u64().toULong()
            val file = "1 $mutedUser Muted User|0\n".encodeToByteArray()
            val payload = ByteArray(4) { (file.size ushr (8 * it)).toByte() } + file
            socket.enqueue(
                packet(
                    ++seq,
                    Msg.SendXferPacket,
                    WireWriter()
                        .u64(xferId3.toLong())
                        .u32(0x80000000L)
                        .bin2(payload)
                        .toByteArray(),
                ),
            )

            await("mute list loaded after retry") { session.muteStore.loaded.value }
            assertEquals(1, session.muteStore.entries.value.size)
            assertEquals(0, session.ctx.muteListXferRetries)
            assertTrue(session.chat.value.isEmpty())
            scope.cancel()
        }

    @Test
    fun muteListXferExhaustingRetriesEmitsSystemNoticeAndKeepsChatSyncFailClosed() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http = chatHistoryHttp()
            val session = newSession(scope, socket, http)
            session.ctx.muteListRetryInitialBackoffMs = 15L
            var seq = connect(session, socket, seed = "http://seed", muteLoaded = false)

            for (attempt in 1..4) {
                await("MuteListRequest #$attempt") { sentPackets(socket, Msg.MuteListRequest).size == attempt }
                socket.enqueue(
                    packet(++seq, Msg.MuteListUpdate, WireWriter().uuid(agent).str1("mutes-$attempt").toByteArray()),
                )
                await("RequestXfer #$attempt") { sentPackets(socket, Msg.RequestXfer).size == attempt }
                val xferId = WireReader(sentPackets(socket, Msg.RequestXfer)[attempt - 1].body).u64().toULong()
                socket.enqueue(packet(++seq, Msg.AbortXfer, WireWriter().u64(xferId.toLong()).u32(1).toByteArray()))
            }

            await("plain-language mute list failure system notice") {
                session.chat.value.any {
                    it.kind == ChatKind.SYSTEM && it.text.contains("mute list", ignoreCase = true)
                }
            }
            Thread.sleep(100)
            assertEquals(4, sentPackets(socket, Msg.MuteListRequest).size)
            assertFalse(session.muteStore.loaded.value)

            session.ctx.social.syncChatHistoryResident(unmutedUser)
            assertFalse(http.requests.any { it.first == "http://history" || it.first == "http://conversations" })

            session.logout()
            assertEquals(0, session.ctx.muteListXferRetries)
            assertEquals(null, session.ctx.muteListRetryJob)
            scope.cancel()
        }
}

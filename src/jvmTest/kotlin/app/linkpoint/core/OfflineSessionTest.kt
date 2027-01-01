package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.i18n.StringsTable
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * U-19 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): at login the session asks once for its
 * offline IMs — over UDP (RetrieveInstantMessages) when the region
 * offers no ReadOfflineMsgs capability, over the capability when it
 * offers the whole trio (ReadOfflineMsgs + AcceptFriendship +
 * AcceptGroupInvite), and back over UDP when the capability fails.
 * Stored messages land in the chat model marked offline with their
 * original send timestamps and count as unread; live messages keep
 * their arrival stamps and no offline mark.
 */
class OfflineSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val friend = Uuid(55L, 66L)
    private val stranger = Uuid(77L, 88L)
    private val pair = Messages.imSessionId(agent, friend)
    private val strangerPair = Messages.imSessionId(agent, stranger)
    private val sentAt = 1_700_000_000L

    /** An inbound ImprovedInstantMessage in template order, with the offline byte and timestamp set. */
    @Suppress("LongParameterList")
    private fun imPacket(
        seq: Int,
        from: Uuid,
        fromName: String,
        offline: Int,
        timestamp: Long,
        text: String,
    ) = packet(
        seq,
        Msg.ImprovedInstantMessage,
        WireWriter()
            .uuid(from)
            .uuid(sessionId)
            .bool(false)
            .uuid(agent)
            .u32(0)
            .uuid(Uuid.ZERO)
            .vec3(0f, 0f, 0f)
            .u8(offline)
            .u8(ImDialog.MESSAGE_FROM_AGENT)
            .uuid(Messages.imSessionId(agent, from))
            .u32(timestamp)
            .str1(fromName)
            .str2(text)
            .bin2(ByteArray(0))
            .u32(0)
            .toByteArray(),
    )

    @Test fun legacyRetrievalAndOfflineMarking() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) })
            var seq =
                connect(
                    session,
                    socket,
                    agent,
                    sessionId,
                    ConnectOptions(preConnectPackets = listOf(useCachedMuteListPacket(agent))),
                )

            // No seed capability → the legacy request goes out, exactly once.
            await("legacy retrieval sent") { sentPackets(socket, Msg.RetrieveInstantMessages).isNotEmpty() }
            Thread.sleep(300)
            assertEquals(1, sentPackets(socket, Msg.RetrieveInstantMessages).size)

            // A stored message comes back as an ordinary IM with the
            // offline byte set and its original timestamp: the chat entry
            // keeps both, and the conversation accrues unread.
            socket.enqueue(
                imPacket(++seq, friend, "Buddy Friend", offline = 1, timestamp = sentAt, text = "while you were out"),
            )
            await("offline message delivered") { session.chat.value.any { it.text == "while you were out" } }
            val stored = session.chat.value.first { it.text == "while you were out" }
            assertTrue(stored.offline)
            assertEquals(sentAt * 1000, stored.timestampMs)
            assertEquals(1, session.unreadCount(pair))

            // A live message from the same friend is stamped on arrival
            // and carries no offline mark.
            val before = System.currentTimeMillis()
            socket.enqueue(imPacket(++seq, friend, "Buddy Friend", offline = 0, timestamp = 0, text = "live now"))
            await("live message delivered") { session.chat.value.any { it.text == "live now" } }
            val live = session.chat.value.first { it.text == "live now" }
            assertFalse(live.offline)
            assertTrue(live.timestampMs >= before)
            assertEquals(2, session.unreadCount(pair))

            scope.cancel()
        }

    /** The capability trio on the seed; the offline cap answers per [offlineReply]. */
    private fun capHttp(offlineReply: HttpResponse): FakeHttp =
        FakeHttp { url, _ ->
            when (url) {
                "http://seed" ->
                    HttpResponse(
                        200,
                        Llsd
                            .toXml(
                                mapOf(
                                    "EventQueueGet" to "http://eq",
                                    "ReadOfflineMsgs" to "http://offline",
                                    "AcceptFriendship" to "http://af",
                                    "AcceptGroupInvite" to "http://agi",
                                ),
                            ).encodeToByteArray(),
                    )
                "http://offline" -> offlineReply
                else -> HttpResponse(200, ByteArray(0))
            }
        }

    private fun storedMsg(
        from: Uuid,
        fromName: String,
        session: Uuid,
        text: String,
    ): Map<String, Any?> =
        mapOf(
            "from_agent_id" to from,
            "from_agent_name" to fromName,
            "to_agent_id" to agent,
            "region_id" to Uuid.ZERO,
            "dialog" to ImDialog.MESSAGE_FROM_AGENT,
            "transaction-id" to session,
            "timestamp" to sentAt.toInt(),
            "message" to text,
            "local_x" to 0.0,
            "local_y" to 0.0,
            "local_z" to 0.0,
        )

    @Test fun capabilityPathDeliversWithoutTheLegacyRequest() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val backlog =
                Llsd
                    .toXml(
                        listOf(
                            listOf(
                                storedMsg(friend, "Buddy Friend", pair, "cap one"),
                                storedMsg(stranger, "Stranger Danger", strangerPair, "cap two"),
                            ),
                        ),
                    ).encodeToByteArray()
            val http = capHttp(HttpResponse(200, backlog))
            val session = newSession(scope, socket, http)
            connect(
                session,
                socket,
                agent,
                sessionId,
                ConnectOptions(
                    seedCapability = "http://seed",
                    preConnectPackets = listOf(useCachedMuteListPacket(agent)),
                ),
            )

            await("cap backlog delivered") { session.chat.value.count { it.offline } == 2 }
            val one = session.chat.value.first { it.text == "cap one" }
            assertEquals(sentAt * 1000, one.timestampMs)
            assertEquals(1, session.unreadCount(pair))
            assertEquals(1, session.unreadCount(strangerPair))
            assertTrue(http.requests.any { it.first == "http://offline" })

            // The legacy request must not follow a successful cap retrieval.
            Thread.sleep(300)
            assertTrue(sentPackets(socket, Msg.RetrieveInstantMessages).isEmpty())

            scope.cancel()
        }

    @Test fun capabilityFailureFallsBackToTheLegacyRequest() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, capHttp(HttpResponse(500, ByteArray(0))))
            connect(
                session,
                socket,
                agent,
                sessionId,
                ConnectOptions(
                    seedCapability = "http://seed",
                    preConnectPackets = listOf(useCachedMuteListPacket(agent)),
                ),
            )

            await("legacy fallback sent") { sentPackets(socket, Msg.RetrieveInstantMessages).isNotEmpty() }
            assertTrue(session.chat.value.isEmpty())

            scope.cancel()
        }

    @Test fun mixedOfflineBatchDeliversValidMessagesAndEmitsNoticeWithoutUdpFallback() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val malformed = storedMsg(friend, "Broken", pair, "bad").toMutableMap().apply { remove("from_agent_id") }
            val backlog =
                Llsd
                    .toXml(
                        mapOf(
                            "messages" to
                                listOf(
                                    storedMsg(friend, "Buddy Friend", pair, "valid one"),
                                    malformed,
                                    storedMsg(stranger, "Stranger Danger", strangerPair, "valid two"),
                                    "not-a-map",
                                    storedMsg(friend, "Buddy Friend", pair, "valid three"),
                                ),
                        ),
                    ).encodeToByteArray()
            val http = capHttp(HttpResponse(200, backlog))
            val session = newSession(scope, socket, http)
            val notices = CopyOnWriteArrayList<ViewerNotice>()
            scope.launch(start = CoroutineStart.UNDISPATCHED) { session.notices.collect { notices += it } }
            connect(
                session,
                socket,
                agent,
                sessionId,
                ConnectOptions(
                    seedCapability = "http://seed",
                    preConnectPackets = listOf(useCachedMuteListPacket(agent)),
                ),
            )

            await("three valid offline messages delivered") { session.chat.value.count { it.offline } == 3 }
            assertEquals(
                listOf("valid one", "valid two", "valid three"),
                session.chat.value
                    .filter { it.offline }
                    .map { it.text },
            )
            await("skipped notice emitted") { notices.filterIsInstance<ViewerNotice.Error>().isNotEmpty() }
            assertEquals(
                StringsTable.text(StringKeys.OFFLINE_MESSAGES_SKIPPED, "en", mapOf("count" to "2")),
                notices.filterIsInstance<ViewerNotice.Error>().first().text,
            )

            // HTTP 200 already drained the server queue — do not send legacy UDP RetrieveInstantMessages.
            Thread.sleep(300)
            assertTrue(sentPackets(socket, Msg.RetrieveInstantMessages).isEmpty())

            scope.cancel()
        }

    @Test fun undecodableOkResponseDoesNotFallBackToUdpAndEmitsNotice() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http = capHttp(HttpResponse(200, "not-valid-llsd".encodeToByteArray()))
            val session = newSession(scope, socket, http)
            val notices = CopyOnWriteArrayList<ViewerNotice>()
            scope.launch(start = CoroutineStart.UNDISPATCHED) { session.notices.collect { notices += it } }
            connect(
                session,
                socket,
                agent,
                sessionId,
                ConnectOptions(
                    seedCapability = "http://seed",
                    preConnectPackets = listOf(useCachedMuteListPacket(agent)),
                ),
            )

            await("undecodable notice emitted") { notices.filterIsInstance<ViewerNotice.Error>().isNotEmpty() }
            assertEquals(
                StringsTable.text(StringKeys.OFFLINE_MESSAGES_UNDECODABLE, "en"),
                notices.filterIsInstance<ViewerNotice.Error>().first().text,
            )
            Thread.sleep(300)
            assertTrue(sentPackets(socket, Msg.RetrieveInstantMessages).isEmpty())

            scope.cancel()
        }
}

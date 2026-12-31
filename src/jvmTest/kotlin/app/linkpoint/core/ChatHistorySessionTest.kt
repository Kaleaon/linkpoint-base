package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.im.ChatHistoryProtocol
import app.linkpoint.core.im.directConversationId
import app.linkpoint.core.im.parseTimeUuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.mute.MuteType
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-54 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): with both history caps offered, the
 * once-per-login sync lists the conversation, pages the whole
 * history down to an empty terminal page, and lands the rows in the
 * store; the stitched view interleaves them with live messages and
 * a live echo of a service row dedups away; without the caps
 * nothing is fetched; a muted resident never syncs.
 *
 * The client paces requests 2.1 s apart, so the full pass takes a
 * few seconds of real time — the waits below allow 30 s.
 */
class ChatHistorySessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val friend = Uuid(55L, 66L)
    private val conversation = directConversationId(agent, friend)

    private val newestId = "b3062000-ebbf-11f1-8000-000000000001"
    private val middleId = "b26d8980-ebbf-11f1-8000-000000000001"
    private val olderId = "b1d4f300-ebbf-11f1-8000-000000000001"

    // Service times relative to the run, so the live echo (stamped on
    // arrival) sorts after them: the newest row is 10 s ago, then one
    // row a second older each. The msg_id ticks stay fixed — the
    // viewer never cross-checks them against created_at.
    private val newestAt = System.currentTimeMillis() / 1000 - 10
    private val middleAt = newestAt - 1
    private val olderAt = newestAt - 2

    private fun iso(ts: Long): String =
        java.time.Instant
            .ofEpochSecond(ts)
            .toString()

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

    private fun rowMap(
        msgId: String,
        createdAt: String,
    ): Map<String, Any?> =
        mapOf(
            "conversation_id" to conversation,
            "msg_id" to msgId,
            "from_id" to friend.toString(),
            "from_name" to "Buddy Friend",
            "message" to "hello",
            "dialog" to 0,
            "created_at" to createdAt,
        )

    private fun pageBody(
        rows: List<Map<String, Any?>>,
        beforeMsgId: String?,
    ): ByteArray =
        Llsd
            .toXml(
                if (beforeMsgId == null) {
                    mapOf("conversation_id" to conversation, "limit" to 100, "messages" to rows)
                } else {
                    mapOf(
                        "conversation_id" to conversation,
                        "limit" to 100,
                        "before_msg_id" to beforeMsgId,
                        "messages" to rows,
                    )
                },
            ).encodeToByteArray()

    private fun capHttp(): FakeHttp =
        FakeHttp { url, body ->
            when (url) {
                "http://seed" ->
                    HttpResponse(
                        200,
                        Llsd
                            .toXml(
                                mapOf(
                                    "EventQueueGet" to "http://eq",
                                    ChatHistoryProtocol.LIST_CAP to "http://conversations",
                                    ChatHistoryProtocol.HISTORY_CAP to "http://history",
                                ),
                            ).encodeToByteArray(),
                    )
                "http://conversations" ->
                    HttpResponse(
                        200,
                        Llsd
                            .toXml(
                                listOf(
                                    mapOf(
                                        "conversation_type" to "direct",
                                        "conversation_id" to conversation,
                                        "other_participant_id" to friend.toString(),
                                        "last_msg_id" to newestId,
                                    ),
                                ),
                            ).encodeToByteArray(),
                    )
                "http://history" ->
                    HttpResponse(
                        200,
                        when {
                            body.contains(olderId) -> pageBody(emptyList(), olderId)
                            body.contains(middleId) -> pageBody(listOf(rowMap(olderId, iso(olderAt))), middleId)
                            else ->
                                pageBody(
                                    listOf(rowMap(newestId, iso(newestAt)), rowMap(middleId, iso(middleAt))),
                                    null,
                                )
                        },
                    )
                else -> HttpResponse(200, ByteArray(0))
            }
        }

    @Test fun capsPresentListsAndPagesHistoryIntoTheStore() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http = capHttp()
            val session = newSession(scope, socket, http)
            var seq =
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

            await("history list fetched", timeoutMs = 30_000L) {
                http.requests.any { it.first == "http://conversations" }
            }
            await("history rows landed", timeoutMs = 30_000L) {
                session.chatHistoryStore.rowsFor(friend).size == 3
            }
            val rows = session.chatHistoryStore.rowsFor(friend)
            assertEquals(listOf(newestId, middleId, olderId), rows.map { it.msgId })
            assertFalse(session.chatHistoryStore.needsSync(friend))
            assertEquals(parseTimeUuid(newestId), session.chatHistoryStore.latestServiceKey(friend))
            // The stitched view shows the three rows oldest-first, all marked history.
            val stitched = session.chatHistoryEntries(friend)
            assertEquals(3, stitched.size)
            assertTrue(stitched.all { it.history })
            assertEquals(listOf(olderAt, middleAt, newestAt), stitched.map { it.timestampMs / 1000 })

            // A live echo of the newest row dedups away: the stitched
            // view keeps one line, and it is the live one. The packet
            // carries the newest row's own send time, so the receipt
            // window matches exactly.
            socket.enqueue(imPacket(++seq, friend, "Buddy Friend", 0, newestAt, "hello"))
            await("live echo delivered", timeoutMs = 30_000L) {
                session.chat.value.any { it.text == "hello" && !it.history }
            }
            await("live occurrence recorded", timeoutMs = 30_000L) {
                session.chatHistoryStore
                    .historyFor(friend)
                    ?.live
                    ?.isNotEmpty() == true
            }
            val stitchedAfter = session.chatHistoryEntries(friend)
            assertEquals(3, stitchedAfter.size)
            assertTrue(stitchedAfter[0].history)
            assertTrue(stitchedAfter[1].history)
            assertFalse(stitchedAfter[2].history)
            assertEquals("hello", stitchedAfter[2].text)
            assertEquals(ChatKind.IM, stitchedAfter[2].kind)

            scope.cancel()
        }

    @Test fun capsAbsentFetchesNothing() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }
            val session = newSession(scope, socket, http)
            connect(
                session,
                socket,
                agent,
                sessionId,
                ConnectOptions(
                    preConnectPackets = listOf(useCachedMuteListPacket(agent)),
                ),
            )
            Thread.sleep(3000)
            assertFalse(http.requests.any { it.first == "http://conversations" || it.first == "http://history" })
            assertTrue(
                session.chatHistoryStore.histories.value
                    .isEmpty(),
            )
            scope.cancel()
        }

    @Test fun mutedResidentNeverSyncs() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http = capHttp()
            val session = newSession(scope, socket, http)
            connect(session, socket, agent, sessionId, ConnectOptions(seedCapability = "http://seed"))
            // The friend is fully muted before the sync's mute-list wait resolves.
            session.muteStore.replaceAll(listOf(MuteEntry(MuteType.RESIDENT, friend, "Buddy Friend", 0)))
            Thread.sleep(8000)
            assertFalse(http.requests.any { it.first == "http://history" })
            assertTrue(session.chatHistoryStore.rowsFor(friend).isEmpty())
            scope.cancel()
        }

    @Test fun interruptedMultiPageSyncFlushesStagedRowsAndKeepsNeedsSync() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            var firstPageSeenInStoreBeforeSecondPage = false
            lateinit var session: ViewerSession
            val http =
                FakeHttp { url, body ->
                    when (url) {
                        "http://seed" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        mapOf(
                                            "EventQueueGet" to "http://eq",
                                            ChatHistoryProtocol.LIST_CAP to "http://conversations",
                                            ChatHistoryProtocol.HISTORY_CAP to "http://history",
                                        ),
                                    ).encodeToByteArray(),
                            )
                        "http://conversations" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        listOf(
                                            mapOf(
                                                "conversation_type" to "direct",
                                                "conversation_id" to conversation,
                                                "other_participant_id" to friend.toString(),
                                                "last_msg_id" to newestId,
                                            ),
                                        ),
                                    ).encodeToByteArray(),
                            )
                        "http://history" ->
                            when {
                                body.contains(olderId) -> HttpResponse(500, ByteArray(0))
                                body.contains(middleId) -> {
                                    // Page 1 must already be applied to the store before page 2 is fetched.
                                    firstPageSeenInStoreBeforeSecondPage =
                                        session.chatHistoryStore.rowsFor(friend).map { it.msgId } ==
                                        listOf(newestId, middleId)
                                    HttpResponse(200, pageBody(listOf(rowMap(olderId, iso(olderAt))), middleId))
                                }
                                else ->
                                    HttpResponse(
                                        200,
                                        pageBody(
                                            listOf(rowMap(newestId, iso(newestAt)), rowMap(middleId, iso(middleAt))),
                                            null,
                                        ),
                                    )
                            }
                        else -> HttpResponse(200, ByteArray(0))
                    }
                }
            val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
            session = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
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

            await("interrupted sync finished", timeoutMs = 30_000L) {
                val h = session.chatHistoryStore.historyFor(friend)
                h != null && h.rows.size == 3 && !h.syncing
            }

            assertTrue(
                "first page should be applied immediately before subsequent pages",
                firstPageSeenInStoreBeforeSecondPage,
            )
            assertEquals(
                listOf(newestId, middleId, olderId),
                session.chatHistoryStore.rowsFor(friend).map { it.msgId },
            )
            assertFalse(session.chatHistoryStore.historyFor(friend)!!.syncing)
            // Page 3 failed before a terminal page was reached, so coveredToken was not updated.
            assertEquals(null, session.chatHistoryStore.historyFor(friend)?.coveredToken)
            // Newest row equals newestId, so advertise a newer token and verify needsSync
            // or verify coveredToken stayed null.
            scope.cancel()
        }
}

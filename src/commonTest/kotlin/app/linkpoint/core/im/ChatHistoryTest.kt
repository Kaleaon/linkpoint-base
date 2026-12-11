package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.model.ChatEntry
import app.linkpoint.core.model.ChatKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * U-54 protocol, format, dedup and store tests: UUIDv1 keys and
 * their Cassandra order, conversation ids, `created_at`
 * normalization, the list/page LLSD validation (including the
 * strict-type and cutoff rules), the CSV archive format, the
 * receipt/sent/local dedup windows, the one-for-one merge, and the
 * store's sync state. No network, no sockets.
 */
class ChatHistoryTest {
    private val agent = Uuid(11L, 22L)
    private val friend = Uuid(55L, 66L)
    private val conversation = directConversationId(agent, friend)

    // UUIDv1 vectors (100 ns ticks since 1582-10-15):
    // newest 2026-11-30T11:00:00Z, middle 10:59:59Z, older 10:59:58Z.
    private val newestId = "b3062000-ebbf-11f1-8000-000000000001"
    private val middleId = "b26d8980-ebbf-11f1-8000-000000000001"
    private val olderId = "b1d4f300-ebbf-11f1-8000-000000000001"
    private val middleSmallTail = "b26d8980-ebbf-11f1-8000-000000000000"
    private val middleLargeTail = "b26d8980-ebbf-11f1-8000-000000000002"

    private fun row(
        msgId: String = newestId,
        fromId: Uuid = friend,
        fromName: String = "Buddy Friend",
        message: String = "hello",
        dialog: Int = 0,
        createdAt: String = "2026-11-30T11:00:00Z",
        conversationId: String = conversation,
    ): ServiceChatRow {
        val key = parseTimeUuid(msgId)!!
        return ServiceChatRow(conversationId, msgId, key, fromId, fromName, message, dialog, createdAt, createdAtUnix(createdAt)!!)
    }

    private fun rowMap(
        msgId: String = newestId,
        fromId: Uuid = friend,
        fromName: String = "Buddy Friend",
        message: String = "hello",
        dialog: Any? = 0,
        createdAt: String = "2026-11-30T11:00:00Z",
    ): Map<String, Any?> = mapOf(
        "conversation_id" to conversation,
        "msg_id" to msgId,
        "from_id" to fromId.toString(),
        "from_name" to fromName,
        "message" to message,
        "dialog" to dialog,
        "created_at" to createdAt,
    )

    private fun pageXml(
        rows: List<Map<String, Any?>>,
        limit: String = "<integer>100</integer>",
        beforeMsgId: String? = null,
        conversationId: String = conversation,
    ): ByteArray {
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><llsd><map>")
        sb.append("<key>conversation_id</key><string>").append(conversationId).append("</string>")
        sb.append("<key>limit</key>").append(limit)
        if (beforeMsgId != null) sb.append("<key>before_msg_id</key><string>").append(beforeMsgId).append("</string>")
        sb.append("<key>messages</key><array>")
        for (r in rows) {
            sb.append("<map>")
            for ((k, v) in r) {
                sb.append("<key>").append(k).append("</key>")
                when (v) {
                    is Int -> sb.append("<integer>").append(v).append("</integer>")
                    is String -> sb.append("<string>").append(v).append("</string>")
                    else -> sb.append("<undef />")
                }
            }
            sb.append("</map>")
        }
        sb.append("</array></map></llsd>")
        return sb.toString().encodeToByteArray()
    }

    @Test fun timeUuidRoundTripAndOrdering() {
        for (id in listOf(newestId, middleId, olderId, middleSmallTail, middleLargeTail)) {
            val key = parseTimeUuid(id)
            assertNotNull(key, id)
            assertEquals(id, formatTimeUuid(key), id)
        }
        assertEquals("", formatTimeUuid(TimeUuidKey.ZERO))
        assertNull(parseTimeUuid(""))
        assertTrue(parseTimeUuid(newestId)!! > parseTimeUuid(middleId)!!)
        assertTrue(parseTimeUuid(middleId)!! > parseTimeUuid(olderId)!!)
        // Same ticks: the final bytes decide, as signed bytes.
        assertTrue(parseTimeUuid(middleSmallTail)!! < parseTimeUuid(middleId)!!)
        assertTrue(parseTimeUuid(middleId)!! < parseTimeUuid(middleLargeTail)!!)
        // Rejections: uppercase, a version-4 UUID, a nil variant, a short string.
        assertNull(parseTimeUuid(newestId.uppercase()))
        assertNull(parseTimeUuid("b3062000-ebbf-41f1-8000-000000000001"))
        assertNull(parseTimeUuid("b3062000-ebbf-11f1-0000-000000000001"))
        assertNull(parseTimeUuid("b3062000-ebbf-11f1"))
    }

    @Test fun directConversationIdOrdersLexicographically() {
        assertEquals(directConversationId(agent, friend), directConversationId(friend, agent))
        // agent "00000000-0000-000b-…" sorts before friend "00000000-0000-0037-…"
        // (the third hex digit decides: 0 < 3).
        assertTrue(directConversationId(agent, friend).startsWith(agent.toString()))
        assertTrue(directConversationId(Uuid(1L, 1L), Uuid(2L, 2L)).startsWith(Uuid(1L, 1L).toString()))
    }

    @Test fun createdAtNormalization() {
        assertEquals("2026-11-30T12:00:00Z", normalizeCreatedAt("2026-11-30T12:00:00Z"))
        assertEquals(1796040000L, createdAtUnix("2026-11-30T12:00:00Z"))
        // An offset converts to UTC; offset-less means UTC; fractions drop.
        assertEquals("2026-11-30T10:00:00Z", normalizeCreatedAt("2026-11-30T12:00:00+02:00"))
        assertEquals("2026-11-30T12:00:00Z", normalizeCreatedAt("2026-11-30T12:00:00"))
        assertEquals("2026-11-30T12:00:00Z", normalizeCreatedAt("2026-11-30T12:00:00.500Z"))
        // Rejections: a non-leap February 29, year zero, bad shapes.
        assertNull(normalizeCreatedAt("2026-02-29T00:00:00Z"))
        assertNull(normalizeCreatedAt("0000-01-01T00:00:00Z"))
        assertNull(normalizeCreatedAt("2026-11-30 12:00:00Z"))
        assertNull(normalizeCreatedAt("2026-11-30T25:00:00Z"))
        assertNull(normalizeCreatedAt("2026-11-30T12:00:00+25:00"))
    }

    @Test fun listParsesDirectRowsAndIgnoresGroups() {
        val other = Uuid(77L, 88L)
        val body = Llsd.toXml(
            listOf(
                mapOf(
                    "conversation_type" to "direct",
                    "conversation_id" to conversation,
                    "other_participant_id" to friend.toString(),
                    "last_msg_id" to newestId,
                ),
                mapOf(
                    "conversation_type" to "group",
                    "conversation_id" to "some-group-conversation",
                    "other_participant_id" to other.toString(),
                    "last_msg_id" to newestId,
                ),
                mapOf(
                    "conversation_type" to "adhoc",
                    "conversation_id" to "some-adhoc-conversation",
                ),
            ),
        ).encodeToByteArray()
        val entries = ChatHistoryProtocol.parseConversationList(body, agent)
        assertNotNull(entries)
        assertEquals(1, entries.size)
        assertEquals(friend, entries[0].residentId)
        assertEquals(newestId, entries[0].lastMsgIdText)
        assertEquals(parseTimeUuid(newestId), entries[0].lastMsgId)
    }

    @Test fun listRejectsBadRows() {
        fun listWith(vararg rows: Map<String, Any?>) =
            Llsd.toXml(rows.toList()).encodeToByteArray()
        val good = mapOf(
            "conversation_type" to "direct",
            "conversation_id" to conversation,
            "other_participant_id" to friend.toString(),
            "last_msg_id" to newestId,
        )
        // A duplicate participant invalidates the whole list.
        assertNull(ChatHistoryProtocol.parseConversationList(listWith(good, good), agent))
        // A direct row whose conversation id does not match the pair.
        assertNull(
            ChatHistoryProtocol.parseConversationList(
                listWith(good + ("conversation_id" to "00000000-0000-0000-0000-000000000000_00000000-0000-0000-0000-000000000001")),
                agent,
            ),
        )
        // A direct row whose last_msg_id is not a UUIDv1.
        assertNull(ChatHistoryProtocol.parseConversationList(listWith(good + ("last_msg_id" to "not-a-uuid")), agent))
        // The agent themself as the other participant.
        assertNull(
            ChatHistoryProtocol.parseConversationList(
                listWith(good + ("other_participant_id" to agent.toString()) + ("conversation_id" to directConversationId(agent, agent))),
                agent,
            ),
        )
        // An unknown conversation type.
        assertNull(ChatHistoryProtocol.parseConversationList(listWith(good + ("conversation_type" to "mystery")), agent))
        // Too many rows.
        val many = Array(10001) {
            mapOf(
                "conversation_type" to "group",
                "conversation_id" to "g$it",
            )
        }
        assertNull(ChatHistoryProtocol.parseConversationList(Llsd.toXml(many.toList()).encodeToByteArray(), agent))
    }

    @Test fun pageParsesHeadAndContinuation() {
        val head = ChatHistoryProtocol.parseHistoryPage(
            pageXml(listOf(rowMap(newestId, createdAt = "2026-11-30T11:00:00Z"), rowMap(middleId, createdAt = "2026-11-30T10:59:59Z"))),
            agent, friend, null,
        )
        assertNotNull(head)
        assertEquals(2, head.rows.size)
        assertEquals(newestId, head.rows[0].msgId)
        assertEquals(middleId, head.rows[1].msgId)
        assertEquals(middleId, head.nextCursor)
        assertFalse(head.terminal)
        val next = ChatHistoryProtocol.parseHistoryPage(
            pageXml(listOf(rowMap(olderId, createdAt = "2026-11-30T10:59:58Z")), beforeMsgId = middleId),
            agent, friend, middleId,
        )
        assertNotNull(next)
        assertEquals(1, next.rows.size)
        assertEquals(olderId, next.rows[0].msgId)
        assertEquals(olderId, next.nextCursor)
        // An empty page is terminal with no cursor.
        val empty = ChatHistoryProtocol.parseHistoryPage(pageXml(emptyList(), beforeMsgId = olderId), agent, friend, olderId)
        assertNotNull(empty)
        assertTrue(empty.rows.isEmpty())
        assertTrue(empty.terminal)
        assertNull(empty.nextCursor)
    }

    @Test fun pageRejectsBadShapes() {
        val good = listOf(rowMap())
        // A continuation that does not echo the requested cursor.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(good, beforeMsgId = olderId), agent, friend, middleId))
        // A head page that carries a cursor.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(good, beforeMsgId = middleId), agent, friend, null))
        // The limit as a real, not an integer.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(good, limit = "<real>100.0</real>"), agent, friend, null))
        // The limit as a string.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(good, limit = "<string>100</string>"), agent, friend, null))
        // A dialog as a string, not an integer.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(listOf(rowMap(dialog = "0"))), agent, friend, null))
        // A dialog the service does not persist (21 is ConsoleAndChatHistory).
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(listOf(rowMap(dialog = 21))), agent, friend, null))
        // Rows in ascending key order.
        assertNull(
            ChatHistoryProtocol.parseHistoryPage(
                pageXml(listOf(rowMap(middleId, createdAt = "2026-11-30T10:59:59Z"), rowMap(newestId, createdAt = "2026-11-30T11:00:00Z"))),
                agent, friend, null,
            ),
        )
        // A row at or above the continuation cursor.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(listOf(rowMap(newestId)), beforeMsgId = middleId), agent, friend, middleId))
        // A wrong conversation id echo.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(good, conversationId = "wrong"), agent, friend, null))
        // A row from a third party.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(listOf(rowMap(fromId = Uuid(77L, 88L)))), agent, friend, null))
        // A message over the 1024-byte bound.
        assertNull(ChatHistoryProtocol.parseHistoryPage(pageXml(listOf(rowMap(message = "x".repeat(1025)))), agent, friend, null))
    }

    @Test fun pageSuppressesRowsAtTheDeletionCutoff() {
        val middleKey = parseTimeUuid(middleId)!!
        val page = ChatHistoryProtocol.parseHistoryPage(
            pageXml(
                listOf(
                    rowMap(newestId, createdAt = "2026-11-30T11:00:00Z"),
                    rowMap(middleId, createdAt = "2026-11-30T10:59:59Z"),
                    rowMap(olderId, createdAt = "2026-11-30T10:59:58Z"),
                ),
            ),
            agent, friend, null,
            deletedBeforeTicks = middleKey.ticks,
        )
        assertNotNull(page)
        // The middle row reaches the cutoff and is suppressed, as is
        // the older row after it; the pass is terminal.
        assertEquals(listOf(newestId), page.rows.map { it.msgId })
        assertTrue(page.terminal)
        assertNull(page.nextCursor)
    }

    @Test fun historyRequestBodyShape() {
        val head = Llsd.parseXml(ChatHistoryProtocol.historyRequestBody(conversation, null).encodeToByteArray()) as Map<*, *>
        assertEquals(conversation, head["conversation_id"])
        assertEquals(100, head["limit"])
        assertFalse(head.containsKey("before_msg_id"))
        val next = Llsd.parseXml(ChatHistoryProtocol.historyRequestBody(conversation, middleId).encodeToByteArray()) as Map<*, *>
        assertEquals(middleId, next["before_msg_id"])
    }

    @Test fun csvRoundTripWithQuoting() {
        val tricky = row(message = "hello, \"world\"\nsecond line", fromName = "Bud,dy")
        val line = ChatHistoryCsv.rowToCsv(tricky)
        val parsed = ChatHistoryCsv.parseCsvRecords("$line\n")
        assertFalse(parsed.tornTail)
        assertEquals(1, parsed.records.size)
        val back = ChatHistoryCsv.rowFromFields(parsed.records[0], agent, friend)
        assertEquals(tricky, back)
        // A header line is not a row (7 fields, but the dialog is not decimal).
        assertNull(ChatHistoryCsv.rowFromFields(ChatHistoryCsv.HEADER.split(","), agent, friend))
        // A torn tail (an unterminated quote) reports torn and drops the record.
        val torn = ChatHistoryCsv.parseCsvRecords("\"abc,def\n")
        assertTrue(torn.tornTail)
        assertTrue(torn.records.isEmpty())
        // A decimal dialog with a leading zero is not a dialog.
        assertNull(parseDecimalDialog("01"))
        assertEquals(0, parseDecimalDialog("0"))
        assertNull(parseDecimalDialog("21"))
    }

    @Test fun sameOccurrenceWindows() {
        val serviceTs = 1796040000L // 2026-11-30T12:00:00Z
        val rowAt = row(createdAt = "2026-11-30T12:00:00Z")
        fun live(ts: Long, source: LiveTimeSource, after: TimeUuidKey? = null) =
            LiveOccurrence("hello", "hello", friend, "Buddy Friend", ts, source, after)
        // Receipt: delay in [-5, +60].
        assertTrue(sameOccurrence(rowAt, live(serviceTs - 5, LiveTimeSource.RECEIPT)))
        assertTrue(sameOccurrence(rowAt, live(serviceTs + 60, LiveTimeSource.RECEIPT)))
        assertFalse(sameOccurrence(rowAt, live(serviceTs - 6, LiveTimeSource.RECEIPT)))
        assertFalse(sameOccurrence(rowAt, live(serviceTs + 61, LiveTimeSource.RECEIPT)))
        // Sent: exact to the second.
        assertTrue(sameOccurrence(rowAt, live(serviceTs, LiveTimeSource.SENT)))
        assertFalse(sameOccurrence(rowAt, live(serviceTs + 1, LiveTimeSource.SENT)))
        // Local: skew within ±59, and the after-key excludes rows already known at send time.
        assertTrue(sameOccurrence(rowAt, live(serviceTs + 59, LiveTimeSource.LOCAL)))
        assertFalse(sameOccurrence(rowAt, live(serviceTs + 60, LiveTimeSource.LOCAL)))
        assertFalse(sameOccurrence(rowAt, live(serviceTs, LiveTimeSource.LOCAL, after = parseTimeUuid(newestId))))
        assertTrue(sameOccurrence(rowAt, live(serviceTs, LiveTimeSource.LOCAL, after = parseTimeUuid(olderId))))
        // A different body, sender, or an untimed live message never matches.
        assertFalse(sameOccurrence(rowAt, live(serviceTs, LiveTimeSource.SENT).copy(originalText = "other")))
        assertFalse(sameOccurrence(rowAt, live(serviceTs, LiveTimeSource.SENT).copy(fromId = agent)))
        assertFalse(sameOccurrence(rowAt, live(0, LiveTimeSource.SENT)))
    }

    @Test fun filterDuplicatesConsumesEachRowOnce() {
        val t = 1796040000L
        val rows = listOf(
            row(newestId, createdAt = "2026-11-30T12:00:00Z"),
            row(middleId, createdAt = "2026-11-30T11:59:59Z"),
        )
        // Two identical live receipts, one per service row: both rows are covered, one-for-one.
        val live = listOf(
            LiveOccurrence("hello", "hello", friend, "Buddy Friend", t, LiveTimeSource.RECEIPT),
            LiveOccurrence("hello", "hello", friend, "Buddy Friend", t - 1, LiveTimeSource.RECEIPT),
        )
        assertTrue(filterDuplicates(rows, live).isEmpty())
        // One live message covers one row; the other stays.
        assertEquals(listOf(middleId), filterDuplicates(rows, live.take(1)).map { it.msgId })
        // A live message with no service row leaves everything.
        val unmatched = filterDuplicates(
            rows,
            listOf(LiveOccurrence("other", "other", friend, "Buddy Friend", t, LiveTimeSource.RECEIPT)),
        )
        assertEquals(2, unmatched.size)
        // A receipt and a local echo competing for a single row: the receipt claims it first.
        val single = listOf(row(newestId, createdAt = "2026-11-30T12:00:00Z"))
        val competing = listOf(
            LiveOccurrence("hello", "hello", friend, "Buddy Friend", t, LiveTimeSource.LOCAL),
            LiveOccurrence("hello", "hello", friend, "Buddy Friend", t, LiveTimeSource.RECEIPT),
        )
        assertTrue(filterDuplicates(single, competing).isEmpty())
    }

    @Test fun mergeHistoryRowsUnionKeepsLoadedIdentity() {
        val loaded = listOf(row(newestId, message = "loaded text"))
        val fresh = listOf(row(newestId, message = "fresh text"), row(middleId))
        val merged = mergeHistoryRows(loaded, fresh)
        assertEquals(listOf(newestId, middleId), merged.map { it.msgId })
        assertEquals("loaded text", merged[0].message)
    }

    @Test fun interleaveHistoryOrdersByTimestamp() {
        val sid = Uuid(99L, 111L)
        val live = listOf(
            ChatEntry(1, ChatKind.IM, friend, "Buddy Friend", "live", 1, sid, false, 1796040000L * 1000),
        )
        val service = listOf(
            row(olderId, createdAt = "2026-11-30T10:59:58Z"),
            row(middleId, createdAt = "2026-11-30T11:59:59Z"),
        )
        val merged = interleaveHistory(service, live) { r ->
            ChatEntry(10, ChatKind.IM, r.fromId, r.fromName, r.message, 1, sid, false, r.createdAtUnix * 1000, history = true)
        }
        assertEquals(listOf("hello", "hello", "live"), merged.map { it.text })
        assertTrue(merged[0].history)
        assertTrue(merged[1].history)
        assertFalse(merged[2].history)
    }

    @Test fun storeSyncState() {
        val store = ChatHistoryStore()
        val entry = ConversationListEntry(friend, newestId, parseTimeUuid(newestId)!!)
        assertFalse(store.needsSync(friend))
        store.updateList(listOf(entry), 1000L)
        assertTrue(store.needsSync(friend))
        assertEquals(parseTimeUuid(newestId), store.historyFor(friend)?.advertisedToken)
        // A complete pass covering the advertised token clears the need.
        store.beginSync(friend, 1001L)
        val added = store.applyPage(friend, listOf(row()), terminal = true, advertisedAtPassStart = parseTimeUuid(newestId), nowMs = 1002L)
        assertEquals(listOf(newestId), added.map { it.msgId })
        assertFalse(store.needsSync(friend))
        assertEquals(parseTimeUuid(newestId), store.latestServiceKey(friend))
        // An unlisted resident with rows still yields a latest key.
        val stranger = Uuid(77L, 88L)
        store.recordLive(
            stranger,
            LiveOccurrence("hi", "hi", stranger, "Stranger", 1796040000L, LiveTimeSource.RECEIPT),
            1003L,
        )
        assertNull(store.latestServiceKey(stranger))
        store.applyPage(
            stranger,
            listOf(row(msgId = middleId, fromId = stranger, createdAt = "2026-11-30T11:59:59Z", conversationId = directConversationId(agent, stranger))),
            terminal = true, advertisedAtPassStart = null, nowMs = 1004L,
        )
        assertEquals(parseTimeUuid(middleId), store.latestServiceKey(stranger))
        // Consent gates presentation.
        assertTrue(store.historyAllowed())
        store.transcriptConsent = false
        assertFalse(store.historyAllowed())
    }

    private fun syntheticRow(
        seq: Int,
        ts: Long,
        fromId: Uuid = friend,
        message: String = "msg-$seq",
        tailOffset: Long = 1L,
    ): ServiceChatRow {
        val ticks = 0x1f1ebbfb1d4f300UL + seq.toULong() * 10_000_000UL
        val tail = (0x8000000000000000UL or tailOffset.toULong()).toLong()
        val key = TimeUuidKey(ticks, tail)
        val msgId = formatTimeUuid(key)
        return ServiceChatRow(
            conversationId = conversation,
            msgId = msgId,
            key = key,
            fromId = fromId,
            fromName = if (fromId == agent) "Me" else "Buddy Friend",
            message = message,
            dialog = 0,
            createdAt = "2026-11-30T12:00:00Z",
            createdAtUnix = ts,
        )
    }

    /** Naive O(L * S log S) baseline matching the pre-optimization filterDuplicates semantics. */
    private fun referenceFilterDuplicates(
        serviceRows: List<ServiceChatRow>,
        live: List<LiveOccurrence>,
    ): List<ServiceChatRow> {
        if (serviceRows.isEmpty() || live.isEmpty()) return serviceRows
        val minServiceTs = serviceRows.minOf { it.createdAtUnix }
        val maxServiceTs = serviceRows.maxOf { it.createdAtUnix }
        val windowStart = minServiceTs - CHAT_HISTORY_MAX_LOCAL_CLOCK_SKEW_SEC
        val windowEnd = maxServiceTs + CHAT_HISTORY_MAX_DELIVERY_DELAY_SEC
        val deliveries = live.filter { it.timestampSec in windowStart..windowEnd }
            .sortedWith(
                compareBy<LiveOccurrence> {
                    when (it.timeSource) {
                        LiveTimeSource.SENT -> 0
                        LiveTimeSource.RECEIPT -> 1
                        LiveTimeSource.LOCAL -> 2
                    }
                }.thenByDescending { it.timestampSec },
            )
        val unmatched = serviceRows.toMutableList()
        for (delivery in deliveries) {
            if (delivery.timeSource == LiveTimeSource.LOCAL) continue
            val ordered = unmatched.sortedByDescending { it.createdAtUnix }
            for (row in ordered) {
                if (sameOccurrence(row, delivery)) {
                    unmatched.remove(row)
                    break
                }
            }
        }
        val locals = deliveries.filter { it.timeSource == LiveTimeSource.LOCAL }
        val localGroups = locals.groupBy { it.fromId to it.originalText }
        val serviceGroups = unmatched.groupBy { it.fromId to it.message }
        for ((key, groupLocals) in localGroups) {
            val groupService = serviceGroups[key] ?: continue
            val sortedLocals = groupLocals.sortedBy { it.timestampSec }
            val sortedService = groupService.sortedBy { it.createdAtUnix }
            val n = sortedLocals.size
            val m = sortedService.size
            val count = Array(n + 1) { IntArray(m + 1) }
            val skew = Array(n + 1) { LongArray(m + 1) }
            for (i in 1..n) {
                for (j in 1..m) {
                    var bestCount = maxOf(count[i - 1][j], count[i][j - 1])
                    var bestSkew = if (count[i - 1][j] >= count[i][j - 1]) skew[i - 1][j] else skew[i][j - 1]
                    val local = sortedLocals[i - 1]
                    val row = sortedService[j - 1]
                    if (sameOccurrence(row, local)) {
                        val pairCount = count[i - 1][j - 1] + 1
                        val pairSkew = skew[i - 1][j - 1] + kotlin.math.abs(local.timestampSec - row.createdAtUnix)
                        if (pairCount > bestCount || (pairCount == bestCount && pairSkew < bestSkew)) {
                            bestCount = pairCount
                            bestSkew = pairSkew
                        }
                    }
                    count[i][j] = bestCount
                    skew[i][j] = bestSkew
                }
            }
            var i = n
            var j = m
            while (i > 0 && j > 0) {
                val local = sortedLocals[i - 1]
                val row = sortedService[j - 1]
                if (sameOccurrence(row, local)) {
                    val pairCount = count[i - 1][j - 1] + 1
                    val pairSkew = skew[i - 1][j - 1] + kotlin.math.abs(local.timestampSec - row.createdAtUnix)
                    if (count[i][j] == pairCount && skew[i][j] == pairSkew) {
                        unmatched.remove(row)
                        i--
                        j--
                        continue
                    }
                }
                if (count[i - 1][j] > count[i][j - 1] ||
                    (count[i - 1][j] == count[i][j - 1] && skew[i - 1][j] <= skew[i][j - 1])
                ) {
                    i--
                } else {
                    j--
                }
            }
        }
        return unmatched
    }

    @Test fun filterDuplicatesMatchesReferenceAcrossTieBreakingAndOutOfOrderInputs() {
        val baseTs = 1796040000L
        // Two rows sharing createdAtUnix and message: stable tie-breaking must claim the first in input order.
        val tieFirst = syntheticRow(seq = 10, ts = baseTs, fromId = friend, message = "same", tailOffset = 1L)
        val tieSecond = syntheticRow(seq = 10, ts = baseTs, fromId = friend, message = "same", tailOffset = 2L)
        val sentOne = listOf(LiveOccurrence("same", "same", friend, "Buddy Friend", baseTs, LiveTimeSource.SENT))
        assertEquals(listOf(tieSecond), filterDuplicates(listOf(tieFirst, tieSecond), sentOne))
        val receiptOne = listOf(LiveOccurrence("same", "same", friend, "Buddy Friend", baseTs + 3, LiveTimeSource.RECEIPT))
        assertEquals(listOf(tieSecond), filterDuplicates(listOf(tieFirst, tieSecond), receiptOne))

        // Mixed SENT, RECEIPT, LOCAL, duplicate bodies, out-of-order inputs, and afterKey exclusions.
        val rows = listOf(
            syntheticRow(seq = 5, ts = baseTs + 10, fromId = agent, message = "dup", tailOffset = 1L),
            syntheticRow(seq = 1, ts = baseTs, fromId = friend, message = "dup", tailOffset = 1L),
            syntheticRow(seq = 9, ts = baseTs + 10, fromId = agent, message = "dup", tailOffset = 2L),
            syntheticRow(seq = 3, ts = baseTs + 5, fromId = friend, message = "dup", tailOffset = 1L),
            syntheticRow(seq = 2, ts = baseTs + 5, fromId = friend, message = "dup", tailOffset = 2L),
            syntheticRow(seq = 7, ts = baseTs + 30, fromId = agent, message = "echo", tailOffset = 1L),
            syntheticRow(seq = 8, ts = baseTs + 40, fromId = agent, message = "echo", tailOffset = 1L),
            syntheticRow(seq = 4, ts = baseTs + 15, fromId = friend, message = "unmatched", tailOffset = 1L),
            syntheticRow(seq = 6, ts = baseTs + 20, fromId = agent, message = "echo", tailOffset = 1L),
        )
        val afterCutoff = rows.first { it.createdAtUnix == baseTs + 20 }.key
        val live = listOf(
            LiveOccurrence("dup", "dup", friend, "Buddy Friend", baseTs + 7, LiveTimeSource.RECEIPT),
            LiveOccurrence("dup", "dup", agent, "Me", baseTs + 10, LiveTimeSource.SENT),
            LiveOccurrence("dup", "dup", friend, "Buddy Friend", baseTs + 5, LiveTimeSource.SENT),
            LiveOccurrence("echo", "echo", agent, "Me", baseTs + 29, LiveTimeSource.LOCAL, afterKey = afterCutoff),
            LiveOccurrence("echo", "echo", agent, "Me", baseTs + 42, LiveTimeSource.LOCAL, afterKey = afterCutoff),
            LiveOccurrence("dup", "dup", agent, "Me", baseTs + 12, LiveTimeSource.LOCAL),
            LiveOccurrence("outside", "outside", friend, "Buddy Friend", baseTs + 10_000, LiveTimeSource.RECEIPT),
        )
        val expected = referenceFilterDuplicates(rows, live)
        val actual = filterDuplicates(rows, live)
        assertEquals(expected, actual)

        // Early returns when all live items fall outside the timestamp window or have disjoint keys.
        val outOfWindow = listOf(LiveOccurrence("dup", "dup", friend, "Buddy Friend", baseTs - 5000, LiveTimeSource.RECEIPT))
        assertEquals(rows, filterDuplicates(rows, outOfWindow))
        val disjointBody = listOf(LiveOccurrence("nope", "nope", friend, "Buddy Friend", baseTs + 5, LiveTimeSource.SENT))
        assertEquals(rows, filterDuplicates(rows, disjointBody))
    }

    @Test fun mergeHistoryRowsHandlesSortedUnsortedAndDuplicateInputs() {
        val r3 = syntheticRow(seq = 3, ts = 1796040003L, message = "third")
        val r2 = syntheticRow(seq = 2, ts = 1796040002L, message = "second")
        val r1 = syntheticRow(seq = 1, ts = 1796040001L, message = "first")
        val r0 = syntheticRow(seq = 0, ts = 1796040000L, message = "zero")

        // Sorted fast path.
        assertEquals(listOf(r3, r2, r1, r0), mergeHistoryRows(listOf(r3, r1), listOf(r2, r0)))
        // Unsorted loaded + unsorted fresh fallback.
        assertEquals(listOf(r3, r2, r1, r0), mergeHistoryRows(listOf(r1, r3), listOf(r0, r2)))
        // Duplicate msgId in loaded: last in loaded wins, matching LinkedHashMap semantics.
        val r2LoadedFirst = r2.copy(message = "loaded-first")
        val r2LoadedSecond = r2.copy(message = "loaded-second")
        val r2Fresh = r2.copy(message = "fresh")
        val mergedDupLoaded = mergeHistoryRows(listOf(r2LoadedFirst, r2LoadedSecond), listOf(r2Fresh, r1))
        assertEquals(listOf(r2LoadedSecond, r1), mergedDupLoaded)
        // Duplicate msgId in fresh: first in fresh wins.
        val r1FreshFirst = r1.copy(message = "fresh-first")
        val r1FreshSecond = r1.copy(message = "fresh-second")
        val mergedDupFresh = mergeHistoryRows(listOf(r3), listOf(r1FreshFirst, r1FreshSecond))
        assertEquals(listOf(r3, r1FreshFirst), mergedDupFresh)
        // Empty cases.
        assertTrue(mergeHistoryRows(emptyList(), emptyList()).isEmpty())
        assertEquals(listOf(r3, r1), mergeHistoryRows(listOf(r1, r3), emptyList()))
        assertEquals(listOf(r2, r0), mergeHistoryRows(emptyList(), listOf(r0, r2)))
    }

    @Test fun filterDuplicatesAndPagedMergeScaleSubQuadratically() {
        val baseTs = 1796000000L
        val totalRows = 50_000
        val pageSize = 100
        val pageCount = totalRows / pageSize // 500 pages

        // Build 50,000 newest-first service rows with realistic repeated bodies.
        val allRows = ArrayList<ServiceChatRow>(totalRows)
        for (i in totalRows - 1 downTo 0) {
            val sender = if (i % 2 == 0) friend else agent
            val body = if (i % 10 == 0) "hello" else "message-${i % 250}"
            allRows.add(syntheticRow(seq = i, ts = baseTs + i.toLong(), fromId = sender, message = body))
        }

        // 500 live occurrences across SENT, RECEIPT, and LOCAL sources.
        val live = ArrayList<LiveOccurrence>(500)
        for (k in 0 until 500) {
            val row = allRows[k * 20]
            val source = when (k % 3) {
                0 -> LiveTimeSource.SENT
                1 -> LiveTimeSource.RECEIPT
                else -> LiveTimeSource.LOCAL
            }
            val liveTs = when (source) {
                LiveTimeSource.SENT -> row.createdAtUnix
                LiveTimeSource.RECEIPT -> row.createdAtUnix + 2
                LiveTimeSource.LOCAL -> row.createdAtUnix + 1
            }
            live.add(LiveOccurrence(row.message, row.message, row.fromId, row.fromName, liveTs, source))
        }

        // 1. Before-and-after scaling check for filterDuplicates at 10,000 and 50,000 rows x 500 live occurrences.
        val rows10k = allRows.subList(0, 10_000)
        val markRef10k = TimeSource.Monotonic.markNow()
        val refFiltered10k = referenceFilterDuplicates(rows10k, live)
        val elapsedRef10k = markRef10k.elapsedNow()

        val mark10k = TimeSource.Monotonic.markNow()
        val filtered10k = filterDuplicates(rows10k, live)
        val elapsed10k = mark10k.elapsedNow()
        assertEquals(refFiltered10k, filtered10k)
        assertEquals(rows10k.size - 500, filtered10k.size)

        val mark50k = TimeSource.Monotonic.markNow()
        val filtered50k = filterDuplicates(allRows, live)
        val elapsed50k = mark50k.elapsedNow()
        assertEquals(totalRows - 500, filtered50k.size)
        assertTrue(elapsed10k < elapsedRef10k, "optimized 10k ($elapsed10k) should beat baseline ($elapsedRef10k)")
        assertTrue(elapsed10k < 5.seconds, "10k filterDuplicates took $elapsed10k")
        assertTrue(elapsed50k < 5.seconds, "50k filterDuplicates took $elapsed50k")

        // 2. Scaling check for 500 paged applyPage calls (linear merge) and batched flush (1st page + 499 staged).
        val unbatchedStore = ChatHistoryStore()
        val markPaged = TimeSource.Monotonic.markNow()
        for (p in 0 until pageCount) {
            val page = allRows.subList(p * pageSize, (p + 1) * pageSize)
            unbatchedStore.applyPage(friend, page, terminal = p == pageCount - 1, advertisedAtPassStart = allRows.first().key, nowMs = p.toLong())
        }
        val elapsedPaged = markPaged.elapsedNow()
        assertEquals(totalRows, unbatchedStore.rowsFor(friend).size)
        assertEquals(allRows.first().key, unbatchedStore.historyFor(friend)?.newest)
        assertTrue(elapsedPaged < 15.seconds, "500 unbatched applyPage calls took $elapsedPaged")

        val batchedStore = ChatHistoryStore()
        val markBatched = TimeSource.Monotonic.markNow()
        batchedStore.applyPage(friend, allRows.subList(0, pageSize), terminal = false, advertisedAtPassStart = allRows.first().key, nowMs = 1L)
        val staged = ArrayList<ServiceChatRow>(totalRows - pageSize)
        for (p in 1 until pageCount) {
            staged.addAll(allRows.subList(p * pageSize, (p + 1) * pageSize))
        }
        batchedStore.applyPage(friend, staged, terminal = true, advertisedAtPassStart = allRows.first().key, nowMs = 2L)
        val elapsedBatched = markBatched.elapsedNow()
        assertEquals(totalRows, batchedStore.rowsFor(friend).size)
        assertEquals(allRows.first().key, batchedStore.historyFor(friend)?.newest)
        assertEquals(unbatchedStore.rowsFor(friend), batchedStore.rowsFor(friend))
        assertTrue(elapsedBatched < elapsedPaged, "batched sync ($elapsedBatched) should beat per-page applyPage ($elapsedPaged)")
        assertTrue(elapsedBatched < 5.seconds, "500 batched sync pages took $elapsedBatched")

        println(
            "ChatHistory scaling benchmark: baselineFilter(10k,500)=$elapsedRef10k, " +
                "filterDuplicates(10k,500)=$elapsed10k, filterDuplicates(50k,500)=$elapsed50k, " +
                "applyPage(500x100)=$elapsedPaged, batchedSync(1+499x100)=$elapsedBatched",
        )
    }
}

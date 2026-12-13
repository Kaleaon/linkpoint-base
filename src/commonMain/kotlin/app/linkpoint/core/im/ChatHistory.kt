package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.LlsdBinary
import app.linkpoint.core.model.ChatEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime

/**
 * Cross-device chat history (design §14 U-54) — the core side of the
 * official viewer's 26.5 chat-history mechanism.
 *
 * Capability pin (official viewer `secondlife/viewer` @
 * `cf5868712b8a6cad93f7bdca550206a318f6c7fa`, release 26.5.1;
 * `llchatservicehistory.cpp` / `llchatservicehistorycore.cpp` +
 * headers, fetched 2026-11-30):
 *
 * - Caps `PersistentChatConversationsRequest` (GET, no body) and
 *   `PersistentChatHistoryRequest` (POST) carry the mechanism; there
 *   is no UDP path for history. The list is an LLSD array (≤ 10000)
 *   of maps; a history page is one POST of
 *   `{conversation_id, limit: 100, before_msg_id?}` answered by a map
 *   with the conversation id echoed exactly, `limit` == 100, and a
 *   `messages` array of ≤ 100 rows, strictly descending by
 *   [TimeUuidKey]. Group/adhoc rows validate and are ignored — scope
 *   is 1:1 direct messages only, as it is for Linden.
 * - A row is `{conversation_id, msg_id, from_id, from_name, message,
 *   dialog, created_at}`. `msg_id` is a UUIDv1 whose 60-bit timestamp
 *   is the sort key ([TimeUuidKey], Cassandra ordering); `dialog` is
 *   one of {0, 3, 4, 20, 22, 26, 38} (MessageFromAgent,
 *   GroupInvitation, InventoryOffered, BusyAutoResponse,
 *   RequestTeleport, RequestLure, FriendshipOffered); `created_at` is
 *   ISO 8601, offset-less meaning UTC.
 * - The viewer persists history per resident as
 *   `chat_service_<uuid>.csv` (header
 *   `conversation_id,msg_id,from_id,from_name,message,dialog,created_at`),
 *   with `chat_service_index.csv` and a `chat_service_state.xml`
 *   holding the deletion cutoff. The core holds the model, the wire
 *   codec and the CSV format; the shell owns the files, the same
 *   split as the U-51 asset blacklist.
 * - Transport: 2.1 s between requests, 30 s HTTP timeout, no HTTP
 *   retries beyond one retry after 5 s for retryable statuses
 *   (< 100, 408, ≥ 500); a 429 gates the client for 120 s; the list
 *   refreshes hourly; a pass is bounded at 50000 rows / 64 MB.
 * - Gates mirror `servicePresentationAllowed()`: rollout (always
 *   true in this core) && transcript consent
 *   (`KeepConversationLogTranscripts > 1`, shell-owned, see
 *   [ChatHistoryStore.transcriptConsent]) && !historySuppressed (the
 *   shell sets [ChatHistoryStore.historySuppressed] while a deletion
 *   or unsafe state is in flight). Muted residents never sync — the
 *   session checks the mute list before fetching, failing closed.
 * - Dedup/merge mirror `llchatservicehistorycore.cpp`:
 *   [sameOccurrence] (receipt/sent/local clock windows), the
 *   priority-ordered one-for-one [filterDuplicates], the
 *   service-id union [mergeHistoryRows], and the timestamp-ordered
 *   [interleaveHistory]. The viewer also reconciles plaintext
 *   conversation logs (legacy wall-clock minutes, SLT offsets) —
 *   this core has no plaintext log, so that half is out of scope by
 *   design and is noted where it would plug in.
 *
 * The grid this core is verified against (local OpenSim 0.9.3.0)
 * offers neither capability, so the server half rests on the
 * protocol tests here; the session proves login + caps fetch +
 * no-fetch-when-absent live.
 */

/** How many rows one history page carries (the viewer's page size). */
public const val CHAT_HISTORY_PAGE_LIMIT: Int = 100

/** Maximum rows in one conversation list answer. */
public const val CHAT_HISTORY_LIST_LIMIT: Int = 10000

/** Maximum rows one sync pass may stage (the viewer's pass bound). */
public const val CHAT_HISTORY_MAX_PASS_ROWS: Int = 50000

/** Maximum bytes one sync pass may stage (the viewer's 64 MB bound). */
public const val CHAT_HISTORY_MAX_PASS_BYTES: Long = 64L * 1024L * 1024L

/** Seconds between history requests (the viewer's 2.1 s pacing). */
public const val CHAT_HISTORY_REQUEST_SPACING_MS: Long = 2100L

/** HTTP timeout for a history request (the viewer's 30 s). */
public const val CHAT_HISTORY_HTTP_TIMEOUT_MS: Long = 30_000L

/** Delay before the single retry of a retryable history request. */
public const val CHAT_HISTORY_RETRY_DELAY_MS: Long = 5000L

/** How long a 429 gates the history client (the viewer's 120 s). */
public const val CHAT_HISTORY_RATE_LIMIT_DELAY_MS: Long = 120_000L

/** How often the conversation list refreshes (the viewer's hourly refresh). */
public const val CHAT_HISTORY_LIST_INTERVAL_MS: Long = 3600_000L

/** Quiet time after the last direct-message activity before a refresh (the viewer's 15 s). */
public const val CHAT_HISTORY_ACTIVITY_REFRESH_DELAY_MS: Long = 15_000L

/** Clock skew admitted for a locally-sent message (the viewer's ±59 s). */
public const val CHAT_HISTORY_MAX_LOCAL_CLOCK_SKEW_SEC: Long = 59L

/** Delivery delay admitted for an online receipt (the viewer's −5 s / +60 s window). */
public const val CHAT_HISTORY_MAX_DELIVERY_DELAY_SEC: Long = 60L

/** How far ahead of the service a receipt may claim to be (the viewer's 5 s lead). */
public const val CHAT_HISTORY_MAX_SERVICE_LEAD_SEC: Long = 5L

/**
 * The dialogs the chat service persists for direct conversations
 * (the viewer's `persistedDirectDialog`): MessageFromAgent (0),
 * GroupInvitation (3), InventoryOffered (4), BusyAutoResponse (20),
 * RequestTeleport (22), RequestLure (26), FriendshipOffered (38).
 * Dialog 21 (ConsoleAndChatHistory) is NOT persisted.
 */
public val PERSISTED_DIRECT_DIALOGS: Set<Int> = setOf(0, 3, 4, 20, 22, 26, 38)

/**
 * A UUIDv1 message key in the viewer's Cassandra order: the 60-bit
 * timestamp ticks first, then the final 8 UUID bytes compared as
 * signed bytes (which is exactly a signed big-endian [Long]
 * comparison — the most significant byte decides the sign, the rest
 * follow in order). The zero key orders before every real key and
 * formats as the empty string, as in the viewer.
 */
public data class TimeUuidKey(
    /** The UUIDv1 60-bit timestamp (100 ns ticks since 1582-10-15). */
    val ticks: ULong,
    /** The final 8 UUID bytes (clock sequence + node) as a signed big-endian long. */
    val tail: Long,
) : Comparable<TimeUuidKey> {
    override fun compareTo(other: TimeUuidKey): Int {
        val byTicks = ticks.compareTo(other.ticks)
        return if (byTicks != 0) byTicks else tail.compareTo(other.tail)
    }

    public companion object {
        public val ZERO: TimeUuidKey = TimeUuidKey(0UL, 0L)
    }
}

/**
 * Parses a UUIDv1 message id into its [TimeUuidKey], or null when the
 * text is not a canonical lowercase UUID, its version nibble is not
 * 1, or its variant bits are not `10xx` — the viewer's
 * `parseTimeUuid` checks, in order. The viewer also requires the
 * UUID to round-trip through its own canonical form; [Uuid.parse]
 * plus the lowercase check below is the same test here.
 */
public fun parseTimeUuid(text: String): TimeUuidKey? {
    if (text.length != 36) return null
    if (text != text.lowercase()) return null
    val uuid = Uuid.parse(text) ?: return null
    val msb = uuid.mostSignificantBits
    val lsb = uuid.leastSignificantBits
    // Version nibble: the high nibble of the time_hi field (byte 6).
    if (((msb ushr 12) and 0xF) != 1L) return null
    // Variant bits: the top two bits of byte 8 must be 10.
    if (((lsb ushr 62) and 0x3) != 0x2L) return null
    val timeLow = (msb ushr 32) and 0xFFFFFFFFL
    val timeMid = (msb ushr 16) and 0xFFFFL
    val timeHi = msb and 0xFFFL
    val ticks = ((timeHi shl 48) or (timeMid shl 32) or timeLow).toULong()
    return TimeUuidKey(ticks, lsb)
}

/**
 * Formats a [TimeUuidKey] back to its canonical UUIDv1 string — the
 * viewer's `formatTimeUuid`, which reverses the field layout. The
 * zero key formats as the empty string (the viewer's "no key" wire
 * value, used for the after-key of a send made before any service
 * row was known).
 */
public fun formatTimeUuid(key: TimeUuidKey): String {
    if (key == TimeUuidKey.ZERO) return ""
    val ticks = key.ticks.toLong()
    val timeLow = (ticks and 0xFFFFFFFFL)
    val timeMid = (ticks ushr 32) and 0xFFFFL
    val timeHi = ((ticks ushr 48) and 0xFFFL) or 0x1000L
    val msb = (timeLow shl 32) or (timeMid shl 16) or timeHi
    return Uuid(msb, key.tail).toString()
}

/**
 * The conversation id for a 1:1 direct conversation: the
 * lexicographically smaller canonical UUID, an underscore, then the
 * larger one — the viewer's `directConversationId`. Comparing the
 * canonical lowercase strings is the same order as comparing the
 * underlying bytes.
 */
public fun directConversationId(agentId: Uuid, residentId: Uuid): String {
    val a = agentId.toString()
    val b = residentId.toString()
    return if (a < b) "${a}_$b" else "${b}_$a"
}

/** Strict ISO 8601 `created_at` shape: `YYYY-MM-DDTHH:MM:SS[.frac](Z|±HH:MM)?`. */
private val CREATED_AT_PATTERN =
    Regex("""^(\d{4})-(\d{2})-(\d{2})T([01]\d|2[0-3]):([0-5]\d):([0-5]\d)(\.\d+)?(Z|[+-]([01]\d|2[0-3]):[0-5]\d)?$""")

/**
 * Normalizes a service `created_at` value to the viewer's stored
 * form — `YYYY-MM-DDTHH:MM:SSZ`, second precision, UTC — or null
 * when the text is not a well-formed ISO timestamp. An offset-less
 * value means UTC (the viewer's LLDate rule); an offset is converted
 * to UTC; a year of 0 or an impossible calendar date (including a
 * non-leap February 29) is rejected. Fractions are dropped: the
 * viewer's LLDate display form is second precision, and dedup
 * compares whole seconds.
 */
public fun normalizeCreatedAt(text: String): String? {
    val match = CREATED_AT_PATTERN.matchEntire(text) ?: return null
    val year = match.groupValues[1].toIntOrNull() ?: return null
    if (year == 0) return null
    val withOffset = if (match.groupValues[8].isEmpty()) "${text}Z" else text
    val instant = runCatching { Instant.parse(withOffset) }.getOrNull() ?: return null
    val dt: LocalDateTime = instant.toLocalDateTime(TimeZone.UTC)
    fun two(n: Int): String = n.toString().padStart(2, '0')
    return "${dt.year}-${two(dt.month.number)}-${two(dt.day)}T${two(dt.hour)}:${two(dt.minute)}:${two(dt.second)}Z"
}

/** Unix seconds for a service `created_at` value, or null when it does not normalize. */
public fun createdAtUnix(text: String): Long? {
    val normalized = normalizeCreatedAt(text) ?: return null
    return runCatching { Instant.parse(normalized).epochSeconds }.getOrNull()
}

/**
 * The viewer's `cleanText`: a wire/CSV text value must be bounded in
 * UTF-8 bytes and NUL-free. (The viewer additionally requires the
 * value to round-trip through its UTF-8 converter; this core's LLSD
 * and CSV parsers already decode UTF-8, so a value that reaches here
 * is a valid string — the byte bound and the NUL check are the
 * checks that still have work to do.)
 */
public fun cleanText(value: String, limitBytes: Int): Boolean =
    '\u0000' !in value && value.encodeToByteArray().size <= limitBytes

/** Whether [text] is a canonical lowercase UUID (the viewer's `parseCanonicalUuid`). */
public fun isCanonicalUuid(text: String): Boolean =
    text.length == 36 && text == text.lowercase() && Uuid.parse(text) != null && Uuid.parse(text)!!.toString() == text

/**
 * Parses a CSV-stored dialog value — a decimal integer with no
 * leading zero (the viewer stores dialogs as decimal text) — or
 * null when it is not a persisted direct dialog.
 */
public fun parseDecimalDialog(text: String): Int? {
    if (text.isEmpty()) return null
    if (text.length > 1 && text[0] == '0') return null
    if (text.any { it !in '0'..'9' }) return null
    val dialog = text.toIntOrNull() ?: return null
    return dialog.takeIf { it in PERSISTED_DIRECT_DIALOGS }
}

/**
 * One persisted direct-message row, as the chat service stores it.
 * `msgId` is the raw UUIDv1 string (the service identity, kept for
 * cursors and CSV round-trips); [key] is its [TimeUuidKey] sort
 * order. [createdAt] is the normalized `created_at` string;
 * [createdAtUnix] its unix seconds, the value dedup compares.
 */
public data class ServiceChatRow(
    val conversationId: String,
    val msgId: String,
    val key: TimeUuidKey,
    val fromId: Uuid,
    val fromName: String,
    val message: String,
    val dialog: Int,
    val createdAt: String,
    val createdAtUnix: Long,
)

/** One entry of the conversation-list answer: a resident and the newest service row known for them. */
public data class ConversationListEntry(
    val residentId: Uuid,
    /** The list's `last_msg_id` as text (a UUIDv1 string; the list invalidates when it does not parse). */
    val lastMsgIdText: String,
    /** The list's `last_msg_id` as a key. */
    val lastMsgId: TimeUuidKey,
)

/**
 * One history page: the rows newest-first, the cursor for the next
 * page (the last row's `msg_id`, null when the page is terminal),
 * and whether the pass is complete — true when the page is empty or
 * a row's key reaches the deletion cutoff, the viewer's two terminal
 * conditions. Rows at or below the cutoff are suppressed from
 * [rows], not merely flagged.
 */
public data class ChatHistoryPage(
    val rows: List<ServiceChatRow>,
    val nextCursor: String?,
    val terminal: Boolean,
)

/**
 * The chat-service wire codec: the LLSD shapes of the list and
 * history answers, validated the way the viewer validates them —
 * the whole page invalidates on any bad row, a wrong
 * `conversation_id` echo or `limit` invalidates the page, and
 * continuation pages must carry the requested cursor back.
 * Bodies decode as LLSD XML first, then LLSD binary, the same
 * fallback [OfflineMessagesProtocol] uses.
 */
public object ChatHistoryProtocol {
    /** The capability that lists the resident's direct conversations. */
    public const val LIST_CAP: String = "PersistentChatConversationsRequest"

    /** The capability that serves one conversation's history pages. */
    public const val HISTORY_CAP: String = "PersistentChatHistoryRequest"

    /** The LLSD body of a history request: `{conversation_id, limit: 100, before_msg_id?}`. */
    public fun historyRequestBody(conversationId: String, beforeMsgId: String?): String =
        Llsd.toXml(
            if (beforeMsgId == null) {
                mapOf("conversation_id" to conversationId, "limit" to CHAT_HISTORY_PAGE_LIMIT)
            } else {
                mapOf("conversation_id" to conversationId, "limit" to CHAT_HISTORY_PAGE_LIMIT, "before_msg_id" to beforeMsgId)
            },
        )

    /** Parses a conversation-list answer; null when the body is not a valid list for this agent. */
    public fun parseConversationList(body: ByteArray, agentId: Uuid): List<ConversationListEntry>? {
        val decoded = decodeLlsd(body) as? List<*> ?: return null
        if (decoded.size > CHAT_HISTORY_LIST_LIMIT) return null
        val entries = ArrayList<ConversationListEntry>(decoded.size)
        val seen = HashSet<Uuid>()
        for (raw in decoded) {
            val map = raw as? Map<*, *> ?: return null
            val conversationType = map["conversation_type"] as? String ?: return null
            val conversationId = map["conversation_id"] as? String ?: return null
            // Every row must carry a known type and a bounded
            // canonical conversation id, even when the row itself is
            // ignored below.
            if (conversationId.isEmpty() || !cleanText(conversationId, 512)) return null
            if (conversationType != "direct" && conversationType != "group" && conversationType != "adhoc") return null
            if (conversationType != "direct") {
                // Validated and ignored: group and adhoc
                // conversations are out of scope even for Linden.
                continue
            }
            // A direct entry needs a valid latest-message token and
            // no duplicate participant.
            val otherParticipantText = map["other_participant_id"] as? String ?: return null
            if (!isCanonicalUuid(otherParticipantText)) return null
            val residentId = Uuid.parse(otherParticipantText)!!
            if (residentId == agentId) return null
            val lastMsgIdText = map["last_msg_id"] as? String ?: return null
            val lastMsgId = parseTimeUuid(lastMsgIdText) ?: return null
            if (conversationId != directConversationId(agentId, residentId)) return null
            if (!seen.add(residentId)) return null
            // The service also lists system traffic with a null
            // participant; only resident conversations can have a
            // local history archive.
            if (residentId != Uuid.ZERO) {
                entries += ConversationListEntry(
                    residentId = residentId,
                    lastMsgIdText = lastMsgIdText,
                    lastMsgId = lastMsgId,
                )
            }
        }
        return entries
    }

    /**
     * Parses one history page for [residentId]; null when the body is
     * not a valid page. `requestedCursor` is the `before_msg_id` this
     * page was asked for (null on the head page): the answer must
     * omit `before_msg_id` on the head and echo the cursor on a
     * continuation. Rows must be strictly descending by key, each
     * below the cursor, and the page is terminal when it is empty or
     * a row's key reaches [deletedBeforeTicks] (inclusive).
     */
    public fun parseHistoryPage(
        body: ByteArray,
        agentId: Uuid,
        residentId: Uuid,
        requestedCursor: String?,
        deletedBeforeTicks: ULong = 0UL,
    ): ChatHistoryPage? {
        val root = decodeLlsd(body) as? Map<*, *> ?: return null
        val conversationId = root["conversation_id"] as? String ?: return null
        if (conversationId != directConversationId(agentId, residentId)) return null
        // The limit must be an LLSD integer equal to the page size —
        // a real or a string "100" is a coercible type and invalidates
        // the page (this core's LLSD parser maps <integer> to Int).
        val limit = root["limit"] as? Int ?: return null
        if (limit != CHAT_HISTORY_PAGE_LIMIT) return null
        val beforeMsgId = root["before_msg_id"] as? String
        if (requestedCursor == null) {
            if (beforeMsgId != null) return null
        } else {
            if (beforeMsgId != requestedCursor) return null
        }
        val rawMessages = root["messages"] as? List<*> ?: return null
        if (rawMessages.size > CHAT_HISTORY_PAGE_LIMIT) return null
        val rows = ArrayList<ServiceChatRow>(rawMessages.size)
        var previous: TimeUuidKey? = null
        var cursorKey: TimeUuidKey? = null
        if (requestedCursor != null) {
            cursorKey = parseTimeUuid(requestedCursor) ?: return null
        }
        var terminal = rawMessages.isEmpty()
        for (raw in rawMessages) {
            val map = raw as? Map<*, *> ?: return null
            val row = parseServiceRow(map, agentId, residentId) ?: return null
            if (cursorKey != null && row.key >= cursorKey) return null
            if (previous != null && row.key >= previous) return null
            previous = row.key
            // The deletion cutoff is inclusive: a row at or below it
            // ends the pass and is suppressed from the page, as are
            // the older rows that follow it in this page.
            if (row.key.ticks <= deletedBeforeTicks) {
                terminal = true
            } else {
                rows += row
            }
        }
        val nextCursor = if (terminal || rows.isEmpty()) null else rows.last().msgId
        return ChatHistoryPage(rows, nextCursor, terminal)
    }

    /** Parses and cross-validates one service row map; null on any bad field. */
    public fun parseServiceRow(map: Map<*, *>, agentId: Uuid, residentId: Uuid): ServiceChatRow? {
        val conversationId = map["conversation_id"] as? String ?: return null
        if (conversationId != directConversationId(agentId, residentId)) return null
        val msgId = map["msg_id"] as? String ?: return null
        val key = parseTimeUuid(msgId) ?: return null
        val fromIdText = map["from_id"] as? String ?: return null
        if (!isCanonicalUuid(fromIdText)) return null
        val fromId = Uuid.parse(fromIdText)!!
        if (fromId != agentId && fromId != residentId) return null
        val fromName = map["from_name"] as? String ?: return null
        if (!cleanText(fromName, 256)) return null
        val message = map["message"] as? String ?: return null
        if (!cleanText(message, 1024)) return null
        val dialog = map["dialog"] as? Int ?: return null
        if (dialog !in PERSISTED_DIRECT_DIALOGS) return null
        val createdAtRaw = map["created_at"] as? String ?: return null
        val createdAt = normalizeCreatedAt(createdAtRaw) ?: return null
        val createdAtUnixValue = createdAtUnix(createdAtRaw) ?: return null
        return ServiceChatRow(
            conversationId = conversationId,
            msgId = msgId,
            key = key,
            fromId = fromId,
            fromName = fromName,
            message = message,
            dialog = dialog,
            createdAt = createdAt,
            createdAtUnix = createdAtUnixValue,
        )
    }

    private fun decodeLlsd(body: ByteArray): Any? =
        runCatching { Llsd.parseXml(body) }.getOrNull()
            ?: runCatching { LlsdBinary.parse(body).value }.getOrNull()
}

/**
 * The durable per-resident archive format: one CSV file per
 * resident, `chat_service_<uuid>.csv`, plus the
 * `chat_service_index.csv` listing them. The core holds the format;
 * the shell owns the files (the U-51 blacklist split). Rows are
 * written oldest-first, as the viewer publishes them; a reader
 * reverses into newest-first order for the store.
 */
public object ChatHistoryCsv {
    /** The header line of every archive file and of the index. */
    public const val HEADER: String = "conversation_id,msg_id,from_id,from_name,message,dialog,created_at"

    /** The header line of the archive index. */
    public const val INDEX_HEADER: String = "filename,agent_id,agent_name,display_name"

    /** The viewer's `quoteCsv`: quote only when the value contains `,` `"` CR or LF, doubling embedded quotes. */
    public fun quoteCsv(value: String): String {
        if (value.none { it == ',' || it == '"' || it == '\r' || it == '\n' }) return value
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            sb.append(ch)
            if (ch == '"') sb.append('"')
        }
        sb.append('"')
        return sb.toString()
    }

    /** One row as a CSV record line (no trailing newline). */
    public fun rowToCsv(row: ServiceChatRow): String =
        listOf(
            row.conversationId,
            row.msgId,
            row.fromId.toString(),
            row.fromName,
            row.message,
            row.dialog.toString(),
            row.createdAt,
        ).joinToString(",") { quoteCsv(it) }

    /** The result of parsing archive text: the records in file order, and whether the tail was torn. */
    public data class CsvParseResult(
        val records: List<List<String>>,
        /** True when the text ends mid-record (an open quote or a pending field) — the viewer's torn-tail case. */
        val tornTail: Boolean,
    )

    /**
     * Parses RFC-4180 records incrementally — quoted fields may span
     * newlines, `""` inside a quoted field is one `"`, and a record
     * ends at CR LF, LF or CR outside quotes — the viewer's
     * `readRecord`. A torn tail reports as [CsvParseResult.tornTail]
     * and is dropped, never half-read.
     */
    public fun parseCsvRecords(text: String): CsvParseResult {
        val records = ArrayList<List<String>>()
        val fields = ArrayList<String>()
        val field = StringBuilder()
        var inQuotes = false
        var fieldStarted = false
        var recordStarted = false
        var torn = false
        var i = 0
        fun endField() {
            fields += field.toString()
            field.clear()
            fieldStarted = false
        }
        fun endRecord() {
            endField()
            records += fields.toList()
            fields.clear()
        }
        while (i < text.length) {
            val ch = text[i]
            recordStarted = true
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        field.append('"')
                        i += 2
                    } else {
                        inQuotes = false
                        i++
                    }
                } else {
                    field.append(ch)
                    i++
                }
            } else {
                when {
                    ch == '"' && !fieldStarted && field.isEmpty() -> {
                        inQuotes = true
                        fieldStarted = true
                        i++
                    }
                    ch == ',' -> {
                        endField()
                        i++
                    }
                    ch == '\r' || ch == '\n' -> {
                        if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                        endRecord()
                        recordStarted = false
                        i++
                    }
                    else -> {
                        field.append(ch)
                        fieldStarted = true
                        i++
                    }
                }
            }
        }
        if (inQuotes) {
            torn = true
        } else if (recordStarted) {
            // A trailing record without its newline is complete when
            // it closed cleanly; only an open quote tears it.
            endRecord()
        }
        return CsvParseResult(records, torn)
    }

    /**
     * Validates one 7-field archive record into a row — the viewer's
     * `rowFromFields`: every field and cross-field identity
     * constraint must match the current account and resident, or the
     * whole record is dropped.
     */
    public fun rowFromFields(fields: List<String>, agentId: Uuid, residentId: Uuid): ServiceChatRow? {
        if (fields.size != 7) return null
        if (fields[0] != directConversationId(agentId, residentId)) return null
        val key = parseTimeUuid(fields[1]) ?: return null
        if (!isCanonicalUuid(fields[2])) return null
        val fromId = Uuid.parse(fields[2])!!
        if (fromId != agentId && fromId != residentId) return null
        if (!cleanText(fields[3], 256) || !cleanText(fields[4], 1024)) return null
        val dialog = parseDecimalDialog(fields[5]) ?: return null
        val createdAt = normalizeCreatedAt(fields[6]) ?: return null
        val createdAtUnixValue = createdAtUnix(fields[6]) ?: return null
        return ServiceChatRow(
            conversationId = fields[0],
            msgId = fields[1],
            key = key,
            fromId = fromId,
            fromName = fields[3],
            message = fields[4],
            dialog = dialog,
            createdAt = createdAt,
            createdAtUnix = createdAtUnixValue,
        )
    }
}

/** What a live message was when the core captured it — the viewer's `chat_service_time_source`. */
public enum class LiveTimeSource {
    /** An online arrival: the service row may lag the receipt by up to 60 s, or lead it by 5 s. */
    RECEIPT,

    /** One of our own sends, captured before any service echo: service rows at or below the after-key cannot be it. */
    LOCAL,

    /** A saved send time (an offline message's stored timestamp): the service row must match to the second. */
    SENT,
}

/**
 * A live 1:1 message captured for dedup, as the viewer captures it
 * in `prepareLiveMessage`/`recordLiveMessage`: the text as shown,
 * the pre-translation body ([originalText] — service bodies omit
 * offline notices and translations, so the comparison uses the
 * original), the sender, the capture time in unix seconds, the time
 * source, and — for our own sends — the latest service key known
 * when the message was sent ([afterKey]).
 */
public data class LiveOccurrence(
    val text: String,
    val originalText: String,
    val fromId: Uuid,
    val fromName: String,
    val timestampSec: Long,
    val timeSource: LiveTimeSource,
    val afterKey: TimeUuidKey? = null,
)

/**
 * Whether a service row and a live occurrence are the same message —
 * the viewer's `sameDirectHistoryOccurrence`, for the core's seam:
 * the same plaintext body (against the live message's original,
 * pre-translation text), the same sender (UUIDs are authoritative
 * here — the viewer's resident-username fallback exists only for
 * plaintext logs, which this core has none of), and a timestamp in
 * the window the time source allows: receipt delay in [−5 s, +60 s],
 * local skew within ±59 s with the after-key exclusion, sent exact
 * to the second. A live occurrence with no timestamp never matches.
 */
public fun sameOccurrence(row: ServiceChatRow, live: LiveOccurrence): Boolean {
    if (live.timestampSec <= 0) return false
    if (row.message != live.originalText) return false
    if (row.fromId != live.fromId) return false
    val serviceTs = row.createdAtUnix
    return when (live.timeSource) {
        LiveTimeSource.RECEIPT -> {
            val delay = live.timestampSec - serviceTs
            delay in -CHAT_HISTORY_MAX_SERVICE_LEAD_SEC..CHAT_HISTORY_MAX_DELIVERY_DELAY_SEC
        }
        LiveTimeSource.LOCAL -> {
            val after = live.afterKey
            if (after != null && row.key <= after) return false
            val skew = live.timestampSec - serviceTs
            skew in -CHAT_HISTORY_MAX_LOCAL_CLOCK_SKEW_SEC..CHAT_HISTORY_MAX_LOCAL_CLOCK_SKEW_SEC
        }
        LiveTimeSource.SENT -> serviceTs == live.timestampSec
    }
}

/**
 * The service rows no live occurrence already covers — the viewer's
 * `filterDuplicates` for the service-only seam (no plaintext rows to
 * reconcile). Deliveries inside the historical window are reserved
 * in priority order (sent first, then receipt, then local, newest
 * first within a priority — the viewer's ascending priority sort);
 * exact sends and receipts claim the first matching row in
 * timestamp-descending order, and local echoes are then matched
 * set-wise per (sender, body) group, maximizing the match count
 * before minimizing total skew (the viewer's
 * `matchLocalOccurrences` objective). A service row is consumed at
 * most once.
 */
public fun filterDuplicates(
    serviceRows: List<ServiceChatRow>,
    live: List<LiveOccurrence>,
): List<ServiceChatRow> {
    if (serviceRows.isEmpty() || live.isEmpty()) return serviceRows
    var minServiceTs = Long.MAX_VALUE
    var maxServiceTs = Long.MIN_VALUE
    for (row in serviceRows) {
        val ts = row.createdAtUnix
        if (ts < minServiceTs) minServiceTs = ts
        if (ts > maxServiceTs) maxServiceTs = ts
    }
    val windowStart = minServiceTs - CHAT_HISTORY_MAX_LOCAL_CLOCK_SKEW_SEC
    val windowEnd = maxServiceTs + CHAT_HISTORY_MAX_DELIVERY_DELAY_SEC
    val inWindow = live.filter { it.timestampSec in windowStart..windowEnd }
    if (inWindow.isEmpty()) return serviceRows
    val deliveries = inWindow.sortedWith(
        compareBy<LiveOccurrence> {
            when (it.timeSource) {
                LiveTimeSource.SENT -> 0
                LiveTimeSource.RECEIPT -> 1
                LiveTimeSource.LOCAL -> 2
            }
        }.thenByDescending { it.timestampSec },
    )
    val deliveryKeys = HashSet<Pair<Uuid, String>>(deliveries.size * 2)
    for (delivery in deliveries) {
        deliveryKeys.add(delivery.fromId to delivery.originalText)
    }
    val buckets = HashMap<Pair<Uuid, String>, ArrayList<Int>>(deliveryKeys.size * 2)
    for (i in serviceRows.indices) {
        val row = serviceRows[i]
        val key = row.fromId to row.message
        if (key in deliveryKeys) {
            buckets.getOrPut(key) { ArrayList() }.add(i)
        }
    }
    if (buckets.isEmpty()) return serviceRows

    val descComparator = compareByDescending<Int> { serviceRows[it].createdAtUnix }.thenBy { it }
    for (bucket in buckets.values) {
        if (bucket.size > 1) bucket.sortWith(descComparator)
    }

    val consumed = BooleanArray(serviceRows.size)
    var consumedCount = 0

    // Exact sends and receipts first, in the priority order above.
    for (delivery in deliveries) {
        if (delivery.timeSource == LiveTimeSource.LOCAL) continue
        if (delivery.timestampSec <= 0) continue
        val bucket = buckets[delivery.fromId to delivery.originalText] ?: continue
        val maxAllowedTs: Long
        val minAllowedTs: Long
        if (delivery.timeSource == LiveTimeSource.SENT) {
            maxAllowedTs = delivery.timestampSec
            minAllowedTs = delivery.timestampSec
        } else {
            maxAllowedTs = delivery.timestampSec + CHAT_HISTORY_MAX_SERVICE_LEAD_SEC
            minAllowedTs = delivery.timestampSec - CHAT_HISTORY_MAX_DELIVERY_DELAY_SEC
        }
        // Binary search for the first position in the descending bucket with createdAtUnix <= maxAllowedTs.
        var lo = 0
        var hi = bucket.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (serviceRows[bucket[mid]].createdAtUnix > maxAllowedTs) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        for (p in lo until bucket.size) {
            val rowIndex = bucket[p]
            val row = serviceRows[rowIndex]
            if (row.createdAtUnix < minAllowedTs) break
            if (consumed[rowIndex]) continue
            if (sameOccurrence(row, delivery)) {
                consumed[rowIndex] = true
                consumedCount++
                break
            }
        }
    }

    // Local echoes, set-wise per (sender, body) group.
    val localGroups = LinkedHashMap<Pair<Uuid, String>, ArrayList<LiveOccurrence>>()
    for (delivery in deliveries) {
        if (delivery.timeSource == LiveTimeSource.LOCAL) {
            localGroups.getOrPut(delivery.fromId to delivery.originalText) { ArrayList() }.add(delivery)
        }
    }
    for ((key, groupLocals) in localGroups) {
        val bucket = buckets[key] ?: continue
        val unconsumedIndices = ArrayList<Int>(bucket.size)
        for (rowIndex in bucket) {
            if (!consumed[rowIndex]) unconsumedIndices.add(rowIndex)
        }
        if (unconsumedIndices.isEmpty()) continue
        val matchedIndices = matchLocalOccurrences(groupLocals, serviceRows, unconsumedIndices)
        for (rowIndex in matchedIndices) {
            if (!consumed[rowIndex]) {
                consumed[rowIndex] = true
                consumedCount++
            }
        }
    }

    if (consumedCount == 0) return serviceRows
    val unmatched = ArrayList<ServiceChatRow>(serviceRows.size - consumedCount)
    for (i in serviceRows.indices) {
        if (!consumed[i]) unmatched.add(serviceRows[i])
    }
    return unmatched
}

/**
 * Maximum-count, minimum-skew matching of one (sender, body)
 * group's local occurrences against its service rows — the
 * viewer's `matchLocalOccurrences` objective, computed here by a
 * plain dynamic program (the groups are small: a page holds at most
 * 100 rows). Both sides arrive sorted by timestamp; a pair is
 * valid only under [sameOccurrence].
 */
private fun matchLocalOccurrences(
    locals: List<LiveOccurrence>,
    serviceRows: List<ServiceChatRow>,
    serviceIndices: List<Int>,
): List<Int> {
    val sortedLocals = locals.sortedBy { it.timestampSec }
    val sortedServiceIndices = serviceIndices.sortedWith(
        compareBy<Int> { serviceRows[it].createdAtUnix }.thenBy { it },
    )
    val n = sortedLocals.size
    val m = sortedServiceIndices.size
    // dp[i][j] = best (pairs, -totalSkew) over the first i locals and first j service rows.
    val count = Array(n + 1) { IntArray(m + 1) }
    val skew = Array(n + 1) { LongArray(m + 1) }
    for (i in 1..n) {
        for (j in 1..m) {
            var bestCount = maxOf(count[i - 1][j], count[i][j - 1])
            var bestSkew = if (count[i - 1][j] >= count[i][j - 1]) skew[i - 1][j] else skew[i][j - 1]
            val local = sortedLocals[i - 1]
            val row = serviceRows[sortedServiceIndices[j - 1]]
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
    // Trace back the chosen pairs.
    val matched = ArrayList<Int>()
    var i = n
    var j = m
    while (i > 0 && j > 0) {
        val local = sortedLocals[i - 1]
        val rowIndex = sortedServiceIndices[j - 1]
        val row = serviceRows[rowIndex]
        if (sameOccurrence(row, local)) {
            val pairCount = count[i - 1][j - 1] + 1
            val pairSkew = skew[i - 1][j - 1] + kotlin.math.abs(local.timestampSec - row.createdAtUnix)
            if (count[i][j] == pairCount && skew[i][j] == pairSkew) {
                matched += rowIndex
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
    return matched
}

/**
 * The union of loaded rows and freshly fetched rows by service id —
 * the viewer's `mergeHistory`: loaded rows win identity (a fresh row
 * with the same `msg_id` is the same row), and the result is
 * newest-first by key.
 */
public fun mergeHistoryRows(
    loaded: List<ServiceChatRow>,
    fresh: List<ServiceChatRow>,
): List<ServiceChatRow> {
    if (loaded.isEmpty() && fresh.isEmpty()) return emptyList()
    val knownIds = HashSet<String>((loaded.size + fresh.size).coerceAtLeast(16))
    var loadedSorted = true
    var loadedHasDuplicates = false
    for (i in loaded.indices) {
        val row = loaded[i]
        if (!knownIds.add(row.msgId)) {
            loadedHasDuplicates = true
        }
        if (loadedSorted && i > 0 && loaded[i - 1].key < row.key) {
            loadedSorted = false
        }
    }
    if (loadedHasDuplicates) {
        val byId = LinkedHashMap<String, ServiceChatRow>(loaded.size + fresh.size)
        for (row in loaded) byId[row.msgId] = row
        for (row in fresh) if (!byId.containsKey(row.msgId)) byId[row.msgId] = row
        return byId.values.sortedByDescending { it.key }
    }
    val uniqueFresh = ArrayList<ServiceChatRow>(fresh.size)
    var freshSorted = true
    for (row in fresh) {
        if (knownIds.add(row.msgId)) {
            if (freshSorted && uniqueFresh.isNotEmpty() && uniqueFresh[uniqueFresh.size - 1].key < row.key) {
                freshSorted = false
            }
            uniqueFresh.add(row)
        }
    }
    if (uniqueFresh.isEmpty()) {
        return if (loadedSorted) loaded.toList() else loaded.sortedByDescending { it.key }
    }
    if (!freshSorted) {
        uniqueFresh.sortByDescending { it.key }
    }
    if (loaded.isEmpty()) return uniqueFresh
    val sortedLoaded = if (loadedSorted) loaded else loaded.sortedByDescending { it.key }
    return mergeSortedHistoryRows(sortedLoaded, uniqueFresh)
}

private fun mergeSortedHistoryRows(
    loaded: List<ServiceChatRow>,
    fresh: List<ServiceChatRow>,
): List<ServiceChatRow> {
    val merged = ArrayList<ServiceChatRow>(loaded.size + fresh.size)
    var i = 0
    var j = 0
    while (i < loaded.size && j < fresh.size) {
        if (loaded[i].key >= fresh[j].key) {
            merged.add(loaded[i++])
        } else {
            merged.add(fresh[j++])
        }
    }
    while (i < loaded.size) merged.add(loaded[i++])
    while (j < fresh.size) merged.add(fresh[j++])
    return merged
}

/**
 * Interleaves service rows into a live conversation, oldest-first —
 * the viewer's `interleaveHistory` for the service-only seam: rows
 * land by their UTC timestamp among the live entries, service rows
 * first on a tie (they are the older record of the same moment),
 * and live order is otherwise preserved. [liveEntries] must already
 * be in timestamp order; [toEntry] converts a row to the chat
 * entry the shell displays (the session supplies the id and the
 * conversation's session id).
 */
public fun interleaveHistory(
    serviceRows: List<ServiceChatRow>,
    liveEntries: List<ChatEntry>,
    toEntry: (ServiceChatRow) -> ChatEntry,
): List<ChatEntry> {
    if (serviceRows.isEmpty()) return liveEntries
    if (liveEntries.isEmpty()) return serviceRows.sortedBy { it.createdAtUnix }.map(toEntry)
    val rows = serviceRows.sortedBy { it.createdAtUnix }
    val merged = ArrayList<ChatEntry>(rows.size + liveEntries.size)
    var r = 0
    for (live in liveEntries) {
        while (r < rows.size && rows[r].createdAtUnix * 1000L <= live.timestampMs) {
            merged += toEntry(rows[r])
            r++
        }
        merged += live
    }
    while (r < rows.size) {
        merged += toEntry(rows[r])
        r++
    }
    return merged
}

/**
 * One resident's synced history state. Rows are newest-first.
 * [advertisedToken] is the list's `last_msg_id` — the newest row
 * the service claims; [coveredToken] is the advertised token as of
 * the last complete pass (the pass proved everything down to the
 * deletion cutoff or the beginning is held); [newest] is the newest
 * row actually held. A re-sync is due when the advertised token
 * moves past both [newest] and [coveredToken].
 */
public data class ResidentHistory(
    val residentId: Uuid,
    val listed: Boolean = false,
    val advertisedToken: TimeUuidKey? = null,
    val coveredToken: TimeUuidKey? = null,
    val newest: TimeUuidKey? = null,
    val rows: List<ServiceChatRow> = emptyList(),
    val syncing: Boolean = false,
    val lastSyncMs: Long = 0L,
    val lastActivityMs: Long = 0L,
    /** Live occurrences captured this login, for dedup (bounded at [ChatHistoryStore.MAX_LIVE_OCCURRENCES]). */
    val live: List<LiveOccurrence> = emptyList(),
)

/**
 * The per-login history store: one [ResidentHistory] per resident,
 * published as a flow for the shell. Cleared on each new login
 * (the viewer keeps its archives on disk across logins; the core's
 * durable half is the CSV format above, which the shell reads back
 * into the store through [applyPage] after login).
 *
 * Shell-owned gates, mirroring the viewer's
 * `servicePresentationAllowed()`: [transcriptConsent] is the
 * `KeepConversationLogTranscripts > 1` setting (default true — the
 * shell sets it false when the user opts out), and
 * [historySuppressed] is set while a deletion or unsafe state is in
 * flight. [deletedBeforeTicks] is the account-wide deletion cutoff
 * from the shell's `chat_service_state.xml` (0 = none).
 */
public class ChatHistoryStore {
    public companion object {
        /** Live occurrences kept per resident (the viewer keeps a session's captures; this bounds the list). */
        public const val MAX_LIVE_OCCURRENCES: Int = 500
    }

    private val _histories = MutableStateFlow<Map<Uuid, ResidentHistory>>(emptyMap())
    /** The synced history per resident, keyed by resident id. */
    public val histories: StateFlow<Map<Uuid, ResidentHistory>> = _histories

    /** The account-wide deletion cutoff in TimeUuid ticks (0 = no cutoff). */
    public var deletedBeforeTicks: ULong = 0UL

    /** The transcript-consent gate (`KeepConversationLogTranscripts > 1`). */
    public var transcriptConsent: Boolean = true

    /** True while a deletion or unsafe state suppresses history presentation. */
    public var historySuppressed: Boolean = false

    /** Whether history may be presented at all (the viewer's `servicePresentationAllowed()` minus rollout). */
    public fun historyAllowed(): Boolean = transcriptConsent && !historySuppressed

    /** One resident's state, or null when nothing is known about them. */
    public fun historyFor(residentId: Uuid): ResidentHistory? = _histories.value[residentId]

    /** The rows held for a resident, newest-first (empty when unknown). */
    public fun rowsFor(residentId: Uuid): List<ServiceChatRow> =
        _histories.value[residentId]?.rows ?: emptyList()

    /** The latest service key known for a resident — the after-key for our next send (null when none is known). */
    public fun latestServiceKey(residentId: Uuid): TimeUuidKey? {
        val history = _histories.value[residentId] ?: return null
        val newest = history.newest
        val covered = history.coveredToken
        return when {
            newest != null && covered != null -> maxOf(newest, covered)
            newest != null -> newest
            covered != null -> covered
            else -> null
        }
    }

    /** Whether a resident's history needs a sync pass (their advertised token moved past what is held). */
    public fun needsSync(residentId: Uuid): Boolean {
        val history = _histories.value[residentId] ?: return false
        val advertised = history.advertisedToken ?: return false
        val held = maxOf(history.newest ?: TimeUuidKey.ZERO, history.coveredToken ?: TimeUuidKey.ZERO)
        return advertised > held
    }

    /** Applies a conversation-list answer: marks residents listed and records their advertised tokens. */
    public fun updateList(entries: List<ConversationListEntry>, nowMs: Long) {
        _histories.update { current ->
            val next = current.toMutableMap()
            for (entry in entries) {
                val existing = next[entry.residentId]
                next[entry.residentId] = (existing ?: ResidentHistory(entry.residentId)).copy(
                    listed = true,
                    advertisedToken = entry.lastMsgId,
                    lastSyncMs = existing?.lastSyncMs ?: nowMs,
                )
            }
            next
        }
    }

    /** Records direct-message activity with a resident (a live message either way, or a persisted dialog). */
    public fun noteActivity(residentId: Uuid, nowMs: Long) {
        _histories.update { current ->
            val existing = current[residentId] ?: ResidentHistory(residentId)
            current + (residentId to existing.copy(lastActivityMs = nowMs))
        }
    }

    /** Records a live 1:1 message for dedup (and notes the activity it is). */
    public fun recordLive(residentId: Uuid, occurrence: LiveOccurrence, nowMs: Long) {
        _histories.update { current ->
            val existing = current[residentId] ?: ResidentHistory(residentId)
            val live = (existing.live + occurrence).takeLast(MAX_LIVE_OCCURRENCES)
            current + (residentId to existing.copy(lastActivityMs = nowMs, live = live))
        }
    }

    /** Marks a sync pass starting for a resident. */
    public fun beginSync(residentId: Uuid, nowMs: Long) {
        _histories.update { current ->
            val existing = current[residentId] ?: ResidentHistory(residentId)
            current + (residentId to existing.copy(syncing = true, lastSyncMs = nowMs))
        }
    }

    /**
     * Applies one fetched page: merges the rows (loaded rows win
     * identity), recomputes the newest key, and — when the page is
     * terminal — records the advertised token the pass started from
     * as covered. Returns the rows that are new to the store. The
     * pass's `syncing` flag is the session's to manage (see
     * `ViewerSession.syncChatHistoryResident`); applying a page —
     * including loading the shell's CSV archive after login — never
     * touches it.
     */
    public fun applyPage(
        residentId: Uuid,
        rows: List<ServiceChatRow>,
        terminal: Boolean,
        advertisedAtPassStart: TimeUuidKey?,
        nowMs: Long,
    ): List<ServiceChatRow> {
        var added: List<ServiceChatRow> = emptyList()
        _histories.update { current ->
            val existing = current[residentId] ?: ResidentHistory(residentId)
            val knownIds = HashSet<String>((existing.rows.size + rows.size).coerceAtLeast(16))
            for (row in existing.rows) knownIds.add(row.msgId)
            val newRows = ArrayList<ServiceChatRow>(rows.size)
            val uniqueNewRows = ArrayList<ServiceChatRow>(rows.size)
            var uniqueFreshSorted = true
            val seenNewIds = HashSet<String>(rows.size.coerceAtLeast(16))
            for (row in rows) {
                if (row.msgId !in knownIds) {
                    newRows.add(row)
                    if (seenNewIds.add(row.msgId)) {
                        if (uniqueFreshSorted && uniqueNewRows.isNotEmpty() && uniqueNewRows[uniqueNewRows.size - 1].key < row.key) {
                            uniqueFreshSorted = false
                        }
                        uniqueNewRows.add(row)
                    }
                }
            }
            added = newRows
            val merged = if (uniqueNewRows.isEmpty()) {
                existing.rows
            } else {
                if (!uniqueFreshSorted) uniqueNewRows.sortByDescending { it.key }
                if (existing.rows.isEmpty()) uniqueNewRows else mergeSortedHistoryRows(existing.rows, uniqueNewRows)
            }
            val newest = merged.firstOrNull()?.key
            current + (residentId to existing.copy(
                rows = merged,
                newest = newest,
                coveredToken = if (terminal) (advertisedAtPassStart ?: newest ?: TimeUuidKey.ZERO) else existing.coveredToken,
                lastSyncMs = nowMs,
            ))
        }
        return added
    }

    /** Marks a sync pass finished without a terminal page (failed or cancelled): the resident stays due for a retry. */
    public fun endSync(residentId: Uuid, nowMs: Long) {
        _histories.update { current ->
            val existing = current[residentId] ?: return@update current
            current + (residentId to existing.copy(syncing = false, lastSyncMs = nowMs))
        }
    }

    /** Clears all per-login history state (called on each new login). */
    public fun clear() {
        _histories.value = emptyMap()
    }
}

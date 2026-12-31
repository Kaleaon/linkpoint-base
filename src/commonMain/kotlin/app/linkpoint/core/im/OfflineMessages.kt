@file:Suppress("ktlint:standard:filename")

package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.LlsdBinary
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Incoming

/**
 * The ReadOfflineMsgs capability's payload (design §14 U-19): the
 * messages the grid stored while we were offline, as one LLSD document.
 *
 * Offline IM has two retrieval mechanisms, and the viewer picks
 * exactly one per login (the official viewer's
 * `LLIMProcessing::requestOfflineMessages`, mirrored by
 * LibreMetaverse's `RetrieveInstantMessagesAsync`):
 *
 *  - the **capability path** — a GET on the region's `ReadOfflineMsgs`
 *    capability, but only when the region also offers
 *    `AcceptFriendship` and `AcceptGroupInvite` (cap-delivered offers
 *    carry no UDP session/transaction context, so those two caps are
 *    what make accepting them possible; without the trio the cap is
 *    not used at all). The answer is an LLSD document whose payload is
 *    either a bare array whose first element is the message array, or
 *    a map holding the array under a `messages` key — both shapes are
 *    live on grids today, mid-rollout (the viewer's "Todo: once
 *    dirtsim-369 releases, remove one of the map/array options").
 *  - the **legacy path** — the UDP `RetrieveInstantMessages` request,
 *    after which the simulator sends the stored messages as ordinary
 *    ImprovedInstantMessages with the Offline byte set. OpenSim only
 *    implements this path (its OfflineMessageModule answers the UDP
 *    request; it offers no ReadOfflineMsgs cap).
 *
 * Either way the store is drained by the retrieval, and exactly one
 * path runs once per login, so a message cannot arrive twice. The
 * session feeds cap-delivered messages through the same dispatch as
 * live ones, marked offline with their original send timestamps.
 *
 * Message fields (the viewer's per-message reads in
 * `requestOfflineMessagesCoro`, cross-checked against LibreMetaverse's
 * OfflineMessageHandlerCallback): `from_agent_id`, `from_agent_name`,
 * `to_agent_id`, `region_id`, `dialog`, `transaction-id` (the IM
 * session id; for a task message — dialog 19 — with a null transaction
 * id, `asset_id` takes its place), `timestamp` (unix seconds, when
 * the sender sent it), `message`, `offline` (defaults to offline when
 * absent), `position` (an LLSD vector) or `local_x`/`local_y`/
 * `local_z`, `binary_bucket` (defaults to a single zero byte), and
 * `from_group` (a boolean, an integer, or the string "Y", depending
 * on the grid's rollout state).
 */
object OfflineMessagesProtocol {
    /**
     * Result of decoding a `ReadOfflineMsgs` payload: all valid
     * messages in stored order plus the number of malformed entries
     * skipped during per-item parsing.
     */
    data class ParseResult(
        val messages: List<Incoming.InstantMessage>,
        val skippedCount: Int = 0,
    )

    /**
     * Parse a capability response body into offline messages, in the
     * grid's stored order. An empty body is an empty list (the viewer
     * reads it as "no offline messages"). Returns null only when the
     * outer LLSD document or `messages` container cannot be decoded
     * into the expected shapes at all; malformed individual entries
     * are skipped so remaining valid messages in the batch are
     * preserved.
     */
    fun parseResponse(body: ByteArray): List<Incoming.InstantMessage>? = parseResponseResult(body)?.messages

    /**
     * Parse a capability response body into [ParseResult] containing
     * all valid messages in stored order and the number of malformed
     * entries skipped. Returns null only when the outer LLSD document
     * or `messages` container is undecodable.
     */
    fun parseResponseResult(body: ByteArray): ParseResult? {
        if (body.isEmpty()) return ParseResult(emptyList(), 0)
        val root = decode(body)
        val messages: List<Any?>? =
            when {
                root is List<*> && root.isEmpty() -> emptyList()
                root is List<*> -> root[0].asLlsdList()
                root is Map<*, *> -> root.asLlsdMap()?.get("messages").asLlsdList()
                else -> null
            }
        return messages?.let { list ->
            val out = ArrayList<Incoming.InstantMessage>(list.size)
            var skipped = 0
            for (element in list) {
                val parsed = element.asLlsdMap()?.let { message(it) }
                if (parsed != null) {
                    out += parsed
                } else {
                    skipped++
                }
            }
            ParseResult(out, skipped)
        }
    }

    /** One message map → the shared inbound shape; null when a required field is unusable. */
    private fun message(m: Map<String, Any?>): Incoming.InstantMessage? {
        val fromId = uuid(m["from_agent_id"]) ?: return null
        val toId = uuid(m["to_agent_id"]) ?: return null
        val dialog = (m["dialog"] as? Number)?.toInt() ?: return null
        var sessionId = uuid(m["transaction-id"]) ?: Uuid.ZERO
        if (sessionId == Uuid.ZERO && dialog == ImDialog.MESSAGE_FROM_OBJECT) {
            sessionId = uuid(m["asset_id"]) ?: Uuid.ZERO
        }
        val position =
            (m["position"].asLlsdList())?.let { p ->
                FloatArray(3) { i -> (p.getOrNull(i) as? Number)?.toFloat() ?: 0f }
            } ?: floatArrayOf(
                (m["local_x"] as? Number)?.toFloat() ?: 0f,
                (m["local_y"] as? Number)?.toFloat() ?: 0f,
                (m["local_z"] as? Number)?.toFloat() ?: 0f,
            )
        return Incoming.InstantMessage(
            fromGroup =
                when (val g = m["from_group"]) {
                    is Boolean -> g
                    is Number -> g.toInt() != 0
                    is String -> g == "Y"
                    else -> false
                },
            fromAgentId = fromId,
            toAgentId = toId,
            regionId = uuid(m["region_id"]) ?: Uuid.ZERO,
            position = position,
            offline = (m["offline"] as? Number)?.toInt() ?: 1,
            dialog = dialog,
            sessionId = sessionId,
            timestamp = (m["timestamp"] as? Number)?.toLong() ?: 0L,
            fromName = m["from_agent_name"] as? String ?: "",
            message = m["message"] as? String ?: "",
            binaryBucket = m["binary_bucket"] as? ByteArray ?: byteArrayOf(0),
        )
    }

    /** LLSD values arrive as [Uuid] when typed, or as strings in looser encodings. */
    private fun uuid(v: Any?): Uuid? =
        when (v) {
            is Uuid -> v
            is String -> runCatching { Uuid.fromString(v) }.getOrNull()
            else -> null
        }

    /** The body may be LLSD XML (what caps answer) or LLSD binary/notation. */
    private fun decode(body: ByteArray): Any? =
        runCatching { Llsd.parseXml(body) }.getOrNull()
            ?: runCatching { LlsdBinary.parse(body).value }.getOrNull()
}

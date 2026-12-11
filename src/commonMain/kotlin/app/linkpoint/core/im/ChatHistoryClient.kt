package app.linkpoint.core.im

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.HttpResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The chat-service HTTP client (design §14 U-54): the list GET and
 * the paged history POSTs over the two Linden capabilities, with the
 * viewer's transport discipline — 2.1 s between requests (shared
 * across list and page fetches, serialized by one mutex so
 * concurrent sync jobs pace correctly), a 30 s timeout, one retry
 * after 5 s for retryable statuses (no status at all, 408, ≥ 500),
 * and a 120 s gate after a 429. A missing capability is a plain
 * null, never an exception: regions without the caps (the local
 * OpenSim grid among them) simply have no server history.
 *
 * The client is transport-only — it returns parsed protocol values
 * and never touches the store; the session drives passes over it.
 */
public class ChatHistoryClient(
    private val http: Http,
    private val getListCap: () -> String?,
    private val getHistoryCap: () -> String?,
    private val clockMs: () -> Long,
    private val sleepMs: suspend (Long) -> Unit = { delay(it) },
) {
    private val paceMutex = Mutex()
    private var nextAllowedMs: Long = 0L

    /** A fetched list, with the raw response size (the sync pass's byte bound counts it). */
    public data class ChatHistoryListFetch(
        val entries: List<ConversationListEntry>,
        val responseBytes: Int,
    )

    /** A fetched page, with the raw response size (the sync pass's byte bound counts it). */
    public data class ChatHistoryPageFetch(
        val page: ChatHistoryPage,
        val responseBytes: Int,
    )

    /** The conversation list for [agentId], or null when the cap is absent, the fetch fails, or the body does not validate. */
    public suspend fun fetchList(agentId: Uuid): ChatHistoryListFetch? {
        val url = getListCap() ?: return null
        val response = requestWithRetry { http.get(url, emptyMap(), CHAT_HISTORY_HTTP_TIMEOUT_MS.toInt()) } ?: return null
        if (!response.ok) return null
        val entries = ChatHistoryProtocol.parseConversationList(response.body, agentId) ?: return null
        return ChatHistoryListFetch(entries, response.body.size)
    }

    /**
     * One history page for [residentId]: the head page when
     * [beforeMsgId] is null, a continuation otherwise. Null when the
     * cap is absent, the fetch fails, or the page does not validate.
     */
    public suspend fun fetchPage(
        agentId: Uuid,
        residentId: Uuid,
        beforeMsgId: String?,
        deletedBeforeTicks: ULong = 0UL,
    ): ChatHistoryPageFetch? {
        val url = getHistoryCap() ?: return null
        val conversationId = directConversationId(agentId, residentId)
        val body = ChatHistoryProtocol.historyRequestBody(conversationId, beforeMsgId)
        val response = requestWithRetry {
            http.post(
                url,
                body.encodeToByteArray(),
                "application/llsd+xml",
                mapOf("Accept" to "application/llsd+xml"),
                CHAT_HISTORY_HTTP_TIMEOUT_MS.toInt(),
            )
        } ?: return null
        if (!response.ok) return null
        val page = ChatHistoryProtocol.parseHistoryPage(response.body, agentId, residentId, beforeMsgId, deletedBeforeTicks) ?: return null
        return ChatHistoryPageFetch(page, response.body.size)
    }

    /**
     * One paced request with the viewer's retry rule. Returns null on
     * a 429 (after gating the client for 120 s), on a non-retryable
     * failure, or when the single retry also fails. The caller checks
     * [HttpResponse.ok] itself — a 4xx that is not retryable is a
     * failed fetch, not an exception.
     */
    private suspend fun requestWithRetry(block: suspend () -> HttpResponse): HttpResponse? {
        var attempt = 0
        while (true) {
            val result = try {
                val waitMs = paceMutex.withLock {
                    val now = clockMs()
                    val slot = maxOf(now, nextAllowedMs)
                    nextAllowedMs = slot + CHAT_HISTORY_REQUEST_SPACING_MS
                    slot - now
                }
                if (waitMs > 0L) sleepMs(waitMs)
                Result.success(block())
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            }
            val response = result.getOrNull()
            if (response != null) {
                if (response.status == 429) {
                    paceMutex.withLock {
                        nextAllowedMs = maxOf(nextAllowedMs, clockMs() + CHAT_HISTORY_RATE_LIMIT_DELAY_MS)
                    }
                    return null
                }
                if (response.ok || !isRetryableStatus(response.status)) return response
            } else {
                val status = (result.exceptionOrNull() as? HttpException)?.status
                if (!isRetryableStatus(status)) return null
            }
            if (attempt >= 1) return null
            attempt++
            sleepMs(CHAT_HISTORY_RETRY_DELAY_MS)
        }
    }

    private fun isRetryableStatus(status: Int?): Boolean =
        status == null || status == 408 || status >= 500
}

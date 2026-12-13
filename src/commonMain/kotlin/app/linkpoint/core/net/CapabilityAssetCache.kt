package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Shared single-flight HTTP asset download and decode cache for capability-backed fetchers.
 *
 * Results (including failures) are remembered per [Uuid] so an asset is requested once. Concurrent
 * callers for the same [Uuid] join the same in-flight [Deferred]; if two calls race to insert,
 * the losing coroutine is cancelled.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CapabilityAssetCache<T>(
    private val http: Http,
    private val scope: CoroutineScope,
    private val capability: () -> String?,
    private val enabled: () -> Boolean = { true },
    maxConcurrent: Int = 4,
    private val coroutineContext: CoroutineContext = EmptyCoroutineContext,
    private val queryParam: String,
    private val headers: Map<String, String> = emptyMap(),
    private val timeoutMs: Int = 60_000,
    private val errorLabel: String,
    private val decode: (Uuid, ByteArray) -> T,
) {
    private val gate = Semaphore(maxConcurrent)
    private val cache = SynchronizedMap<Uuid, Deferred<Result<T>>>()

    fun peek(id: Uuid): T? {
        val d = cache[id] ?: return null
        return if (d.isCompleted) d.getCompleted().getOrNull() else null
    }

    fun failure(id: Uuid): Throwable? {
        val d = cache[id] ?: return null
        return if (d.isCompleted) d.getCompleted().exceptionOrNull() else null
    }

    fun release(id: Uuid) {
        val d = cache[id] ?: return
        if (d.isCompleted && d.getCompleted().isSuccess) cache.remove(id, d)
    }

    val pending: Int get() = cache.valuesSnapshot().count { !it.isCompleted }

    fun request(id: Uuid): Deferred<Result<T>>? {
        if (!enabled()) return null
        cache[id]?.let { return it }
        val cap = capability() ?: return null
        val job = scope.async(coroutineContext) {
            gate.withPermit {
                runCatching {
                    val sep = if (cap.contains('?')) '&' else '?'
                    val r = http.get("$cap${sep}$queryParam=$id", headers, timeoutMs)
                    if (!r.ok) throw HttpException("$errorLabel $id: HTTP ${r.status}", r.status)
                    decode(id, r.body)
                }
            }
        }
        val prior = cache.putIfAbsent(id, job)
        if (prior != null) {
            job.cancel()
            return prior
        }
        return job
    }

    fun clear() {
        cache.clear()
    }
}

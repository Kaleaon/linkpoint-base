package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap
import app.linkpoint.core.scene.AssetFetchPipeline
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async

/**
 * Shared single-flight HTTP asset download and decode cache for capability-backed fetchers.
 *
 * Results (including failures) are remembered per [Uuid] so an asset is requested once. Concurrent
 * callers for the same [Uuid] join the same in-flight [Deferred]; if two calls race to insert,
 * the losing coroutine is cancelled. Downloads and CPU decodes run through [AssetFetchPipeline]
 * with independent IO and decode concurrency limits.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class CapabilityAssetCache<T>(
    private val http: Http,
    private val scope: CoroutineScope,
    private val capability: () -> String?,
    private val enabled: () -> Boolean = { true },
    maxIoConcurrent: Int = 4,
    maxDecodeConcurrent: Int = 4,
    decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val queryParam: String,
    private val headers: Map<String, String> = emptyMap(),
    private val timeoutMs: Int = 60_000,
    private val errorLabel: String,
    private val decode: (Uuid, ByteArray) -> T,
) {
    private val pipeline = AssetFetchPipeline(
        maxIoConcurrent = maxIoConcurrent,
        maxDecodeConcurrent = maxDecodeConcurrent,
        decodeDispatcher = decodeDispatcher,
    )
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
        val job = scope.async {
            pipeline.execute(
                download = {
                    val sep = if (cap.contains('?')) '&' else '?'
                    val r = http.get("$cap${sep}$queryParam=$id", headers, timeoutMs)
                    if (!r.ok) throw HttpException("$errorLabel $id: HTTP ${r.status}", r.status)
                    r.body
                },
                decode = { body -> decode(id, body) },
            )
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

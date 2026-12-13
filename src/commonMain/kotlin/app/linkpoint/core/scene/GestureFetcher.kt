package app.linkpoint.core.scene

import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException
import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async

/**
 * Downloads gesture assets from the region's ViewerAsset capability
 * (`?asset_id=<uuid>` — the generic-asset query the viewer's asset
 * storage and LibreMetaverse both build) and parses them with
 * [Gesture.parse]. Results (including failures) are remembered so a
 * gesture is requested once. [enabled] is the text-mode gate (D60.4):
 * while it answers false no request is made at all.
 */
class GestureFetcher(
    private val http: Http,
    private val scope: CoroutineScope,
    private val capability: () -> String?,
    private val enabled: () -> Boolean = { true },
    maxConcurrent: Int = 4,
    maxIoConcurrent: Int = maxConcurrent,
    maxDecodeConcurrent: Int = maxConcurrent,
    decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val pipeline = AssetFetchPipeline(
        maxIoConcurrent = maxIoConcurrent,
        maxDecodeConcurrent = maxDecodeConcurrent,
        decodeDispatcher = decodeDispatcher,
    )
    private val cache = SynchronizedMap<Uuid, Deferred<Result<Gesture>>>()

    /** The parsed gesture if it has arrived, null while pending, failed or unavailable. */
    fun peek(id: Uuid): Gesture? {
        val d = cache[id] ?: return null
        if (!d.isCompleted) return null
        return d.getCompleted().getOrNull()
    }

    /** Start (or join) the download + parse. Null while disabled or while no capability is known yet. */
    fun request(id: Uuid): Deferred<Result<Gesture>>? {
        if (!enabled()) return null
        cache[id]?.let { return it }
        val cap = capability() ?: return null
        val job = scope.async {
            pipeline.execute(
                download = {
                    val sep = if (cap.contains('?')) '&' else '?'
                    val r = http.get("$cap${sep}asset_id=$id", mapOf("Accept" to "application/octet-stream"), 30_000)
                    if (!r.ok) throw HttpException("Gesture $id: HTTP ${r.status}", r.status)
                    r.body
                },
                decode = { body ->
                    Gesture.parse(body) ?: throw HttpException("Gesture $id: not a valid v2 gesture asset")
                },
            )
        }
        val prior = cache.putIfAbsent(id, job)
        if (prior != null) {
            job.cancel()
            return prior
        }
        return job
    }

    fun failure(id: Uuid): Throwable? {
        val d = cache[id] ?: return null
        return if (d.isCompleted) d.getCompleted().exceptionOrNull() else null
    }

    fun clear() {
        cache.clear()
    }
}

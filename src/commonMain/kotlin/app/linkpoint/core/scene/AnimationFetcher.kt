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
 * Downloads animation assets from the region's ViewerAsset capability
 * (`?animatn_id=<uuid>` — the asset-type query the viewer's asset
 * storage and LibreMetaverse both build) and decodes them with
 * [KeyframeMotion]. Results (including failures) are remembered so an
 * animation is requested once; [AnimationPlayer] layers its
 * retry-after-30s policy on top for the failures.
 *
 * Animations are runtime-fetched grid assets — including the 118
 * built-ins — and are never bundled with the viewer.
 */
class AnimationFetcher(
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
    private val cache = SynchronizedMap<Uuid, Deferred<Result<KeyframeAnimation>>>()

    /** The decoded animation if it has arrived, null while pending, failed or unavailable. */
    fun peek(id: Uuid): KeyframeAnimation? {
        val d = cache[id] ?: return null
        if (!d.isCompleted) return null
        return d.getCompleted().getOrNull()
    }

    /** Start (or join) the download + decode. Cheap to call repeatedly; it is a no-op once started. Null while disabled (D60.4) or while no capability is known yet. */
    fun request(id: Uuid): Deferred<Result<KeyframeAnimation>>? {
        if (!enabled()) return null
        cache[id]?.let { return it }
        val cap = capability() ?: return null
        val job = scope.async {
            pipeline.execute(
                download = {
                    val sep = if (cap.contains('?')) '&' else '?'
                    val r = http.get("$cap${sep}animatn_id=$id", mapOf("Accept" to "application/octet-stream"), 30_000)
                    if (!r.ok) throw HttpException("Animation $id: HTTP ${r.status}", r.status)
                    r.body
                },
                decode = { body ->
                    KeyframeMotion.decode(body, id)
                        ?: throw HttpException("Animation $id: not a valid .anim asset")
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

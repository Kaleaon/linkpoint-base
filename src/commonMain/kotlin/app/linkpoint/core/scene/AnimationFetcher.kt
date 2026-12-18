package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.CapabilityAssetCache
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers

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
    http: Http,
    scope: CoroutineScope,
    capability: () -> String?,
    enabled: () -> Boolean = { true },
    maxConcurrent: Int = 4,
    maxIoConcurrent: Int = maxConcurrent,
    maxDecodeConcurrent: Int = maxConcurrent,
    decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val cache = CapabilityAssetCache(
        http = http,
        scope = scope,
        capability = capability,
        enabled = enabled,
        maxIoConcurrent = maxIoConcurrent,
        maxDecodeConcurrent = maxDecodeConcurrent,
        decodeDispatcher = decodeDispatcher,
        queryParam = "animatn_id",
        headers = mapOf("Accept" to "application/octet-stream"),
        timeoutMs = 30_000,
        errorLabel = "Animation",
        decode = { id, body ->
            KeyframeMotion.decode(body, id)
                ?: throw HttpException("Animation $id: not a valid .anim asset")
        },
    )

    /** The decoded animation if it has arrived, null while pending, failed or unavailable. */
    fun peek(id: Uuid): KeyframeAnimation? = cache.peek(id)

    /** Start (or join) the download + decode. Cheap to call repeatedly; it is a no-op once started. Null while disabled (D60.4) or while no capability is known yet. */
    fun request(id: Uuid): Deferred<Result<KeyframeAnimation>>? = cache.request(id)

    fun failure(id: Uuid): Throwable? = cache.failure(id)

    fun clear() {
        cache.clear()
    }
}

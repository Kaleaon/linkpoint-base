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
 * Downloads gesture assets from the region's ViewerAsset capability
 * (`?asset_id=<uuid>` — the generic-asset query the viewer's asset
 * storage and LibreMetaverse both build) and parses them with
 * [Gesture.parse]. Results (including failures) are remembered so a
 * gesture is requested once. [enabled] is the text-mode gate (D60.4):
 * while it answers false no request is made at all.
 */
class GestureFetcher(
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
        queryParam = "asset_id",
        headers = mapOf("Accept" to "application/octet-stream"),
        timeoutMs = 30_000,
        errorLabel = "Gesture",
        decode = { id, body ->
            Gesture.parse(body) ?: throw HttpException("Gesture $id: not a valid v2 gesture asset")
        },
    )

    /** The parsed gesture if it has arrived, null while pending, failed or unavailable. */
    fun peek(id: Uuid): Gesture? = cache.peek(id)

    /** Start (or join) the download + parse. Null while disabled or while no capability is known yet. */
    fun request(id: Uuid): Deferred<Result<Gesture>>? = cache.request(id)

    fun failure(id: Uuid): Throwable? = cache.failure(id)

    fun clear() {
        cache.clear()
    }
}

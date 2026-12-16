package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.CapabilityAssetCache
import app.linkpoint.core.net.Http
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers

/**
 * Downloads mesh assets from the region's GetMesh2/GetMesh capability and decodes them. Results
 * (including failures) are remembered so an object is requested once.
 */
class MeshFetcher(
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
        queryParam = "mesh_id",
        headers = mapOf("Accept" to "application/vnd.ll.mesh"),
        timeoutMs = 60_000,
        errorLabel = "Mesh",
        decode = { _, body -> LlMesh.decode(body) },
    )

    /** The decoded mesh if it has arrived, null while pending, failed or unavailable. */
    fun peek(id: Uuid): LlMesh.Decoded? = cache.peek(id)

    /** Start (or join) the download. Call every frame for visible meshes; it is cheap once started. Null while disabled (D60.4) or while no capability is known yet. */
    fun request(id: Uuid): Deferred<Result<LlMesh.Decoded>>? = cache.request(id)

    fun failure(id: Uuid): Throwable? = cache.failure(id)

    fun clear() { cache.clear() }
}

/**
 * Downloads prim.mat material assets (design §6, step 2) from the
 * region's ViewerAsset capability (`/?material_id=<uuid>`, asset type
 * 57) and parses them into [GltfMaterial]s. Results (including
 * failures) are remembered so a material is requested once.
 */
class MaterialFetcher(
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
        queryParam = "material_id",
        headers = emptyMap(),
        timeoutMs = 60_000,
        errorLabel = "Material",
        decode = { _, body -> GltfMaterial.parseAsset(body) },
    )

    /** The parsed material if it has arrived, null while pending, failed or unavailable. */
    fun peek(id: Uuid): GltfMaterial? = cache.peek(id)

    /** Start (or join) the download. Call every frame for visible materials; it is cheap once started. Null while disabled (D60.4) or while no capability is known yet. */
    fun request(id: Uuid): Deferred<Result<GltfMaterial>>? = cache.request(id)

    fun failure(id: Uuid): Throwable? = cache.failure(id)

    fun clear() { cache.clear() }
}

/**
 * Downloads sculpt maps (JPEG 2000 textures) and decodes them at the small size sculpt geometry
 * needs. The decoded image is kept so the same map can be turned into geometry for any sculpt type.
 */
class SculptFetcher(
    http: Http,
    scope: CoroutineScope,
    capability: () -> String?,
    enabled: () -> Boolean = { true },
    private val maxDimension: Int = 64,
    maxIoConcurrent: Int = 4,
    maxDecodeConcurrent: Int = 2,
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
        queryParam = "texture_id",
        headers = mapOf("Accept" to "image/x-j2c"),
        timeoutMs = 60_000,
        errorLabel = "Sculpt map",
        decode = { _, body ->
            var d = 0
            var m = app.linkpoint.core.image.J2kHeader.size(body)?.let { maxOf(it.first, it.second) } ?: 0
            while (m > maxDimension) { m = (m + 1) / 2; d++ }
            app.linkpoint.core.image.J2kDecoder.decode(body, d)
        },
    )

    fun peek(id: Uuid): app.linkpoint.core.image.J2kImage? = cache.peek(id)

    fun failure(id: Uuid): Throwable? = cache.failure(id)

    fun request(id: Uuid): Boolean = cache.request(id) != null

    fun clear() { cache.clear() }
}

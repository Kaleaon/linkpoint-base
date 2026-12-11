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
 * Downloads mesh assets from the region's GetMesh2/GetMesh capability and decodes them. Results
 * (including failures) are remembered so an object is requested once.
 */
class MeshFetcher(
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
    private val cache = SynchronizedMap<Uuid, Deferred<Result<LlMesh.Decoded>>>()

    /** The decoded mesh if it has arrived, null while pending, failed or unavailable. */
    fun peek(id: Uuid): LlMesh.Decoded? {
        val d = cache[id] ?: return null
        if (!d.isCompleted) return null
        return d.getCompleted().getOrNull()
    }

    /** Start (or join) the download. Call every frame for visible meshes; it is cheap once started. Null while disabled (D60.4) or while no capability is known yet. */
    fun request(id: Uuid): Deferred<Result<LlMesh.Decoded>>? {
        if (!enabled()) return null
        cache[id]?.let { return it }
        val cap = capability() ?: return null
        val job = scope.async {
            pipeline.execute(
                download = {
                    val sep = if (cap.contains('?')) '&' else '?'
                    val r = http.get("$cap${sep}mesh_id=$id", mapOf("Accept" to "application/vnd.ll.mesh"), 60_000)
                    if (!r.ok) throw HttpException("Mesh $id: HTTP ${r.status}", r.status)
                    r.body
                },
                decode = { body -> LlMesh.decode(body) },
            )
        }
        val prior = cache.putIfAbsent(id, job)
        if (prior != null) { job.cancel(); return prior }
        return job
    }

    fun failure(id: Uuid): Throwable? {
        val d = cache[id] ?: return null
        return if (d.isCompleted) d.getCompleted().exceptionOrNull() else null
    }

    fun clear() { cache.clear() }
}

/**
 * Downloads prim.mat material assets (design §6, step 2) from the
 * region's ViewerAsset capability (`/?material_id=<uuid>`, asset type
 * 57) and parses them into [GltfMaterial]s. Results (including
 * failures) are remembered so a material is requested once.
 */
class MaterialFetcher(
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
    private val cache = SynchronizedMap<Uuid, Deferred<Result<GltfMaterial>>>()

    /** The parsed material if it has arrived, null while pending, failed or unavailable. */
    fun peek(id: Uuid): GltfMaterial? {
        val d = cache[id] ?: return null
        if (!d.isCompleted) return null
        return d.getCompleted().getOrNull()
    }

    /** Start (or join) the download. Call every frame for visible materials; it is cheap once started. Null while disabled (D60.4) or while no capability is known yet. */
    fun request(id: Uuid): Deferred<Result<GltfMaterial>>? {
        if (!enabled()) return null
        cache[id]?.let { return it }
        val cap = capability() ?: return null
        val job = scope.async {
            pipeline.execute(
                download = {
                    val sep = if (cap.contains('?')) '&' else '?'
                    val r = http.get("$cap${sep}material_id=$id", emptyMap(), 60_000)
                    if (!r.ok) throw HttpException("Material $id: HTTP ${r.status}", r.status)
                    r.body
                },
                decode = { body -> GltfMaterial.parseAsset(body) },
            )
        }
        val prior = cache.putIfAbsent(id, job)
        if (prior != null) { job.cancel(); return prior }
        return job
    }

    fun failure(id: Uuid): Throwable? {
        val d = cache[id] ?: return null
        return if (d.isCompleted) d.getCompleted().exceptionOrNull() else null
    }

    fun clear() { cache.clear() }
}

/**
 * Downloads sculpt maps (JPEG 2000 textures) and decodes them at the small size sculpt geometry
 * needs. The decoded image is kept so the same map can be turned into geometry for any sculpt type.
 */
class SculptFetcher(
    private val http: Http,
    private val scope: CoroutineScope,
    private val capability: () -> String?,
    private val enabled: () -> Boolean = { true },
    private val maxDimension: Int = 64,
    maxIoConcurrent: Int = 4,
    maxDecodeConcurrent: Int = 2,
    decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val pipeline = AssetFetchPipeline(
        maxIoConcurrent = maxIoConcurrent,
        maxDecodeConcurrent = maxDecodeConcurrent,
        decodeDispatcher = decodeDispatcher,
    )
    private val cache = SynchronizedMap<Uuid, Deferred<Result<app.linkpoint.core.image.J2kImage>>>()

    fun peek(id: Uuid): app.linkpoint.core.image.J2kImage? {
        val d = cache[id] ?: return null
        return if (d.isCompleted) d.getCompleted().getOrNull() else null
    }

    fun failure(id: Uuid): Throwable? {
        val d = cache[id] ?: return null
        return if (d.isCompleted) d.getCompleted().exceptionOrNull() else null
    }

    fun request(id: Uuid): Boolean {
        if (!enabled()) return false
        if (cache.containsKey(id)) return true
        val cap = capability() ?: return false
        val job = scope.async {
            pipeline.execute(
                download = {
                    val sep = if (cap.contains('?')) '&' else '?'
                    val r = http.get("$cap${sep}texture_id=$id", mapOf("Accept" to "image/x-j2c"), 60_000)
                    if (!r.ok) throw HttpException("Sculpt map $id: HTTP ${r.status}", r.status)
                    r.body
                },
                decode = { body ->
                    var d = 0
                    var m = app.linkpoint.core.image.J2kHeader.size(body)?.let { maxOf(it.first, it.second) } ?: 0
                    while (m > maxDimension) { m = (m + 1) / 2; d++ }
                    app.linkpoint.core.image.J2kDecoder.decode(body, d)
                },
            )
        }
        val prior = cache.putIfAbsent(id, job)
        if (prior != null) job.cancel()
        return true
    }

    fun clear() { cache.clear() }
}

package app.linkpoint.core.inventory

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

open class AisHttpException(
    val statusCode: Int,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

class AisCapabilityUnavailableException(
    statusCode: Int,
    message: String,
    cause: Throwable? = null,
) : AisHttpException(statusCode, message, cause)

/**
 * The service answered 410 Gone to a delete: the object was
 * already gone server-side. Both reference implementations treat
 * this as a successful delete with a reconcile attached (the
 * official viewer refetches the parent folder — and deletes its
 * local item copy for items; LibreMetaverse logs it as success),
 * so it is a distinct type the session can reconcile on rather
 * than a failure.
 */
class AisAlreadyGoneException(
    message: String,
    cause: Throwable? = null,
) : AisHttpException(410, message, cause)

@Serializable
data class AisEmbeddedItem(
    val item_id: String? = null,
    val id: String? = null,
    val asset_id: String? = null,
    val name: String? = null,
)

@Serializable
data class AisEmbeddedLink(
    val item_id: String? = null,
    val id: String? = null,
    val target_id: String? = null,
)

@Serializable
data class AisEmbeddedPayload(
    val items: List<AisEmbeddedItem>? = null,
    val links: List<AisEmbeddedLink>? = null,
    val categories: List<AisEmbeddedItem>? = null,
)

@Serializable
data class AisEmbeddedResponse(
    val _embedded: AisEmbeddedPayload? = null,
    val item_id: String? = null,
    val id: String? = null,
)

@Serializable
data class AisItemEmbeddedMap(
    val _embedded: Map<String, JsonElement>? = null,
)

/**
 * The AIS3 mutation surface (InventoryAPIv3), shaped on the
 * official viewer's llaisapi.cpp and LibreMetaverse's
 * InventoryAISClient, which agree on every operation here:
 * LLSD-XML bodies, `?tid={random}` on creates and copies, PATCH
 * for updates, DELETE for removes. There is deliberately no
 * move operation: category/item moves are not AIS3 operations in
 * the viewer (they ride the UDP Move messages), and this client's
 * earlier MOVE-verb shape — a lineage invention no reference
 * implements — was removed in U-22 rather than wired anywhere.
 */
interface AisOperations {
    suspend fun copyCategory(
        folderId: String,
        targetFolderId: String,
    ): String

    suspend fun createFolder(
        parentId: String,
        name: String,
        folderType: Int = -1,
    ): String

    suspend fun deleteFolder(folderId: String): Boolean

    suspend fun purgeDescendents(folderId: String): Boolean

    suspend fun deleteItem(itemId: String): Boolean

    /** Create a link inside [destFolderId]; returns the new link's item id. */
    suspend fun createLink(
        destFolderId: String,
        linkedId: String,
        type: Int,
        invType: Int,
        name: String,
        desc: String,
    ): String

    /** PATCH an item with a partial-updates map (LLSD values); true on a 2xx answer. */
    suspend fun updateItem(
        itemId: String,
        updates: Map<String, Any?>,
    ): Boolean

    /** PATCH a category with a partial-updates map (LLSD values); true on a 2xx answer. */
    suspend fun updateCategory(
        categoryId: String,
        updates: Map<String, Any?>,
    ): Boolean

    suspend fun postInventory(
        folderId: String,
        jsonPayload: String,
    ): String
}

interface AisTransport {
    suspend fun execute(
        method: String,
        url: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): AisHttpResponse
}

data class AisHttpResponse(
    val statusCode: Int,
    val body: String,
)

class OkHttpAisTransport(
    private val httpClient: (
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ) -> AisHttpResponse,
) : AisTransport {
    override suspend fun execute(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): AisHttpResponse {
        val response = httpClient(method, url, body, headers)
        if (response.statusCode == 405 || response.statusCode == 501) {
            throw AisCapabilityUnavailableException(
                response.statusCode,
                "WebDAV verb $method unavailable or blocked by grid endpoint: HTTP ${response.statusCode}",
            )
        }
        if (response.statusCode !in 200..299) {
            throw AisHttpException(
                response.statusCode,
                "AIS HTTP $method request failed with status code ${response.statusCode}",
            )
        }
        return response
    }
}

/**
 * The session's [AisTransport]: AIS3 verbs over the core
 * [app.linkpoint.core.net.Http] seam (U-22), with the same status
 * mapping as [OkHttpAisTransport]. A verb the platform's Http
 * cannot send at all (the JVM actual cannot put PATCH/COPY/MOVE
 * through HttpURLConnection) arrives as
 * [UnsupportedOperationException] and is mapped to
 * [AisCapabilityUnavailableException] — the verb is unavailable
 * on this platform, which is precisely what the fallback policy
 * treats as "no AIS3 path here". The viewer's AIS timeout is
 * 180 s (llaisapi.cpp's HTTP_TIMEOUT); every call uses it.
 */
class HttpAisTransport(
    private val http: app.linkpoint.core.net.Http,
) : AisTransport {
    override suspend fun execute(
        method: String,
        url: String,
        body: String?,
        headers: Map<String, String>,
    ): AisHttpResponse {
        val contentType = headers["Content-Type"]
        val sentHeaders = if (body != null && contentType != null) headers - "Content-Type" else headers
        val response =
            try {
                http.request(
                    method,
                    url,
                    body?.encodeToByteArray(),
                    if (body != null) contentType ?: "application/llsd+xml" else null,
                    sentHeaders,
                    180_000,
                )
            } catch (e: UnsupportedOperationException) {
                throw AisCapabilityUnavailableException(
                    501,
                    "HTTP verb $method is unavailable on this platform: ${e.message}",
                    e,
                )
            }
        if (response.status == 405 || response.status == 501) {
            throw AisCapabilityUnavailableException(
                response.status,
                "WebDAV verb $method unavailable or blocked by grid endpoint: HTTP ${response.status}",
            )
        }
        if (response.status !in 200..299) {
            throw AisHttpException(
                response.status,
                "AIS HTTP $method request failed with status code ${response.status}",
            )
        }
        return AisHttpResponse(response.status, response.body.decodeToString())
    }
}

class AisClient(
    private val transport: AisTransport,
    private val capabilityUrl: String,
) : AisOperations {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }

    /**
     * COPY a category into [targetFolderId]. The Destination
     * header carries the destination category's id as a plain
     * string (both reference implementations send exactly that —
     * not a URL), and the request URL carries a fresh `?tid=`,
     * like every AIS3 create-shaped call.
     */
    override suspend fun copyCategory(
        folderId: String,
        targetFolderId: String,
    ): String {
        val validFolderId = Uuid.fromString(folderId).toString()
        val validTargetFolderId = Uuid.fromString(targetFolderId).toString()
        val response =
            transport.execute(
                method = "COPY",
                url = "$capabilityUrl/category/$validFolderId?tid=${Uuid.random()}",
                headers = mapOf("Destination" to validTargetFolderId),
            )
        return extractLlsdCreatedId(response.body, "_created_categories") ?: validFolderId
    }

    /**
     * Create a folder: POST the CreateInventory categories body
     * (the viewer's `asAISCreateCatLLSD` shape — the new
     * category's id is the null UUID in the body; the service
     * assigns the real id and returns it in `_created_categories`).
     * A 2xx answer without a created id is a failure, mirroring
     * the viewer's at-least-once null-id completion callback.
     */
    override suspend fun createFolder(
        parentId: String,
        name: String,
        folderType: Int,
    ): String {
        val validParentUuid = Uuid.fromString(parentId)
        val body =
            Llsd.toXml(
                mapOf(
                    "categories" to
                        listOf(
                            mapOf(
                                "category_id" to Uuid.ZERO,
                                "parent_id" to validParentUuid,
                                "type_default" to folderType,
                                "name" to name,
                            ),
                        ),
                ),
            )
        val response =
            transport.execute(
                method = "POST",
                url = "$capabilityUrl/category/$validParentUuid?tid=${Uuid.random()}",
                body = body,
                headers = mapOf("Content-Type" to "application/llsd+xml", "Accept" to "application/llsd+xml"),
            )
        return extractLlsdCreatedId(response.body, "_created_categories")
            ?: throw AisHttpException(response.statusCode, "AIS3 folder creation returned no category id")
    }

    override suspend fun deleteFolder(folderId: String): Boolean {
        val validFolderId = Uuid.fromString(folderId).toString()
        try {
            val response =
                transport.execute(
                    method = "DELETE",
                    url = "$capabilityUrl/category/$validFolderId",
                )
            return response.statusCode in 200..299
        } catch (e: AisHttpException) {
            if (e.statusCode ==
                410
            ) {
                throw AisAlreadyGoneException("Category $validFolderId is already gone on the service", e)
            }
            throw e
        }
    }

    override suspend fun purgeDescendents(folderId: String): Boolean {
        val validFolderId = Uuid.fromString(folderId).toString()
        try {
            val response =
                transport.execute(
                    method = "DELETE",
                    url = "$capabilityUrl/category/$validFolderId/children",
                )
            return response.statusCode in 200..299
        } catch (e: AisHttpException) {
            if (e.statusCode == 410) {
                throw AisAlreadyGoneException("Category $validFolderId children are already gone on the service", e)
            }
            throw e
        }
    }

    override suspend fun deleteItem(itemId: String): Boolean {
        val validItemId = Uuid.fromString(itemId).toString()
        try {
            val response =
                transport.execute(
                    method = "DELETE",
                    url = "$capabilityUrl/item/$validItemId",
                )
            return response.statusCode in 200..299
        } catch (e: AisHttpException) {
            if (e.statusCode ==
                410
            ) {
                throw AisAlreadyGoneException("Item $validItemId is already gone on the service", e)
            }
            throw e
        }
    }

    /**
     * Create a link: POST the CreateInventory links body — one
     * link map with `linked_id`, `type` and `inv_type` as LLSD
     * integers (the S8 casts every viewer codebase makes) plus
     * name/desc. The new link's id comes back in `_embedded`'s
     * links (LibreMetaverse's parse) or `_created_items` (the
     * viewer's completion rule); a 2xx answer with neither is a
     * failure, as with folder creation.
     */
    override suspend fun createLink(
        destFolderId: String,
        linkedId: String,
        type: Int,
        invType: Int,
        name: String,
        desc: String,
    ): String {
        val validDestFolderId = Uuid.fromString(destFolderId).toString()
        val validLinkedUuid = Uuid.fromString(linkedId)
        val body =
            Llsd.toXml(
                mapOf(
                    "links" to
                        listOf(
                            mapOf(
                                "linked_id" to validLinkedUuid,
                                "type" to type,
                                "inv_type" to invType,
                                "name" to name,
                                "desc" to desc,
                            ),
                        ),
                ),
            )
        val response =
            transport.execute(
                method = "POST",
                url = "$capabilityUrl/category/$validDestFolderId?tid=${Uuid.random()}",
                body = body,
                headers = mapOf("Content-Type" to "application/llsd+xml", "Accept" to "application/llsd+xml"),
            )
        return extractLlsdCreatedId(response.body, "_created_items")
            ?: throw AisHttpException(response.statusCode, "AIS3 link creation returned no item id")
    }

    override suspend fun updateItem(
        itemId: String,
        updates: Map<String, Any?>,
    ): Boolean {
        val validItemId = Uuid.fromString(itemId).toString()
        val response =
            transport.execute(
                method = "PATCH",
                url = "$capabilityUrl/item/$validItemId",
                body = Llsd.toXml(updates),
                headers = mapOf("Content-Type" to "application/llsd+xml", "Accept" to "application/llsd+xml"),
            )
        return response.statusCode in 200..299
    }

    override suspend fun updateCategory(
        categoryId: String,
        updates: Map<String, Any?>,
    ): Boolean {
        val validCategoryId = Uuid.fromString(categoryId).toString()
        val response =
            transport.execute(
                method = "PATCH",
                url = "$capabilityUrl/category/$validCategoryId",
                body = Llsd.toXml(updates),
                headers = mapOf("Content-Type" to "application/llsd+xml", "Accept" to "application/llsd+xml"),
            )
        return response.statusCode in 200..299
    }

    /**
     * The first created id an AIS3 reply carries: the [metaKey]
     * array (`_created_categories` / `_created_items`) first, then
     * the `_embedded` content maps (items / links / categories —
     * LibreMetaverse reads created objects from there). Null when
     * the body is not LLSD or carries no id.
     */
    private fun extractLlsdCreatedId(
        responseBody: String,
        metaKey: String,
    ): String? {
        if (responseBody.isBlank()) return null
        val root = runCatching { Llsd.parseXml(responseBody) }.getOrNull().asLlsdMap() ?: return null
        root[metaKey].asLlsdList()?.firstOrNull()?.let { return it.toString() }
        val embedded = root["_embedded"].asLlsdMap() ?: return null
        for (key in listOf("items", "links", "categories")) {
            val entries = embedded[key]
            val first =
                when (entries) {
                    is List<*> -> entries.firstOrNull()
                    is Map<*, *> -> entries.values.firstOrNull()
                    else -> null
                }
            val m = first.asLlsdMap() ?: continue
            (m["item_id"] as? Uuid)?.let { return it.toString() }
            (m["category_id"] as? Uuid)?.let { return it.toString() }
        }
        return null
    }

    override suspend fun postInventory(
        folderId: String,
        jsonPayload: String,
    ): String {
        val validFolderId = Uuid.fromString(folderId).toString()
        val response =
            transport.execute(
                method = "POST",
                url = "$capabilityUrl/category/$validFolderId",
                body = jsonPayload,
                headers = mapOf("Content-Type" to "application/json"),
            )
        return extractIdFromResponse(response.body, validFolderId)
    }

    fun parseEmbeddedPayload(responseBody: String): AisEmbeddedResponse {
        if (responseBody.isBlank()) return AisEmbeddedResponse()
        return try {
            json.decodeFromString<AisEmbeddedResponse>(responseBody)
        } catch (e: Exception) {
            AisEmbeddedResponse()
        }
    }

    private fun extractIdFromResponse(
        responseBody: String,
        fallbackId: String,
    ): String {
        if (responseBody.isBlank()) return fallbackId
        val decoded = parseEmbeddedPayload(responseBody)
        decoded.item_id?.let { return it }
        decoded.id?.let { return it }

        decoded._embedded?.let { embedded ->
            embedded.items?.firstOrNull()?.let { item ->
                item.item_id?.let { return it }
                item.id?.let { return it }
            }
            embedded.links?.firstOrNull()?.let { link ->
                link.item_id?.let { return it }
                link.id?.let { return it }
            }
            embedded.categories?.firstOrNull()?.let { cat ->
                cat.id?.let { return it }
                cat.item_id?.let { return it }
            }
        }

        // Try map-based decoding fallback for custom vendor formats
        return try {
            val mapResponse = json.decodeFromString<AisItemEmbeddedMap>(responseBody)
            mapResponse._embedded?.let { map ->
                for ((_, element) in map) {
                    if (element is kotlinx.serialization.json.JsonArray) {
                        for (item in element) {
                            val obj = item.jsonObject
                            val idVal =
                                obj["item_id"]?.jsonPrimitive?.content
                                    ?: obj["id"]?.jsonPrimitive?.content
                                    ?: obj["asset_id"]?.jsonPrimitive?.content
                            if (idVal != null && idVal.isNotEmpty()) return idVal
                        }
                    }
                }
            }
            fallbackId
        } catch (e: Exception) {
            fallbackId
        }
    }
}

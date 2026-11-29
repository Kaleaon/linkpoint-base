package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.scene.AlphaMode
import app.linkpoint.core.scene.GltfMaterial
import app.linkpoint.core.scene.MAX_MATERIAL_UPDATES
import app.linkpoint.core.scene.MaterialUpdate
import app.linkpoint.core.scene.MaterialWriter
import app.linkpoint.core.scene.TextureSlot
import app.linkpoint.core.scene.TextureTransform
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/**
 * Outbound ModifyMaterialParams write path (design §6, step 7; pinned official
 * viewer cf58687, llgltfmateriallist.h:88-97 + llgltfmateriallist.cpp:62-125,
 * :325-391, :435-466, :719-757): the request is one LLSD array per POST, each
 * element exactly {object_id, side, gltf_json} or {object_id, side, asset_id};
 * the validator rejects a null object id, a missing payload, or both payload
 * forms; flush POSTs to the cap, parses success/message, and clears the queue
 * with no retry; 255 pending updates is the flush trigger. F266.2: an empty
 * gltf_json IS a valid payload (the clear-overrides form) and side −1 means
 * all faces — both were rejected by the trunk port before the fix.
 */
class MaterialWriterTest {
    private val objectId = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val assetId = Uuid.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee")
    private val baseUuid = Uuid.fromString("22222222-3333-4444-5555-666666666666")
    private val mrUuid = Uuid.fromString("33333333-4444-5555-6666-777777777777")
    private val capUrl = "https://example.invalid/cap/modify-material-params"

    private class RecordingHttp(var reply: HttpResponse) : Http {
        val posts = ArrayList<Triple<String, ByteArray, String>>()
        override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int) =
            HttpResponse(404, ByteArray(0))
        override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse {
            posts += Triple(url, body, contentType)
            return reply
        }
    }

    private fun successReply() = HttpResponse(200, Llsd.toXml(mapOf("success" to true)).toByteArray())
    private fun writer(http: RecordingHttp, cap: String? = capUrl) = MaterialWriter(http, { cap })

    private fun elementsOf(xml: String): List<Map<String, Any?>> {
        val parsed = Llsd.parseXml(xml.toByteArray())
        val list = parsed.asLlsdList() ?: error("request is not an LLSD array")
        return list.map { it.asLlsdMap() ?: error("element is not an LLSD map") }
    }

    @Test fun modifyBuildsGltfJsonElement() {
        val w = writer(RecordingHttp(successReply()))
        val req = w.buildRequest(listOf(MaterialUpdate.Modify(objectId, 2, """{"materials":[{}]}""")))
        val el = elementsOf(req)
        assertEquals(1, el.size)
        assertEquals(objectId, el[0]["object_id"])
        assertEquals(2, el[0]["side"])
        assertEquals("""{"materials":[{}]}""", el[0]["gltf_json"])
        assertFalse(el[0].containsKey("asset_id"))
        assertEquals(3, el[0].size)
    }

    @Test fun applyBuildsAssetIdElement() {
        val w = writer(RecordingHttp(successReply()))
        val req = w.buildRequest(listOf(MaterialUpdate.Apply(objectId, 0, assetId)))
        val el = elementsOf(req)
        assertEquals(1, el.size)
        assertEquals(objectId, el[0]["object_id"])
        assertEquals(0, el[0]["side"])
        assertEquals(assetId, el[0]["asset_id"])
        assertFalse(el[0].containsKey("gltf_json"))
        assertEquals(3, el[0].size)
    }

    @Test fun mixedRequestNeverPutsBothKeysInOneElement() {
        val w = writer(RecordingHttp(successReply()))
        val req = w.buildRequest(listOf(
            MaterialUpdate.Modify(objectId, 0, "{}"),
            MaterialUpdate.Apply(objectId, 1, assetId),
            MaterialUpdate.Apply(objectId, 2, Llsd.NIL_UUID),
        ))
        val el = elementsOf(req)
        assertEquals(3, el.size)
        assertTrue(el[0].containsKey("gltf_json") && !el[0].containsKey("asset_id"))
        assertTrue(el[1].containsKey("asset_id") && !el[1].containsKey("gltf_json"))
        assertEquals(Llsd.NIL_UUID, el[2]["asset_id"])
    }

    @Test fun emptyGltfJsonIsTheClearForm() {
        // F266.2: the viewer's queueModify(obj, side, mat=null) clears the override by writing gltf_json = "";
        // is_valid_update counts gltf_json by presence, empty string included.
        val w = writer(RecordingHttp(successReply()))
        assertTrue(w.queueModify(objectId, 0, ""))
        assertEquals(1, w.pendingCount)
        val el = elementsOf(w.buildRequest(listOf(MaterialUpdate.Modify(objectId, 0, ""))))
        assertEquals("", el[0]["gltf_json"])
        assertEquals(3, el[0].size)
    }

    @Test fun sideMinusOneAddressesAllFaces() {
        // F266.2: side == -1 is "TE index of face to set, or -1 for all faces" (llgltfmateriallist.h:88-97).
        val w = writer(RecordingHttp(successReply()))
        assertTrue(w.queueModify(objectId, -1, "{}"))
        assertTrue(w.queueApply(objectId, -1, assetId))
        assertEquals(2, w.pendingCount)
    }

    @Test fun nullObjectIdIsRejected() {
        val w = writer(RecordingHttp(successReply()))
        assertFalse(w.queueModify(Llsd.NIL_UUID, 0, "{}"))
        assertFalse(w.queueApply(Llsd.NIL_UUID, 0, assetId))
        assertEquals(0, w.pendingCount)
    }

    @Test fun sideBelowMinusOneIsRejected() {
        val w = writer(RecordingHttp(successReply()))
        assertFalse(w.queueModify(objectId, -2, "{}"))
        assertFalse(w.queueApply(objectId, -2, assetId))
        assertEquals(0, w.pendingCount)
    }

    @Test fun blankApplyWithNullAssetIdIsAccepted() {
        // The viewer's blank form (llpanelface.cpp:4798) — a null-UUID asset id is valid.
        val w = writer(RecordingHttp(successReply()))
        assertTrue(w.queueApply(objectId, 3, Llsd.NIL_UUID))
        assertEquals(1, w.pendingCount)
    }

    @Test fun flushPostsArrayAndParsesSuccess() = runBlocking {
        val http = RecordingHttp(successReply())
        val w = writer(http)
        assertTrue(w.queueModify(objectId, 0, "{}"))
        assertTrue(w.queueApply(objectId, 1, assetId))
        assertTrue(w.flush())
        assertEquals(1, http.posts.size)
        assertEquals(capUrl, http.posts[0].first)
        assertEquals("application/llsd+xml", http.posts[0].third)
        assertEquals(2, elementsOf(http.posts[0].second.toString(Charsets.UTF_8)).size)
        assertEquals(0, w.pendingCount)
    }

    @Test fun flushClearsQueueOnReplyFailure() = runBlocking {
        val http = RecordingHttp(HttpResponse(200, Llsd.toXml(mapOf("success" to false, "message" to "nope")).toByteArray()))
        val w = writer(http)
        w.queueApply(objectId, 0, assetId)
        assertFalse(w.flush())
        assertEquals(0, w.pendingCount) // no retry, no re-queue — the viewer's rule
    }

    @Test fun flushClearsQueueOnTransportFailure() = runBlocking {
        val http = RecordingHttp(HttpResponse(500, ByteArray(0)))
        val w = writer(http)
        w.queueApply(objectId, 0, assetId)
        assertFalse(w.flush())
        assertEquals(0, w.pendingCount)
    }

    @Test fun flushWithUnparseableReplyReturnsFalse() = runBlocking {
        // F267.3: a 200 with a non-XML body must read as a refusal, not throw out of flush().
        val http = RecordingHttp(HttpResponse(200, "not xml at all".toByteArray(Charsets.UTF_8)))
        val w = writer(http)
        w.queueApply(objectId, 0, assetId)
        assertFalse(w.flush())
        assertEquals(0, w.pendingCount) // the queue still clears — no retry, no re-queue
    }

    @Test fun flushReadsIntegerOneAsSuccess() = runBlocking {
        // Live leg C: OpenSim answers <integer>1</integer> for success, not a boolean — the first live flush
        // read that as a refusal although the grid had applied the override.
        val body = """<?xml version="1.0" encoding="UTF-8"?><llsd><map><key>success</key><integer>1</integer></map></llsd>"""
        val http = RecordingHttp(HttpResponse(200, body.toByteArray(Charsets.UTF_8)))
        val w = writer(http)
        w.queueApply(objectId, 0, assetId)
        assertTrue(w.flush())
    }

    @Test fun flushReadsIntegerZeroAsRefusal() = runBlocking {
        val body = """<?xml version="1.0" encoding="UTF-8"?><llsd><map><key>success</key><integer>0</integer></map></llsd>"""
        val http = RecordingHttp(HttpResponse(200, body.toByteArray(Charsets.UTF_8)))
        val w = writer(http)
        w.queueApply(objectId, 0, assetId)
        assertFalse(w.flush())
    }

    @Test fun flushWithoutCapSendsNothing() = runBlocking {
        val http = RecordingHttp(successReply())
        val w = writer(http, cap = null)
        w.queueApply(objectId, 0, assetId)
        assertFalse(w.flush())
        assertTrue(http.posts.isEmpty())
        assertEquals(0, w.pendingCount)
    }

    @Test fun flushWithNothingPendingIsANoopSuccess() = runBlocking {
        val http = RecordingHttp(successReply())
        val w = writer(http)
        assertTrue(w.flush())
        assertTrue(http.posts.isEmpty())
    }

    @Test fun flushNeededAt255() {
        var calls = 0
        val w = MaterialWriter(RecordingHttp(successReply()), { capUrl }) { calls++ }
        repeat(MAX_MATERIAL_UPDATES - 1) { w.queueApply(objectId, 0, assetId) }
        assertFalse(w.flushNeeded)
        assertEquals(0, calls)
        w.queueApply(objectId, 0, assetId)
        assertTrue(w.flushNeeded)
        assertEquals(1, calls)
        assertEquals(MAX_MATERIAL_UPDATES, w.pendingCount)
    }

    @Test fun toGltfJsonRoundTripsFullMaterial() {
        val m = GltfMaterial(
            baseColor = floatArrayOf(0.5f, 0.25f, 0.125f, 1f),
            metallicFactor = 0.2f, roughnessFactor = 0.8f,
            emissive = floatArrayOf(0.1f, 0.2f, 0.3f),
            alphaMode = AlphaMode.MASK, alphaCutoff = 0.25f, doubleSided = true,
            textures = mapOf(TextureSlot.BASE_COLOR to baseUuid, TextureSlot.METALLIC_ROUGHNESS to mrUuid),
            transforms = mapOf(
                TextureSlot.BASE_COLOR to TextureTransform(0.1f, 0.2f, 2f, 3f, 0.5f),
                TextureSlot.METALLIC_ROUGHNESS to TextureTransform(),
            ),
        )
        val back = GltfMaterial.parseGltf(m.toGltfJson())
        assertArrayEquals(m.baseColor, back.baseColor, 0.001f)
        assertEquals(m.metallicFactor, back.metallicFactor, 0.001f)
        assertEquals(m.roughnessFactor, back.roughnessFactor, 0.001f)
        assertArrayEquals(m.emissive, back.emissive, 0.001f)
        assertEquals(m.alphaMode, back.alphaMode)
        assertEquals(m.alphaCutoff, back.alphaCutoff, 0.001f)
        assertTrue(back.doubleSided)
        assertEquals(baseUuid, back.textures[TextureSlot.BASE_COLOR])
        assertEquals(mrUuid, back.textures[TextureSlot.METALLIC_ROUGHNESS])
        val xf = back.transforms[TextureSlot.BASE_COLOR]!!
        assertEquals(0.1f, xf.offsetU, 0.001f); assertEquals(0.2f, xf.offsetV, 0.001f)
        assertEquals(2f, xf.scaleU, 0.001f); assertEquals(3f, xf.scaleV, 0.001f)
        assertEquals(0.5f, xf.rotation, 0.001f)
    }

    @Test fun toGltfJsonOfDefaultMaterialOmitsDefaultsAndParsesBack() {
        val json = GltfMaterial().toGltfJson()
        val obj = Json.parseToJsonElement(json).jsonObject
        val mat = obj["materials"]!!.jsonArray[0].jsonObject
        assertFalse(mat.containsKey("alphaMode"))
        assertFalse(mat.containsKey("doubleSided"))
        assertFalse(obj.containsKey("textures"))
        assertFalse(obj.containsKey("images"))
        val back = GltfMaterial.parseGltf(json)
        assertArrayEquals(floatArrayOf(1f, 1f, 1f, 1f), back.baseColor, 0f)
        assertEquals(1f, back.metallicFactor, 0f)
        assertEquals(AlphaMode.OPAQUE, back.alphaMode)
        assertTrue(back.textures.isEmpty())
    }
}

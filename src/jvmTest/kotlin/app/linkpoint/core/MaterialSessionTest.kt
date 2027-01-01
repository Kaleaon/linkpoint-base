package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.GltfMaterial
import app.linkpoint.core.scene.Vec3
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * PBR material overrides end-to-end at the session level (design §6,
 * steps 2–7; U-29): 0x4175 overrides land in the scene store, 0x80
 * base material ids land on the object, the resolve reads the fetched
 * asset, and the outbound ModifyMaterialParams flush POSTs one LLSD
 * array. Scripted socket only — no live sockets (Joe's rule).
 */
class MaterialSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)
    private val textures = Uuid(400L, 4L)
    private val notecards = Uuid(500L, 5L)
    private val materialId = Uuid.fromString("11111111-2222-3333-4444-555555555555")
    private val objectId = Uuid.fromString("22222222-3333-4444-5555-666666666666")

    private fun skeleton() =
        listOf(
            InventoryFolder(root, null, "My Inventory", 8, 1),
            InventoryFolder(textures, root, "Textures", 0, 1),
            InventoryFolder(notecards, root, "Notecards", 6, 1),
        )

    private fun materialEnvelope(): ByteArray {
        val json = """{"asset":{"version":"2.0"},"materials":[{"pbrMetallicRoughness":{"metallicFactor":0.3}}]}"""
        return "{'version':'1.1','type':'GLTF 2.0','data':'$json'}".toByteArray(Charsets.UTF_8)
    }

    private fun testHttp(): FakeHttp {
        val caps =
            mapOf<String, Any?>(
                "FetchInventoryDescendents2" to "http://test/fetch",
                "ViewerAsset" to "http://test/asset",
                "ModifyMaterialParams" to "http://test/modify",
                "RenderMaterials" to "http://test/render",
            )
        val http =
            FakeHttp { url, _ ->
                when {
                    url == "http://test/seed" -> HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                    url == "http://test/fetch" ->
                        HttpResponse(
                            200,
                            Llsd.toXml(mapOf("folders" to emptyList<Any>())).encodeToByteArray(),
                        )
                    url.startsWith("http://test/asset") -> HttpResponse(200, materialEnvelope())
                    url == "http://test/modify" ->
                        HttpResponse(
                            200,
                            Llsd.toXml(mapOf("success" to true)).encodeToByteArray(),
                        )
                    else -> HttpResponse(200, ByteArray(0))
                }
            }
        return http
    }

    private suspend fun connectReady(
        session: ViewerSession,
        socket: ScriptedSocket,
    ) {
        connect(
            session,
            socket,
            agent,
            sessionId,
            ConnectOptions(
                seedCapability = "http://test/seed",
                inventoryRootId = root,
                inventorySkeleton = skeleton(),
            ),
        )
        await("capabilities settled") { session.capabilities.value.containsKey("ViewerAsset") }
    }

    private fun streamingBody(
        method: Int,
        data: ByteArray,
    ): ByteArray = WireWriter().u16(method).bin2(data).toByteArray()

    @Test fun overrideMessageLandsInSceneStoreAndNullsUnlistedFaces() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            connectReady(session, socket)
            val first = "{'id':i77,'te':[i0,i2],'od':[{'mf':r0.2},{'rf':r0.9}]}".toByteArray(Charsets.UTF_8)
            socket.enqueue(packet(2, Msg.GenericStreamingMessage, streamingBody(0x4175, first)))
            await("override applied") { session.scene.overridesFor(77L)?.size == 2 }
            assertEquals(0.2f, session.scene.overridesFor(77L)!![0]!!.metallicFactor!!, 0.001f)
            assertEquals(0.9f, session.scene.overridesFor(77L)!![2]!!.roughnessFactor!!, 0.001f)
            // A second message lists only face 2: the unlisted face's override is nulled (the viewer's rule).
            val second = "{'id':i77,'te':[i2],'od':[{'rf':r0.5}]}".toByteArray(Charsets.UTF_8)
            socket.enqueue(packet(3, Msg.GenericStreamingMessage, streamingBody(0x4175, second)))
            await("override replaced") { session.scene.overridesFor(77L)?.size == 1 }
            assertEquals(0.5f, session.scene.overridesFor(77L)!![2]!!.roughnessFactor!!, 0.001f)
            scope.cancel()
        }

    @Test fun unknownStreamingMethodIsCountedAndMalformedOverrideDropped() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            connectReady(session, socket)
            socket.enqueue(packet(2, Msg.GenericStreamingMessage, streamingBody(0x1234, ByteArray(0))))
            await("unknown method counted") { session.unknownStreamingMethodsSeen == 1 }
            socket.enqueue(
                packet(3, Msg.GenericStreamingMessage, streamingBody(0x4175, "[i1,i2]".toByteArray(Charsets.UTF_8))),
            )
            Thread.sleep(200)
            assertEquals(1, session.unknownStreamingMethodsSeen)
            assertNull(session.scene.overridesFor(1L))
            scope.cancel()
        }

    @Test fun baseMaterialIdResolvesThroughFetchedAsset() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket, testHttp())
            connectReady(session, socket)
            val spec =
                ObjectSpec(
                    77,
                    fullId = objectId,
                    position = Vec3(10f, 20f, 30f),
                    materialIds = mapOf(0 to materialId),
                )
            socket.enqueue(packet(2, Msg.ObjectUpdate, ObjectPackets.full(spec)))
            await("object arrived") { session.scene.get(77L) != null }
            assertEquals(mapOf(0 to materialId), session.scene.get(77L)!!.materialIds)
            // Before the fetch, the face resolves to the sDefault.
            assertEquals(1f, session.resolveFaceMaterial(77L, 0).metallic, 0f)
            session.requestFaceMaterial(77L, 0)
            await("material fetched") { session.materialFetcher.peek(materialId) != null }
            assertEquals(0.3f, session.resolveFaceMaterial(77L, 0).metallic, 0.001f)
            // A face with no material id and no override is the sDefault too.
            assertEquals(1f, session.resolveFaceMaterial(77L, 1).metallic, 0f)
            scope.cancel()
        }

    @Test fun modifyAndClearFlushAsOneLlsdArray() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http = testHttp()
            val session = newSession(scope, socket, http)
            connectReady(session, socket)
            assertTrue(session.queueFaceMaterialModify(objectId, 0, GltfMaterial(metallicFactor = 0.3f)))
            assertTrue(session.queueFaceMaterialClear(objectId, 1))
            assertEquals(2, session.materialUpdatesPending.value)
            assertTrue(session.flushMaterialUpdates())
            assertEquals(0, session.materialUpdatesPending.value)
            val post = http.requests.single { it.first == "http://test/modify" }
            val elements =
                Llsd
                    .parseXml(post.second.encodeToByteArray())
                    .asLlsdList()!!
                    .map { it.asLlsdMap()!! }
            assertEquals(2, elements.size)
            assertEquals(objectId, elements[0]["object_id"])
            assertEquals(0, elements[0]["side"])
            assertTrue((elements[0]["gltf_json"] as String).contains("0.3"))
            assertEquals(objectId, elements[1]["object_id"])
            assertEquals(1, elements[1]["side"])
            assertEquals("", elements[1]["gltf_json"]) // the clear form
            scope.cancel()
        }

    @Test fun modifyMaterialParamsCapIsWanted() {
        assertTrue(
            app.linkpoint.core.net.Caps.WANTED
                .contains("ModifyMaterialParams"),
        )
    }
}

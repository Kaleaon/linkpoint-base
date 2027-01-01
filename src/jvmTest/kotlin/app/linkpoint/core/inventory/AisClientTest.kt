package app.linkpoint.core.inventory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class AisClientTest {
    @Test
    fun testTransportThrowsCapabilityUnavailableOn405And501() =
        runBlocking {
            val transport405 =
                OkHttpAisTransport { method, _, _, _ ->
                    AisHttpResponse(405, "Method Not Allowed")
                }
            val transport501 =
                OkHttpAisTransport { method, _, _, _ ->
                    AisHttpResponse(501, "Not Implemented")
                }

            try {
                transport405.execute("MOVE", "http://grid.example/ais/category/123")
                fail("Expected AisCapabilityUnavailableException for HTTP 405")
            } catch (e: AisCapabilityUnavailableException) {
                assertEquals(405, e.statusCode)
                assertTrue(e.message!!.contains("MOVE"))
            }

            try {
                transport501.execute("COPY", "http://grid.example/ais/category/123")
                fail("Expected AisCapabilityUnavailableException for HTTP 501")
            } catch (e: AisCapabilityUnavailableException) {
                assertEquals(501, e.statusCode)
                assertTrue(e.message!!.contains("COPY"))
            }
        }

    @Test
    fun testAisClientThrowsCapabilityUnavailableExceptionOnWebDavVerbError() =
        runBlocking {
            val transport =
                OkHttpAisTransport { _, _, _, _ ->
                    AisHttpResponse(405, "Method Not Allowed")
                }
            val aisClient = AisClient(transport, "http://grid.example/ais")

            try {
                aisClient.copyCategory(folderId, targetFolderId)
                fail("Expected AisCapabilityUnavailableException")
            } catch (e: AisCapabilityUnavailableException) {
                assertEquals(405, e.statusCode)
            }

            try {
                aisClient.createLink(folderId, "66666666-6666-6666-6666-666666666666", 25, 8, "link", "")
                fail("Expected AisCapabilityUnavailableException")
            } catch (e: AisCapabilityUnavailableException) {
                assertEquals(405, e.statusCode)
            }
        }

    /** Records the last request and answers with a canned LLSD body. */
    private class RecordingTransport(
        var responseBody: String = "",
        var failure: Exception? = null,
    ) : AisTransport {
        var method: String? = null
        var url: String? = null
        var body: String? = null
        var headers: Map<String, String> = emptyMap()

        override suspend fun execute(
            method: String,
            url: String,
            body: String?,
            headers: Map<String, String>,
        ): AisHttpResponse {
            failure?.let { throw it }
            this.method = method
            this.url = url
            this.body = body
            this.headers = headers
            return AisHttpResponse(200, responseBody)
        }
    }

    private val parentId = "11111111-1111-1111-1111-111111111111"
    private val createdId = "22222222-2222-2222-2222-222222222222"
    private val folderId = "44444444-4444-4444-4444-444444444444"
    private val targetFolderId = "55555555-5555-5555-5555-555555555555"
    private val itemId = "77777777-7777-7777-7777-777777777777"
    private val categoryId = "88888888-8888-8888-8888-888888888888"

    @Test
    fun testCreateFolderSendsLlsdCategoriesBodyAndReadsCreatedId() =
        runBlocking {
            val transport =
                RecordingTransport(
                    """<llsd><map><key>_created_categories</key><array><uuid>$createdId</uuid></array></map></llsd>""",
                )
            val client = AisClient(transport, "http://grid.example/ais")
            val id = client.createFolder(parentId, "New Folder", -1)
            assertEquals(createdId, id)
            assertEquals("POST", transport.method)
            assertTrue(transport.url!!.startsWith("http://grid.example/ais/category/$parentId?tid="))
            val body = transport.body!!
            assertTrue(body.contains("<key>categories</key>"))
            // The create body carries the null UUID: AIS3 assigns the id server-side.
            assertTrue(body.contains("<key>category_id</key><uuid>00000000-0000-0000-0000-000000000000</uuid>"))
            assertTrue(body.contains("<key>parent_id</key><uuid>$parentId</uuid>"))
            assertTrue(body.contains("<key>type_default</key><integer>-1</integer>"))
            assertTrue(body.contains("<key>name</key><string>New Folder</string>"))
            assertEquals("application/llsd+xml", transport.headers["Content-Type"])
        }

    @Test
    fun testCreateFolderWithoutCreatedIdFails() =
        runBlocking {
            val transport = RecordingTransport("<llsd><map></map></llsd>")
            val client = AisClient(transport, "http://grid.example/ais")
            try {
                client.createFolder(parentId, "New Folder", -1)
                fail("Expected AisHttpException when the service assigns no id")
            } catch (e: AisHttpException) {
                assertEquals(200, e.statusCode)
            }
        }

    @Test
    fun testUpdateItemPatchesWithLlsdBody() =
        runBlocking {
            val transport = RecordingTransport("<llsd><map></map></llsd>")
            val client = AisClient(transport, "http://grid.example/ais")
            assertTrue(client.updateItem(itemId, mapOf("name" to "Renamed")))
            assertEquals("PATCH", transport.method)
            assertEquals("http://grid.example/ais/item/$itemId", transport.url)
            assertTrue(transport.body!!.contains("<key>name</key><string>Renamed</string>"))
        }

    @Test
    fun testUpdateCategoryPatchesWithLlsdBody() =
        runBlocking {
            val transport = RecordingTransport("<llsd><map></map></llsd>")
            val client = AisClient(transport, "http://grid.example/ais")
            assertTrue(client.updateCategory(categoryId, mapOf("name" to "Renamed", "type" to 6)))
            assertEquals("PATCH", transport.method)
            assertEquals("http://grid.example/ais/category/$categoryId", transport.url)
            assertTrue(transport.body!!.contains("<key>type</key><integer>6</integer>"))
        }

    @Test
    fun testCreateLinkSendsIntegerTypedLinkBodyAndReadsEmbeddedId() =
        runBlocking {
            val linkId = "33333333-3333-3333-3333-333333333333"
            val transport =
                RecordingTransport(
                    """<llsd><map><key>_embedded</key><map><key>links</key><array><map><key>item_id</key><uuid>$linkId</uuid></map></array></map></map></llsd>""",
                )
            val client = AisClient(transport, "http://grid.example/ais")
            val id = client.createLink(parentId, createdId, 25, 8, "Folder Link", "")
            assertEquals(linkId, id)
            assertEquals("POST", transport.method)
            assertTrue(transport.url!!.startsWith("http://grid.example/ais/category/$parentId?tid="))
            val body = transport.body!!
            assertTrue(body.contains("<key>links</key>"))
            assertTrue(body.contains("<key>linked_id</key><uuid>$createdId</uuid>"))
            // type / inv_type ride as LLSD integers (the S8 casts), never as strings.
            assertTrue(body.contains("<key>type</key><integer>25</integer>"))
            assertTrue(body.contains("<key>inv_type</key><integer>8</integer>"))
        }

    @Test
    fun testCopyCategorySendsPlainDestinationId() =
        runBlocking {
            val transport =
                RecordingTransport(
                    """<llsd><map><key>_created_categories</key><array><uuid>$createdId</uuid></array></map></llsd>""",
                )
            val client = AisClient(transport, "http://grid.example/ais")
            val id = client.copyCategory(parentId, targetFolderId)
            assertEquals(createdId, id)
            assertEquals("COPY", transport.method)
            assertTrue(transport.url!!.startsWith("http://grid.example/ais/category/$parentId?tid="))
            // The Destination header is the destination id as a plain string, not a URL.
            assertEquals(targetFolderId, transport.headers["Destination"])
        }

    @Test
    fun testDelete410BecomesAlreadyGone() =
        runBlocking {
            val transport = RecordingTransport(failure = AisHttpException(410, "Gone"))
            val client = AisClient(transport, "http://grid.example/ais")
            try {
                client.deleteItem(itemId)
                fail("Expected AisAlreadyGoneException")
            } catch (e: AisAlreadyGoneException) {
                assertEquals(410, e.statusCode)
            }
            try {
                client.deleteFolder(folderId)
                fail("Expected AisAlreadyGoneException")
            } catch (e: AisAlreadyGoneException) {
                assertEquals(410, e.statusCode)
            }
        }

    @Test
    fun testPostInventoryDeserializesEmbeddedPayloadUsingTypedModels() =
        runBlocking {
            val jsonResponseBody =
                """
                {
                  "_embedded": {
                    "items": [
                      {
                        "item_id": "item-uuid-9999",
                        "name": "New Item",
                        "asset_id": "asset-uuid-8888"
                      }
                    ]
                  }
                }
                """.trimIndent()

            val transport =
                OkHttpAisTransport { _, _, _, _ ->
                    AisHttpResponse(200, jsonResponseBody)
                }
            val aisClient = AisClient(transport, "http://grid.example/ais")

            val resultId = aisClient.postInventory(folderId, """{"name":"New Item"}""")
            assertEquals("item-uuid-9999", resultId)
        }

    @Test
    fun testPostInventoryDeserializesEmbeddedLinkUsingTypedModels() =
        runBlocking {
            val jsonResponseBody =
                """
                {
                  "_embedded": {
                    "links": [
                      {
                        "item_id": "link-item-uuid-7777",
                        "target_id": "target-uuid-6666"
                      }
                    ]
                  }
                }
                """.trimIndent()

            val transport =
                OkHttpAisTransport { _, _, _, _ ->
                    AisHttpResponse(200, jsonResponseBody)
                }
            val aisClient = AisClient(transport, "http://grid.example/ais")

            val resultId = aisClient.postInventory(folderId, """{"target":"6666"}""")
            assertEquals("link-item-uuid-7777", resultId)
        }

    @Test
    fun testPostInventoryHandlesCustomVendorMapFormatFallback() =
        runBlocking {
            val jsonResponseBody =
                """
                {
                  "_embedded": {
                    "custom_item_key": [
                      {
                        "item_id": "custom-vendor-id-1234"
                      }
                    ]
                  }
                }
                """.trimIndent()

            val transport =
                OkHttpAisTransport { _, _, _, _ ->
                    AisHttpResponse(200, jsonResponseBody)
                }
            val aisClient = AisClient(transport, "http://grid.example/ais")

            val resultId = aisClient.postInventory(folderId, """{"name":"Custom"}""")
            assertEquals("custom-vendor-id-1234", resultId)
        }

    @Test
    fun testAisClientRejectsNonUuidAndInjectionIdsBeforeTransport() =
        runBlocking {
            val transport = RecordingTransport("<llsd><map></map></llsd>")
            val client = AisClient(transport, "http://grid.example/ais")
            val badIds =
                listOf(
                    "not-a-uuid",
                    "../admin",
                    "$folderId\r\nX-Injected: 1",
                    "$folderId\nX-Injected: 1",
                    "$folderId\u0000",
                    "$folderId?extra=1",
                )

            suspend fun assertRejected(block: suspend () -> Unit) {
                try {
                    block()
                    fail("Expected IllegalArgumentException for malformed UUID")
                } catch (_: IllegalArgumentException) {
                    assertNull("Transport must not be invoked on invalid ID", transport.url)
                }
            }

            for (bad in badIds) {
                assertRejected { client.copyCategory(bad, targetFolderId) }
                assertRejected { client.copyCategory(folderId, bad) }
                assertRejected { client.createFolder(bad, "Folder", -1) }
                assertRejected { client.deleteFolder(bad) }
                assertRejected { client.purgeDescendents(bad) }
                assertRejected { client.deleteItem(bad) }
                assertRejected { client.createLink(bad, itemId, 25, 8, "Link", "") }
                assertRejected { client.createLink(folderId, bad, 25, 8, "Link", "") }
                assertRejected { client.updateItem(bad, mapOf("name" to "Renamed")) }
                assertRejected { client.updateCategory(bad, mapOf("name" to "Renamed")) }
                assertRejected { client.postInventory(bad, "{}") }
            }
        }

    @Test
    fun testPurgeDescendentsSendsDeleteChildrenAndMaps410ToAlreadyGone() =
        runBlocking {
            val transport = RecordingTransport("<llsd><map></map></llsd>")
            val client = AisClient(transport, "http://grid.example/ais")
            assertTrue(client.purgeDescendents(folderId))
            assertEquals("DELETE", transport.method)
            assertEquals("http://grid.example/ais/category/$folderId/children", transport.url)

            val goneTransport = RecordingTransport(failure = AisHttpException(410, "Gone"))
            val goneClient = AisClient(goneTransport, "http://grid.example/ais")
            try {
                goneClient.purgeDescendents(folderId)
                fail("Expected AisAlreadyGoneException on HTTP 410")
            } catch (e: AisAlreadyGoneException) {
                assertEquals(410, e.statusCode)
            }
        }
}

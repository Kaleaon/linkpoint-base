package app.linkpoint.core.inventory

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AisClientTest {

    @Test
    fun testTransportThrowsCapabilityUnavailableOn405And501() = runBlocking {
        val transport405 = OkHttpAisTransport { method, _, _, _ ->
            AisHttpResponse(405, "Method Not Allowed")
        }
        val transport501 = OkHttpAisTransport { method, _, _, _ ->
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
    fun testAisClientThrowsCapabilityUnavailableExceptionOnWebDavVerbError() = runBlocking {
        val transport = OkHttpAisTransport { _, _, _, _ ->
            AisHttpResponse(405, "Method Not Allowed")
        }
        val aisClient = AisClient(transport, "http://grid.example/ais")

        try {
            aisClient.copyCategory("folder-1", "folder-2")
            fail("Expected AisCapabilityUnavailableException")
        } catch (e: AisCapabilityUnavailableException) {
            assertEquals(405, e.statusCode)
        }

        try {
            aisClient.createLink("folder-1", "66666666-6666-6666-6666-666666666666", 25, 8, "link", "")
            fail("Expected AisCapabilityUnavailableException")
        } catch (e: AisCapabilityUnavailableException) {
            assertEquals(405, e.statusCode)
        }
    }

    /** Records the last request and answers with a canned LLSD body. */
    private class RecordingTransport(var responseBody: String = "", var failure: Exception? = null) : AisTransport {
        var method: String? = null
        var url: String? = null
        var body: String? = null
        var headers: Map<String, String> = emptyMap()
        override suspend fun execute(method: String, url: String, body: String?, headers: Map<String, String>): AisHttpResponse {
            failure?.let { throw it }
            this.method = method; this.url = url; this.body = body; this.headers = headers
            return AisHttpResponse(200, responseBody)
        }
    }

    private val parentId = "11111111-1111-1111-1111-111111111111"
    private val createdId = "22222222-2222-2222-2222-222222222222"

    @Test
    fun testCreateFolderSendsLlsdCategoriesBodyAndReadsCreatedId() = runBlocking {
        val transport = RecordingTransport(
            """<llsd><map><key>_created_categories</key><array><uuid>$createdId</uuid></array></map></llsd>"""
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
    fun testCreateFolderWithoutCreatedIdFails() = runBlocking {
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
    fun testUpdateItemPatchesWithLlsdBody() = runBlocking {
        val transport = RecordingTransport("<llsd><map></map></llsd>")
        val client = AisClient(transport, "http://grid.example/ais")
        assertTrue(client.updateItem("item-1", mapOf("name" to "Renamed")))
        assertEquals("PATCH", transport.method)
        assertEquals("http://grid.example/ais/item/item-1", transport.url)
        assertTrue(transport.body!!.contains("<key>name</key><string>Renamed</string>"))
    }

    @Test
    fun testUpdateCategoryPatchesWithLlsdBody() = runBlocking {
        val transport = RecordingTransport("<llsd><map></map></llsd>")
        val client = AisClient(transport, "http://grid.example/ais")
        assertTrue(client.updateCategory("cat-1", mapOf("name" to "Renamed", "type" to 6)))
        assertEquals("PATCH", transport.method)
        assertEquals("http://grid.example/ais/category/cat-1", transport.url)
        assertTrue(transport.body!!.contains("<key>type</key><integer>6</integer>"))
    }

    @Test
    fun testCreateLinkSendsIntegerTypedLinkBodyAndReadsEmbeddedId() = runBlocking {
        val linkId = "33333333-3333-3333-3333-333333333333"
        val transport = RecordingTransport(
            """<llsd><map><key>_embedded</key><map><key>links</key><array><map><key>item_id</key><uuid>$linkId</uuid></map></array></map></map></llsd>"""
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
    fun testCopyCategorySendsPlainDestinationId() = runBlocking {
        val transport = RecordingTransport(
            """<llsd><map><key>_created_categories</key><array><uuid>$createdId</uuid></array></map></llsd>"""
        )
        val client = AisClient(transport, "http://grid.example/ais")
        val id = client.copyCategory(parentId, "dest-folder")
        assertEquals(createdId, id)
        assertEquals("COPY", transport.method)
        assertTrue(transport.url!!.startsWith("http://grid.example/ais/category/$parentId?tid="))
        // The Destination header is the destination id as a plain string, not a URL.
        assertEquals("dest-folder", transport.headers["Destination"])
    }

    @Test
    fun testDelete410BecomesAlreadyGone() = runBlocking {
        val transport = RecordingTransport(failure = AisHttpException(410, "Gone"))
        val client = AisClient(transport, "http://grid.example/ais")
        try {
            client.deleteItem("item-1")
            fail("Expected AisAlreadyGoneException")
        } catch (e: AisAlreadyGoneException) {
            assertEquals(410, e.statusCode)
        }
        try {
            client.deleteFolder("folder-1")
            fail("Expected AisAlreadyGoneException")
        } catch (e: AisAlreadyGoneException) {
            assertEquals(410, e.statusCode)
        }
    }

    @Test
    fun testPostInventoryDeserializesEmbeddedPayloadUsingTypedModels() = runBlocking {
        val jsonResponseBody = """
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

        val transport = OkHttpAisTransport { _, _, _, _ ->
            AisHttpResponse(200, jsonResponseBody)
        }
        val aisClient = AisClient(transport, "http://grid.example/ais")

        val resultId = aisClient.postInventory("folder-1", """{"name":"New Item"}""")
        assertEquals("item-uuid-9999", resultId)
    }

    @Test
    fun testPostInventoryDeserializesEmbeddedLinkUsingTypedModels() = runBlocking {
        val jsonResponseBody = """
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

        val transport = OkHttpAisTransport { _, _, _, _ ->
            AisHttpResponse(200, jsonResponseBody)
        }
        val aisClient = AisClient(transport, "http://grid.example/ais")

        val resultId = aisClient.postInventory("folder-1", """{"target":"6666"}""")
        assertEquals("link-item-uuid-7777", resultId)
    }

    @Test
    fun testPostInventoryHandlesCustomVendorMapFormatFallback() = runBlocking {
        val jsonResponseBody = """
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

        val transport = OkHttpAisTransport { _, _, _, _ ->
            AisHttpResponse(200, jsonResponseBody)
        }
        val aisClient = AisClient(transport, "http://grid.example/ais")

        val resultId = aisClient.postInventory("folder-1", """{"name":"Custom"}""")
        assertEquals("custom-vendor-id-1234", resultId)
    }
}

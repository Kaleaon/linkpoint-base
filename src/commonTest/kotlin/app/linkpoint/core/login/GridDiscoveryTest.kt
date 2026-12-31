package app.linkpoint.core.login

import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.HttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GridDiscoveryTest {
    private class RecordingHttp(
        private val responder: (url: String, headers: Map<String, String>, maxResponseBytes: Int?) -> HttpResponse,
    ) : Http {
        val requestedUrls = mutableListOf<String>()
        val requestedHeaders = mutableListOf<Map<String, String>>()
        val requestedMaxBytes = mutableListOf<Int?>()

        override suspend fun get(
            url: String,
            headers: Map<String, String>,
            timeoutMs: Int,
        ): HttpResponse {
            requestedUrls.add(url)
            requestedHeaders.add(headers)
            requestedMaxBytes.add(null)
            return responder(url, headers, null)
        }

        override suspend fun get(
            url: String,
            headers: Map<String, String>,
            timeoutMs: Int,
            maxResponseBytes: Int,
        ): HttpResponse {
            requestedUrls.add(url)
            requestedHeaders.add(headers)
            requestedMaxBytes.add(maxResponseBytes)
            return responder(url, headers, maxResponseBytes)
        }

        override suspend fun post(
            url: String,
            body: ByteArray,
            contentType: String,
            headers: Map<String, String>,
            timeoutMs: Int,
        ): HttpResponse = error("Unexpected POST to $url")
    }

    @Test
    fun gridThreeAndFourArgConstructorsRemainCompatible() {
        val threeArg = Grid("custom", "Custom Grid", "https://login.example.org/")
        assertEquals("custom", threeArg.key)
        assertEquals("Custom Grid", threeArg.label)
        assertEquals("https://login.example.org/", threeArg.loginUrl)
        assertEquals("", threeArg.termsUrl)
        assertNull(threeArg.gridInfo)

        val fourArg = Grid("custom", "Custom Grid", "https://login.example.org/", "https://example.org/tos")
        assertEquals("https://example.org/tos", fourArg.termsUrl)
        assertNull(fourArg.gridInfo)
    }

    @Test
    fun normalizeLoginUriDefaultsToHttpsAndNormalizesHostAndPath() {
        assertEquals("https://login.osgrid.org/", normalizeLoginUri("login.osgrid.org"))
        assertEquals("https://grid.kitely.com:8002/", normalizeLoginUri("  grid.kitely.com:8002  "))
        assertEquals(
            "https://login.example.org/cgi-bin/login.cgi",
            normalizeLoginUri("HTTPS://Login.Example.ORG:443/cgi-bin/login.cgi"),
        )
        assertEquals("https://[::1]:8002/", normalizeLoginUri("[::1]:8002"))
    }

    @Test
    fun normalizeLoginUriEnforcesHttpsUnlessOptedIn() {
        assertFailsWith<IllegalArgumentException> {
            normalizeLoginUri("http://127.0.0.1:9000/login")
        }
        assertEquals(
            "http://127.0.0.1:9000/login",
            normalizeLoginUri("http://127.0.0.1:9000/login", allowCleartextHttp = true),
        )
        assertEquals(
            "http://local.opensim.test/",
            normalizeLoginUri("http://local.opensim.test:80", allowCleartextHttp = true),
        )
    }

    @Test
    fun normalizeLoginUriRejectsUnsafeOrMalformedInputs() {
        val invalid =
            listOf(
                "",
                "   ",
                "ftp://example.org/",
                "javascript:alert(1)",
                "file:///etc/passwd",
                "https://user:pass@example.org/",
                "https://example.org:99999/",
                "https://example.org:0/",
                "https://example.org/path with spaces",
                "https://example.org/\r\nX-Injected: 1",
            )
        for (candidate in invalid) {
            assertFailsWith<IllegalArgumentException>("Expected rejection for: $candidate") {
                normalizeLoginUri(candidate, allowCleartextHttp = true)
            }
        }
    }

    @Test
    fun gridInfoUrlForDerivesRootEndpoint() {
        assertEquals("https://login.osgrid.org/get_grid_info", gridInfoUrlFor("login.osgrid.org"))
        assertEquals("https://grid.kitely.com:8002/get_grid_info", gridInfoUrlFor("https://grid.kitely.com:8002/login"))
        assertEquals(
            "https://example.org:8002/get_grid_info",
            gridInfoUrlFor("https://example.org:8002/cgi-bin/login.cgi?foo=bar"),
        )
        assertEquals(
            "http://127.0.0.1:9000/get_grid_info",
            gridInfoUrlFor("http://127.0.0.1:9000/login", allowCleartextHttp = true),
        )
    }

    @Test
    fun customGridKeyIsDeterministicAndFallbackLabelIsReadable() {
        val k1 = customGridKey("https://Grid.Example.ORG:8002")
        val k2 = customGridKey("grid.example.org:8002/")
        assertEquals(k1, k2)
        assertTrue(k1.startsWith("custom-grid-example-org-"))

        assertEquals("grid.example.org:8002", fallbackGridLabel("https://grid.example.org:8002/login"))
        assertEquals("login.osgrid.org", fallbackGridLabel("https://login.osgrid.org:443/"))
    }

    @Test
    fun parseGridInfoXmlParsesFullValidDocument() {
        val xml =
            """
            <?xml version="1.0" encoding="utf-8"?>
            <gridinfo>
                <gridnick>osgrid</gridnick>
                <gridname>OSgrid</gridname>
                <login>https://login.osgrid.org/</login>
                <welcome>https://www.osgrid.org/splash</welcome>
                <destinations>https://www.osgrid.org/destinations</destinations>
                <register>https://www.osgrid.org/register</register>
                <password>https://www.osgrid.org/password</password>
                <help>https://www.osgrid.org/help</help>
                <economy>https://www.osgrid.org/economy</economy>
            </gridinfo>
            """.trimIndent()

        val info = parseGridInfoXml(xml)
        assertNotNull(info)
        assertEquals("osgrid", info.gridNick)
        assertEquals("OSgrid", info.gridName)
        assertEquals("https://login.osgrid.org/", info.loginUrl)
        assertEquals("https://www.osgrid.org/splash", info.welcomeUrl)
        assertEquals("https://www.osgrid.org/destinations", info.destinationsUrl)
        assertEquals("https://www.osgrid.org/register", info.registerUrl)
        assertEquals("https://www.osgrid.org/password", info.passwordUrl)
        assertEquals("https://www.osgrid.org/help", info.helpUrl)
        assertEquals("https://www.osgrid.org/economy", info.economyUrl)
    }

    @Test
    fun parseGridInfoXmlHandlesMissingFieldsCaseInsensitiveTagsAndSanitizesUrls() {
        val xml =
            """
            <GridInfo>
                <GridName>  Partial Grid  </GridName>
                <welcome>javascript:alert(1)</welcome>
                <register>file:///etc/passwd</register>
                <help>https://user:secret@example.org/help</help>
                <password>https://example.org/reset</password>
            </GridInfo>
            """.trimIndent()

        val info = parseGridInfoXml(xml)
        assertNotNull(info)
        assertNull(info.gridNick)
        assertEquals("Partial Grid", info.gridName)
        assertNull(info.loginUrl)
        assertNull(info.welcomeUrl)
        assertNull(info.registerUrl)
        assertNull(info.helpUrl)
        assertEquals("https://example.org/reset", info.passwordUrl)
    }

    @Test
    fun parseGridInfoXmlRejectsXxeDoctypeMalformedXmlAndWrongRoot() {
        val xxe =
            """
            <?xml version="1.0"?>
            <!DOCTYPE gridinfo [
                <!ENTITY xxe SYSTEM "file:///etc/passwd">
            ]>
            <gridinfo><gridname>&xxe;</gridname></gridinfo>
            """.trimIndent()
        assertNull(parseGridInfoXml(xxe))
        assertNull(parseGridInfoXml(""))
        assertNull(parseGridInfoXml("<gridinfo><gridname>unclosed</gridinfo>"))
        assertNull(parseGridInfoXml("<other><gridname>Wrong Root</gridname></other>"))
    }

    @Test
    fun resolveCustomGridFetchesMetadataWithCapAndNoCredentials() =
        runBlocking {
            val xml =
                """
                <gridinfo>
                    <gridnick>kitely</gridnick>
                    <gridname>Kitely Virtual World</gridname>
                    <login>https://grid.kitely.com:8002/login</login>
                    <register>https://www.kitely.com/register</register>
                </gridinfo>
                """.trimIndent()
            val http =
                RecordingHttp { _, _, _ ->
                    HttpResponse(200, xml.encodeToByteArray())
                }

            val grid = resolveCustomGrid(http, "grid.kitely.com:8002")

            assertEquals(listOf("https://grid.kitely.com:8002/get_grid_info"), http.requestedUrls)
            assertEquals(listOf<Int?>(MAX_GRID_INFO_BYTES), http.requestedMaxBytes)
            val sentHeaders = http.requestedHeaders.single()
            assertTrue(
                sentHeaders.keys.none {
                    it.equals("Authorization", ignoreCase = true) ||
                        it.equals("Cookie", ignoreCase = true)
                },
            )

            assertEquals("Kitely Virtual World", grid.label)
            assertEquals("https://grid.kitely.com:8002/login", grid.loginUrl)
            assertEquals(customGridKey("https://grid.kitely.com:8002/login"), grid.key)
            assertEquals("kitely", grid.gridInfo?.gridNick)
            assertEquals("https://www.kitely.com/register", grid.gridInfo?.registerUrl)
        }

    @Test
    fun resolveCustomGridRejectsOversizedGridInfoResponse() =
        runBlocking {
            val oversized = ByteArray(MAX_GRID_INFO_BYTES + 1) { ' '.code.toByte() }
            val http = RecordingHttp { _, _, _ -> HttpResponse(200, oversized) }

            val grid = resolveCustomGrid(http, "https://oversized.example.org:8002/")
            assertNull(grid.gridInfo)
            assertEquals("oversized.example.org:8002", grid.label)
            assertEquals("https://oversized.example.org:8002/", grid.loginUrl)
        }

    @Test
    fun resolveCustomGridIgnoresUntrustedLoginOverrides() =
        runBlocking {
            val crossHostXml =
                """
                <gridinfo>
                    <gridname>Trusted Name</gridname>
                    <login>https://evil.example.com:8002/login</login>
                </gridinfo>
                """.trimIndent()
            val crossHostGrid =
                resolveCustomGrid(
                    RecordingHttp { _, _, _ -> HttpResponse(200, crossHostXml.encodeToByteArray()) },
                    "https://good.example.org:8002/",
                )
            assertEquals("https://good.example.org:8002/", crossHostGrid.loginUrl)
            assertNull(crossHostGrid.gridInfo?.loginUrl)
            assertEquals("Trusted Name", crossHostGrid.label)

            val downgradeXml =
                """
                <gridinfo>
                    <gridname>Downgrade Grid</gridname>
                    <login>http://good.example.org:8002/login</login>
                </gridinfo>
                """.trimIndent()
            val downgradeGrid =
                resolveCustomGrid(
                    RecordingHttp { _, _, _ -> HttpResponse(200, downgradeXml.encodeToByteArray()) },
                    "https://good.example.org:8002/",
                    allowCleartextHttp = true,
                )
            assertEquals("https://good.example.org:8002/", downgradeGrid.loginUrl)
            assertNull(downgradeGrid.gridInfo?.loginUrl)
        }

    @Test
    fun resolveCustomGridFallsBackGracefullyOn404OrTransportError() =
        runBlocking {
            val notFoundHttp = RecordingHttp { _, _, _ -> HttpResponse(404, "Not Found".encodeToByteArray()) }
            val fallbackGrid = resolveCustomGrid(notFoundHttp, "private.grid.example:8002")
            assertEquals("private.grid.example:8002", fallbackGrid.label)
            assertEquals("https://private.grid.example:8002/", fallbackGrid.loginUrl)
            assertNull(fallbackGrid.gridInfo)

            val failingHttp = RecordingHttp { _, _, _ -> throw HttpException("Connection refused") }
            val namedFallback =
                resolveCustomGrid(
                    failingHttp,
                    "http://127.0.0.1:9000/login",
                    customLabel = "Local Dev Grid",
                    allowCleartextHttp = true,
                )
            assertEquals("Local Dev Grid", namedFallback.label)
            assertEquals("http://127.0.0.1:9000/login", namedFallback.loginUrl)
            assertNull(namedFallback.gridInfo)
        }
}

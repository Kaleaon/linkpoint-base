package app.linkpoint.core.net

import app.linkpoint.core.FakeHttp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * The HTTP seam contract (WORK-QUEUE item 3, step 1), fake-based only —
 * the design's contract section pinned against a recording fake, the
 * way [UdpSocketTest] pins the UDP contract. A redirect case would
 * need a local server; live-socket tests cannot run in the sandbox
 * (standing rule), so redirect following stays a property of the
 * platform actuals, verified on an unrestricted machine.
 */
class HttpContractTest {

    /** An [Http] that records exactly what the caller handed it. */
    private class RecordingHttp(private val reply: HttpResponse) : Http {
        var lastMethod: String? = null
        var lastUrl: String? = null
        var lastHeaders: Map<String, String>? = null
        var lastTimeoutMs: Int? = null
        var lastBody: ByteArray? = null
        var lastContentType: String? = null

        override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse {
            lastMethod = "GET"; lastUrl = url; lastHeaders = headers; lastTimeoutMs = timeoutMs
            lastBody = null; lastContentType = null
            return reply
        }

        override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse {
            lastMethod = "POST"; lastUrl = url; lastHeaders = headers; lastTimeoutMs = timeoutMs
            lastBody = body; lastContentType = contentType
            return reply
        }
    }

    @Test
    fun okIs200To299() {
        assertFalse(HttpResponse(199, ByteArray(0)).ok)
        assertTrue(HttpResponse(200, ByteArray(0)).ok)
        assertTrue(HttpResponse(204, ByteArray(0)).ok)
        assertTrue(HttpResponse(299, ByteArray(0)).ok)
        assertFalse(HttpResponse(300, ByteArray(0)).ok)
        assertFalse(HttpResponse(404, ByteArray(0)).ok)
        assertFalse(HttpResponse(500, ByteArray(0)).ok)
    }

    @Test
    fun textDecodesUtf8() {
        val body = "héllo → ✓".encodeToByteArray()
        assertEquals("héllo → ✓", HttpResponse(200, body).text)
    }

    @Test
    fun errorBodyIsReturnedAsAValueNotThrown() = runBlocking {
        // The contract: a status is a value. The error body comes back
        // in the response; callers branch on status/ok.
        val http = RecordingHttp(HttpResponse(404, "no such cap".encodeToByteArray()))
        val r = http.get("https://grid.example/cap")
        assertEquals(404, r.status)
        assertFalse(r.ok)
        assertEquals("no such cap", r.text)
    }

    @Test
    fun defaultTimeoutIsThirtySeconds() = runBlocking {
        val http = RecordingHttp(HttpResponse(200, ByteArray(0)))
        http.get("https://grid.example/")
        assertEquals(30_000, http.lastTimeoutMs)
        http.post("https://grid.example/", ByteArray(0), "text/plain")
        assertEquals(30_000, http.lastTimeoutMs)
    }

    @Test
    fun perRequestTimeoutPassesThrough() = runBlocking {
        // The event queue long-polls at 100 s: the timeout is per
        // request, not per client.
        val http = RecordingHttp(HttpResponse(200, ByteArray(0)))
        http.post("https://grid.example/eq", ByteArray(0), "application/llsd+xml", timeoutMs = 100_000)
        assertEquals(100_000, http.lastTimeoutMs)
    }

    @Test
    fun headersPassThroughVerbatim() = runBlocking {
        val http = RecordingHttp(HttpResponse(200, ByteArray(0)))
        val headers = mapOf("Accept" to "application/llsd+xml", "X-Test" to "1")
        http.post("https://grid.example/seed", ByteArray(0), "application/llsd+xml", headers)
        assertEquals(headers, http.lastHeaders)
    }

    @Test
    fun postCarriesBodyAndContentTypeGetSendsNoBody() = runBlocking {
        val http = RecordingHttp(HttpResponse(200, ByteArray(0)))
        http.post("https://grid.example/", "<llsd/>".encodeToByteArray(), "application/llsd+xml")
        assertEquals("POST", http.lastMethod)
        assertEquals("<llsd/>", http.lastBody!!.decodeToString())
        assertEquals("application/llsd+xml", http.lastContentType)
        http.get("https://grid.example/")
        assertEquals("GET", http.lastMethod)
        assertNull(http.lastBody)
    }

    @Test
    fun sharedFakeRecordsUrlAndDecodedBody() = runBlocking {
        val http = FakeHttp { url, body -> HttpResponse(200, "saw:$url:$body".encodeToByteArray()) }
        val r = http.post("https://grid.example/seed", "<x/>".encodeToByteArray(), "application/llsd+xml")
        assertEquals("saw:https://grid.example/seed:<x/>", r.text)
        http.get("https://grid.example/tex")
        assertEquals(
            listOf("https://grid.example/seed" to "<x/>", "https://grid.example/tex" to ""),
            http.requests,
        )
    }

    @Test
    fun httpExceptionCarriesStatusAndMessage() {
        val e = HttpException("Seed capability answered HTTP 503", 503)
        assertEquals("Seed capability answered HTTP 503", e.message)
        assertEquals(503, e.status)
        assertNull(HttpException("transport failed").status)
    }

    /** A [BaseHttp] subclass that records arguments delivered to [execute]. */
    private class RecordingBaseHttp(
        private val reply: HttpResponse = HttpResponse(200, ByteArray(0)),
    ) : BaseHttp() {
        var executeCount: Int = 0
        var lastMethod: String? = null
        var lastUrl: String? = null
        var lastBody: ByteArray? = null
        var lastContentType: String? = null
        var lastHeaders: Map<String, String>? = null
        var lastTimeoutMs: Int? = null
        var lastMaxResponseBytes: Int? = null

        override suspend fun execute(
            method: String,
            url: String,
            body: ByteArray?,
            contentType: String?,
            headers: Map<String, String>,
            timeoutMs: Int,
            maxResponseBytes: Int,
        ): HttpResponse {
            executeCount++
            lastMethod = method
            lastUrl = url
            lastBody = body
            lastContentType = contentType
            lastHeaders = headers
            lastTimeoutMs = timeoutMs
            lastMaxResponseBytes = maxResponseBytes
            return reply
        }
    }

    @Test
    fun baseHttpForwardsGetAndPostUnchanged() = runBlocking {
        val http = RecordingBaseHttp()
        val getHeaders = mapOf("Accept" to "application/llsd+xml")
        http.get("https://grid.example/cap", getHeaders, timeoutMs = 45_000)
        assertEquals(1, http.executeCount)
        assertEquals("GET", http.lastMethod)
        assertEquals("https://grid.example/cap", http.lastUrl)
        assertNull(http.lastBody)
        assertNull(http.lastContentType)
        assertEquals(getHeaders, http.lastHeaders)
        assertEquals(45_000, http.lastTimeoutMs)
        assertEquals(Http.DEFAULT_MAX_RESPONSE_BYTES, http.lastMaxResponseBytes)

        val payload = "<llsd/>".encodeToByteArray()
        val postHeaders = mapOf("X-Test" to "1")
        http.post("http://grid.example/seed", payload, "application/llsd+xml", postHeaders, timeoutMs = 100_000)
        assertEquals(2, http.executeCount)
        assertEquals("POST", http.lastMethod)
        assertEquals("http://grid.example/seed", http.lastUrl)
        assertEquals("<llsd/>", http.lastBody!!.decodeToString())
        assertEquals("application/llsd+xml", http.lastContentType)
        assertEquals(postHeaders, http.lastHeaders)
        assertEquals(100_000, http.lastTimeoutMs)
        assertEquals(Http.DEFAULT_MAX_RESPONSE_BYTES, http.lastMaxResponseBytes)

        http.get("https://grid.example/small", getHeaders, timeoutMs = 5_000, maxResponseBytes = 512)
        assertEquals(3, http.executeCount)
        assertEquals("GET", http.lastMethod)
        assertEquals(512, http.lastMaxResponseBytes)

        http.post("http://grid.example/small", payload, "application/llsd+xml", postHeaders, timeoutMs = 5_000, maxResponseBytes = 1024)
        assertEquals(4, http.executeCount)
        assertEquals("POST", http.lastMethod)
        assertEquals(1024, http.lastMaxResponseBytes)
    }

    @Test
    fun baseHttpNormalizesVerbsToUppercase() = runBlocking {
        val http = RecordingBaseHttp()
        http.request("get", "https://grid.example/a")
        assertEquals("GET", http.lastMethod)
        assertEquals(Http.DEFAULT_MAX_RESPONSE_BYTES, http.lastMaxResponseBytes)

        http.request("put", "http://grid.example/b", "data".encodeToByteArray(), "text/plain", maxResponseBytes = 2048)
        assertEquals("PUT", http.lastMethod)
        assertEquals(2048, http.lastMaxResponseBytes)

        http.request("PaTcH", "HTTPS://grid.example/c")
        assertEquals("PATCH", http.lastMethod)
        assertEquals("HTTPS://grid.example/c", http.lastUrl)

        http.request("delete", "HTTP://grid.example/d")
        assertEquals("DELETE", http.lastMethod)
        assertEquals("HTTP://grid.example/d", http.lastUrl)
    }

    @Test
    fun baseHttpRejectsUnsupportedUrlSchemesBeforeExecute() = runBlocking {
        val http = RecordingBaseHttp()
        for (badUrl in listOf("ftp://example.com", "http:/x", "file:///etc/passwd", "javascript:alert(1)", "")) {
            val getErr = assertFailsWith<IllegalArgumentException> { http.get(badUrl) }
            assertEquals("Only http(s) URLs are supported", getErr.message)

            val postErr = assertFailsWith<IllegalArgumentException> {
                http.post(badUrl, ByteArray(0), "text/plain")
            }
            assertEquals("Only http(s) URLs are supported", postErr.message)

            val reqErr = assertFailsWith<IllegalArgumentException> { http.request("get", badUrl) }
            assertEquals("Only http(s) URLs are supported", reqErr.message)
        }
        assertEquals(0, http.executeCount)
    }

    @Test
    fun baseHttpRejectsNonPositiveMaxResponseBytesBeforeExecute() = runBlocking {
        val http = RecordingBaseHttp()
        for (bad in listOf(0, -1, Int.MIN_VALUE)) {
            val getErr = assertFailsWith<IllegalArgumentException> {
                http.get("https://grid.example/a", maxResponseBytes = bad)
            }
            assertEquals("maxResponseBytes must be positive, was $bad", getErr.message)

            val postErr = assertFailsWith<IllegalArgumentException> {
                http.post("https://grid.example/b", ByteArray(0), "text/plain", maxResponseBytes = bad)
            }
            assertEquals("maxResponseBytes must be positive, was $bad", postErr.message)

            val reqErr = assertFailsWith<IllegalArgumentException> {
                http.request("GET", "https://grid.example/c", maxResponseBytes = bad)
            }
            assertEquals("maxResponseBytes must be positive, was $bad", reqErr.message)
        }
        assertEquals(0, http.executeCount)
    }

    @Test
    fun validatorAcceptsValidRequests() {
        HttpValidation.validateRequest(
            url = "https://grid.example/cap?tid=1",
            method = "POST",
            headers = mapOf("Accept" to "application/llsd+xml", "X-Custom_Header.1" to "value; charset=utf-8"),
            contentType = "application/llsd+xml; charset=utf-8",
        )
        HttpValidation.validateRequest(
            url = "http://grid.example/asset",
            method = "COPY",
            headers = mapOf("Destination" to "11111111-1111-1111-1111-111111111111"),
            contentType = null,
        )
    }

    @Test
    fun validatorRejectsUnsupportedUrlSchemesAndControlChars() {
        assertFailsWith<IllegalArgumentException> {
            HttpValidation.validateRequest("file:///etc/passwd", "GET", emptyMap(), null)
        }
        assertFailsWith<IllegalArgumentException> {
            HttpValidation.validateRequest("ftp://grid.example/asset", "GET", emptyMap(), null)
        }
        for (bad in listOf("https://grid.example/\r\nX-Injected: 1", "https://grid.example/\n", "https://grid.example/\u0000")) {
            assertFailsWith<IllegalArgumentException> {
                HttpValidation.validateRequest(bad, "GET", emptyMap(), null)
            }
        }
    }

    @Test
    fun validatorRejectsInvalidMethods() {
        for (bad in listOf("", "GET ", "GET\r\n", "GET\n", "GET\u0000", "G:T", "GET/1.1")) {
            assertFailsWith<IllegalArgumentException> {
                HttpValidation.validateRequest("https://grid.example/", bad, emptyMap(), null)
            }
        }
    }

    @Test
    fun validatorRejectsInvalidHeaderNames() {
        for (bad in listOf("", "X-Bad Name", "X-Bad:Name", "X-Bad\r", "X-Bad\n", "X-Bad\u0000", "X-Bad/1")) {
            assertFailsWith<IllegalArgumentException> {
                HttpValidation.validateRequest("https://grid.example/", "GET", mapOf(bad to "ok"), null)
            }
        }
    }

    @Test
    fun validatorRejectsCrLfAndNulInHeaderValues() {
        for (bad in listOf("ok\r\nX-Injected: 1", "ok\r", "ok\n", "ok\u0000")) {
            assertFailsWith<IllegalArgumentException> {
                HttpValidation.validateRequest("https://grid.example/", "GET", mapOf("X-Test" to bad), null)
            }
        }
    }

    @Test
    fun validatorRejectsCrLfAndNulInContentType() {
        for (bad in listOf("text/plain\r\nX-Injected: 1", "text/plain\r", "text/plain\n", "text/plain\u0000")) {
            assertFailsWith<IllegalArgumentException> {
                HttpValidation.validateRequest("https://grid.example/", "POST", emptyMap(), bad)
            }
        }
    }

    @Test
    fun safeRedirectAllowsSameSchemeAndHttpToHttpsUpgrade() {
        assertEquals(
            "https://cdn.example/asset/1",
            HttpValidation.resolveSafeRedirectUrl("https://sim.example/cap", "https://cdn.example/asset/1"),
        )
        assertEquals(
            "http://cdn.example/asset/1",
            HttpValidation.resolveSafeRedirectUrl("http://sim.example/cap", "http://cdn.example/asset/1"),
        )
        assertEquals(
            "https://cdn.example/asset/1",
            HttpValidation.resolveSafeRedirectUrl("http://sim.example/cap", "https://cdn.example/asset/1"),
        )
        assertEquals(
            "https://cdn.example/asset/1",
            HttpValidation.resolveSafeRedirectUrl("https://sim.example/cap", "//cdn.example/asset/1"),
        )
        assertEquals(
            "https://sim.example:8443/v2/asset",
            HttpValidation.resolveSafeRedirectUrl("https://sim.example:8443/v1/cap?x=1", "/v2/asset"),
        )
        assertEquals(
            "https://sim.example/v1/next",
            HttpValidation.resolveSafeRedirectUrl("https://sim.example/v1/cap?x=1", "next"),
        )
    }

    @Test
    fun safeRedirectRejectsHttpsToHttpDowngradeAndNonHttpSchemes() {
        assertNull(HttpValidation.resolveSafeRedirectUrl("https://sim.example/cap", "http://sim.example/cap"))
        assertNull(HttpValidation.resolveSafeRedirectUrl("https://sim.example/cap", "HTTP://evil.example/leak"))
        assertNull(HttpValidation.resolveSafeRedirectUrl("https://sim.example/cap", "file:///etc/passwd"))
        assertNull(HttpValidation.resolveSafeRedirectUrl("http://sim.example/cap", "ftp://files.example/a"))
        assertNull(HttpValidation.resolveSafeRedirectUrl("https://sim.example/cap", "javascript:alert(1)"))
        assertNull(HttpValidation.resolveSafeRedirectUrl("https://sim.example/cap", "https://cdn.example/a\r\nX-Bad: 1"))
        assertNull(HttpValidation.resolveSafeRedirectUrl("https://sim.example/cap", ""))
    }

    @Test
    fun defaultMaxResponseBytesIsSixteenMiB() {
        assertEquals(16 * 1024 * 1024, Http.DEFAULT_MAX_RESPONSE_BYTES)
    }

    @Test
    fun explicitMaxResponseBytesForwardsToOverloadsAndLegacyFakesKeepWorking() = runBlocking {
        // Legacy fake (RecordingHttp) only overrides the original 3-arg get / 5-arg post
        // signatures; calling the maxResponseBytes overloads must still work via default delegation.
        val legacy = RecordingHttp(HttpResponse(200, "ok".encodeToByteArray()))
        assertEquals("ok", legacy.get("https://grid.example/a", maxResponseBytes = 1024).text)
        assertEquals("ok", legacy.post("https://grid.example/b", ByteArray(0), "text/plain", maxResponseBytes = 2048).text)
        assertEquals("ok", legacy.request("GET", "https://grid.example/c", maxResponseBytes = 4096).text)

        // Cap-aware implementation receives the explicit maxResponseBytes value.
        var seenCap: Int? = null
        val capAware = object : Http {
            override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse =
                get(url, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

            override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int, maxResponseBytes: Int): HttpResponse {
                seenCap = maxResponseBytes
                return HttpResponse(200, ByteArray(0))
            }

            override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse =
                post(url, body, contentType, headers, timeoutMs, Http.DEFAULT_MAX_RESPONSE_BYTES)

            override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int, maxResponseBytes: Int): HttpResponse {
                seenCap = maxResponseBytes
                return HttpResponse(200, ByteArray(0))
            }
        }
        capAware.get("https://grid.example/default")
        assertEquals(Http.DEFAULT_MAX_RESPONSE_BYTES, seenCap)
        capAware.get("https://grid.example/small", maxResponseBytes = 512)
        assertEquals(512, seenCap)
        capAware.post("https://grid.example/post", ByteArray(0), "text/plain", maxResponseBytes = 1024)
        assertEquals(1024, seenCap)
        capAware.request("POST", "https://grid.example/req", ByteArray(0), "text/plain", maxResponseBytes = 2048)
        assertEquals(2048, seenCap)
    }
}

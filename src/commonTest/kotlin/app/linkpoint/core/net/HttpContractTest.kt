package app.linkpoint.core.net

import app.linkpoint.core.FakeHttp
import kotlin.test.Test
import kotlin.test.assertEquals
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

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.audio.SoundFetcher
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Live loopback tests for [UrlConnectionHttp] response size cap enforcement.
 */
class UrlConnectionHttpTest {
    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private val chunkedBytesWritten = AtomicLong(0)

    @Before
    fun setUp() {
        chunkedBytesWritten.set(0)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/fixed") { exchange ->
            val size = exchange.requestURI.query?.removePrefix("size=")?.toInt() ?: 0
            val payload = ByteArray(size) { (it % 251).toByte() }
            if (exchange.requestMethod == "HEAD") {
                exchange.responseHeaders.add("Content-Length", size.toString())
                exchange.sendResponseHeaders(200, -1)
            } else {
                exchange.sendResponseHeaders(200, payload.size.toLong())
                exchange.responseBody.use { it.write(payload) }
            }
        }
        server.createContext("/chunked") { exchange ->
            val size = exchange.requestURI.query
                ?.split('&')
                ?.firstOrNull { it.startsWith("size=") }
                ?.removePrefix("size=")
                ?.toInt() ?: 0
            exchange.sendResponseHeaders(200, 0) // chunked transfer encoding, no Content-Length
            val chunk = ByteArray(16 * 1024)
            var remaining = size
            try {
                exchange.responseBody.use { out ->
                    while (remaining > 0) {
                        val n = minOf(remaining, chunk.size)
                        out.write(chunk, 0, n)
                        out.flush()
                        chunkedBytesWritten.addAndGet(n.toLong())
                        remaining -= n
                    }
                }
            } catch (_: Exception) {
                // Client disconnected after hitting maxResponseBytes.
            }
        }
        server.createContext("/error") { exchange ->
            val size = exchange.requestURI.query?.removePrefix("size=")?.toInt() ?: 0
            val payload = ByteArray(size) { 'E'.code.toByte() }
            exchange.sendResponseHeaders(500, 0) // chunked error body
            try {
                exchange.responseBody.use { it.write(payload) }
            } catch (_: Exception) {
                // Client disconnected after hitting maxResponseBytes.
            }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun responseAtExactLimitSucceeds() = runBlocking {
        val http = UrlConnectionHttp()
        val resp = http.get("$baseUrl/fixed?size=4096", maxResponseBytes = 4096)
        assertEquals(200, resp.status)
        assertEquals(4096, resp.body.size)
        assertArrayEquals(ByteArray(4096) { (it % 251).toByte() }, resp.body)
    }

    @Test
    fun fixedResponseExceedingLimitThrowsHttpException() = runBlocking {
        val http = UrlConnectionHttp()
        try {
            http.get("$baseUrl/fixed?size=4097", maxResponseBytes = 4096)
            fail("Expected HttpException for oversized fixed response")
        } catch (e: HttpException) {
            assertEquals(200, e.status)
            assertTrue(e.message!!.contains("limit") || e.message!!.contains("exceeds"))
        }
    }

    @Test
    fun chunkedResponseExceedingLimitAbortsEarlyWithHttpException() = runBlocking {
        val http = UrlConnectionHttp()
        val totalToServe = 8 * 1024 * 1024 // 8 MiB
        try {
            http.get("$baseUrl/chunked?size=$totalToServe", maxResponseBytes = 64 * 1024)
            fail("Expected HttpException for oversized chunked response")
        } catch (e: HttpException) {
            assertEquals(200, e.status)
            assertTrue(e.message!!.contains("limit"))
        }
        assertTrue(
            "Expected client to abort well before reading all 8 MiB, but server wrote ${chunkedBytesWritten.get()} bytes",
            chunkedBytesWritten.get() < totalToServe / 2,
        )
    }

    @Test
    fun errorBodyWithinLimitIsReturnedAndOverLimitThrowsHttpException() = runBlocking {
        val http = UrlConnectionHttp()
        val okErr = http.get("$baseUrl/error?size=128", maxResponseBytes = 256)
        assertEquals(500, okErr.status)
        assertEquals(128, okErr.body.size)

        try {
            http.get("$baseUrl/error?size=512", maxResponseBytes = 256)
            fail("Expected HttpException for oversized error response")
        } catch (e: HttpException) {
            assertEquals(500, e.status)
            assertTrue(e.message!!.contains("limit"))
        }
    }

    @Test
    fun headRequestWithLargeContentLengthSucceeds() = runBlocking {
        val http = UrlConnectionHttp()
        val resp = http.request("HEAD", "$baseUrl/fixed?size=104857600", maxResponseBytes = 1024)
        assertEquals(200, resp.status)
        assertEquals(0, resp.body.size)
    }

    @Test
    fun nonPositiveMaxResponseBytesThrowsIllegalArgumentException() = runBlocking {
        val http = UrlConnectionHttp()
        for (bad in listOf(0, -1, Int.MIN_VALUE)) {
            try {
                http.get("$baseUrl/fixed?size=1", maxResponseBytes = bad)
                fail("Expected IllegalArgumentException for get maxResponseBytes=$bad")
            } catch (_: IllegalArgumentException) {
            }
            try {
                http.post("$baseUrl/fixed?size=1", ByteArray(0), "text/plain", maxResponseBytes = bad)
                fail("Expected IllegalArgumentException for post maxResponseBytes=$bad")
            } catch (_: IllegalArgumentException) {
            }
            try {
                http.request("GET", "$baseUrl/fixed?size=1", maxResponseBytes = bad)
                fail("Expected IllegalArgumentException for request maxResponseBytes=$bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun soundFetcherPassesTightLimitToHttp() = runBlocking {
        val http = UrlConnectionHttp()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val fetcher = SoundFetcher(
                http = http,
                scope = scope,
                capability = { "$baseUrl/chunked?size=${2 * 1024 * 1024}" },
                maxBytesPerSound = 32 * 1024,
            )
            val id = Uuid.random()
            fetcher.request(id)
            val deadline = System.currentTimeMillis() + 5000
            while (fetcher.failure(id) == null && System.currentTimeMillis() < deadline) {
                delay(10)
            }
            val failure = fetcher.failure(id)
            assertTrue("Expected HttpException, got $failure", failure is HttpException)
            assertTrue(failure!!.message!!.contains("limit"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun malformedUrlsThrowMalformedUrlException() = runBlocking {
        val http = UrlConnectionHttp()
        val malformedUrls = listOf(
            "http://127.0.0.1:notaport/test",
            "http://127.0.0.1/path with spaces",
            "https://example.com:abc/path",
        )
        for (badUrl in malformedUrls) {
            try {
                http.get(badUrl)
                fail("Expected MalformedURLException for $badUrl")
            } catch (_: MalformedURLException) {
            }
        }
    }
}

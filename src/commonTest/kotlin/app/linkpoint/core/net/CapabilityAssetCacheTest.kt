package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield

class CapabilityAssetCacheTest {

    private class SuspendingHttp(
        private val onGet: suspend (url: String, headers: Map<String, String>, timeoutMs: Int) -> HttpResponse,
    ) : Http {
        data class Call(val url: String, val headers: Map<String, String>, val timeoutMs: Int)

        val calls = mutableListOf<Call>()

        override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse {
            calls += Call(url, headers, timeoutMs)
            return onGet(url, headers, timeoutMs)
        }

        override suspend fun post(
            url: String,
            body: ByteArray,
            contentType: String,
            headers: Map<String, String>,
            timeoutMs: Int,
        ): HttpResponse = throw UnsupportedOperationException()
    }

    @Test
    fun disabledGateSkipsCapabilityAndHttp() = runBlocking {
        var capCalls = 0
        val http = SuspendingHttp { _, _, _ -> HttpResponse(200, "ok".encodeToByteArray()) }
        val cache = CapabilityAssetCache(
            http = http,
            scope = this,
            capability = { capCalls++; "https://sim.example/cap" },
            enabled = { false },
            queryParam = "asset_id",
            errorLabel = "Asset",
            decode = { _, body -> body.decodeToString() },
        )

        val id = Uuid.random()
        assertNull(cache.request(id))
        assertEquals(0, capCalls)
        assertEquals(0, http.calls.size)
        assertEquals(0, cache.pending)
        assertNull(cache.peek(id))
        assertNull(cache.failure(id))
    }

    @Test
    fun missingCapabilityReturnsNullWithoutHttp() = runBlocking {
        val http = SuspendingHttp { _, _, _ -> HttpResponse(200, "ok".encodeToByteArray()) }
        val cache = CapabilityAssetCache(
            http = http,
            scope = this,
            capability = { null },
            queryParam = "asset_id",
            errorLabel = "Asset",
            decode = { _, body -> body.decodeToString() },
        )

        val id = Uuid.random()
        assertNull(cache.request(id))
        assertEquals(0, http.calls.size)
        assertEquals(0, cache.pending)
    }

    @Test
    fun querySeparatorHeadersTimeoutAndErrorStatusArePreserved() = runBlocking {
        val http = SuspendingHttp { url, _, _ ->
            if (url.contains("token=1")) HttpResponse(404, ByteArray(0))
            else HttpResponse(200, "payload".encodeToByteArray())
        }
        val headers = mapOf("Accept" to "application/octet-stream")
        var capUrl = "https://sim.example/cap"
        val cache = CapabilityAssetCache(
            http = http,
            scope = this,
            capability = { capUrl },
            queryParam = "mesh_id",
            headers = headers,
            timeoutMs = 30_000,
            errorLabel = "Mesh",
            decode = { _, body -> body.decodeToString() },
        )

        val okId = Uuid.random()
        val okResult = cache.request(okId)!!.await()
        assertEquals("payload", okResult.getOrThrow())
        assertEquals("payload", cache.peek(okId))
        assertNull(cache.failure(okId))
        assertEquals("https://sim.example/cap?mesh_id=$okId", http.calls[0].url)
        assertEquals(headers, http.calls[0].headers)
        assertEquals(30_000, http.calls[0].timeoutMs)

        capUrl = "https://sim.example/cap?token=1"
        val badId = Uuid.random()
        val badResult = cache.request(badId)!!.await()
        assertTrue(badResult.isFailure)
        assertNull(cache.peek(badId))
        val err = assertIs<HttpException>(cache.failure(badId))
        assertEquals("Mesh $badId: HTTP 404", err.message)
        assertEquals(404, err.status)
        assertEquals("https://sim.example/cap?token=1&mesh_id=$badId", http.calls[1].url)
    }

    @Test
    fun raceCancelsLosingDeferredAndPerformsSingleHttpCall() = runBlocking {
        val id = Uuid.random()
        val http = SuspendingHttp { _, _, _ -> HttpResponse(200, "once".encodeToByteArray()) }
        lateinit var cache: CapabilityAssetCache<String>
        var racingCall: Deferred<Result<String>>? = null
        var capCalls = 0

        cache = CapabilityAssetCache(
            http = http,
            scope = this,
            capability = {
                capCalls++
                if (capCalls == 1) {
                    // Simulate a concurrent caller winning putIfAbsent before the first caller inserts.
                    racingCall = cache.request(id)
                }
                "https://sim.example/cap"
            },
            queryParam = "asset_id",
            errorLabel = "Asset",
            decode = { _, body -> body.decodeToString() },
        )

        val firstReturn = cache.request(id)!!
        assertSame(racingCall, firstReturn)
        assertEquals("once", firstReturn.await().getOrThrow())
        assertEquals(1, http.calls.size)
        assertEquals(0, cache.pending)
    }

    @Test
    fun pendingTracksInFlightRequestsUntilCompletion() = runBlocking {
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        val id1 = Uuid.random()
        val id2 = Uuid.random()

        val http = SuspendingHttp { url, _, _ ->
            if (url.contains(id1.toString())) {
                gate1.await()
                HttpResponse(200, "one".encodeToByteArray())
            } else {
                gate2.await()
                HttpResponse(500, ByteArray(0))
            }
        }
        val cache = CapabilityAssetCache(
            http = http,
            scope = this,
            capability = { "https://sim.example/cap" },
            maxIoConcurrent = 2,
            maxDecodeConcurrent = 2,
            queryParam = "texture_id",
            errorLabel = "Texture",
            decode = { _, body -> body.decodeToString() },
        )

        val d1 = cache.request(id1)!!
        val d2 = cache.request(id2)!!
        assertEquals(2, cache.pending)
        assertNull(cache.peek(id1))
        assertNull(cache.failure(id2))

        gate1.complete(Unit)
        assertEquals("one", d1.await().getOrThrow())
        assertEquals(1, cache.pending)

        gate2.complete(Unit)
        assertTrue(d2.await().isFailure)
        assertEquals(0, cache.pending)
    }

    @Test
    fun releaseDropsSuccessKeepsFailureAndIgnoresInFlight() = runBlocking {
        val inFlightGate = CompletableDeferred<Unit>()
        val okId = Uuid.random()
        val badId = Uuid.random()
        val slowId = Uuid.random()
        var okFetches = 0
        var badFetches = 0

        val http = SuspendingHttp { url, _, _ ->
            when {
                url.contains(okId.toString()) -> {
                    okFetches++
                    HttpResponse(200, "v$okFetches".encodeToByteArray())
                }
                url.contains(badId.toString()) -> {
                    badFetches++
                    HttpResponse(404, ByteArray(0))
                }
                else -> {
                    inFlightGate.await()
                    HttpResponse(200, "slow".encodeToByteArray())
                }
            }
        }
        val cache = CapabilityAssetCache(
            http = http,
            scope = this,
            capability = { "https://sim.example/cap" },
            maxIoConcurrent = 4,
            maxDecodeConcurrent = 4,
            queryParam = "texture_id",
            errorLabel = "Texture",
            decode = { _, body -> body.decodeToString() },
        )

        // Completed success is removed by release() and re-fetched on the next request().
        assertEquals("v1", cache.request(okId)!!.await().getOrThrow())
        assertEquals("v1", cache.peek(okId))
        cache.release(okId)
        assertNull(cache.peek(okId))
        assertEquals("v2", cache.request(okId)!!.await().getOrThrow())
        assertEquals(2, okFetches)

        // Completed failure is retained across release().
        val failedDeferred = cache.request(badId)!!
        assertTrue(failedDeferred.await().isFailure)
        cache.release(badId)
        assertIs<HttpException>(cache.failure(badId))
        assertSame(failedDeferred, cache.request(badId))
        assertEquals(1, badFetches)

        // In-flight entry is not removed by release().
        val slowDeferred = cache.request(slowId)!!
        yield()
        assertEquals(1, cache.pending)
        cache.release(slowId)
        assertEquals(1, cache.pending)
        assertSame(slowDeferred, cache.request(slowId))
        inFlightGate.complete(Unit)
        assertEquals("slow", slowDeferred.await().getOrThrow())
        assertEquals(0, cache.pending)
    }

    @Test
    fun clearDropsBothSuccessesAndFailures() = runBlocking {
        var calls = 0
        val http = SuspendingHttp { _, _, _ ->
            calls++
            if (calls == 1) HttpResponse(500, ByteArray(0))
            else HttpResponse(200, "recovered".encodeToByteArray())
        }
        val cache = CapabilityAssetCache(
            http = http,
            scope = this,
            capability = { "https://sim.example/cap" },
            queryParam = "asset_id",
            errorLabel = "Asset",
            decode = { _, body -> body.decodeToString() },
        )

        val id = Uuid.random()
        assertTrue(cache.request(id)!!.await().isFailure)
        assertIs<HttpException>(cache.failure(id))

        cache.clear()
        assertNull(cache.failure(id))
        assertEquals("recovered", cache.request(id)!!.await().getOrThrow())
        assertEquals(2, calls)
    }
}

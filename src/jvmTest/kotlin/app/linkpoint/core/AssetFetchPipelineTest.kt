package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.image.TextureFetcher
import app.linkpoint.core.mock.Wire
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.scene.AnimationFetcher
import app.linkpoint.core.scene.AssetFetchPipeline
import app.linkpoint.core.scene.GestureFetcher
import app.linkpoint.core.scene.MaterialFetcher
import app.linkpoint.core.scene.MeshFetcher
import app.linkpoint.core.scene.SculptFetcher
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.time.measureTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class AssetFetchPipelineTest {
    private class ControllableHttp(
        private val onGet: suspend (url: String) -> HttpResponse,
    ) : Http {
        override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse = onGet(url)
        override suspend fun post(
            url: String,
            body: ByteArray,
            contentType: String,
            headers: Map<String, String>,
            timeoutMs: Int,
        ): HttpResponse = throw UnsupportedOperationException()
    }

    private class TrackingDispatcher(threadName: String) : CoroutineDispatcher() {
        private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, threadName).apply { isDaemon = true } }
        private val delegate = executor.asCoroutineDispatcher()
        val dispatches = AtomicInteger(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatches.incrementAndGet()
            delegate.dispatch(context, block)
        }

        fun close() {
            delegate.close()
        }
    }

    private fun j2kFixture(): ByteArray =
        File(javaClass.getResource("/j2k/rev5.j2k")!!.toURI()).readBytes()

    private fun materialBytes(): ByteArray {
        val baseUuid = Uuid.fromString("11111111-2222-3333-4444-555555555555")
        val json = """{"asset":{"version":"2.0"},"materials":[{"pbrMetallicRoughness":{"metallicFactor":0.4}}],"textures":[{"source":0}],"images":[{"uri":"$baseUuid"}]}"""
        return "{'version':'1.1','type':'GLTF 2.0','data':'${json.replace("'", "\\'")}'}".toByteArray(Charsets.UTF_8)
    }

    private fun minimalAnimBytes(): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
        fun s32(v: Int) { for (s in 0..24 step 8) out.write((v ushr s) and 0xFF) }
        fun f32(v: Float) = s32(java.lang.Float.floatToIntBits(v))
        u16(1); u16(0)
        s32(0); f32(1f); out.write(0)
        f32(0f); f32(1f); s32(1)
        f32(0f); f32(0f); s32(0)
        s32(1)
        out.write("mPelvis".toByteArray()); out.write(0)
        s32(0); s32(0); s32(0)
        s32(0)
        return out.toByteArray()
    }

    private fun gestureBytes(): ByteArray =
        "2\n0\n0\n/hi\nhi!\n1\n2\nHello!\n0\n".encodeToByteArray()

    @Test fun slowHttpDownloadDoesNotBlockReadyPayloadFromDecoding() = runBlocking {
        val slowId = Uuid.random()
        val fastId = Uuid.random()
        val slowStarted = CompletableDeferred<Unit>()
        val releaseSlow = CompletableDeferred<Unit>()
        val meshBytes = Wire.riggedLimbMesh(listOf("mPelvis"))

        val http = ControllableHttp { url ->
            if (url.contains(slowId.toString())) {
                slowStarted.complete(Unit)
                releaseSlow.await()
            }
            HttpResponse(200, meshBytes)
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val fetcher = MeshFetcher(
                http = http,
                scope = scope,
                capability = { "https://sim.test/GetMesh2" },
                maxIoConcurrent = 2,
                maxDecodeConcurrent = 1,
            )

            val slowJob = fetcher.request(slowId)!!
            withTimeout(2_000) { slowStarted.await() }

            val fastJob = fetcher.request(fastId)!!
            val fastResult = withTimeout(2_000) { fastJob.await() }

            assertTrue("fast payload should finish decoding while slow HTTP is still blocked", fastResult.isSuccess)
            assertFalse("slow HTTP request should still be pending", slowJob.isCompleted)

            releaseSlow.complete(Unit)
            val slowResult = withTimeout(2_000) { slowJob.await() }
            assertTrue(slowResult.isSuccess)
        } finally {
            scope.cancel()
        }
    }

    @Test fun slowDecodeDoesNotBlockNewHttpDownloadFromStarting() = runBlocking {
        val pipeline = AssetFetchPipeline(
            maxIoConcurrent = 1,
            maxDecodeConcurrent = 1,
            decodeDispatcher = Dispatchers.Default,
        )

        val firstDecodeStarted = CompletableDeferred<Unit>()
        val releaseFirstDecode = CompletableDeferred<Unit>()
        val secondHttpStarted = CompletableDeferred<Unit>()
        val secondHttpFinished = CompletableDeferred<Unit>()

        val first = async {
            pipeline.execute(
                download = { byteArrayOf(1) },
                decode = {
                    firstDecodeStarted.complete(Unit)
                    releaseFirstDecode.await()
                    "first"
                },
            )
        }

        withTimeout(2_000) { firstDecodeStarted.await() }

        val second = async {
            pipeline.execute(
                download = {
                    secondHttpStarted.complete(Unit)
                    byteArrayOf(2).also { secondHttpFinished.complete(Unit) }
                },
                decode = { "second" },
            )
        }

        withTimeout(2_000) {
            secondHttpStarted.await()
            secondHttpFinished.await()
        }
        assertFalse("first decode should still be running when second HTTP download completes", first.isCompleted)

        releaseFirstDecode.complete(Unit)
        assertEquals("first", withTimeout(2_000) { first.await().getOrThrow() })
        assertEquals("second", withTimeout(2_000) { second.await().getOrThrow() })
    }

    @Test fun inFlightGateBoundsQueuedPayloadsWhenDecodeLags() = runBlocking {
        val pipeline = AssetFetchPipeline(
            maxIoConcurrent = 2,
            maxDecodeConcurrent = 1,
            decodeDispatcher = Dispatchers.Default,
            maxInFlight = 2,
        )

        val firstDecodeStarted = CompletableDeferred<Unit>()
        val releaseFirstDecode = CompletableDeferred<Unit>()
        val secondHttpDone = CompletableDeferred<Unit>()
        val thirdHttpStarted = CompletableDeferred<Unit>()

        val first = async {
            pipeline.execute(
                download = { byteArrayOf(1) },
                decode = {
                    firstDecodeStarted.complete(Unit)
                    releaseFirstDecode.await()
                    1
                },
            )
        }
        withTimeout(2_000) { firstDecodeStarted.await() }

        val second = async {
            pipeline.execute(
                download = { byteArrayOf(2).also { secondHttpDone.complete(Unit) } },
                decode = { 2 },
            )
        }
        withTimeout(2_000) { secondHttpDone.await() }

        val third = async {
            pipeline.execute(
                download = {
                    thirdHttpStarted.complete(Unit)
                    byteArrayOf(3)
                },
                decode = { 3 },
            )
        }

        // Give the dispatcher a chance to schedule third; inFlightGate (2 permits) must hold it back.
        delay(80)
        assertFalse("third download must wait while inFlightGate is saturated", thirdHttpStarted.isCompleted)

        releaseFirstDecode.complete(Unit)
        withTimeout(2_000) { thirdHttpStarted.await() }
        assertEquals(listOf(1, 2, 3), withTimeout(2_000) { listOf(first, second, third).awaitAll().map { it.getOrThrow() } })
    }

    @Test fun allSixFetchersRunDecodeOnDecodeDispatcherAndSkipDecodeOnHttpError() = runBlocking {
        val callerDispatcher = TrackingDispatcher("caller-scope-worker")
        val decodeDispatcher = TrackingDispatcher("custom-decode-worker")
        val callerScope = CoroutineScope(SupervisorJob() + callerDispatcher)
        try {
            // 1. MeshFetcher
            run {
                val okId = Uuid.random(); val errId = Uuid.random()
                val meshBytes = Wire.riggedLimbMesh(listOf("mPelvis"))
                val http = FakeHttp { url, _ ->
                    if (url.contains(okId.toString())) HttpResponse(200, meshBytes) else HttpResponse(404, ByteArray(0))
                }
                val fetcher = MeshFetcher(http, callerScope, { "https://sim.test/GetMesh2" }, decodeDispatcher = decodeDispatcher)
                decodeDispatcher.dispatches.set(0)
                assertTrue(fetcher.request(okId)!!.await().isSuccess)
                assertTrue("MeshFetcher should dispatch decode on decodeDispatcher", decodeDispatcher.dispatches.get() >= 1)

                decodeDispatcher.dispatches.set(0)
                val err = fetcher.request(errId)!!.await()
                assertTrue(err.isFailure)
                assertTrue(fetcher.failure(errId) is HttpException)
                assertEquals("MeshFetcher should not dispatch decode on HTTP error", 0, decodeDispatcher.dispatches.get())
            }

            // 2. MaterialFetcher
            run {
                val okId = Uuid.random(); val errId = Uuid.random()
                val bytes = materialBytes()
                val http = FakeHttp { url, _ ->
                    if (url.contains(okId.toString())) HttpResponse(200, bytes) else HttpResponse(404, ByteArray(0))
                }
                val fetcher = MaterialFetcher(http, callerScope, { "https://sim.test/asset" }, decodeDispatcher = decodeDispatcher)
                decodeDispatcher.dispatches.set(0)
                assertTrue(fetcher.request(okId)!!.await().isSuccess)
                assertTrue("MaterialFetcher should dispatch decode on decodeDispatcher", decodeDispatcher.dispatches.get() >= 1)

                decodeDispatcher.dispatches.set(0)
                val err = fetcher.request(errId)!!.await()
                assertTrue(err.isFailure)
                assertTrue(fetcher.failure(errId) is HttpException)
                assertEquals("MaterialFetcher should not dispatch decode on HTTP error", 0, decodeDispatcher.dispatches.get())
            }

            // 3. AnimationFetcher
            run {
                val okId = Uuid.random(); val errId = Uuid.random()
                val bytes = minimalAnimBytes()
                val http = FakeHttp { url, _ ->
                    if (url.contains(okId.toString())) HttpResponse(200, bytes) else HttpResponse(404, ByteArray(0))
                }
                val fetcher = AnimationFetcher(http, callerScope, { "https://sim.test/asset" }, decodeDispatcher = decodeDispatcher)
                decodeDispatcher.dispatches.set(0)
                assertTrue(fetcher.request(okId)!!.await().isSuccess)
                assertTrue("AnimationFetcher should dispatch decode on decodeDispatcher", decodeDispatcher.dispatches.get() >= 1)

                decodeDispatcher.dispatches.set(0)
                val err = fetcher.request(errId)!!.await()
                assertTrue(err.isFailure)
                assertTrue(fetcher.failure(errId) is HttpException)
                assertEquals("AnimationFetcher should not dispatch decode on HTTP error", 0, decodeDispatcher.dispatches.get())
            }

            // 4. GestureFetcher
            run {
                val okId = Uuid.random(); val errId = Uuid.random()
                val bytes = gestureBytes()
                val http = FakeHttp { url, _ ->
                    if (url.contains(okId.toString())) HttpResponse(200, bytes) else HttpResponse(404, ByteArray(0))
                }
                val fetcher = GestureFetcher(http, callerScope, { "https://sim.test/asset" }, decodeDispatcher = decodeDispatcher)
                decodeDispatcher.dispatches.set(0)
                assertTrue(fetcher.request(okId)!!.await().isSuccess)
                assertTrue("GestureFetcher should dispatch decode on decodeDispatcher", decodeDispatcher.dispatches.get() >= 1)

                decodeDispatcher.dispatches.set(0)
                val err = fetcher.request(errId)!!.await()
                assertTrue(err.isFailure)
                assertTrue(fetcher.failure(errId) is HttpException)
                assertEquals("GestureFetcher should not dispatch decode on HTTP error", 0, decodeDispatcher.dispatches.get())
            }

            // 5. TextureFetcher
            run {
                val okId = Uuid.random(); val errId = Uuid.random()
                val bytes = j2kFixture()
                val http = FakeHttp { url, _ ->
                    if (url.contains(okId.toString())) HttpResponse(200, bytes) else HttpResponse(404, ByteArray(0))
                }
                val fetcher = TextureFetcher(http, callerScope, { "https://sim.test/tex" }, decodeDispatcher = decodeDispatcher)
                decodeDispatcher.dispatches.set(0)
                assertTrue(fetcher.request(okId))
                withTimeout(5_000) { while (fetcher.peek(okId) == null) delay(10) }
                assertTrue("TextureFetcher should dispatch decode on decodeDispatcher", decodeDispatcher.dispatches.get() >= 1)

                decodeDispatcher.dispatches.set(0)
                assertTrue(fetcher.request(errId))
                withTimeout(5_000) { while (fetcher.failure(errId) == null) delay(10) }
                assertTrue(fetcher.failure(errId) is HttpException)
                assertEquals("TextureFetcher should not dispatch decode on HTTP error", 0, decodeDispatcher.dispatches.get())
            }

            // 6. SculptFetcher
            run {
                val okId = Uuid.random(); val errId = Uuid.random()
                val bytes = j2kFixture()
                val http = FakeHttp { url, _ ->
                    if (url.contains(okId.toString())) HttpResponse(200, bytes) else HttpResponse(404, ByteArray(0))
                }
                val fetcher = SculptFetcher(http, callerScope, { "https://sim.test/tex" }, decodeDispatcher = decodeDispatcher)
                decodeDispatcher.dispatches.set(0)
                assertTrue(fetcher.request(okId))
                withTimeout(5_000) { while (fetcher.peek(okId) == null) delay(10) }
                assertTrue("SculptFetcher should dispatch decode on decodeDispatcher", decodeDispatcher.dispatches.get() >= 1)

                decodeDispatcher.dispatches.set(0)
                assertTrue(fetcher.request(errId))
                withTimeout(5_000) { while (fetcher.failure(errId) == null) delay(10) }
                assertTrue(fetcher.failure(errId) is HttpException)
                assertEquals("SculptFetcher should not dispatch decode on HTTP error", 0, decodeDispatcher.dispatches.get())
            }
        } finally {
            callerScope.cancel()
            callerDispatcher.close()
            decodeDispatcher.close()
        }
    }

    @Test fun twoStagePipelineOutperformsCoupledBaselineAndOverlapsIoWithDecode() = runBlocking {
        val batchSize = 8
        val permits = 2
        val ioDelayMs = 60L
        val decodeDelayMs = 60L

        suspend fun runBatch(
            runner: suspend (download: suspend () -> ByteArray, decode: suspend (ByteArray) -> Int) -> Result<Int>,
        ): Pair<Long, Int> {
            val activeTotal = AtomicInteger(0)
            val maxActiveTotal = AtomicInteger(0)
            fun track(delta: Int) {
                val cur = activeTotal.addAndGet(delta)
                while (true) {
                    val prev = maxActiveTotal.get()
                    if (cur <= prev || maxActiveTotal.compareAndSet(prev, cur)) break
                }
            }

            val elapsed = measureTime {
                (0 until batchSize).map { i ->
                    async(Dispatchers.Default) {
                        runner(
                            {
                                track(+1)
                                try {
                                    delay(ioDelayMs)
                                    byteArrayOf(i.toByte())
                                } finally {
                                    track(-1)
                                }
                            },
                            { body ->
                                track(+1)
                                try {
                                    delay(decodeDelayMs)
                                    body[0].toInt()
                                } finally {
                                    track(-1)
                                }
                            },
                        ).getOrThrow()
                    }
                }.awaitAll()
            }
            return elapsed.inWholeMilliseconds to maxActiveTotal.get()
        }

        // Coupled baseline: single Semaphore(2) across both HTTP and decode.
        val coupledGate = Semaphore(permits)
        val (coupledMs, coupledMaxActive) = runBatch { download, decode ->
            coupledGate.withPermit {
                runCatching {
                    val body = download()
                    decode(body)
                }
            }
        }

        // Decoupled two-stage pipeline: Semaphore(2) for IO + Semaphore(2) for decode.
        val pipeline = AssetFetchPipeline(
            maxIoConcurrent = permits,
            maxDecodeConcurrent = permits,
            decodeDispatcher = Dispatchers.Default,
        )
        val (decoupledMs, decoupledMaxActive) = runBatch { download, decode ->
            pipeline.execute(download = download, decode = decode)
        }

        // Regression check: a single coupled semaphore can never exceed `permits` active stages,
        // while the two-stage pipeline overlaps IO and decode (> permits simultaneously active).
        assertTrue(
            "coupled baseline cannot overlap beyond $permits active stages, got $coupledMaxActive",
            coupledMaxActive <= permits,
        )
        assertTrue(
            "two-stage pipeline should overlap IO and decode (> $permits active stages), got $decoupledMaxActive",
            decoupledMaxActive > permits,
        )
        assertTrue(
            "two-stage pipeline (${decoupledMs}ms) should finish faster than coupled baseline (${coupledMs}ms)",
            decoupledMs < coupledMs,
        )
    }
}

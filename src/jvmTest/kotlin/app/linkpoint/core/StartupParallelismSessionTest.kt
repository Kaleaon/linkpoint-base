package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.im.ChatHistoryProtocol
import app.linkpoint.core.im.directConversationId
import app.linkpoint.core.input.GameControlGate
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.net.Caps
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.voice.VoiceAvailability
import app.linkpoint.core.voice.VoiceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Regression and concurrency tests for shared SimulatorFeatures resolution
 * and bounded-parallel startup HTTP loops in [ViewerSession].
 */
private class ScriptedSocket : UdpSocket {
    override val localPort = 54321
    override val remoteHost = "127.0.0.1"
    override val remotePort = 9000
    val sent = CopyOnWriteArrayList<ByteArray>()
    private val queue = ConcurrentLinkedQueue<ByteArray>()

    @Volatile private var closed = false

    fun enqueue(bytes: ByteArray) = queue.add(bytes)

    override fun connect(
        host: String,
        port: Int,
    ) = Unit

    override fun send(bytes: ByteArray): Boolean {
        if (closed) return false
        sent.add(bytes.copyOf())
        return true
    }

    override fun receive(buffer: ByteArray): ReceivedDatagram? {
        val next = if (closed) null else queue.poll()
        return if (next == null) {
            if (!closed) Thread.sleep(2)
            null
        } else {
            val len = minOf(next.size, buffer.size)
            next.copyInto(buffer, endIndex = len)
            ReceivedDatagram(len, remoteHost, remotePort)
        }
    }

    override fun close() {
        closed = true
    }
}

private class SuspendingCountingHttp(
    private val handler: suspend (method: String, url: String, body: String) -> HttpResponse,
) : Http {
    val getUrls = CopyOnWriteArrayList<String>()
    val postUrls = CopyOnWriteArrayList<String>()

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse {
        getUrls += url
        return handler("GET", url, "")
    }

    override suspend fun post(
        url: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse {
        postUrls += url
        return handler("POST", url, body.decodeToString())
    }
}

private fun await(
    what: String,
    timeoutMs: Long = 10_000,
    cond: () -> Boolean,
) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (!cond()) {
        assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
        Thread.sleep(10)
    }
}

private fun packet(
    seq: Int,
    id: Int,
    body: ByteArray,
) = PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

private fun sentPackets(
    socket: ScriptedSocket,
    id: Int,
) = socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

private fun newSession(
    scope: CoroutineScope,
    socket: ScriptedSocket,
    http: Http,
    clock: () -> Long = { System.currentTimeMillis() },
): ViewerSession {
    val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
    return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit }, clock = clock)
}

private fun displayNamesXml(ids: List<Uuid>): ByteArray {
    val agents =
        ids.joinToString("") { id ->
            """
            <map>
            <key>username</key><string>user.${id.leastSignificantBits}</string>
            <key>display_name</key><string>Display ${id.leastSignificantBits}</string>
            <key>legacy_first_name</key><string>First${id.leastSignificantBits}</string>
            <key>legacy_last_name</key><string>Last</string>
            <key>id</key><uuid>$id</uuid>
            <key>is_display_name_default</key><boolean>false</boolean>
            </map>
            """.trimIndent()
        }
    return "<llsd><map><key>agents</key><array>$agents</array></map></llsd>".encodeToByteArray()
}

private fun idsFromUrl(url: String): List<Uuid> =
    url
        .substringAfter("?", "")
        .split("&")
        .filter { it.startsWith("ids=") }
        .map { Uuid.parse(it.removePrefix("ids="))!! }

private fun updateMax(
    maxRef: AtomicInteger,
    current: Int,
) {
    while (true) {
        val prev = maxRef.get()
        if (current <= prev) return
        if (maxRef.compareAndSet(prev, current)) return
    }
}

class StartupParallelismSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)

    private suspend fun connect(
        session: ViewerSession,
        socket: ScriptedSocket,
        seed: String,
        muteLoaded: Boolean = false,
    ) {
        var seq = 0
        socket.enqueue(
            packet(
                ++seq,
                Msg.AgentMovementComplete,
                WireWriter()
                    .uuid(agent)
                    .uuid(sessionId)
                    .vec3(128f, 128f, 30f)
                    .vec3(0f, 1f, 0f)
                    .u64(0L)
                    .toByteArray(),
            ),
        )
        if (muteLoaded) {
            socket.enqueue(
                packet(++seq, Msg.UseCachedMuteList, WireWriter().uuid(agent).toByteArray()),
            )
        }
        session.connect(
            LoginResult(
                agentId = agent.toString(),
                sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(),
                circuitCode = 4242,
                simIp = "127.0.0.1",
                simPort = 9000,
                seedCapability = seed,
                firstName = "Linkpoint",
                lastName = "Tester",
                regionX = 0,
                regionY = 0,
                message = "",
                buddies = emptyList(),
                inventoryRootId = null,
                mfaHash = null,
                raw = emptyMap(),
            ),
        )
    }

    // -------------------------------------------------------------------------
    // 1. Shared SimulatorFeatures on region entry
    // -------------------------------------------------------------------------

    @Test fun regionEntryPostsSeedOnceAndGetsSimulatorFeaturesOnce() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http =
                SuspendingCountingHttp { method, url, _ ->
                    when {
                        method == "POST" && url == "http://seed" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        mapOf(
                                            "EventQueueGet" to "http://eq",
                                            "SimulatorFeatures" to "http://features",
                                        ),
                                    ).encodeToByteArray(),
                            )
                        method == "GET" && url == "http://features" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        mapOf(
                                            "VoiceServerType" to "webrtc",
                                            "GameControlEnabled" to true,
                                        ),
                                    ).encodeToByteArray(),
                            )
                        url == "http://eq" -> {
                            delay(50)
                            HttpResponse(499, ByteArray(0))
                        }
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val session = newSession(scope, socket, http)
            connect(session, socket, seed = "http://seed")

            await("voice and game control gates settled") {
                session.voice.availability.value == VoiceAvailability.WebRtc &&
                    session.gameControlEnabled.value
            }
            delay(100)

            assertEquals(1, http.postUrls.count { it == "http://seed" })
            assertEquals(1, http.getUrls.count { it == "http://features" })
            assertEquals(VoiceAvailability.WebRtc, session.voice.availability.value)
            assertTrue(session.gameControlEnabled.value)

            scope.cancel()
        }

    @Test fun regionEntryUsesInlineSimulatorFeaturesWithoutExtraGet() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http =
                SuspendingCountingHttp { method, url, _ ->
                    when {
                        method == "POST" && url == "http://seed" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        mapOf(
                                            "EventQueueGet" to "http://eq",
                                            "SimulatorFeatures" to
                                                mapOf(
                                                    "VoiceServerType" to "webrtc",
                                                    "GameControlEnabled" to true,
                                                ),
                                        ),
                                    ).encodeToByteArray(),
                            )
                        url == "http://eq" -> {
                            delay(50)
                            HttpResponse(499, ByteArray(0))
                        }
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val session = newSession(scope, socket, http)
            connect(session, socket, seed = "http://seed")

            await("inline simulator features settled") {
                session.voice.availability.value == VoiceAvailability.WebRtc &&
                    session.gameControlEnabled.value
            }
            delay(100)

            assertEquals(1, http.postUrls.count { it == "http://seed" })
            assertTrue(http.getUrls.isEmpty())

            scope.cancel()
        }

    @Test fun regionEntryWithoutSimulatorFeaturesKeepsGatesClosedWithoutExtraSeedPosts() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val http =
                SuspendingCountingHttp { method, url, _ ->
                    when {
                        method == "POST" && url == "http://seed" ->
                            HttpResponse(
                                200,
                                Llsd.toXml(mapOf("EventQueueGet" to "http://eq")).encodeToByteArray(),
                            )
                        url == "http://eq" -> {
                            delay(50)
                            HttpResponse(499, ByteArray(0))
                        }
                        else -> HttpResponse(500, ByteArray(0))
                    }
                }
            val session = newSession(scope, socket, http)
            connect(session, socket, seed = "http://seed")

            await("caps arrived") { session.capabilities.value["EventQueueGet"] == "http://eq" }
            delay(150)

            assertEquals(1, http.postUrls.count { it == "http://seed" })
            assertTrue(http.getUrls.isEmpty())
            assertEquals(VoiceAvailability.Unknown, session.voice.availability.value)
            assertFalse(session.gameControlEnabled.value)

            scope.cancel()
        }

    @Test fun capsHelpersAndGateUnitContracts() =
        runBlocking {
            assertTrue(GameControlGate.isEnabled(mapOf("GameControlEnabled" to true)))
            assertFalse(GameControlGate.isEnabled(mapOf("GameControlEnabled" to false)))
            assertFalse(GameControlGate.isEnabled(emptyMap()))
            assertFalse(GameControlGate.isEnabled(null))

            val http = SuspendingCountingHttp { _, _, _ -> HttpResponse(500, ByteArray(0)) }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val controller = VoiceController(http, scope) { emptyMap() }
            controller.onRegionEntered("http://seed", prefetchedFeatures = null, featuresKnown = true)
            assertEquals(VoiceAvailability.Unknown, controller.availability.value)
            assertTrue(http.postUrls.isEmpty())
            assertTrue(http.getUrls.isEmpty())

            controller.onRegionEntered(
                "http://seed",
                prefetchedFeatures = mapOf("VoiceServerType" to "webrtc"),
            )
            assertEquals(VoiceAvailability.WebRtc, controller.availability.value)
            assertTrue(http.postUrls.isEmpty())

            val seedResult =
                Caps.SeedResult(
                    caps = mapOf("EventQueueGet" to "http://eq"),
                    simulatorFeatures = mapOf("GameControlEnabled" to true),
                )
            assertEquals(true, Caps.fetchSimulatorFeatures(http, seedResult)?.get("GameControlEnabled"))
            assertTrue(http.getUrls.isEmpty())
            scope.cancel()
        }

    // -------------------------------------------------------------------------
    // 2. Bounded parallel fetchDisplayNames benchmark & partial failure
    // -------------------------------------------------------------------------

    private fun boundedNamesHttp(
        inFlight: AtomicInteger,
        maxInFlight: AtomicInteger,
        delayMs: Long,
    ): SuspendingCountingHttp =
        SuspendingCountingHttp { method, url, _ ->
            when {
                method == "POST" && url == "http://seed" ->
                    HttpResponse(
                        200,
                        Llsd
                            .toXml(mapOf("EventQueueGet" to "http://eq", "GetDisplayNames" to "http://names"))
                            .encodeToByteArray(),
                    )
                url == "http://eq" -> {
                    delay(50)
                    HttpResponse(499, ByteArray(0))
                }
                url.startsWith("http://names") -> {
                    val cur = inFlight.incrementAndGet()
                    updateMax(maxInFlight, cur)
                    try {
                        delay(delayMs)
                        HttpResponse(200, displayNamesXml(idsFromUrl(url)))
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
                else -> HttpResponse(404, ByteArray(0))
            }
        }

    @Test fun fetchDisplayNamesRunsConcurrentlyBoundedAtFour() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val delayMs = 150L
            val http = boundedNamesHttp(inFlight, maxInFlight, delayMs)
            val session = newSession(scope, socket, http)
            connect(session, socket, seed = "http://seed")
            await("GetDisplayNames cap arrived") { session.capabilities.value["GetDisplayNames"] == "http://names" }

            // 4 chunks (360 UUIDs) -> should finish in ~1 round-trip budget (150ms) instead of 4 * 150ms = 600ms.
            val fourChunks = (1L..360L).map { Uuid(1000L, it) }
            val start4 = System.currentTimeMillis()
            val resolved4 = session.resolveNames(fourChunks)
            val elapsed4 = System.currentTimeMillis() - start4
            assertEquals(360, resolved4.size)
            assertEquals(4, maxInFlight.get())
            assertTrue(
                "4 chunks took ${elapsed4}ms; expected concurrent (~${delayMs}ms) " +
                    "vs sequential (${4 * delayMs}ms)",
                elapsed4 < 450L,
            )
            assertTrue(sentPackets(socket, Msg.UUIDNameRequest).isEmpty())

            // 6 additional chunks (540 UUIDs): must never exceed 4 in-flight
            // and must finish faster than sequential (900ms).
            maxInFlight.set(0)
            val sixChunks = (1L..540L).map { Uuid(2000L, it) }
            val start6 = System.currentTimeMillis()
            val resolved6 = session.resolveNames(sixChunks)
            val elapsed6 = System.currentTimeMillis() - start6
            assertEquals(540, resolved6.size)
            assertEquals(4, maxInFlight.get())
            assertTrue(
                "6 chunks took ${elapsed6}ms; expected <= 4 concurrent (~${2 * delayMs}ms) " +
                    "vs sequential (${6 * delayMs}ms)",
                elapsed6 < 650L,
            )
            assertTrue(sentPackets(socket, Msg.UUIDNameRequest).isEmpty())

            scope.cancel()
        }

    @Test fun fetchDisplayNamesPartialFailureAppliesValidChunksAndFallsBackToUdp() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val ids = (1L..360L).map { Uuid(3000L, it) }
            val badChunkMarker = ids[95].toString() // in chunk 2
            val http =
                SuspendingCountingHttp { method, url, _ ->
                    when {
                        method == "POST" && url == "http://seed" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        mapOf(
                                            "EventQueueGet" to "http://eq",
                                            "GetDisplayNames" to "http://names",
                                        ),
                                    ).encodeToByteArray(),
                            )
                        url == "http://eq" -> {
                            delay(50)
                            HttpResponse(499, ByteArray(0))
                        }
                        url.startsWith("http://names") -> {
                            if (url.contains(badChunkMarker)) {
                                HttpResponse(500, ByteArray(0))
                            } else {
                                HttpResponse(200, displayNamesXml(idsFromUrl(url)))
                            }
                        }
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val session = newSession(scope, socket, http)
            connect(session, socket, seed = "http://seed")
            await("GetDisplayNames cap arrived") { session.capabilities.value["GetDisplayNames"] == "http://names" }

            val resolved = session.resolveNames(ids)
            // Valid chunks (3 * 90 = 270) still populated nameStore.
            assertEquals(270, resolved.size)
            assertEquals("First1 Last", session.nameOf(ids[0]))
            assertEquals("First181 Last", session.nameOf(ids[180]))
            assertEquals(null, session.nameOf(ids[95]))
            // Failure caused fetchDisplayNames to return false, triggering UDP fallback.
            assertTrue(
                "Expected UDP fallback UUIDNameRequest packets",
                sentPackets(socket, Msg.UUIDNameRequest).isNotEmpty(),
            )

            // Also test invalid XML in a chunk.
            socket.sent.clear()
            val ids2 = (1L..180L).map { Uuid(4000L, it) }
            val badXmlMarker = ids2[95].toString()
            val httpXml =
                SuspendingCountingHttp { method, url, _ ->
                    when {
                        method == "POST" && url == "http://seed" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        mapOf(
                                            "EventQueueGet" to "http://eq",
                                            "GetDisplayNames" to "http://names",
                                        ),
                                    ).encodeToByteArray(),
                            )
                        url == "http://eq" -> {
                            delay(50)
                            HttpResponse(499, ByteArray(0))
                        }
                        url.startsWith("http://names") -> {
                            if (url.contains(badXmlMarker)) {
                                HttpResponse(200, "<llsd><broken".encodeToByteArray())
                            } else {
                                HttpResponse(200, displayNamesXml(idsFromUrl(url)))
                            }
                        }
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }
            val socket2 = ScriptedSocket()
            val session2 = newSession(scope, socket2, httpXml)
            connect(session2, socket2, seed = "http://seed")
            await("GetDisplayNames cap arrived (2)") {
                session2.capabilities.value["GetDisplayNames"] == "http://names"
            }

            val resolved2 = session2.resolveNames(ids2)
            assertEquals(90, resolved2.size)
            assertEquals("First1 Last", session2.nameOf(ids2[0]))
            assertTrue(
                "Expected UDP fallback after invalid XML",
                sentPackets(socket2, Msg.UUIDNameRequest).isNotEmpty(),
            )

            scope.cancel()
        }

    // -------------------------------------------------------------------------
    // 3. Bounded parallel syncChatHistoryAtLogin, sequential paging & cancellation
    // -------------------------------------------------------------------------

    @Test fun syncChatHistoryAtLoginRunsBoundedConcurrentResidentsWithSequentialPaging() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val residents = (1L..6L).map { Uuid(5000L, it) }
            val convToResident = residents.associateBy { directConversationId(agent, it) }
            val newestIds = residents.mapIndexed { idx, _ -> "b3062000-ebbf-11f1-8000-00000000000${idx + 1}" }
            val olderIds = residents.mapIndexed { idx, _ -> "b1d4f300-ebbf-11f1-8000-00000000000${idx + 1}" }
            val nowSec = System.currentTimeMillis() / 1000 - 20
            val isoNewest =
                java.time.Instant
                    .ofEpochSecond(nowSec)
                    .toString()
            val isoOlder =
                java.time.Instant
                    .ofEpochSecond(nowSec - 5)
                    .toString()

            val globalInFlight = AtomicInteger(0)
            val maxGlobalInFlight = AtomicInteger(0)
            val perResidentInFlight = ConcurrentHashMap<Uuid, AtomicInteger>()
            val maxPerResidentInFlight = ConcurrentHashMap<Uuid, AtomicInteger>()
            val perResidentCursors = ConcurrentHashMap<Uuid, CopyOnWriteArrayList<String>>()
            val fakeClock = AtomicLong(1_000_000L)

            val http =
                SuspendingCountingHttp { method, url, body ->
                    when {
                        method == "POST" && url == "http://seed" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        mapOf(
                                            "EventQueueGet" to "http://eq",
                                            ChatHistoryProtocol.LIST_CAP to "http://conversations",
                                            ChatHistoryProtocol.HISTORY_CAP to "http://history",
                                        ),
                                    ).encodeToByteArray(),
                            )
                        url == "http://eq" -> {
                            delay(50)
                            HttpResponse(499, ByteArray(0))
                        }
                        url == "http://conversations" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        residents.mapIndexed { idx, res ->
                                            mapOf(
                                                "conversation_type" to "direct",
                                                "conversation_id" to directConversationId(agent, res),
                                                "other_participant_id" to res.toString(),
                                                "last_msg_id" to newestIds[idx],
                                            )
                                        },
                                    ).encodeToByteArray(),
                            )
                        url == "http://history" -> {
                            val req = Llsd.parseXml(body.encodeToByteArray()).asLlsdMap()!!
                            val convId = req["conversation_id"] as String
                            val before = req["before_msg_id"] as? String
                            val res = convToResident[convId]!!
                            val idx = residents.indexOf(res)

                            val gCur = globalInFlight.incrementAndGet()
                            updateMax(maxGlobalInFlight, gCur)
                            val rInFlight = perResidentInFlight.computeIfAbsent(res) { AtomicInteger(0) }
                            val rMax = maxPerResidentInFlight.computeIfAbsent(res) { AtomicInteger(0) }
                            val rCur = rInFlight.incrementAndGet()
                            updateMax(rMax, rCur)
                            perResidentCursors.computeIfAbsent(res) { CopyOnWriteArrayList() }.add(before ?: "HEAD")

                            try {
                                delay(80)
                                val rows =
                                    when (before) {
                                        null ->
                                            listOf(
                                                mapOf(
                                                    "conversation_id" to convId,
                                                    "msg_id" to newestIds[idx],
                                                    "from_id" to res.toString(),
                                                    "from_name" to "Res $idx",
                                                    "message" to "newest $idx",
                                                    "dialog" to 0,
                                                    "created_at" to isoNewest,
                                                ),
                                            )
                                        newestIds[idx] ->
                                            listOf(
                                                mapOf(
                                                    "conversation_id" to convId,
                                                    "msg_id" to olderIds[idx],
                                                    "from_id" to res.toString(),
                                                    "from_name" to "Res $idx",
                                                    "message" to "older $idx",
                                                    "dialog" to 0,
                                                    "created_at" to isoOlder,
                                                ),
                                            )
                                        else -> emptyList()
                                    }
                                val respMap =
                                    if (before == null) {
                                        mapOf("conversation_id" to convId, "limit" to 100, "messages" to rows)
                                    } else {
                                        mapOf(
                                            "conversation_id" to convId,
                                            "limit" to 100,
                                            "before_msg_id" to before,
                                            "messages" to rows,
                                        )
                                    }
                                HttpResponse(200, Llsd.toXml(respMap).encodeToByteArray())
                            } finally {
                                rInFlight.decrementAndGet()
                                globalInFlight.decrementAndGet()
                            }
                        }
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }

            // Advancing clock skips 2.1s pacing sleep so concurrency is directly exercised.
            val session = newSession(scope, socket, http, clock = { fakeClock.addAndGet(5_000L) })
            connect(session, socket, seed = "http://seed", muteLoaded = true)

            await("all 6 residents synced") {
                residents.all {
                    !session.chatHistoryStore.needsSync(it) && session.chatHistoryStore.rowsFor(it).size == 2
                }
            }

            assertEquals(4, maxGlobalInFlight.get())
            for ((idx, res) in residents.withIndex()) {
                assertEquals(
                    "per-resident paging must stay strictly sequential",
                    1,
                    maxPerResidentInFlight[res]!!.get(),
                )
                assertEquals(listOf("HEAD", newestIds[idx], olderIds[idx]), perResidentCursors[res])
            }

            scope.cancel()
        }

    @Test fun syncChatHistoryAtLoginCancelsCleanlyOnDisconnect() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val residents = (1L..6L).map { Uuid(6000L, it) }
            val newestIds = residents.mapIndexed { idx, _ -> "b3062000-ebbf-11f1-8000-00000000001${idx + 1}" }
            val inFlight = AtomicInteger(0)
            val fakeClock = AtomicLong(1_000_000L)

            val http =
                SuspendingCountingHttp { method, url, _ ->
                    when {
                        method == "POST" && url == "http://seed" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        mapOf(
                                            "EventQueueGet" to "http://eq",
                                            ChatHistoryProtocol.LIST_CAP to "http://conversations",
                                            ChatHistoryProtocol.HISTORY_CAP to "http://history",
                                        ),
                                    ).encodeToByteArray(),
                            )
                        url == "http://eq" -> {
                            delay(50)
                            HttpResponse(499, ByteArray(0))
                        }
                        url == "http://conversations" ->
                            HttpResponse(
                                200,
                                Llsd
                                    .toXml(
                                        residents.mapIndexed { idx, res ->
                                            mapOf(
                                                "conversation_type" to "direct",
                                                "conversation_id" to directConversationId(agent, res),
                                                "other_participant_id" to res.toString(),
                                                "last_msg_id" to newestIds[idx],
                                            )
                                        },
                                    ).encodeToByteArray(),
                            )
                        url == "http://history" -> {
                            inFlight.incrementAndGet()
                            try {
                                delay(10_000)
                                HttpResponse(200, Llsd.toXml(emptyMap<String, Any?>()).encodeToByteArray())
                            } finally {
                                inFlight.decrementAndGet()
                            }
                        }
                        else -> HttpResponse(404, ByteArray(0))
                    }
                }

            val session = newSession(scope, socket, http, clock = { fakeClock.addAndGet(5_000L) })
            connect(session, socket, seed = "http://seed", muteLoaded = true)

            await("4 residents in flight") { inFlight.get() == 4 }
            // Enqueue LogoutReply so logout() tears down immediately without waiting 5s.
            socket.enqueue(
                packet(
                    10,
                    Msg.LogoutReply,
                    WireWriter()
                        .uuid(agent)
                        .uuid(sessionId)
                        .u8(0)
                        .toByteArray(),
                ),
            )
            session.logout()

            await("all in-flight history requests cancelled quickly", timeoutMs = 2_000) { inFlight.get() == 0 }
            await("chat history store cleared on disconnect", timeoutMs = 2_000) {
                session.chatHistoryStore.histories.value
                    .isEmpty() &&
                    residents.all { session.chatHistoryStore.historyFor(it) == null }
            }

            scope.cancel()
        }
}

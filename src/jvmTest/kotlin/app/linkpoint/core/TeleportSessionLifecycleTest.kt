package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.InventoryItem
import app.linkpoint.core.model.MediaPlayback
import app.linkpoint.core.model.MediaState
import app.linkpoint.core.model.NearbyAvatar
import app.linkpoint.core.model.ParcelInfo
import app.linkpoint.core.model.ParcelMedia
import app.linkpoint.core.model.TeleportPhase
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Outgoing
import app.linkpoint.core.net.Packet
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.CameraPreset
import app.linkpoint.core.scene.CameraState
import app.linkpoint.core.scene.DirectorKeyframe
import app.linkpoint.core.scene.DirectorPlaybackState
import app.linkpoint.core.scene.DirectorTrack
import app.linkpoint.core.scene.Vec3
import app.linkpoint.core.terrain.TerrainPatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class TeleportSessionLifecycleTest {
    private class FakeCircuitSocket(
        private val onClientPacket: (FakeCircuitSocket, Packet) -> Unit = { _, _ -> },
    ) : UdpSocket {
        override var localPort: Int = 40_000
            private set
        override var remoteHost: String = ""
            private set
        override var remotePort: Int = -1
            private set

        @Volatile var closed: Boolean = false
            private set

        @Volatile var autoAck: Boolean = true

        val sentPackets = CopyOnWriteArrayList<Packet>()
        private val inbox = LinkedBlockingQueue<ByteArray>()
        private val serverSeq = AtomicInteger(0)

        override fun connect(
            host: String,
            port: Int,
        ) {
            remoteHost = host
            remotePort = port
            localPort = port + 10_000
        }

        override fun send(bytes: ByteArray): Boolean {
            if (closed) return false
            val decoded = PacketCodec.decode(bytes, bytes.size)
            sentPackets += decoded
            if (decoded.reliable && autoAck) {
                enqueueServer(Messages.packetAck(listOf(decoded.sequence)))
            }
            onClientPacket(this, decoded)
            return true
        }

        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            val next = if (closed) null else inbox.poll(25, TimeUnit.MILLISECONDS)
            return next?.let {
                val len = minOf(it.size, buffer.size)
                it.copyInto(buffer, 0, 0, len)
                ReceivedDatagram(len, remoteHost, remotePort)
            }
        }

        override fun close() {
            closed = true
        }

        fun enqueueServer(
            msg: Outgoing,
            zero: Boolean = false,
        ) {
            val seq = serverSeq.incrementAndGet()
            val flags = if (msg.reliable) PacketFlags.RELIABLE else 0
            val encoded =
                if (zero) {
                    PacketCodec.encodeZeroCoded(seq, flags, msg.id, msg.body)
                } else {
                    PacketCodec.encode(seq, flags, msg.id, msg.body)
                }
            inbox.offer(encoded)
        }
    }

    private suspend fun <T> waitFor(
        timeoutMs: Long = 3_000L,
        predicate: () -> T?,
    ): T {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            predicate()?.let { return it }
            delay(15)
        }
        error("Condition not satisfied within ${timeoutMs}ms")
    }

    private fun handshakePacket(regionName: String): Outgoing {
        val w =
            WireWriter()
                .u32(0)
                .u8(13)
                .str1(regionName)
                .uuid(Uuid.random())
                .bool(false)
                .f32(20f)
                .f32(1f)
                .uuid(Uuid.random())
        repeat(4) { w.uuid(Uuid.ZERO) }
        repeat(4) { w.uuid(Uuid(9, it.toLong())) }
        repeat(4) { w.f32(10f + it) }
        repeat(4) { w.f32(40f) }
        return Outgoing(Msg.RegionHandshake, w.toByteArray(), true)
    }

    private fun movementCompletePacket(
        agentId: Uuid,
        gridX: Int = 1000,
        gridY: Int = 1001,
    ): Outgoing =
        Outgoing(
            Msg.AgentMovementComplete,
            WireWriter()
                .uuid(agentId)
                .uuid(Uuid.random())
                .vec3(10f, 20f, 30f)
                .vec3(1f, 0f, 0f)
                .u64(((gridX * 256L) shl 32) or (gridY * 256L))
                .u32(0)
                .u16(0)
                .toByteArray(),
            true,
        )

    private fun mapBlockReplyPacket(
        agentId: Uuid,
        regions: List<Triple<String, Int, Int>>,
    ): Outgoing {
        val w = WireWriter().uuid(agentId).u32(0).u8(regions.size)
        regions.forEach { (name, gx, gy) ->
            w
                .u16(gx)
                .u16(gy)
                .str1(name)
                .u8(13)
                .u32(0)
                .u8(20)
                .u8(0)
                .uuid(Uuid.ZERO)
        }
        return Outgoing(Msg.MapBlockReply, w.toByteArray(), true)
    }

    private fun chatPacket(
        from: String,
        text: String,
    ): Outgoing =
        Outgoing(
            Msg.ChatFromSimulator,
            WireWriter()
                .str1(from)
                .uuid(Uuid.random())
                .uuid(Uuid.random())
                .u8(1)
                .u8(1)
                .u8(1)
                .vec3(0f, 0f, 0f)
                .str2(text)
                .toByteArray(),
            true,
        )

    private fun loginResult(
        agentId: Uuid,
        sessionId: Uuid,
        simPort: Int = 9000,
    ) = LoginResult(
        agentId = agentId.toString(),
        sessionId = sessionId.toString(),
        secureSessionId = "",
        circuitCode = 99,
        simIp = "127.0.0.1",
        simPort = simPort,
        seedCapability = "",
        firstName = "Test",
        lastName = "Resident",
        regionX = 256_000,
        regionY = 256_256,
        message = "",
        buddies = emptyList(),
        inventoryRootId = null,
        mfaHash = null,
        raw = emptyMap(),
    )

    private fun buildCircuit(
        scope: CoroutineScope,
        endpoint: Endpoint,
        socket: FakeCircuitSocket,
        resendIntervalMs: Long = 1_000L,
        maxResends: Int = 5,
    ): Circuit {
        socket.connect(endpoint.host, endpoint.port)
        return Circuit(
            scope = scope,
            remote = endpoint,
            socket = socket,
            resendIntervalMs = resendIntervalMs,
            maxResends = maxResends,
            ackIntervalMs = 20L,
        )
    }

    private fun seedLandmarkInventory(
        session: ViewerSession,
        landmarkId: Uuid,
        name: String,
    ) {
        val folderId = Uuid.random()
        session.ctx._inventory.value =
            session.ctx._inventory.value.copy(
                items =
                    mapOf(
                        folderId to
                            listOf(
                                InventoryItem(
                                    id = Uuid.random(),
                                    parentId = folderId,
                                    name = name,
                                    assetType = 3,
                                    invType = 3,
                                    assetId = landmarkId,
                                    description = "",
                                ),
                            ),
                    ),
            )
    }

    private suspend fun startTestDirectorPlayback(session: ViewerSession) {
        val kf1 =
            DirectorKeyframe(
                timeSeconds = 0.0,
                position = Vec3(0f, 0f, 20f),
                rotation = CameraState.lookAt(Vec3(0f, 0f, 20f), Vec3(1f, 0f, 20f)),
                fovRadians = CameraPreset.DEFAULT_FOV_RADIANS,
                durationSeconds = 3.0,
            )
        val kf2 =
            DirectorKeyframe(
                timeSeconds = 3.0,
                position = Vec3(10f, 0f, 20f),
                rotation = CameraState.lookAt(Vec3(10f, 0f, 20f), Vec3(11f, 0f, 20f)),
                fovRadians = CameraPreset.DEFAULT_FOV_RADIANS,
                durationSeconds = 0.0,
            )
        assertTrue(session.setDirectorTrack(DirectorTrack(name = "Test", keyframes = listOf(kf1, kf2))))
        assertTrue(session.playDirectorTrack(startDelayMs = 0L))
        waitFor { session.directorState.value.takeIf { it == DirectorPlaybackState.PLAYING } }
    }

    private suspend fun populateOriginWorldState(
        session: ViewerSession,
        originSocket: FakeCircuitSocket,
        agentId: Uuid,
    ): ParcelMedia {
        originSocket.enqueueServer(
            Outgoing(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(101, position = Vec3(1f, 2f, 3f))), false),
        )
        waitFor { session.scene.get(101L) }
        session.heightmap.put(TerrainPatch(0, 0, FloatArray(256) { 22f }))
        session.ctx._nearby.value = listOf(NearbyAvatar(Uuid.random(), "Alice", 10, 20, 30, 5.0))
        val media = ParcelMedia("https://example.com/stream", null, true, "audio/mpeg", "Music", 0, 0, false)
        session.ctx._parcel.value = ParcelInfo(1, "Home Parcel", "Desc", 512, agentId, 100, 10, "", "", media)
        session.ctx._parcelMedia.value = media
        session.ctx._mediaPlayback.value = MediaPlayback(state = MediaState.PLAYING)
        return media
    }

    private fun originHandshakeSocket(
        agentId: Uuid,
        regionName: String,
    ): FakeCircuitSocket =
        FakeCircuitSocket { sock, pkt ->
            if (pkt.messageId == Msg.CompleteAgentMovement) {
                sock.enqueueServer(handshakePacket(regionName))
                sock.enqueueServer(movementCompletePacket(agentId))
            }
        }

    private fun stagedDestSocket(
        regionName: String,
        objectLocalId: Long,
        objectPosition: Vec3,
    ): FakeCircuitSocket =
        FakeCircuitSocket { sock, pkt ->
            if (pkt.messageId == Msg.CompleteAgentMovement) {
                sock.enqueueServer(handshakePacket(regionName))
                sock.enqueueServer(
                    Outgoing(
                        Msg.ObjectUpdate,
                        ObjectPackets.full(ObjectSpec(objectLocalId, position = objectPosition)),
                        false,
                    ),
                )
            }
        }

    @Test
    fun manualTeleportLifecycleTransitionsThroughAllPhases() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = ViewerSession(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope)

            assertNull(session.teleportSession.value)

            // 1. Initiating
            session.startTeleportSession("Ahern")
            var current = session.teleportSession.value
            assertNotNull(current)
            assertEquals("Ahern", current?.destination)
            assertEquals(TeleportPhase.INITIATING, current?.phase)
            assertEquals(15, current?.stepPercent)
            assertTrue(current?.statusText?.contains("Ahern") == true)

            // 2. Contacting (TeleportStart)
            session.updateTeleportProgress(TeleportPhase.CONTACTING, 40, "Contacting destination region...")
            current = session.teleportSession.value
            assertEquals(TeleportPhase.CONTACTING, current?.phase)
            assertEquals(40, current?.stepPercent)

            // 3. Preparing (TeleportProgress)
            session.updateTeleportProgress(TeleportPhase.PREPARING, 65, "Preparing avatar transfer...")
            current = session.teleportSession.value
            assertEquals(TeleportPhase.PREPARING, current?.phase)
            assertEquals(65, current?.stepPercent)

            // 4. Arriving (TeleportFinish)
            session.updateTeleportProgress(TeleportPhase.ARRIVING, 90, "Arriving at destination...")
            current = session.teleportSession.value
            assertEquals(TeleportPhase.ARRIVING, current?.phase)
            assertEquals(90, current?.stepPercent)

            // 5. Completed
            session.completeTeleportSession("Ahern")
            current = session.teleportSession.value
            assertEquals(TeleportPhase.COMPLETED, current?.phase)
            assertEquals(100, current?.stepPercent)
            assertEquals("Arrived at destination", current?.statusText)

            scope.cancel()
        }

    @Test
    fun teleportFailureTransitionsToFailedStateWithError() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = ViewerSession(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope)

            session.startTeleportSession("Full Region")
            session.failTeleportSession("Target region is full")

            val current = session.teleportSession.value
            assertNotNull(current)
            assertEquals(TeleportPhase.FAILED, current?.phase)
            assertEquals("Target region is full", current?.error)
            assertTrue(current?.statusText?.contains("Target region is full") == true)

            // Cancel resets session
            session.cancelTeleportSession()
            assertNull(session.teleportSession.value)

            scope.cancel()
        }

    @Test
    fun retryTeleportRestartsTeleportSession() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = ViewerSession(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope)

            session.startTeleportSession("Retry Target")
            session.failTeleportSession("Connection lost")
            assertEquals(TeleportPhase.FAILED, session.teleportSession.value?.phase)

            session.retryTeleport()
            val retried = session.teleportSession.value
            assertNotNull(retried)
            assertEquals("Retry Target", retried?.destination)
            assertEquals(TeleportPhase.INITIATING, retried?.phase)

            scope.cancel()
        }

    @Test
    fun cancelTeleportSessionTransmitsTeleportCancelAndCancelsLookupAndTimeout() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val agentId = Uuid.random()
            val sessionId = Uuid.random()
            val socket = originHandshakeSocket(agentId, "Origin")
            val session =
                ViewerSession(
                    http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
                    scope = scope,
                    circuitFactory = { s, h, p -> buildCircuit(s, Endpoint(h, p), socket) },
                )
            session.ctx.teleport.overallTimeoutMs = 200L
            session.connect(loginResult(agentId, sessionId))
            session.ctx.arrivedAt = 0L

            // Cancel while a MapNameRequest lookup is pending
            val lookupJob =
                scope.launch {
                    try {
                        session.teleport("SlowRegion")
                    } catch (_: CancellationException) {
                        // expected when cancelled
                    }
                }
            waitFor { socket.sentPackets.firstOrNull { it.messageId == Msg.MapNameRequest } }
            assertEquals(TeleportPhase.INITIATING, session.teleportSession.value?.phase)

            session.cancelTeleportSession()
            assertNull(session.teleportSession.value)
            val cancelPkt = waitFor { socket.sentPackets.firstOrNull { it.messageId == Msg.TeleportCancel } }
            val reader = WireReader(cancelPkt.body)
            assertEquals(agentId, reader.uuid())
            assertEquals(sessionId, reader.uuid())

            lookupJob.join()
            // Even after the timeout window passes, cancelled attempt must not flip to FAILED
            delay(260)
            assertNull(session.teleportSession.value)

            session.logout()
            scope.cancel()
        }

    @Test
    fun teleportToLandmarkUsesUnifiedCoordinatorPipelineAndSupportsRetry() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val agentId = Uuid.random()
            val sessionId = Uuid.random()
            val landmarkId = Uuid.random()
            val originSocket = originHandshakeSocket(agentId, "Origin")
            val session =
                ViewerSession(
                    http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
                    scope = scope,
                    circuitFactory = { s, h, p -> buildCircuit(s, Endpoint(h, p), originSocket) },
                )
            session.connect(loginResult(agentId, sessionId))
            session.ctx.arrivedAt = 0L

            seedLandmarkInventory(session, landmarkId, "Crystal Cove")
            startTestDirectorPlayback(session)

            session.setMovement(forward = 1, strafe = 0, fly = true)
            assertTrue(session.ctx.controlFlags != 0L)

            session.teleportToLandmark(landmarkId)

            assertEquals(DirectorPlaybackState.IDLE, session.directorState.value)
            assertEquals("Crystal Cove", session.teleportSession.value?.destination)
            assertEquals(TeleportPhase.INITIATING, session.teleportSession.value?.phase)

            val lmPacket =
                waitFor { originSocket.sentPackets.firstOrNull { it.messageId == Msg.TeleportLandmarkRequest } }
            val lmReader = WireReader(lmPacket.body)
            assertEquals(agentId, lmReader.uuid())
            assertEquals(sessionId, lmReader.uuid())
            assertEquals(landmarkId, lmReader.uuid())
            assertEquals(0L, session.ctx.controlFlags)

            session.failTeleportSession("Landmark unavailable")
            assertEquals(TeleportPhase.FAILED, session.teleportSession.value?.phase)

            session.retryTeleport()
            assertEquals(TeleportPhase.INITIATING, session.teleportSession.value?.phase)
            waitFor {
                originSocket.sentPackets.count { it.messageId == Msg.TeleportLandmarkRequest }.takeIf { it >= 2 }
            }

            session.logout()
            scope.cancel()
        }

    @Test
    fun completionClearDelayDoesNotClearNewerTeleportAttempt() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val session = ViewerSession(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope)

            session.startTeleportSession("FirstRegion")
            session.completeTeleportSession("FirstRegion")
            assertEquals(TeleportPhase.COMPLETED, session.teleportSession.value?.phase)

            // Start a newer teleport well within the 500 ms completion clear window
            delay(50)
            session.startTeleportSession("SecondRegion")
            assertEquals("SecondRegion", session.teleportSession.value?.destination)
            assertEquals(TeleportPhase.INITIATING, session.teleportSession.value?.phase)

            // Wait past the original 500 ms timer
            delay(600)
            val stillActive = session.teleportSession.value
            assertNotNull("Old 500ms clear timer must not clear a newer teleport", stillActive)
            assertEquals("SecondRegion", stillActive?.destination)
            assertEquals(TeleportPhase.INITIATING, stillActive?.phase)

            scope.cancel()
        }

    private fun mapLookupSocket(
        agentId: Uuid,
        requestedNames: CopyOnWriteArrayList<String>,
    ): FakeCircuitSocket =
        FakeCircuitSocket { sock, pkt ->
            when (pkt.messageId) {
                Msg.CompleteAgentMovement -> {
                    sock.enqueueServer(handshakePacket("Origin"))
                    sock.enqueueServer(movementCompletePacket(agentId))
                }
                Msg.MapNameRequest -> {
                    val r = WireReader(pkt.body)
                    r.uuid()
                    r.uuid()
                    r.u32()
                    r.u32()
                    r.u8()
                    val name = r.str1()
                    requestedNames += name
                    val hits =
                        if (name.equals("GoodRegion", ignoreCase = true)) {
                            listOf(Triple("GoodRegion", 1010, 1020))
                        } else {
                            emptyList()
                        }
                    sock.enqueueServer(mapBlockReplyPacket(agentId, hits))
                }
            }
        }

    @Test
    fun failedRegionLookupAndTeleportFailedClearStaleRetryRequest() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val agentId = Uuid.random()
            val sessionId = Uuid.random()
            val requestedNames = CopyOnWriteArrayList<String>()
            val socket = mapLookupSocket(agentId, requestedNames)
            val session =
                ViewerSession(
                    http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
                    scope = scope,
                    circuitFactory = { s, h, p -> buildCircuit(s, Endpoint(h, p), socket) },
                )
            session.connect(loginResult(agentId, sessionId))
            session.ctx.arrivedAt = 0L

            session.teleport("GoodRegion")
            waitFor { socket.sentPackets.firstOrNull { it.messageId == Msg.TeleportLocationRequest } }
            assertNotNull(session.ctx.teleport.lastTeleportRequest)

            socket.enqueueServer(
                Outgoing(Msg.TeleportFailed, WireWriter().uuid(agentId).str1("Denied").toByteArray(), true),
            )
            waitFor { session.teleportSession.value?.takeIf { it.phase == TeleportPhase.FAILED } }
            assertNull(session.ctx.teleport.lastTeleportRequest)

            session.teleport("GoodRegion")
            waitFor { socket.sentPackets.count { it.messageId == Msg.TeleportLocationRequest }.takeIf { it >= 2 } }
            assertNotNull(session.ctx.teleport.lastTeleportRequest)

            val failed = runCatching { session.teleport("MistypedRegion") }.exceptionOrNull()
            assertTrue(failed is IllegalArgumentException)
            assertEquals(TeleportPhase.FAILED, session.teleportSession.value?.phase)
            assertNull("New lookup must clear stale lastTeleportRequest", session.ctx.teleport.lastTeleportRequest)

            // retryTeleport() must retry "MistypedRegion", not resend GoodRegion's request
            val locationCountBefore = socket.sentPackets.count { it.messageId == Msg.TeleportLocationRequest }
            session.retryTeleport()
            waitFor { requestedNames.count { it == "MistypedRegion" }.takeIf { it >= 2 } }
            delay(100)
            assertEquals(locationCountBefore, socket.sentPackets.count { it.messageId == Msg.TeleportLocationRequest })

            session.logout()
            scope.cancel()
        }

    @Test
    fun silentSimulatorDropTransitionsToFailedWhenOverallTimeoutExpires() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val agentId = Uuid.random()
            val sessionId = Uuid.random()
            val socket = originHandshakeSocket(agentId, "Origin")
            val session =
                ViewerSession(
                    http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
                    scope = scope,
                    circuitFactory = { s, h, p -> buildCircuit(s, Endpoint(h, p), socket) },
                )
            session.ctx.teleport.overallTimeoutMs = 150L
            session.connect(loginResult(agentId, sessionId))
            session.ctx.arrivedAt = 0L

            session.teleportHome()
            waitFor { socket.sentPackets.firstOrNull { it.messageId == Msg.TeleportLandmarkRequest } }

            val failed =
                waitFor(timeoutMs = 2_000L) {
                    session.teleportSession.value?.takeIf { it.phase == TeleportPhase.FAILED }
                }
            assertTrue(failed.error?.contains("timed out", ignoreCase = true) == true)

            session.logout()
            scope.cancel()
        }

    @Test
    fun enterSimulatorTimeoutRollsBackWorldStateAndReattachesMessagesAndLostListeners() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val agentId = Uuid.random()
            val sessionId = Uuid.random()
            lateinit var originSocket: FakeCircuitSocket
            lateinit var destSocket: FakeCircuitSocket
            val notices = CopyOnWriteArrayList<ViewerNotice>()

            val session =
                ViewerSession(
                    http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
                    scope = scope,
                    handshakeTimeoutMs = 250L,
                    circuitFactory = { s, h, p ->
                        if (p == 9000) {
                            originSocket = originHandshakeSocket(agentId, "OriginRegion")
                            buildCircuit(s, Endpoint(h, p), originSocket, resendIntervalMs = 20L, maxResends = 1)
                        } else {
                            destSocket = stagedDestSocket("BrokenDest", 999L, Vec3(5f, 6f, 7f))
                            buildCircuit(s, Endpoint(h, p), destSocket)
                        }
                    },
                )
            scope.launch(start = CoroutineStart.UNDISPATCHED) { session.notices.collect { notices += it } }

            session.connect(loginResult(agentId, sessionId, simPort = 9000))
            waitFor { session.region.value?.takeIf { it.name == "OriginRegion" } }
            val originalCircuit = session.currentCircuit!!
            val originalMedia = populateOriginWorldState(session, originSocket, agentId)

            val ex =
                runCatching {
                    session.ctx.connection.enterSimulator("127.0.0.1", 9001, "", timeoutMs = 250L)
                }.exceptionOrNull()
            assertTrue("Expected HttpException on handshake timeout, got $ex", ex is HttpException)

            assertTrue(destSocket.closed)
            assertSame(originalCircuit, session.currentCircuit)
            assertEquals(ConnectionState.CONNECTED, session.state.value)
            assertEquals("OriginRegion", session.region.value?.name)
            assertNotNull("Previous scene object must survive timeout", session.scene.get(101L))
            assertNull("Buffered destination object must not pollute scene", session.scene.get(999L))
            assertEquals(22f, session.heightmap.at(1f, 1f))
            assertEquals(1, session.nearby.value.size)
            assertEquals("Home Parcel", session.parcel.value?.name)
            assertEquals(originalMedia, session.parcelMedia.value)
            assertEquals(MediaState.PLAYING, session.mediaPlayback.value.state)

            originSocket.enqueueServer(chatPacket("OriginFriend", "still connected"))
            waitFor { session.chat.value.firstOrNull { it.text == "still connected" } }

            originSocket.autoAck = false
            originalCircuit.send(Messages.useCircuitCode(99, sessionId, agentId))
            assertNotNull(waitFor(timeoutMs = 2_000L) { notices.filterIsInstance<ViewerNotice.Error>().firstOrNull() })

            session.logout()
            scope.cancel()
        }

    @Test
    fun enterSimulatorBuffersPacketsUntilAgentMovementCompleteThenClearsAndReplays() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val agentId = Uuid.random()
            val sessionId = Uuid.random()
            lateinit var originSocket: FakeCircuitSocket
            var destSocket: FakeCircuitSocket? = null

            val session =
                ViewerSession(
                    http = FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
                    scope = scope,
                    handshakeTimeoutMs = 2_000L,
                    circuitFactory = { s, h, p ->
                        if (p == 9000) {
                            originSocket = originHandshakeSocket(agentId, "OriginRegion")
                            buildCircuit(s, Endpoint(h, p), originSocket)
                        } else {
                            val dest = stagedDestSocket("DestRegion", 202L, Vec3(8f, 9f, 10f))
                            destSocket = dest
                            buildCircuit(s, Endpoint(h, p), dest)
                        }
                    },
                )

            session.connect(loginResult(agentId, sessionId, simPort = 9000))
            waitFor { session.region.value?.takeIf { it.name == "OriginRegion" } }
            originSocket.enqueueServer(
                Outgoing(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(101, position = Vec3(1f, 2f, 3f))), false),
            )
            waitFor { session.scene.get(101L) }

            val enterJob =
                scope.launch {
                    session.ctx.connection.enterSimulator("127.0.0.1", 9001, "", timeoutMs = 2_000L)
                }

            waitFor { destSocket?.sentPackets?.firstOrNull { it.messageId == Msg.RegionHandshakeReply } }
            delay(60)
            assertNotNull("Old scene must stay intact before AgentMovementComplete", session.scene.get(101L))
            assertNull("New scene object must stay buffered until handshake completes", session.scene.get(202L))

            destSocket!!.enqueueServer(movementCompletePacket(agentId, gridX = 1005, gridY = 1006))
            enterJob.join()

            assertNull("Old scene object must be cleared after AgentMovementComplete", session.scene.get(101L))
            assertNotNull("Buffered packet must be replayed onto fresh scene", session.scene.get(202L))
            assertEquals("DestRegion", session.region.value?.name)

            session.logout()
            scope.cancel()
        }
}

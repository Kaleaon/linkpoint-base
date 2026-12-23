package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.input.GameControlMode
import app.linkpoint.core.input.GameControlSemantic
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.net.AgentControl
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * U-55 end to end over a scripted socket (no real sockets — the standing
 * sandbox rule): a controller feed drives AgentUpdate flags through the
 * live session path and, when the region gate is open, a GameControlData
 * packet with the pinned wire shape; with the gate closed nothing is sent
 * to scripts while the avatar still moves; keyboard movement is mirrored
 * into GameControlData; sit/stand ride one AgentUpdate each.
 */
class GameControlSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val target = Uuid(55L, 66L)

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54321
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()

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
            if (closed) return null
            val next =
                queue.poll() ?: run {
                    Thread.sleep(2)
                    return null
                }
            next.copyInto(buffer, endIndex = minOf(next.size, buffer.size))
            return ReceivedDatagram(minOf(next.size, buffer.size), remoteHost, remotePort)
        }

        override fun close() {
            closed = true
        }
    }

    private fun await(
        what: String,
        cond: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 30_000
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

    /**
     * Models the real seed/cap flow: the seed caps POST answers cap URLs
     * (including EventQueueGet and SimulatorFeatures); GETting the
     * SimulatorFeatures URL answers the feature map.
     */
    private fun capHttp(gameControlEnabled: Boolean?): FakeHttp =
        FakeHttp { url, body ->
            when {
                url == "http://features" -> {
                    val features =
                        if (gameControlEnabled == null) {
                            emptyMap<String, Any?>()
                        } else {
                            mapOf("GameControlEnabled" to gameControlEnabled)
                        }
                    HttpResponse(200, Llsd.toXml(features).encodeToByteArray())
                }
                body.contains("EventQueueGet") ->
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
                else ->
                    HttpResponse(
                        200,
                        Llsd.toXml(mapOf("SimulatorFeatures" to "http://features")).encodeToByteArray(),
                    )
            }
        }

    private suspend fun connect(
        session: ViewerSession,
        socket: ScriptedSocket,
        seed: String,
        seq: Int,
    ): Int {
        var s = seq
        val moveBody =
            WireWriter()
                .uuid(agent)
                .uuid(sessionId)
                .vec3(128f, 128f, 30f)
                .vec3(0f, 1f, 0f)
                .u64(0L)
                .toByteArray()
        socket.enqueue(packet(++s, Msg.AgentMovementComplete, moveBody))
        socket.enqueue(
            packet(++s, Msg.UseCachedMuteList, WireWriter().uuid(agent).toByteArray()),
        )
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
        return s
    }

    private data class AgentUpdateSeen(
        val controlFlags: Long,
        val bodyYaw: Float,
    )

    private data class GameControlSeen(
        val packet: Int,
        val mode: Int,
        val axes: List<Int>,
        val buttons: Long,
        val modeAxes: List<Int>,
        val modeButtons: Long,
    )

    private fun decodeSent(socket: ScriptedSocket): Pair<List<AgentUpdateSeen>, List<GameControlSeen>> {
        val updates = mutableListOf<AgentUpdateSeen>()
        val gameControl = mutableListOf<GameControlSeen>()
        for (raw in socket.sent) {
            val p =
                try {
                    PacketCodec.decode(raw)
                } catch (e: Exception) {
                    continue
                }
            when (p.messageId) {
                Msg.AgentUpdate -> {
                    val r = WireReader(p.body)
                    r.uuid()
                    r.uuid()
                    r.vec3() // body rotation
                    r.vec3() // head rotation
                    r.u8() // state
                    r.vec3() // camera centre
                    r.vec3()
                    r.vec3()
                    r.vec3() // camera axes
                    r.f32() // far
                    val flags = r.u32()
                    updates += AgentUpdateSeen(flags, 0f)
                }
                Msg.GameControlData -> {
                    val r = WireReader(p.body)
                    r.uuid()
                    r.uuid()
                    val packetNum = r.u8()
                    val mode = r.u8()
                    val axes = List(r.u8()) { r.s16() }
                    val buttons = if (r.u8() == 1) r.u32() else 0L
                    val modeAxes = List(r.u8()) { r.s16() }
                    val modeButtons = if (r.u8() == 1) r.u32() else 0L
                    gameControl += GameControlSeen(packetNum, mode, axes, buttons, modeAxes, modeButtons)
                }
            }
        }
        return updates to gameControl
    }

    private fun runSession(
        gameControlEnabled: Boolean?,
        block: (ViewerSession, ScriptedSocket) -> Unit,
    ) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val http = capHttp(gameControlEnabled)
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        val session = ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
        connect(session, socket, "http://seed", 0)
        await("connected") { session.state.value == ConnectionState.CONNECTED }
        try {
            block(session, socket)
        } finally {
            scope.cancel()
        }
    }

    @Test fun controllerFeedDrivesAgentUpdateAndGameControlData() =
        runSession(true) { session, socket ->
            await("gate open") { session.gameControlEnabled.value }
            socket.sent.clear()
            // Left stick full forward (LEFTY −1): AT_POS + FAST_AT, no nudge bit.
            session.feedGameControlInput(listOf(0f, -1f, 0f, 0f, 0f, 0f), emptySet())
            await("agent update sent") { decodeSent(socket).first.isNotEmpty() }
            await("game control sent") { decodeSent(socket).second.isNotEmpty() }
            val (updates, gameControl) = decodeSent(socket)
            val flags = updates.last().controlFlags
            assertTrue(flags and AgentControl.AT_POS != 0L)
            assertTrue(flags and AgentControl.FAST_AT != 0L)
            assertTrue(flags and AgentControl.NUDGE_AT_POS == 0L)
            val seen = gameControl.last()
            assertEquals(GameControlMode.AVATAR.wire, seen.mode)
            assertEquals(listOf(0, -32767), seen.axes)
            assertEquals(0L, seen.buttons)
            assertEquals(listOf(0, 32767), seen.modeAxes)
            assertEquals(0L, seen.modeButtons)
            assertTrue(session.gameControlActions.value.isRunning)
            // Release the stick: flags clear, GameControlData goes back to zero axes.
            socket.sent.clear()
            session.feedGameControlInput(listOf(0f, 0f, 0f, 0f, 0f, 0f), emptySet())
            await("released update sent") { decodeSent(socket).first.isNotEmpty() }
            assertEquals(0L, decodeSent(socket).first.last().controlFlags)
            assertFalse(session.gameControlActions.value.isRunning)
        }

    @Test fun gateClosedSendsNoGameControlDataButAvatarStillMoves() =
        runSession(null) { session, socket ->
            Thread.sleep(2000)
            assertFalse(session.gameControlEnabled.value)
            socket.sent.clear()
            session.feedGameControlInput(listOf(0f, -1f, 0f, 0f, 0f, 0f), emptySet())
            await("agent update sent") { decodeSent(socket).first.isNotEmpty() }
            Thread.sleep(1500)
            val (updates, gameControl) = decodeSent(socket)
            assertTrue(updates.last().controlFlags and AgentControl.AT_POS != 0L)
            assertTrue(gameControl.isEmpty())
        }

    @Test fun keyboardMovementMirrorsIntoGameControlData() =
        runSession(true) { session, socket ->
            await("gate open") { session.gameControlEnabled.value }
            socket.sent.clear()
            // W, walking: half-deflection LEFTY in the canonical axes, +16383 ADVANCE.
            // (Keyboard forward is + on the canonical axis — setExternalInput writes
            // control-flag polarity directly — while stick-up forward is − in SDL
            // convention; the semantic fold-in agrees either way.)
            session.setMovement(1, 0, fast = false)
            await("game control sent") { decodeSent(socket).second.isNotEmpty() }
            val seen = decodeSent(socket).second.last()
            assertEquals(listOf(0, 16383), seen.axes)
            assertEquals(listOf(0, 16383), seen.modeAxes)
            // And the keyboard's own AgentUpdate carries AT_POS without FAST_AT.
            val flags = decodeSent(socket).first.last().controlFlags
            assertTrue(flags and AgentControl.AT_POS != 0L)
            assertTrue(flags and AgentControl.FAST_AT == 0L)
            assertTrue(flags and AgentControl.NUDGE_AT_POS == 0L)
        }

    @Test fun sitAndStandRideOneAgentUpdateEach() =
        runSession(true) { session, socket ->
            await("gate open") { session.gameControlEnabled.value }
            socket.sent.clear()
            session.sitOnGround()
            await("sit update sent") {
                decodeSent(socket).first.any { it.controlFlags and AgentControl.SIT_ON_GROUND != 0L }
            }
            val sitCount = decodeSent(socket).first.count { it.controlFlags and AgentControl.SIT_ON_GROUND != 0L }
            assertEquals(1, sitCount)
            socket.sent.clear()
            session.standUp()
            await("stand update sent") {
                decodeSent(socket).first.any { it.controlFlags and AgentControl.STAND_UP != 0L }
            }
            assertEquals(1, decodeSent(socket).first.count { it.controlFlags and AgentControl.STAND_UP != 0L })
            // Sitting on an object sends AgentRequestSit (High 6, reliable) with the target.
            socket.sent.clear()
            session.requestSitOnObject(target)
            await("request sit sent") {
                socket.sent.any { PacketCodec.decode(it).messageId == Msg.AgentRequestSit }
            }
            val raw = socket.sent.first { PacketCodec.decode(it).messageId == Msg.AgentRequestSit }
            val p = PacketCodec.decode(raw)
            assertTrue(p.reliable)
            val r = WireReader(p.body)
            r.uuid()
            r.uuid()
            assertEquals(target, r.uuid())
        }

    @Test fun modeChangeResendsWithNewActionMode() =
        runSession(true) { session, socket ->
            await("gate open") { session.gameControlEnabled.value }
            session.feedGameControlInput(listOf(0f, -1f, 0f, 0f, 0f, 0f), emptySet())
            await("avatar mode sent") { decodeSent(socket).second.any { it.mode == GameControlMode.AVATAR.wire } }
            socket.sent.clear()
            session.setGameControlMode(GameControlMode.MOUSELOOK)
            await("mouselook mode sent") { decodeSent(socket).second.any { it.mode == GameControlMode.MOUSELOOK.wire } }
            val seen = decodeSent(socket).second.last { it.mode == GameControlMode.MOUSELOOK.wire }
            assertEquals(32767, seen.modeAxes[GameControlSemantic.ADVANCE])
        }
}

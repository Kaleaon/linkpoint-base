package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.input.GameControlMode
import app.linkpoint.core.input.GameControlSemantic
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.net.AgentControl
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.WireReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
        val session = newSession(scope, socket, http)
        connect(
            session,
            socket,
            agent,
            sessionId,
            ConnectOptions(seedCapability = "http://seed", preConnectPackets = listOf(useCachedMuteListPacket(agent))),
        )
        await("connected", timeoutMs = 30_000L) { session.state.value == ConnectionState.CONNECTED }
        try {
            block(session, socket)
        } finally {
            scope.cancel()
        }
    }

    @Test fun controllerFeedDrivesAgentUpdateAndGameControlData() =
        runSession(true) { session, socket ->
            await("gate open", timeoutMs = 30_000L) { session.gameControlEnabled.value }
            socket.sent.clear()
            // Left stick full forward (LEFTY −1): AT_POS + FAST_AT, no nudge bit.
            session.feedGameControlInput(listOf(0f, -1f, 0f, 0f, 0f, 0f), emptySet())
            await("agent update sent", timeoutMs = 30_000L) { decodeSent(socket).first.isNotEmpty() }
            await("game control sent", timeoutMs = 30_000L) { decodeSent(socket).second.isNotEmpty() }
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
            await("released update sent", timeoutMs = 30_000L) { decodeSent(socket).first.isNotEmpty() }
            assertEquals(0L, decodeSent(socket).first.last().controlFlags)
            assertFalse(session.gameControlActions.value.isRunning)
        }

    @Test fun gateClosedSendsNoGameControlDataButAvatarStillMoves() =
        runSession(null) { session, socket ->
            Thread.sleep(2000)
            assertFalse(session.gameControlEnabled.value)
            socket.sent.clear()
            session.feedGameControlInput(listOf(0f, -1f, 0f, 0f, 0f, 0f), emptySet())
            await("agent update sent", timeoutMs = 30_000L) { decodeSent(socket).first.isNotEmpty() }
            Thread.sleep(1500)
            val (updates, gameControl) = decodeSent(socket)
            assertTrue(updates.last().controlFlags and AgentControl.AT_POS != 0L)
            assertTrue(gameControl.isEmpty())
        }

    @Test fun keyboardMovementMirrorsIntoGameControlData() =
        runSession(true) { session, socket ->
            await("gate open", timeoutMs = 30_000L) { session.gameControlEnabled.value }
            socket.sent.clear()
            // W, walking: half-deflection LEFTY in the canonical axes, +16383 ADVANCE.
            // (Keyboard forward is + on the canonical axis — setExternalInput writes
            // control-flag polarity directly — while stick-up forward is − in SDL
            // convention; the semantic fold-in agrees either way.)
            session.setMovement(1, 0, fast = false)
            await("game control sent", timeoutMs = 30_000L) { decodeSent(socket).second.isNotEmpty() }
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
            await("gate open", timeoutMs = 30_000L) { session.gameControlEnabled.value }
            socket.sent.clear()
            session.sitOnGround()
            await("sit update sent", timeoutMs = 30_000L) {
                decodeSent(socket).first.any { it.controlFlags and AgentControl.SIT_ON_GROUND != 0L }
            }
            val sitCount = decodeSent(socket).first.count { it.controlFlags and AgentControl.SIT_ON_GROUND != 0L }
            assertEquals(1, sitCount)
            socket.sent.clear()
            session.standUp()
            await("stand update sent", timeoutMs = 30_000L) {
                decodeSent(socket).first.any { it.controlFlags and AgentControl.STAND_UP != 0L }
            }
            assertEquals(1, decodeSent(socket).first.count { it.controlFlags and AgentControl.STAND_UP != 0L })
            // Sitting on an object sends AgentRequestSit (High 6, reliable) with the target.
            socket.sent.clear()
            session.requestSitOnObject(target)
            await("request sit sent", timeoutMs = 30_000L) {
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
            await("gate open", timeoutMs = 30_000L) { session.gameControlEnabled.value }
            session.feedGameControlInput(listOf(0f, -1f, 0f, 0f, 0f, 0f), emptySet())
            await("avatar mode sent", timeoutMs = 30_000L) {
                decodeSent(socket).second.any {
                    it.mode ==
                        GameControlMode.AVATAR.wire
                }
            }
            socket.sent.clear()
            session.setGameControlMode(GameControlMode.MOUSELOOK)
            await("mouselook mode sent", timeoutMs = 30_000L) {
                decodeSent(socket).second.any {
                    it.mode ==
                        GameControlMode.MOUSELOOK.wire
                }
            }
            val seen = decodeSent(socket).second.last { it.mode == GameControlMode.MOUSELOOK.wire }
            assertEquals(32767, seen.modeAxes[GameControlSemantic.ADVANCE])
        }
}

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.LoginResult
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
import app.linkpoint.core.scene.AoAnimation
import app.linkpoint.core.scene.AoSet
import app.linkpoint.core.scene.AoState
import app.linkpoint.core.scene.AoStateConfig
import app.linkpoint.core.scene.AoStep
import app.linkpoint.core.scene.BuiltInAnimations
import java.util.concurrent.CopyOnWriteArrayList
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
 * U-52 end to end over a scripted socket (no real sockets — the standing
 * sandbox rule): the AO verbs drive the engine through a live session, the
 * AvatarAnimation interception sends the batched AgentAnimation toggles on
 * the wire, and other avatars pass through raw.
 *
 * Note on what is asserted: the session test proves the wire (the toggles the
 * session actually sends) and the engine state the session holds. It does NOT
 * assert on `animationPlayer.playing(...)`: that reports only animations whose
 * assets LOADED, and the scripted session's asset fetcher can never load
 * against FakeHttp — so a `playing()` assertion would time out even when the
 * wiring is correct. The effective playlist the session feeds the player is
 * covered by the pure engine tests ([app.linkpoint.core.scene.AnimationOverrideTest]);
 * the live leg (OpenSim) is where the player actually plays.
 */
class AnimationOverrideSessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val friend = Uuid(55L, 66L)
    private val standIn = Uuid(1001L, 1L)
    private val walkIn = Uuid(1002L, 1L)

    private fun set() = AoSet(
        "Test",
        sitOverride = true,
        states = mapOf(
            AoState.STANDING to AoStateConfig(AoState.STANDING, steps = listOf(AoStep("stand", members = listOf(AoAnimation("stand", standIn))))),
            AoState.WALKING to AoStateConfig(AoState.WALKING, steps = listOf(AoStep("walk", members = listOf(AoAnimation("walk", walkIn))))),
        ),
    )

    /** A scripted [UdpSocket]: datagrams are queued by the test, sends are recorded. */
    private class ScriptedSocket : UdpSocket {
        override val localPort = 54321
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
        @Volatile private var closed = false

        fun enqueue(bytes: ByteArray) = queue.add(bytes)
        override fun connect(host: String, port: Int) = Unit
        override fun send(bytes: ByteArray): Boolean {
            if (closed) return false
            sent.add(bytes.copyOf())
            return true
        }
        override fun receive(buffer: ByteArray): ReceivedDatagram? {
            if (closed) return null
            val next = queue.poll() ?: run {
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

    private fun await(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond()) {
            assertTrue("timed out waiting for $what", System.currentTimeMillis() < deadline)
            Thread.sleep(10)
        }
    }

    private fun packet(seq: Int, id: Int, body: ByteArray) =
        PacketCodec.encode(seq, PacketFlags.RELIABLE, id, body)

    private fun animationPacket(seq: Int, sender: Uuid, animations: List<Pair<Uuid, Int>>) =
        packet(
            seq, Msg.AvatarAnimation,
            WireWriter().uuid(sender).u8(animations.size).apply {
                for ((id, s) in animations) uuid(id).s32(s)
            }.u8(animations.size).apply {
                for ((_, _) in animations) uuid(sender)
            }.u8(0).toByteArray(),
        )

    /** Every (animation, start) toggle the session sent, in send order. */
    private fun sentToggles(socket: ScriptedSocket): List<Pair<Uuid, Boolean>> {
        val out = mutableListOf<Pair<Uuid, Boolean>>()
        for (bytes in socket.sent) {
            val decoded = PacketCodec.decode(bytes)
            if (decoded.messageId != Msg.AgentAnimation) continue
            val r = WireReader(decoded.body)
            r.uuid(); r.uuid()
            val count = r.u8()
            repeat(count) { out += r.uuid() to r.bool() }
        }
        return out
    }

    private fun awaitToggle(what: String, socket: ScriptedSocket, toggle: Pair<Uuid, Boolean>) =
        await(what) { sentToggles(socket).contains(toggle) }

    private suspend fun connect(session: ViewerSession, socket: ScriptedSocket) {
        socket.enqueue(
            packet(1, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = "",
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = emptyList(),
                inventoryRootId = null, mfaHash = null, raw = emptyMap(),
            ),
        )
    }

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket): ViewerSession {
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope, circuitFactory = { _, _, _ -> circuit })
    }

    @Test fun enableStopsBuiltInAndStartsReplacementOnTheWire() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.selectAoSet(set())
            // The sim signals STAND while the AO is disabled: tracked, but nothing is sent.
            socket.enqueue(animationPacket(2, agent, listOf(BuiltInAnimations.STAND to 1)))
            await("STAND tracked while disabled") { session.animationOverride.lastMotion == BuiltInAnimations.STAND }
            assertTrue(sentToggles(socket).isEmpty())
            // Enable: the transition goes out as one batched AgentAnimation.
            session.setAnimationOverrideEnabled(true)
            awaitToggle("STOP(STAND) on enable", socket, BuiltInAnimations.STAND to false)
            assertTrue(sentToggles(socket).contains(standIn to true))
            // The sim echoes the replacement (STAND stopped): the engine holds it.
            socket.enqueue(animationPacket(3, agent, listOf(standIn to 2)))
            await("replacement held") { session.aoPlaying() == setOf(standIn) }
            assertEquals(AoState.STANDING, session.aoCurrentState())
        } finally {
            scope.cancel()
        }
    }

    @Test fun signalDrivenOverrideStartsAndStops() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.selectAoSet(set())
            session.setAnimationOverrideEnabled(true)
            socket.enqueue(animationPacket(2, agent, listOf(BuiltInAnimations.STAND to 1)))
            awaitToggle("START(standIn) on STAND", socket, standIn to true)
            await("stand replacement held") { session.aoPlaying() == setOf(standIn) }
            assertFalse(session.aoPlaying().contains(BuiltInAnimations.STAND))
            // The built-in disappears: the override stops.
            socket.enqueue(animationPacket(3, agent, emptyList()))
            awaitToggle("STOP(standIn) on empty list", socket, standIn to false)
            await("nothing held") { session.aoPlaying().isEmpty() }
        } finally {
            scope.cancel()
        }
    }

    @Test fun stateChangeSwapsReplacements() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.selectAoSet(set())
            session.setAnimationOverrideEnabled(true)
            socket.enqueue(animationPacket(2, agent, listOf(BuiltInAnimations.STAND to 1)))
            awaitToggle("START(standIn)", socket, standIn to true)
            socket.enqueue(animationPacket(3, agent, listOf(BuiltInAnimations.WALK to 1)))
            awaitToggle("START(walkIn)", socket, walkIn to true)
            awaitToggle("STOP(standIn)", socket, standIn to false)
            await("walk replacement held") { session.aoPlaying() == setOf(walkIn) }
            assertEquals(AoState.WALKING, session.aoCurrentState())
        } finally {
            scope.cancel()
        }
    }

    @Test fun otherAvatarsPassThroughRaw() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.selectAoSet(set())
            session.setAnimationOverrideEnabled(true)
            socket.enqueue(animationPacket(2, friend, listOf(BuiltInAnimations.STAND to 1)))
            // Let the message process, then confirm nothing was sent and the self engine never noticed.
            Thread.sleep(500)
            assertTrue(sentToggles(socket).isEmpty())
            assertEquals(Uuid.ZERO, session.animationOverride.lastMotion)
            assertTrue(session.aoPlaying().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun disableRestoresBuiltIn() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            session.selectAoSet(set())
            session.setAnimationOverrideEnabled(true)
            socket.enqueue(animationPacket(2, agent, listOf(BuiltInAnimations.STAND to 1)))
            awaitToggle("START(standIn)", socket, standIn to true)
            session.setAnimationOverrideEnabled(false)
            // Disable sends synchronously: stop the replacement, restore the built-in.
            assertTrue(sentToggles(socket).contains(standIn to false))
            assertTrue(sentToggles(socket).contains(BuiltInAnimations.STAND to true))
            assertTrue(session.aoPlaying().isEmpty())
            // The sim echoes STAND: tracked again while disabled, nothing sent.
            val sentBefore = sentToggles(socket).size
            socket.enqueue(animationPacket(3, agent, listOf(BuiltInAnimations.STAND to 2)))
            await("STAND tracked while disabled") { session.animationOverride.lastMotion == BuiltInAnimations.STAND }
            assertEquals(sentBefore, sentToggles(socket).size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun cycleVerbAdvancesTheStep() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        try {
            connect(session, socket)
            val twoStep = AoSet(
                "Test",
                sitOverride = true,
                states = mapOf(
                    AoState.STANDING to AoStateConfig(
                        AoState.STANDING,
                        steps = listOf(
                            AoStep("one", members = listOf(AoAnimation("one", standIn))),
                            AoStep("two", members = listOf(AoAnimation("two", walkIn))),
                        ),
                    ),
                ),
            )
            session.selectAoSet(twoStep)
            session.setAnimationOverrideEnabled(true)
            socket.enqueue(animationPacket(2, agent, listOf(BuiltInAnimations.STAND to 1)))
            awaitToggle("START(standIn)", socket, standIn to true)
            session.cycleAoStateNext()
            assertTrue(sentToggles(socket).contains(walkIn to true))
            assertTrue(sentToggles(socket).contains(standIn to false))
            // The sim echoes the new step: the engine holds it.
            socket.enqueue(animationPacket(3, agent, listOf(BuiltInAnimations.STAND to 1, walkIn to 2)))
            await("second step held") { session.aoPlaying() == setOf(walkIn) }
            assertEquals(AoState.STANDING, session.aoCurrentState())
        } finally {
            scope.cancel()
        }
    }
}

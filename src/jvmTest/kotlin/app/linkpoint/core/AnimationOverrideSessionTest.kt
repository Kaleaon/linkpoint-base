package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.AoAnimation
import app.linkpoint.core.scene.AoSet
import app.linkpoint.core.scene.AoState
import app.linkpoint.core.scene.AoStateConfig
import app.linkpoint.core.scene.AoStep
import app.linkpoint.core.scene.BuiltInAnimations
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

    private fun set() =
        AoSet(
            "Test",
            sitOverride = true,
            states =
                mapOf(
                    AoState.STANDING to
                        AoStateConfig(
                            AoState.STANDING,
                            steps = listOf(AoStep("stand", members = listOf(AoAnimation("stand", standIn)))),
                        ),
                    AoState.WALKING to
                        AoStateConfig(
                            AoState.WALKING,
                            steps = listOf(AoStep("walk", members = listOf(AoAnimation("walk", walkIn)))),
                        ),
                ),
        )

    private fun animationPacket(
        seq: Int,
        sender: Uuid,
        animations: List<Pair<Uuid, Int>>,
    ) = packet(
        seq,
        Msg.AvatarAnimation,
        WireWriter()
            .uuid(sender)
            .u8(animations.size)
            .apply {
                for ((id, s) in animations) uuid(id).s32(s)
            }.u8(animations.size)
            .apply {
                for ((_, _) in animations) uuid(sender)
            }.u8(0)
            .toByteArray(),
    )

    /** Every (animation, start) toggle the session sent, in send order. */
    private fun sentToggles(socket: ScriptedSocket): List<Pair<Uuid, Boolean>> {
        val out = mutableListOf<Pair<Uuid, Boolean>>()
        for (bytes in socket.sent) {
            val decoded = PacketCodec.decode(bytes)
            if (decoded.messageId != Msg.AgentAnimation) continue
            val r = WireReader(decoded.body)
            r.uuid()
            r.uuid()
            val count = r.u8()
            repeat(count) { out += r.uuid() to r.bool() }
        }
        return out
    }

    private fun awaitToggle(
        what: String,
        socket: ScriptedSocket,
        toggle: Pair<Uuid, Boolean>,
    ) = await(what) { sentToggles(socket).contains(toggle) }

    @Test fun enableStopsBuiltInAndStartsReplacementOnTheWire() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                session.selectAoSet(set())
                // The sim signals STAND while the AO is disabled: tracked, but nothing is sent.
                socket.enqueue(animationPacket(2, agent, listOf(BuiltInAnimations.STAND to 1)))
                await("STAND tracked while disabled") {
                    session.animationOverride.lastMotion == BuiltInAnimations.STAND
                }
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

    @Test fun signalDrivenOverrideStartsAndStops() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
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

    @Test fun stateChangeSwapsReplacements() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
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

    @Test fun otherAvatarsPassThroughRaw() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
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

    @Test fun disableRestoresBuiltIn() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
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
                await("STAND tracked while disabled") {
                    session.animationOverride.lastMotion == BuiltInAnimations.STAND
                }
                assertEquals(sentBefore, sentToggles(socket).size)
            } finally {
                scope.cancel()
            }
        }

    @Test fun cycleVerbAdvancesTheStep() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket, agent, sessionId)
                val twoStep =
                    AoSet(
                        "Test",
                        sitOverride = true,
                        states =
                            mapOf(
                                AoState.STANDING to
                                    AoStateConfig(
                                        AoState.STANDING,
                                        steps =
                                            listOf(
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

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.model.RadarPresenceTransition
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Outgoing
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.scene.BuiltInAnimations
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for shared radar presence tracking (enter/leave diffing, firstSeenAtMs preservation
 * and region-crossing reset, typing/sitting derivation) and [ViewerSession.requestTeleport].
 */
class RadarPresenceTest {
    private val noHttp = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun login(sim: FakeSim) =
        LoginResult(
            agentId = sim.agent.toString(),
            sessionId = Uuid.random().toString(),
            secureSessionId = "",
            circuitCode = 99,
            simIp = "127.0.0.1",
            simPort = sim.socket.localPort,
            seedCapability = "",
            firstName = "Test",
            lastName = "Resident",
            regionX = 256000,
            regionY = 256256,
            message = "",
            buddies = emptyList(),
            inventoryRootId = null,
            mfaHash = null,
            raw = emptyMap(),
        )

    private suspend fun <T> eventually(
        timeoutMs: Long = 5000,
        f: () -> T?,
    ): T {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            f()?.let { return it }
            delay(25)
        }
        throw AssertionError("condition not met in ${timeoutMs}ms")
    }

    private fun injectCoarse(
        sim: FakeSim,
        selfPos: Triple<Int, Int, Int>,
        others: List<Pair<Uuid, Triple<Int, Int, Int>>>,
    ) {
        val count = 1 + others.size
        val w = WireWriter().u8(count)
        w.u8(selfPos.first).u8(selfPos.second).u8(selfPos.third / 4)
        for ((_, pos) in others) {
            w.u8(pos.first).u8(pos.second).u8(pos.third / 4)
        }
        w.u16(0).u16(0xFFFF).u8(count)
        w.uuid(sim.agent)
        for ((id, _) in others) {
            w.uuid(id)
        }
        sim.inject(Outgoing(Msg.CoarseLocationUpdate, w.toByteArray(), false))
    }

    @Test
    fun requestTeleportSendsDialog26AndRecordsSystemMessage() =
        runBlocking {
            FakeSim().use { sim ->
                val sc = scope()
                val s = ViewerSession(noHttp, sc)
                s.connect(login(sim))
                val target = Uuid.random()
                s.requestTeleport(target, "Can I join you?")
                val sent = eventually { sim.imsSent.firstOrNull { it.first == ImDialog.REQUEST_LURE } }
                assertEquals(ImDialog.REQUEST_LURE, sent.first)
                assertEquals(target, sent.second)
                assertEquals("Can I join you?", sent.third)
                assertTrue(s.chat.value.any { it.kind == ChatKind.SYSTEM && it.text.contains("Teleport request sent") })
                s.logout()
                sc.cancel()
            }
        }

    @Test
    fun requestTeleportRejectsSelfAndDisconnected() =
        runBlocking {
            val disconnected = ViewerSession(noHttp, CoroutineScope(Dispatchers.Default))
            assertThrows(IllegalStateException::class.java) { disconnected.requestTeleport(Uuid.random()) }

            FakeSim().use { sim ->
                val sc = scope()
                val s = ViewerSession(noHttp, sc)
                s.connect(login(sim))
                assertThrows(IllegalArgumentException::class.java) { s.requestTeleport(sim.agent) }
                s.logout()
                sc.cancel()
            }
        }

    @Test
    fun coarseDiffEmitsEnterLeaveAndPreservesFirstSeenAcrossUpdates() =
        runBlocking {
            FakeSim().use { sim ->
                val sc = scope()
                val s = ViewerSession(noHttp, sc)
                s.connect(login(sim))

                val events = mutableListOf<app.linkpoint.core.model.RadarPresenceEvent>()
                val collector = sc.launch { s.radarPresenceEvents.collect { events.add(it) } }
                delay(50)

                val alice = Uuid.random()
                val bob = Uuid.random()

                // Initial seed snapshot should populate firstSeenAtMs without emitting a burst of ENTER events.
                injectCoarse(sim, Triple(128, 128, 24), listOf(alice to Triple(130, 128, 24)))
                val seedList = eventually { s.nearby.value.takeIf { it.size == 1 } }
                val aliceFirstSeen = seedList.first().firstSeenAtMs
                assertNotNull("initial seed should stamp firstSeenAtMs", aliceFirstSeen)
                delay(50)
                assertTrue("initial seed should not emit enter burst", events.isEmpty())

                // Bob enters; Alice's firstSeenAtMs must be preserved.
                injectCoarse(
                    sim,
                    Triple(128, 128, 24),
                    listOf(alice to Triple(132, 128, 24), bob to Triple(140, 128, 24)),
                )
                val twoNearby = eventually { s.nearby.value.takeIf { it.size == 2 } }
                assertEquals(aliceFirstSeen, twoNearby.first { it.id == alice }.firstSeenAtMs)
                assertNotNull(twoNearby.first { it.id == bob }.firstSeenAtMs)
                eventually {
                    events.firstOrNull {
                        it.avatarId == bob && it.transition == RadarPresenceTransition.ENTER
                    }
                }

                // Alice leaves; LEAVE event emitted for Alice.
                injectCoarse(sim, Triple(128, 128, 24), listOf(bob to Triple(140, 128, 24)))
                eventually { s.nearby.value.takeIf { it.size == 1 && it.first().id == bob } }
                eventually {
                    events.firstOrNull {
                        it.avatarId == alice && it.transition == RadarPresenceTransition.LEAVE
                    }
                }

                collector.cancel()
                s.logout()
                sc.cancel()
            }
        }

    private fun injectAvatarAnimation(
        sim: FakeSim,
        agentId: Uuid,
        animIds: List<Uuid>,
    ) {
        val w = WireWriter().uuid(agentId).u8(animIds.size)
        for ((idx, animId) in animIds.withIndex()) {
            w.uuid(animId).s32(idx + 1)
        }
        w.u8(0).u8(0)
        sim.inject(Outgoing(Msg.AvatarAnimation, w.toByteArray(), false))
    }

    @Test
    fun typingAndSittingFlagsDerivedFromAnimations() =
        runBlocking {
            FakeSim().use { sim ->
                val sc = scope()
                val s = ViewerSession(noHttp, sc)
                s.connect(login(sim))

                val typer = Uuid.random()
                val animSitter = Uuid.random()
                val bystander = Uuid.random()

                injectAvatarAnimation(sim, typer, listOf(BuiltInAnimations.TYPE))
                injectAvatarAnimation(sim, animSitter, listOf(BuiltInAnimations.SIT))
                delay(100)

                injectCoarse(
                    sim,
                    Triple(128, 128, 24),
                    listOf(
                        typer to Triple(130, 128, 24),
                        animSitter to Triple(132, 128, 24),
                        bystander to Triple(135, 128, 24),
                    ),
                )

                val byId = eventually { s.nearby.value.takeIf { it.size == 3 } }.associateBy { it.id }
                assertTrue(byId.getValue(typer).isTyping)
                assertFalse(byId.getValue(typer).isSitting)

                assertFalse(byId.getValue(animSitter).isTyping)
                assertTrue(byId.getValue(animSitter).isSitting)

                assertFalse(byId.getValue(bystander).isTyping)
                assertFalse(byId.getValue(bystander).isSitting)

                s.logout()
                sc.cancel()
            }
        }
}

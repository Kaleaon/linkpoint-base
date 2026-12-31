package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.im.DEFAULT_GROUP_SNOOZE_DURATION_MS
import app.linkpoint.core.im.PresenceAutoResponseConfig
import app.linkpoint.core.im.PresenceStatus
import app.linkpoint.core.login.Buddy
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.mute.MuteFlags
import app.linkpoint.core.mute.MuteType
import app.linkpoint.core.net.AgentControl
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Outgoing
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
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
import java.util.concurrent.atomic.AtomicLong

class PresenceSessionTest {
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
            buddies = listOf(Buddy(sim.friend.toString(), 1, 1)),
            inventoryRootId = null,
            mfaHash = null,
            raw = emptyMap(),
        )

    private suspend fun <T> eventually(
        timeoutMs: Long = 5_000,
        f: () -> T?,
    ): T {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            f()?.let { return it }
            delay(25)
        }
        throw AssertionError("condition not met in ${timeoutMs}ms")
    }

    private fun parseControlFlags(agentUpdateBody: ByteArray): Long {
        val r = WireReader(agentUpdateBody)
        r.uuid()
        r.uuid()
        r.vec3()
        r.vec3()
        r.u8()
        r.vec3()
        r.vec3()
        r.vec3()
        r.vec3()
        r.f32()
        return r.u32()
    }

    @Suppress("LongParameterList")
    private fun inboundImPacket(
        fromAgentId: Uuid,
        toAgentId: Uuid,
        fromName: String,
        message: String,
        dialog: Int = ImDialog.MESSAGE_FROM_AGENT,
        fromGroup: Boolean = false,
        offline: Int = 0,
        sessionId: Uuid = Messages.imSessionId(fromAgentId, toAgentId),
    ): Outgoing {
        val w =
            WireWriter()
                .uuid(fromAgentId)
                .uuid(Uuid.ZERO)
                .bool(fromGroup)
                .uuid(toAgentId)
                .u32(0)
                .uuid(Uuid.ZERO)
                .vec3(0f, 0f, 0f)
                .u8(offline)
                .u8(dialog)
                .uuid(sessionId)
                .u32(0)
                .str1(fromName)
                .str2(message)
                .bin2(ByteArray(0))
        return Outgoing(Msg.ImprovedInstantMessage, w.toByteArray(), true)
    }

    private suspend fun awaitDialog20(
        sim: FakeSim,
        recipient: Uuid,
        expectedText: String,
    ) {
        eventually {
            sim.imsSent.firstOrNull {
                it.first == ImDialog.BUSY_AUTO_RESPONSE &&
                    it.second == recipient &&
                    it.third == expectedText
            }
        }
    }

    @Test
    fun setPresenceStatusUpdatesAgentControlAwayInAgentUpdate() =
        runBlocking {
            FakeSim().use { sim ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val http = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }
                val session = ViewerSession(http, scope)
                try {
                    session.connect(login(sim))

                    sim.agentUpdates.clear()
                    session.setPresenceStatus(PresenceStatus.AWAY)
                    val awayFlags =
                        eventually {
                            sim.agentUpdates.lastOrNull()?.let(::parseControlFlags)?.takeIf {
                                it and AgentControl.AWAY != 0L
                            }
                        }
                    assertTrue(awayFlags and AgentControl.AWAY != 0L)

                    sim.agentUpdates.clear()
                    session.setPresenceStatus(PresenceStatus.BUSY)
                    val busyFlags =
                        eventually {
                            sim.agentUpdates.lastOrNull()?.let(::parseControlFlags)?.takeIf {
                                it and AgentControl.AWAY != 0L
                            }
                        }
                    assertTrue(busyFlags and AgentControl.AWAY != 0L)

                    sim.agentUpdates.clear()
                    session.setPresenceStatus(PresenceStatus.ONLINE)
                    val onlineFlags =
                        eventually {
                            sim.agentUpdates.lastOrNull()?.let(::parseControlFlags)?.takeIf {
                                it and AgentControl.AWAY == 0L
                            }
                        }
                    assertEquals(0L, onlineFlags and AgentControl.AWAY)
                } finally {
                    session.logout()
                    scope.cancel()
                }
            }
        }

    @Test
    fun sendsDialog20AutoResponsesForOnlineNonFriendAndMutedModes() =
        runBlocking {
            FakeSim().use { sim ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val http = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }
                val session = ViewerSession(http, scope, clock = { 100_000L })
                try {
                    session.connect(login(sim))
                    val stranger = Uuid.random()
                    val mutedSender = Uuid.random()
                    session.muteStore.replaceAll(
                        listOf(MuteEntry(MuteType.RESIDENT, mutedSender, "Muted Resident", MuteFlags.TEXT_CHAT)),
                    )
                    session.updatePresenceAutoResponseConfig(
                        PresenceAutoResponseConfig(
                            onlineAutoResponseEnabled = true,
                            onlineAutoResponseMessage = "Online reply",
                            nonFriendAutoResponseEnabled = true,
                            nonFriendAutoResponseMessage = "Non-friend reply",
                            mutedAutoResponseEnabled = true,
                            mutedAutoResponseMessage = "Muted reply",
                        ),
                    )

                    sim.inject(inboundImPacket(sim.friend, sim.agent, "Pal Friendly", "hi"))
                    awaitDialog20(sim, sim.friend, "Online reply")

                    session.updatePresenceAutoResponseConfig(
                        session.presenceAutoResponseConfig.value.copy(onlineAutoResponseEnabled = false),
                    )
                    sim.inject(inboundImPacket(stranger, sim.agent, "Stranger One", "hello"))
                    awaitDialog20(sim, stranger, "Non-friend reply")

                    sim.inject(inboundImPacket(mutedSender, sim.agent, "Muted Resident", "ping"))
                    awaitDialog20(sim, mutedSender, "Muted reply")
                    assertFalse(session.chat.value.any { it.fromId == mutedSender && !it.outgoing })
                } finally {
                    session.logout()
                    scope.cancel()
                }
            }
        }

    @Test
    fun sendsDialog20ForAwayAndBusyAndBlocksLoopsAndOfflineReplies() =
        runBlocking {
            FakeSim().use { sim ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val http = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }
                val session = ViewerSession(http, scope, clock = { 200_000L })
                try {
                    session.connect(login(sim))
                    session.updatePresenceAutoResponseConfig(
                        PresenceAutoResponseConfig(awayMessage = "Away reply", busyMessage = "Busy reply"),
                    )

                    val awayPeer = Uuid.random()
                    session.setPresenceStatus(PresenceStatus.AWAY)
                    sim.inject(inboundImPacket(awayPeer, sim.agent, "Away Peer", "are you there?"))
                    awaitDialog20(sim, awayPeer, "Away reply")

                    val sentCountBefore = sim.imsSent.size
                    val autoReplyPeer = Uuid.random()
                    sim.inject(
                        inboundImPacket(
                            autoReplyPeer,
                            sim.agent,
                            "Auto Peer",
                            "I am also away",
                            dialog = ImDialog.BUSY_AUTO_RESPONSE,
                        ),
                    )
                    eventually { session.chat.value.firstOrNull { it.fromId == autoReplyPeer } }

                    val offlinePeer = Uuid.random()
                    sim.inject(inboundImPacket(offlinePeer, sim.agent, "Offline Peer", "offline msg", offline = 1))
                    eventually { session.chat.value.firstOrNull { it.fromId == offlinePeer } }
                    delay(150)
                    assertEquals(sentCountBefore, sim.imsSent.size)

                    val busyPeer = Uuid.random()
                    session.setPresenceStatus(PresenceStatus.BUSY)
                    sim.inject(inboundImPacket(busyPeer, sim.agent, "Busy Peer", "urgent"))
                    awaitDialog20(sim, busyPeer, "Busy reply")
                } finally {
                    session.logout()
                    scope.cancel()
                }
            }
        }

    @Test
    fun snoozedGroupChatSuppressesUnreadWhileKeepingChatLog() =
        runBlocking {
            FakeSim().use { sim ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                val http = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }
                val clockMs = AtomicLong(50_000L)
                val session =
                    ViewerSession(
                        http,
                        scope,
                        clock = { clockMs.get() },
                        silenceTimeoutMs = 60L * 60L * 1_000L,
                    )
                try {
                    session.connect(login(sim))
                    val groupId = Uuid.random()
                    val speaker = Uuid.random()
                    session.conversationStore.snooze(groupId, DEFAULT_GROUP_SNOOZE_DURATION_MS, clockMs.get())
                    assertTrue(session.conversationStore.isSnoozed(groupId, clockMs.get()))

                    sim.inject(
                        inboundImPacket(
                            speaker,
                            sim.agent,
                            "Group Member",
                            "noisy msg",
                            fromGroup = true,
                            sessionId = groupId,
                        ),
                    )
                    eventually { session.chat.value.firstOrNull { it.text == "noisy msg" } }
                    assertEquals(0, session.conversationStore.unreadIn(groupId))

                    clockMs.addAndGet(DEFAULT_GROUP_SNOOZE_DURATION_MS + 1_000L)
                    assertFalse(session.conversationStore.isSnoozed(groupId, clockMs.get()))
                    sim.inject(
                        inboundImPacket(
                            speaker,
                            sim.agent,
                            "Group Member",
                            "after msg",
                            fromGroup = true,
                            sessionId = groupId,
                        ),
                    )
                    eventually { session.chat.value.firstOrNull { it.text == "after msg" } }
                    val unread = eventually { session.conversationStore.unreadIn(groupId).takeIf { it == 1 } }
                    assertEquals(1, unread)
                } finally {
                    session.logout()
                    scope.cancel()
                }
            }
        }
}

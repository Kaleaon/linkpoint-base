package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.ChatKind
import app.linkpoint.core.mute.MuteEntry
import app.linkpoint.core.mute.MuteFlags
import app.linkpoint.core.mute.MuteType
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.ImDialog
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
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
 * U-18 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): inbound IMs accumulate unread counts per
 * conversation, the active conversation and mark-read hold them down,
 * typing indications (dialogs 41/42) drive the conversation store
 * without ever surfacing as chat or as a friendship offer, group
 * session traffic counts under its session id, a muted sender counts
 * for nothing, and the outbound typing sends carry the right dialog,
 * target and session id.
 */
class ConversationSessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val friend = Uuid(55L, 66L)
    private val stranger = Uuid(77L, 88L)
    private val group = Uuid(99L, 111L)
    private val pair = Messages.imSessionId(agent, friend)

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

    private fun sentPackets(socket: ScriptedSocket, id: Int) =
        socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

    /** An inbound ImprovedInstantMessage in template order. */
    private fun imPacket(seq: Int, from: Uuid, fromName: String, dialog: Int, imSession: Uuid, text: String, fromGroup: Boolean = false) =
        packet(seq, Msg.ImprovedInstantMessage, WireWriter()
            .uuid(from).uuid(sessionId)
            .bool(fromGroup).uuid(agent).u32(0).uuid(Uuid.ZERO).vec3(0f, 0f, 0f)
            .u8(0).u8(dialog).uuid(imSession).u32(0)
            .str1(fromName).str2(text).bin2(ByteArray(0))
            .u32(0)
            .toByteArray())

    @Test fun unreadTypingAndReadStateAcrossConversations() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        val session = ViewerSession(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope, circuitFactory = { _, _, _ -> circuit })
        var seq = 0
        socket.enqueue(
            packet(++seq, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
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
        val now = { System.currentTimeMillis() }

        // Two inbound IMs: the one-to-one conversation accrues unread.
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.MESSAGE_FROM_AGENT, pair, "hello"))
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.MESSAGE_FROM_AGENT, pair, "still there?"))
        await("unread accrues") { session.unreadCount(pair) == 2 }
        assertEquals(2, session.totalUnreadCount)

        // A typing start is state, not chat: no unread change, no chat
        // entry, and — the U-18 regression — no friendship offer.
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.START_TYPING, pair, ""))
        await("typing noted") { friend in session.conversationStore.typingIn(pair, now()) }
        assertEquals(2, session.unreadCount(pair))
        assertTrue(session.offers.value.isEmpty())
        assertFalse(session.chat.value.any { it.text.contains("friendship offer") })
        assertEquals(2, session.chat.value.count { it.kind == ChatKind.IM })

        // The next real message clears the typing indication and counts.
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.MESSAGE_FROM_AGENT, pair, "typed it"))
        await("message lands") { session.unreadCount(pair) == 3 }
        assertEquals(emptySet<Uuid>(), session.conversationStore.typingIn(pair, now()))

        // Typing stop clears an indication on its own.
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.START_TYPING, pair, ""))
        await("typing again") { friend in session.conversationStore.typingIn(pair, now()) }
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.STOP_TYPING, pair, ""))
        await("typing stopped") { session.conversationStore.typingIn(pair, now()).isEmpty() }

        // Opening the conversation reads it and holds new arrivals at zero…
        session.setActiveConversation(pair)
        assertEquals(0, session.unreadCount(pair))
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.MESSAGE_FROM_AGENT, pair, "while open"))
        await("active arrival delivered") { session.chat.value.any { it.text == "while open" } }
        assertEquals(0, session.unreadCount(pair))

        // …until the shell looks away; then mark-read clears it again.
        session.setActiveConversation(null)
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.MESSAGE_FROM_AGENT, pair, "missed you"))
        await("unread returns") { session.unreadCount(pair) == 1 }
        session.markConversationRead(pair)
        assertEquals(0, session.unreadCount(pair))

        // Group session traffic counts under the group id, and session
        // typing is tracked there too.
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.SESSION_SEND, group, "group hi", fromGroup = true))
        await("group unread") { session.unreadCount(group) == 1 }
        socket.enqueue(imPacket(++seq, friend, "Buddy Friend", ImDialog.START_TYPING, group, ""))
        await("group typing") { friend in session.conversationStore.typingIn(group, now()) }

        // A muted sender's IM never reaches the chat model, so it
        // counts for nothing either.
        session.muteStore.addOrUpdate(MuteEntry(MuteType.RESIDENT, stranger, "Stranger Danger", MuteFlags.ALL))
        val strangerPair = Messages.imSessionId(agent, stranger)
        socket.enqueue(imPacket(++seq, stranger, "Stranger Danger", ImDialog.MESSAGE_FROM_AGENT, strangerPair, "spam"))
        // Give the (non-)delivery a moment: the chat must not grow.
        Thread.sleep(300)
        assertEquals(0, session.unreadCount(strangerPair))
        assertFalse(session.chat.value.any { it.text == "spam" })

        // Outbound typing: P2P is addressed to the resident under the
        // pair session id; session typing is addressed to the session.
        socket.sent.clear()
        session.sendTyping(friend, typing = true)
        session.sendTyping(friend, typing = false)
        session.sendSessionTyping(group, typing = true)
        val sent = sentPackets(socket, Msg.ImprovedInstantMessage)
        assertEquals(3, sent.size)
        fun fields(p: app.linkpoint.core.net.Packet): List<Any> {
            val r = WireReader(p.body)
            r.uuid(); r.uuid()
            val fromGroupFlag = r.bool(); val to = r.uuid()
            r.u32(); r.uuid(); r.vec3(); r.u8()
            val dialog = r.u8(); val imSession = r.uuid()
            return listOf(fromGroupFlag, to, dialog, imSession)
        }
        assertEquals(listOf(false, friend, ImDialog.START_TYPING, pair), fields(sent[0]))
        assertEquals(listOf(false, friend, ImDialog.STOP_TYPING, pair), fields(sent[1]))
        assertEquals(listOf(false, group, ImDialog.START_TYPING, group), fields(sent[2]))
        // F247.1: every outbound typing packet carries the official
        // viewer's literal "typing" text (llimview.cpp's sendTypingState).
        fun textOf(p: app.linkpoint.core.net.Packet): String {
            val r = WireReader(p.body)
            r.uuid(); r.uuid(); r.bool(); r.uuid(); r.u32(); r.uuid(); r.vec3(); r.u8(); r.u8(); r.uuid(); r.u32(); r.str1()
            return r.str2()
        }
        assertEquals(listOf("typing", "typing", "typing"), sent.map { textOf(it) })

        scope.cancel()
    }
}

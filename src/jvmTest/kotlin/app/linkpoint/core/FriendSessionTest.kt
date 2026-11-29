package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.Buddy
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.FriendRights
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
 * U-16 end to end over a scripted socket (no real sockets — the standing
 * sandbox rule): the login buddy list seeds the friends model, a rights
 * grant goes out as GrantUserRights and only lands when the grid's
 * ChangeUserRights echo arrives, a friend's own grant updates the other
 * direction, presence notifications flip the online flag, and removal
 * works in both directions (ours by send, theirs by inbound packet).
 */
class FriendSessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val friendA = Uuid(55L, 66L)
    private val friendB = Uuid(77L, 88L)
    private val newcomer = Uuid(99L, 111L)
    private val stranger = Uuid(121L, 131L)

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

    @Test fun friendRemovalAndRightsEndToEnd() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        val session = ViewerSession(
            FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope,
            circuitFactory = { _, _, _ -> circuit },
        )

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
                message = "",
                buddies = listOf(
                    Buddy(friendA.toString(), FriendRights.SEE_ONLINE, FriendRights.SEE_ONLINE),
                    Buddy(friendB.toString(), FriendRights.ALL, FriendRights.NONE),
                ),
                inventoryRootId = null,
                mfaHash = null, raw = emptyMap(),
            ),
        )

        // The buddy list seeded the model with both rights directions.
        await("friends seeded") { session.friends.value.size == 2 }
        val a0 = session.friends.value.first { it.id == friendA }
        assertEquals(FriendRights.SEE_ONLINE, a0.rightsGiven)
        assertEquals(FriendRights.SEE_ONLINE, a0.rightsHas)
        val b0 = session.friends.value.first { it.id == friendB }
        assertEquals(FriendRights.ALL, b0.rightsGiven)
        assertEquals(FriendRights.NONE, b0.rightsHas)

        // Grant friendA map rights too: the packet goes out, but the local
        // copy waits for the grid's ChangeUserRights echo (no optimistic
        // update — LibreMetaverse's flow).
        session.setFriendRights(friendA, FriendRights.SEE_ONLINE or FriendRights.SEE_ON_MAP)
        val grants = sentPackets(socket, Msg.GrantUserRights)
        assertEquals(1, grants.size)
        val gr = WireReader(grants[0].body)
        assertEquals(agent, gr.uuid()); assertEquals(sessionId, gr.uuid())
        assertEquals(1, gr.u8()); assertEquals(friendA, gr.uuid()); assertEquals(3, gr.s32())
        assertEquals(FriendRights.SEE_ONLINE, session.friends.value.first { it.id == friendA }.rightsGiven)

        // The echo (granter = us, block names friendA) applies the change.
        socket.enqueue(
            packet(++seq, Msg.ChangeUserRights, WireWriter().uuid(agent).u8(1)
                .uuid(friendA).s32(3).toByteArray()),
        )
        await("echo applied") { session.friends.value.first { it.id == friendA }.rightsGiven == 3 }

        // friendB changes what we hold over them: granter = friendB, the
        // block names us, so friendB's rightsHas updates instead.
        socket.enqueue(
            packet(++seq, Msg.ChangeUserRights, WireWriter().uuid(friendB).u8(1)
                .uuid(agent).s32(5).toByteArray()),
        )
        await("their grant applied") { session.friends.value.first { it.id == friendB }.rightsHas == 5 }
        assertEquals(FriendRights.ALL, session.friends.value.first { it.id == friendB }.rightsGiven)

        // Presence notifications flip the online flag both ways.
        socket.enqueue(packet(++seq, Msg.OnlineNotification, WireWriter().u8(1).uuid(friendA).toByteArray()))
        await("friendA online") { session.friends.value.first { it.id == friendA }.online == true }
        socket.enqueue(packet(++seq, Msg.OfflineNotification, WireWriter().u8(1).uuid(friendA).toByteArray()))
        await("friendA offline") { session.friends.value.first { it.id == friendA }.online == false }

        // A friendship accepted over IM joins with the protocol's default
        // rights (see-online both ways) and online = true.
        fun im(dialog: Int, from: Uuid, name: String, text: String, sessionForIm: Uuid) =
            packet(++seq, Msg.ImprovedInstantMessage, WireWriter().uuid(from).uuid(sessionId)
                .bool(false).uuid(agent).u32(0).uuid(Uuid.ZERO).vec3(0f, 0f, 0f)
                .u8(0).u8(dialog).uuid(sessionForIm).u32(0).str1(name).str2(text).bin2(ByteArray(0)).toByteArray())
        socket.enqueue(im(39, newcomer, "New Resident", "accepted", Uuid(1L, 2L)))
        await("newcomer added") { session.friends.value.any { it.id == newcomer } }
        val n0 = session.friends.value.first { it.id == newcomer }
        assertEquals(true, n0.online)
        assertEquals(FriendRights.SEE_ONLINE, n0.rightsGiven)
        assertEquals(FriendRights.SEE_ONLINE, n0.rightsHas)

        // Removing a non-friend sends nothing.
        session.removeFriend(stranger)
        assertTrue(sentPackets(socket, Msg.TerminateFriendship).isEmpty())

        // Removing friendB sends TerminateFriendship and drops them locally.
        session.removeFriend(friendB)
        val terms = sentPackets(socket, Msg.TerminateFriendship)
        assertEquals(1, terms.size)
        val tr = WireReader(terms[0].body)
        assertEquals(agent, tr.uuid()); assertEquals(sessionId, tr.uuid()); assertEquals(friendB, tr.uuid())
        assertFalse(session.friends.value.any { it.id == friendB })

        // When friendA removes us, the inbound packet drops them here too,
        // with a system line saying so.
        socket.enqueue(
            packet(++seq, Msg.TerminateFriendship, WireWriter().uuid(agent).uuid(sessionId).uuid(friendA).toByteArray()),
        )
        await("friendA dropped") { session.friends.value.none { it.id == friendA } }
        await("removal announced") { session.chat.value.any { it.text.contains("removed you as a friend") } }

        scope.cancel()
    }
}

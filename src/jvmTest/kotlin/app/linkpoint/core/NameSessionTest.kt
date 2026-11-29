package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.Buddy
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-17 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): buddy names arrive over the UDP name reply
 * into the shared name cache, people searches round-trip by query id
 * and seed the cache, exact-name resolution and friend-by-name build
 * on them, and — with a seed capability served by a fake HTTP layer —
 * the GetDisplayNames cap resolves names without any UDP request.
 */
class NameSessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val friendA = Uuid(55L, 66L)
    private val friendB = Uuid(77L, 88L)
    private val stranger = Uuid(99L, 111L)
    private val newcomer = Uuid(121L, 131L)
    private val other = Uuid(141L, 151L)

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

    /** The (queryId, text, flags, start) of the [index]-th DirFindQuery sent so far. */
    private fun sentQuery(socket: ScriptedSocket, index: Int): List<Any> {
        val p = sentPackets(socket, Msg.DirFindQuery)[index]
        val r = WireReader(p.body)
        r.uuid(); r.uuid()
        return listOf(r.uuid(), r.str1(), r.u32(), r.s32())
    }

    private fun peopleReply(seq: Int, queryId: Uuid, vararg hits: Array<Any>) =
        packet(seq, Msg.DirPeopleReply, WireWriter().uuid(agent).uuid(queryId).u8(hits.size).apply {
            for (h in hits) {
                uuid(h[0] as Uuid).str1(h[1] as String).str1(h[2] as String).str1(h[3] as String)
                    .bool(h[4] as Boolean).s32(h[5] as Int)
            }
        }.toByteArray())

    private suspend fun connect(
        session: ViewerSession, socket: ScriptedSocket, seed: String = "", buddies: List<Buddy> = emptyList(),
    ) {
        socket.enqueue(
            packet(1, Msg.AgentMovementComplete, WireWriter().uuid(agent).uuid(sessionId)
                .vec3(128f, 128f, 30f).vec3(0f, 1f, 0f).u64(0L).toByteArray()),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(), sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(), circuitCode = 4242,
                simIp = "127.0.0.1", simPort = 9000, seedCapability = seed,
                firstName = "Linkpoint", lastName = "Tester", regionX = 0, regionY = 0,
                message = "", buddies = buddies,
                inventoryRootId = null, mfaHash = null, raw = emptyMap(),
            ),
        )
    }

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket, http: FakeHttp): ViewerSession {
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(http, scope, circuitFactory = { _, _, _ -> circuit })
    }

    @Test fun udpNamesSearchAndExactResolution() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) })
        connect(session, socket, buddies = listOf(Buddy(friendA.toString(), 1, 1)))
        var seq = 1

        // Our own name is cached from the login.
        assertEquals("Linkpoint Tester", session.nameOf(agent))

        // The buddy's name arrives over UUIDNameReply (asked for at
        // connect) and fills both the friend entry and the name cache.
        socket.enqueue(
            packet(++seq, Msg.UUIDNameReply, WireWriter().u8(1).uuid(friendA).str1("Buddy").str1("Friend").toByteArray()),
        )
        await("buddy named") { session.friends.value.firstOrNull()?.name == "Buddy Friend" }
        assertEquals("Buddy Friend", session.nameOf(friendA))

        // A people search round-trips under its query id; the wire
        // carries the trimmed text, the People flag and the page start.
        val search = scope.async { session.searchPeople("Linkpoint") }
        await("query sent") { sentPackets(socket, Msg.DirFindQuery).isNotEmpty() }
        val (queryId, text, flags, start) = sentQuery(socket, 0)
        assertEquals("Linkpoint", text); assertEquals(1L, flags); assertEquals(0, start)
        socket.enqueue(
            peopleReply(++seq, queryId as Uuid,
                arrayOf(friendB, "Linkpoint", "Friend", "", false, 0),
                arrayOf(stranger, "Linkpoint", "Tester", "Testers", false, 0)),
        )
        val hits = search.await()!!
        assertEquals(2, hits.size)
        assertEquals(friendB, hits[0].id); assertEquals("Linkpoint Friend", hits[0].fullName)
        assertEquals("Testers", hits[1].group)
        // Hits seed the name cache too.
        assertEquals("Linkpoint Tester", session.nameOf(stranger))

        // Exact resolution is served from the cache — no second query.
        assertEquals(friendB, session.findUuidByName("linkpoint friend"))
        assertEquals(1, sentPackets(socket, Msg.DirFindQuery).size)

        // A name nobody cached resolves through a fresh search.
        val find = scope.async { session.findUuidByName("New Person") }
        await("second query sent") { sentPackets(socket, Msg.DirFindQuery).size == 2 }
        val (queryId2, _, _, _) = sentQuery(socket, 1)
        socket.enqueue(peopleReply(++seq, queryId2 as Uuid, arrayOf(newcomer, "New", "Person", "", false, 0)))
        assertEquals(newcomer, find.await())

        // A page whose only hit is a *different* full name resolves to
        // null: partial matches are picker material, not an identity.
        val miss = scope.async { session.findUuidByName("Ghost Person") }
        await("third query sent") { sentPackets(socket, Msg.DirFindQuery).size == 3 }
        val (queryId3, _, _, _) = sentQuery(socket, 2)
        socket.enqueue(peopleReply(++seq, queryId3 as Uuid, arrayOf(other, "Ghost", "Personnel", "", false, 0)))
        assertNull(miss.await())

        scope.cancel()
    }

    @Test fun friendRequestByNameSendsTheOfferToTheResolvedId() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket, FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) })
        connect(session, socket)
        var seq = 1

        val send = scope.async { session.sendFriendRequestByName("Exact Person") }
        await("query sent") { sentPackets(socket, Msg.DirFindQuery).isNotEmpty() }
        val (queryId, _, _, _) = sentQuery(socket, 0)
        socket.enqueue(peopleReply(++seq, queryId as Uuid, arrayOf(newcomer, "Exact", "Person", "", false, 0)))
        assertTrue(send.await())

        val offers = sentPackets(socket, Msg.ImprovedInstantMessage)
        assertEquals(1, offers.size)
        val r = WireReader(offers[0].body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertFalse(r.bool()) // not from a group
        assertEquals(newcomer, r.uuid()) // ToAgentID: the resolved resident
        r.u32(); r.uuid(); r.vec3(); r.u8()
        assertEquals(38, r.u8()) // dialog: friendship offered

        // An unmatched name sends nothing and reports false.
        val before = sentPackets(socket, Msg.ImprovedInstantMessage).size
        val miss = scope.async { session.sendFriendRequestByName("Nobody Here") }
        await("second query sent") { sentPackets(socket, Msg.DirFindQuery).size == 2 }
        val (queryId2, _, _, _) = sentQuery(socket, 1)
        socket.enqueue(peopleReply(++seq, queryId2 as Uuid, arrayOf(other, "Nobody", "Hereford", "", false, 0)))
        assertFalse(miss.await())
        assertEquals(before, sentPackets(socket, Msg.ImprovedInstantMessage).size)

        scope.cancel()
    }

    @Test fun displayNamesCapResolvesWithoutUdp() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val namesXml = """
            <llsd><map><key>agents</key><array><map>
            <key>username</key><string>stranger.person</string>
            <key>display_name</key><string>Stranger P.</string>
            <key>legacy_first_name</key><string>Stranger</string>
            <key>legacy_last_name</key><string>Person</string>
            <key>id</key><uuid>$stranger</uuid>
            <key>is_display_name_default</key><boolean>false</boolean>
            </map></array></map></llsd>
        """.trimIndent()
        val http = FakeHttp { url, _ ->
            when {
                url == "http://seed" -> HttpResponse(
                    200,
                    Llsd.toXml(mapOf("EventQueueGet" to "http://eq", "GetDisplayNames" to "http://names")).encodeToByteArray(),
                )
                url == "http://eq" -> HttpResponse(404, ByteArray(0))
                url.startsWith("http://names") -> HttpResponse(200, namesXml.encodeToByteArray())
                else -> HttpResponse(200, ByteArray(0))
            }
        }
        val session = newSession(scope, socket, http)
        connect(session, socket, seed = "http://seed")
        await("caps arrived") { session.capabilities.value["GetDisplayNames"] == "http://names" }

        val resolved = session.resolveNames(listOf(stranger))
        val name = resolved[stranger]!!
        assertEquals("Stranger Person", name.fullName)
        assertEquals("Stranger P.", name.displayName)
        assertEquals("Stranger Person", session.nameOf(stranger))
        // The cap was queried in the documented shape, and no UDP name
        // request went out for the id at all.
        assertTrue(http.requests.any { it.first == "http://names?ids=$stranger" })
        assertTrue(sentPackets(socket, Msg.UUIDNameRequest).isEmpty())

        // A second resolve is a pure cache hit: no further cap traffic.
        val getsBefore = http.requests.count { it.first.startsWith("http://names") }
        assertEquals(name, session.resolveNames(listOf(stranger))[stranger])
        assertEquals(getsBefore, http.requests.count { it.first.startsWith("http://names") })

        scope.cancel()
    }
}

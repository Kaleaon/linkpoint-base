package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.directory.DirSearchStatus
import app.linkpoint.core.directory.EventCategory
import app.linkpoint.core.directory.ParcelCategory
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.names.DirFindFlags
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
 * U-25 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): places searches round-trip through
 * DirPlacesQuery/DirPlacesReply with the viewer's default flags,
 * events searches pack their query text and round-trip through
 * DirEventsReply, replies are correlated by query id (a stale reply
 * completes nothing), pagination rides QueryStart with the 101st
 * hit as the more-pages signal, and every completed page lands in
 * the session's directory store.
 */
class DirectorySessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val parcelA = Uuid(55L, 66L)
    private val parcelB = Uuid(77L, 88L)
    private val owner = Uuid(99L, 111L)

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

    private fun placesReply(seq: Int, queryId: Uuid, status: Int, vararg hits: Array<Any>) =
        packet(seq, Msg.DirPlacesReply, WireWriter().uuid(agent).u8(1).uuid(queryId).u8(hits.size).apply {
            for (h in hits) {
                uuid(h[0] as Uuid).str1(h[1] as String).bool(h[2] as Boolean).bool(h[3] as Boolean).f32(h[4] as Float)
            }
        }.u8(1).s32(status).toByteArray())

    private fun eventsReply(seq: Int, queryId: Uuid, status: Int, vararg hits: Array<Any>) =
        packet(seq, Msg.DirEventsReply, WireWriter().uuid(agent).uuid(queryId).u8(hits.size).apply {
            for (h in hits) {
                uuid(h[0] as Uuid).str1(h[1] as String).u32((h[2] as Long)).str1(h[3] as String)
                    .u32((h[4] as Long)).s32(h[5] as Int)
            }
        }.u8(1).s32(status).toByteArray())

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

    @Test fun placesSearchRoundTripsAndPublishes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        connect(session, socket)
        var seq = 1

        val search = scope.async { session.searchPlaces("park") }
        await("places query sent") { sentPackets(socket, Msg.DirPlacesQuery).isNotEmpty() }
        val sent = sentPackets(socket, Msg.DirPlacesQuery)[0]
        val r = WireReader(sent.body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        val queryId = r.uuid()
        assertEquals("park", r.str1())
        assertEquals(
            (DirFindFlags.DWELL_SORT or DirFindFlags.INCLUDE_ALL_MATURITIES).toLong(),
            r.u32(),
        )
        assertEquals(0xFF, r.u8()) // Category: Any
        assertEquals("", r.str1()) // SimName
        assertEquals(0, r.s32())

        socket.enqueue(
            placesReply(++seq, queryId, 0,
                arrayOf(parcelA, "Central Park", false, false, 55.5f),
                arrayOf(parcelB, "Sale Lot", true, false, 1.25f)),
        )
        val page = search.await()!!
        assertEquals(queryId, page.queryId)
        assertEquals(0, page.queryStart)
        assertEquals(0, page.status)
        assertFalse(page.hasMore)
        assertEquals(2, page.hits.size)
        assertEquals(parcelA, page.hits[0].parcelId)
        assertEquals("Central Park", page.hits[0].name)
        assertEquals(55.5f, page.hits[0].dwell)
        assertTrue(page.hits[1].forSale)
        // The same page is the store's places page.
        assertEquals(page, session.directoryStore.placesPage.value)

        scope.cancel()
    }

    @Test fun placesSearchPagesForwardWithTheExtraHitAsMoreSignal() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        connect(session, socket)
        var seq = 1

        val search = scope.async { session.searchPlaces("land", queryStart = 100, category = ParcelCategory.RESIDENTIAL) }
        await("places query sent") { sentPackets(socket, Msg.DirPlacesQuery).isNotEmpty() }
        val r = WireReader(sentPackets(socket, Msg.DirPlacesQuery)[0].body)
        r.uuid(); r.uuid()
        val queryId = r.uuid()
        r.str1(); r.u32()
        assertEquals(ParcelCategory.RESIDENTIAL, r.u8())
        r.str1()
        assertEquals(100, r.s32()) // QueryStart rides through

        // 101 hits: a full page plus the more-pages signal hit. A
        // raw 101-hit packet would overflow the circuit's receive
        // buffer — real simulators split such replies and send
        // them zerocoded (OpenSim splits at 1000 bytes), so the
        // reply goes out zerocoded with compact hits, the shape a
        // grid actually puts on the wire.
        val hits = Array(101) { i -> arrayOf<Any>(Uuid(0L, 1000L + i), "", false, false, 0f) }
        val body = WireWriter().uuid(agent).u8(1).uuid(queryId).u8(hits.size).apply {
            for (h in hits) {
                uuid(h[0] as Uuid).str1(h[1] as String).bool(h[2] as Boolean).bool(h[3] as Boolean).f32(h[4] as Float)
            }
        }.u8(1).s32(0).toByteArray()
        socket.enqueue(PacketCodec.encodeZeroCoded(++seq, PacketFlags.RELIABLE, Msg.DirPlacesReply, body))
        val page = search.await()!!
        assertEquals(101, page.hits.size)
        assertEquals(Uuid(0L, 1000L), page.hits.first().parcelId)
        assertEquals(Uuid(0L, 1100L), page.hits.last().parcelId)
        assertTrue(page.hasMore)
        assertEquals(100, page.queryStart)

        scope.cancel()
    }

    @Test fun stalePlacesReplyCompletesNothing() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        connect(session, socket)
        var seq = 1

        val search = scope.async { session.searchPlaces("park") }
        await("places query sent") { sentPackets(socket, Msg.DirPlacesQuery).isNotEmpty() }
        val r = WireReader(sentPackets(socket, Msg.DirPlacesQuery)[0].body)
        r.uuid(); r.uuid()
        val queryId = r.uuid()

        // A reply under some other query id — an old search's answer
        // arriving late — is dropped whole: the search stays
        // outstanding and the store stays empty.
        socket.enqueue(placesReply(++seq, Uuid(4242L, 4343L), 0, arrayOf(parcelA, "Stale", false, false, 0f)))
        Thread.sleep(250)
        assertFalse(search.isCompleted)
        assertNull(session.directoryStore.placesPage.value)

        socket.enqueue(placesReply(++seq, queryId, 0, arrayOf(parcelB, "Fresh", false, false, 2f)))
        val page = search.await()!!
        assertEquals(1, page.hits.size)
        assertEquals("Fresh", page.hits[0].name)

        scope.cancel()
    }

    @Test fun eventsSearchPacksTheQueryAndRoundTrips() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        connect(session, socket)
        var seq = 1

        val search = scope.async { session.searchEvents("jazz", day = "1", category = EventCategory.LIVE_MUSIC) }
        await("events query sent") { sentPackets(socket, Msg.DirFindQuery).isNotEmpty() }
        val r = WireReader(sentPackets(socket, Msg.DirFindQuery)[0].body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        val queryId = r.uuid()
        assertEquals("1|20|jazz", r.str1()) // "<day>|<category>|<text>"
        assertEquals(
            (DirFindFlags.DATE_EVENTS or DirFindFlags.INCLUDE_ALL_MATURITIES).toLong(),
            r.u32(),
        )
        assertEquals(0, r.s32())

        socket.enqueue(
            eventsReply(++seq, queryId, 0,
                arrayOf(owner, "Jazz Night", 777L, "11/30 7:00 PM", 1761000000L, 1)),
        )
        val page = search.await()!!
        assertEquals(1, page.hits.size)
        val hit = page.hits[0]
        assertEquals(owner, hit.ownerId)
        assertEquals("Jazz Night", hit.name)
        assertEquals(777L, hit.eventId)
        assertEquals("11/30 7:00 PM", hit.date)
        assertEquals(1761000000L, hit.unixTime)
        assertEquals(1, hit.flags)
        assertEquals(page, session.directoryStore.eventsPage.value)

        scope.cancel()
    }

    @Test fun eventsSearchDefaultsToUpcomingAndCarriesTheReplyStatus() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        connect(session, socket)
        var seq = 1

        val search = scope.async { session.searchEvents("") }
        await("events query sent") { sentPackets(socket, Msg.DirFindQuery).isNotEmpty() }
        val r = WireReader(sentPackets(socket, Msg.DirFindQuery)[0].body)
        r.uuid(); r.uuid()
        val queryId = r.uuid()
        assertEquals("u|0|", r.str1()) // upcoming, all categories, no text

        // Nobody matched: an empty page is a real answer (not null),
        // and its status says why.
        socket.enqueue(eventsReply(++seq, queryId, DirSearchStatus.FOUND_NONE))
        val page = search.await()!!
        assertTrue(page.hits.isEmpty())
        assertEquals(DirSearchStatus.FOUND_NONE, page.status)
        assertFalse(page.hasMore)

        scope.cancel()
    }

    @Test fun peopleSearchPublishesItsPageToTheDirectoryStore() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        connect(session, socket)
        var seq = 1

        val search = scope.async { session.searchPeople("Linkpoint") }
        await("people query sent") { sentPackets(socket, Msg.DirFindQuery).isNotEmpty() }
        val r = WireReader(sentPackets(socket, Msg.DirFindQuery)[0].body)
        r.uuid(); r.uuid()
        val queryId = r.uuid()
        socket.enqueue(
            packet(++seq, Msg.DirPeopleReply, WireWriter().uuid(agent).uuid(queryId).u8(1)
                .uuid(owner).str1("Linkpoint").str1("Friend").str1("").bool(false).s32(0).toByteArray()),
        )
        val hits = search.await()!!
        assertEquals(1, hits.size)
        val page = session.directoryStore.peoplePage.value!!
        assertEquals(queryId, page.queryId)
        assertEquals(hits, page.hits)
        assertEquals(0, page.status)

        scope.cancel()
    }
}

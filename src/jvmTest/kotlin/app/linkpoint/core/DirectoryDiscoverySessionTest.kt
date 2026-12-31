package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.directory.ClassifiedCategory
import app.linkpoint.core.directory.ClassifiedQueryFlags
import app.linkpoint.core.directory.LandSearchType
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.names.DirFindFlags
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.SimEvent
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class DirectoryDiscoverySessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val parcelA = Uuid(55L, 66L)
    private val parcelB = Uuid(77L, 88L)
    private val owner = Uuid(99L, 111L)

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
            val next = if (closed) null else queue.poll()
            if (next == null) {
                if (!closed) Thread.sleep(2)
                return null
            }
            val size = minOf(next.size, buffer.size)
            next.copyInto(buffer, endIndex = size)
            return ReceivedDatagram(size, remoteHost, remotePort)
        }

        override fun close() {
            closed = true
        }
    }

    private fun await(
        what: String,
        cond: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 10_000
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

    private fun sentPackets(
        socket: ScriptedSocket,
        id: Int,
    ) = socket.sent.map { PacketCodec.decode(it) }.filter { it.messageId == id }

    private suspend fun connect(
        session: ViewerSession,
        socket: ScriptedSocket,
    ) {
        socket.enqueue(
            packet(
                1,
                Msg.AgentMovementComplete,
                WireWriter()
                    .uuid(agent)
                    .uuid(sessionId)
                    .vec3(128f, 128f, 30f)
                    .vec3(0f, 1f, 0f)
                    .u64(0L)
                    .toByteArray(),
            ),
        )
        session.connect(
            LoginResult(
                agentId = agent.toString(),
                sessionId = sessionId.toString(),
                secureSessionId = sessionId.toString(),
                circuitCode = 4242,
                simIp = "127.0.0.1",
                simPort = 9000,
                seedCapability = "",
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
    }

    private fun newSession(
        scope: CoroutineScope,
        socket: ScriptedSocket,
    ): ViewerSession {
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(
            FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
            scope,
            circuitFactory = { _, _, _ -> circuit },
        )
    }

    @Test fun groupsSearchRoundTripAndPublish() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)
            val groupId = Uuid(201L, 202L)
            val groupsSearch = scope.async { session.searchGroups("builders") }
            await("groups query sent") { sentPackets(socket, Msg.DirFindQuery).isNotEmpty() }
            val gr = WireReader(sentPackets(socket, Msg.DirFindQuery)[0].body)
            gr.uuid()
            gr.uuid()
            val groupsQueryId = gr.uuid()
            assertEquals("builders", gr.str1())
            assertEquals((DirFindFlags.GROUPS or DirFindFlags.INCLUDE_ALL_MATURITIES).toLong(), gr.u32())
            socket.enqueue(
                packet(
                    2,
                    Msg.DirGroupsReply,
                    WireWriter()
                        .uuid(agent)
                        .uuid(groupsQueryId)
                        .u8(1)
                        .uuid(groupId)
                        .str1("Bay City Builders")
                        .s32(180)
                        .f32(5.5f)
                        .toByteArray(),
                ),
            )
            val groupsPage = groupsSearch.await()!!
            assertEquals(1, groupsPage.hits.size)
            assertEquals("Bay City Builders", groupsPage.hits[0].groupName)
            assertEquals(groupsPage, session.directoryStore.groupsPage.value)
            scope.cancel()
        }

    @Test fun classifiedsSearchRoundTripAndPublish() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)
            val classifiedId = Uuid(301L, 302L)
            val classifiedsSearch =
                scope.async { session.searchClassifieds("outfit", category = ClassifiedCategory.SHOPPING) }
            await("classifieds query sent") { sentPackets(socket, Msg.DirClassifiedQuery).isNotEmpty() }
            val cr = WireReader(sentPackets(socket, Msg.DirClassifiedQuery)[0].body)
            cr.uuid()
            cr.uuid()
            val classifiedQueryId = cr.uuid()
            assertEquals("outfit", cr.str1())
            assertEquals(ClassifiedQueryFlags.INCLUDE_ALL_MATURITIES.toLong(), cr.u32())
            assertEquals(ClassifiedCategory.SHOPPING.toLong(), cr.u32())
            socket.enqueue(
                packet(
                    2,
                    Msg.DirClassifiedReply,
                    WireWriter()
                        .uuid(agent)
                        .uuid(classifiedQueryId)
                        .u8(1)
                        .uuid(classifiedId)
                        .str1("Cyberpunk Outfitters")
                        .u8(ClassifiedQueryFlags.INC_PG)
                        .u32(1700000000L)
                        .u32(1730000000L)
                        .s32(100)
                        .u8(1)
                        .s32(0)
                        .toByteArray(),
                ),
            )
            val classifiedsPage = classifiedsSearch.await()!!
            assertEquals(1, classifiedsPage.hits.size)
            assertEquals("Cyberpunk Outfitters", classifiedsPage.hits[0].name)
            assertEquals(classifiedsPage, session.directoryStore.classifiedsPage.value)
            scope.cancel()
        }

    @Test fun landSearchUdpRoundTripAndPublish() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)
            val landSearch =
                scope.async { session.searchLand(searchType = LandSearchType.MAINLAND, price = 4000, area = 1024) }
            await("land query sent") { sentPackets(socket, Msg.DirLandQuery).isNotEmpty() }
            val lr = WireReader(sentPackets(socket, Msg.DirLandQuery)[0].body)
            lr.uuid()
            lr.uuid()
            val landQueryId = lr.uuid()
            socket.enqueue(
                packet(
                    2,
                    Msg.DirLandReply,
                    WireWriter()
                        .uuid(agent)
                        .uuid(landQueryId)
                        .u8(1)
                        .uuid(parcelA)
                        .str1("Mainland Waterfront")
                        .bool(false)
                        .bool(true)
                        .s32(3500)
                        .s32(1024)
                        .toByteArray(),
                ),
            )
            val landPage = landSearch.await()!!
            assertEquals(1, landPage.hits.size)
            assertEquals("Mainland Waterfront", landPage.hits[0].name)
            assertEquals(landPage, session.directoryStore.landPage.value)
            scope.cancel()
        }

    @Test fun landSearchEventQueueRoundTripAndPublish() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)
            val eqLandSearch = scope.async { session.searchLand(queryStart = 100) }
            await("land query sent") { sentPackets(socket, Msg.DirLandQuery).isNotEmpty() }
            val lr = WireReader(sentPackets(socket, Msg.DirLandQuery)[0].body)
            lr.uuid()
            lr.uuid()
            val eqLandQueryId = lr.uuid()
            session.ctx.dispatch.onEvent(
                SimEvent(
                    "DirLandReply",
                    mapOf(
                        "QueryData" to listOf(mapOf("QueryID" to eqLandQueryId)),
                        "QueryReplies" to
                            listOf(
                                mapOf(
                                    "ParcelID" to parcelB,
                                    "Name" to "Estate Beachfront",
                                    "Auction" to false,
                                    "ForSale" to true,
                                    "SalePrice" to 6200,
                                    "ActualArea" to 4096,
                                ),
                            ),
                    ),
                ),
            )
            val eqLandPage = eqLandSearch.await()!!
            assertEquals(1, eqLandPage.hits.size)
            assertEquals(parcelB, eqLandPage.hits[0].parcelId)
            assertEquals("Estate Beachfront", eqLandPage.hits[0].name)
            scope.cancel()
        }

    @Test fun parcelInfoHydrationRoundTrip() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)
            val parcelReq = scope.async { session.requestParcelInfo(parcelA) }
            await("parcel info request sent") { sentPackets(socket, Msg.ParcelInfoRequest).isNotEmpty() }
            socket.enqueue(
                packet(
                    2,
                    Msg.ParcelInfoReply,
                    WireWriter()
                        .uuid(agent)
                        .uuid(parcelA)
                        .uuid(owner)
                        .str1("Ahern Hub")
                        .str1("Welcome area")
                        .s32(2048)
                        .s32(2048)
                        .u8(0)
                        .f32(256128f)
                        .f32(256128f)
                        .f32(25f)
                        .str1("Ahern")
                        .uuid(Uuid.ZERO)
                        .f32(45f)
                        .s32(0)
                        .s32(0)
                        .toByteArray(),
                ),
            )
            val parcelInfo = parcelReq.await()!!
            assertEquals("Ahern Hub", parcelInfo.name)
            assertEquals("Welcome area", parcelInfo.desc)
            scope.cancel()
        }

    @Test fun eventInfoHydrationRoundTrip() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)
            val eventReq = scope.async { session.requestEventInfo(555L) }
            await("event info request sent") { sentPackets(socket, Msg.EventInfoRequest).isNotEmpty() }
            socket.enqueue(
                packet(
                    2,
                    Msg.EventInfoReply,
                    WireWriter()
                        .uuid(agent)
                        .u32(555L)
                        .str1("Host")
                        .str1("Gallery Opening")
                        .str1("Arts")
                        .str2("Live art showcase")
                        .str1("12/31 6:00 PM")
                        .u32(1767204000L)
                        .u32(60L)
                        .u32(0L)
                        .u32(0L)
                        .str1("Da Boom")
                        .f64(256100.0)
                        .f64(256100.0)
                        .f64(30.0)
                        .u32(0L)
                        .toByteArray(),
                ),
            )
            val eventInfo = eventReq.await()!!
            assertEquals("Gallery Opening", eventInfo.name)
            assertEquals(60, eventInfo.duration)
            scope.cancel()
        }

    @Test fun directoryAndInspectorTimeoutCleansUpWaiters() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)
            session.ctx.directoryTimeoutMs = 50L
            assertNull(session.searchGroups("timeout"))
            assertNull(session.searchClassifieds("timeout"))
            assertNull(session.searchLand())
            assertNull(session.requestParcelInfo(parcelB))
            assertNull(session.requestEventInfo(999L))
            assertNull(session.requestGroupProfileAsync(Uuid(1L, 9L), timeoutMs = 50L))
            assertNull(session.joinGroupAsync(Uuid(1L, 9L), timeoutMs = 50L))
            assertTrue(
                session.ctx.groupsWaits
                    .valuesSnapshot()
                    .isEmpty(),
            )
            assertTrue(
                session.ctx.directoryClassifiedsWaits
                    .valuesSnapshot()
                    .isEmpty(),
            )
            assertTrue(
                session.ctx.landWaits
                    .valuesSnapshot()
                    .isEmpty(),
            )
            assertTrue(
                session.ctx.parcelInfoWaits
                    .valuesSnapshot()
                    .isEmpty(),
            )
            assertTrue(
                session.ctx.eventInfoWaits
                    .valuesSnapshot()
                    .isEmpty(),
            )
            assertTrue(
                session.ctx.groupProfileWaits
                    .valuesSnapshot()
                    .isEmpty(),
            )
            assertTrue(
                session.ctx.joinGroupWaits
                    .valuesSnapshot()
                    .isEmpty(),
            )
            scope.cancel()
        }

    @Test fun disconnectCancelsPendingDirectoryWaiters() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket)
            session.ctx.directoryTimeoutMs = 8_000L
            val pendingGroup = scope.async { session.searchGroups("pending") }
            await("pending groups query sent") { sentPackets(socket, Msg.DirFindQuery).isNotEmpty() }
            session.ctx.connection.teardown()
            await("disconnect cancels waiter") { pendingGroup.isCompleted }
            assertTrue(
                session.ctx.groupsWaits
                    .valuesSnapshot()
                    .isEmpty(),
            )
            scope.cancel()
        }
}

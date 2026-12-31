package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.ParcelFlags
import app.linkpoint.core.model.ParcelInfo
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ParcelTransactionsSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val group = Uuid(55L, 66L)
    private val owner = Uuid(77L, 88L)
    private val covenantId = Uuid(99L, 111L)

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54322
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9001
        val sent = CopyOnWriteArrayList<ByteArray>()
        private val queue = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()

        @Volatile
        private var closed = false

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
            val len = minOf(next.size, buffer.size)
            next.copyInto(buffer, endIndex = len)
            return ReceivedDatagram(len, remoteHost, remotePort)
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
                circuitCode = 4243,
                simIp = "127.0.0.1",
                simPort = 9001,
                seedCapability = "",
                firstName = "Linkpoint",
                lastName = "LandTester",
                regionX = 0,
                regionY = 0,
                message = "",
                buddies = emptyList(),
                inventoryRootId = null,
                mfaHash = null,
                raw = emptyMap(),
            ),
        )
        await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
        socket.sent.clear()
    }

    private fun newSession(
        scope: CoroutineScope,
        socket: ScriptedSocket,
    ): ViewerSession {
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9001), socket)
        return ViewerSession(
            FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
            scope,
            circuitFactory = { _, _, _ -> circuit },
        )
    }

    @Test
    fun buyParcelDeedAndAbandonEndToEnd() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket)

                // Group buy without groupId is rejected locally
                assertFalse(
                    session.buyParcel(
                        localId = 12,
                        forGroup = true,
                        groupId = null,
                        removeContribution = false,
                        parcelArea = 512,
                        parcelPrice = 1000,
                    ),
                )
                assertTrue(sentPackets(socket, Msg.ParcelBuy).isEmpty())

                // Valid group buy transmits ParcelBuy (Low 213)
                assertTrue(
                    session.buyParcel(
                        localId = 12,
                        forGroup = true,
                        groupId = group,
                        removeContribution = true,
                        parcelArea = 512,
                        parcelPrice = 1000,
                    ),
                )
                await("ParcelBuy packet") { sentPackets(socket, Msg.ParcelBuy).isNotEmpty() }
                val buyReader = WireReader(sentPackets(socket, Msg.ParcelBuy).first().body)
                assertEquals(agent, buyReader.uuid())
                assertEquals(sessionId, buyReader.uuid())
                assertEquals(group, buyReader.uuid())
                assertTrue(buyReader.bool())
                assertTrue(buyReader.bool())
                assertEquals(12, buyReader.s32())
                assertTrue(buyReader.bool())
                assertEquals(1000, buyReader.s32())
                assertEquals(512, buyReader.s32())

                // Deed to group rejects Uuid.ZERO and sends ParcelDeedToGroup (Low 207) when valid
                assertFalse(session.deedParcelToGroup(12, Uuid.ZERO, true))
                assertTrue(session.deedParcelToGroup(12, group, true))
                await("ParcelDeedToGroup packet") { sentPackets(socket, Msg.ParcelDeedToGroup).isNotEmpty() }

                // Abandon sends ParcelRelease (Low 212)
                assertTrue(session.abandonParcel(12))
                await("ParcelRelease packet") { sentPackets(socket, Msg.ParcelRelease).isNotEmpty() }
            } finally {
                session.logout()
                scope.cancel()
            }
        }

    @Test
    fun requestEstateCovenantResolvesReply() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket)

                val covenantDeferred =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        session.requestEstateCovenant(timeoutMs = 5_000L)
                    }
                await("EstateCovenantRequest packet") { sentPackets(socket, Msg.EstateCovenantRequest).isNotEmpty() }
                socket.enqueue(
                    packet(
                        2,
                        Msg.EstateCovenantReply,
                        WireWriter()
                            .uuid(covenantId)
                            .u32(1_735_689_600L)
                            .str1("Bay City")
                            .uuid(owner)
                            .toByteArray(),
                    ),
                )
                val info = covenantDeferred.await()
                assertNotNull(info)
                assertEquals(covenantId, info!!.covenantId)
                assertEquals(1_735_689_600L, info.covenantTimestamp)
                assertEquals("Bay City", info.estateName)
                assertEquals(owner, info.estateOwnerId)
            } finally {
                session.logout()
                scope.cancel()
            }
        }

    @Test
    fun buyParcelPassValidatesBalanceAndPassEligibilityBeforeTransmitting() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            try {
                connect(session, socket)

                // Set current parcel without USE_PASS_LIST -> rejected locally
                session.ctx._parcel.value =
                    ParcelInfo(
                        localId = 7,
                        name = "Private Club",
                        description = "",
                        areaSqm = 512,
                        ownerId = owner,
                        maxPrims = 117,
                        totalPrims = 40,
                        musicUrl = "",
                        mediaUrl = "",
                        parcelFlags = 0,
                        passPrice = 100,
                        passHours = 2f,
                    )
                session.ctx._balance.value = 500
                assertFalse(session.buyParcelPass(7))
                assertTrue(sentPackets(socket, Msg.ParcelBuyPass).isEmpty())

                // Enable pass list, but insufficient L$ balance -> rejected locally
                session.ctx._parcel.value =
                    session.ctx._parcel.value!!.copy(
                        parcelFlags = ParcelFlags.USE_PASS_LIST,
                    )
                session.ctx._balance.value = 50
                assertFalse(session.buyParcelPass(7))
                assertTrue(sentPackets(socket, Msg.ParcelBuyPass).isEmpty())

                // Sufficient balance -> sends ParcelBuyPass (Low 206) and requests balance refresh
                session.ctx._balance.value = 250
                assertTrue(session.buyParcelPass(7))
                await("ParcelBuyPass packet") { sentPackets(socket, Msg.ParcelBuyPass).isNotEmpty() }
                await("MoneyBalanceRequest refresh") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
                val r = WireReader(sentPackets(socket, Msg.ParcelBuyPass).first().body)
                assertEquals(agent, r.uuid())
                assertEquals(sessionId, r.uuid())
                assertEquals(7, r.s32())
                assertEquals(0, r.remaining)
            } finally {
                session.logout()
                scope.cancel()
            }
        }
}

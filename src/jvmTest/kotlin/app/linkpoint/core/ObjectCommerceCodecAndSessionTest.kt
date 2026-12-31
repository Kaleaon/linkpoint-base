package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.BuyObjectResult
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.ObjectPayPriceInfo
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class ObjectCommerceCodecAndSessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val objectId = Uuid(55L, 66L)
    private val rootFolderId = Uuid(77L, 88L)
    private val objectsFolderId = Uuid(99L, 100L)
    private val receivedItemsFolderId = Uuid(101L, 102L)
    private val explicitCategoryId = Uuid(103L, 104L)

    private class ScriptedSocket : UdpSocket {
        override val localPort = 54322
        override val remoteHost = "127.0.0.1"
        override val remotePort = 9000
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
            var result: ReceivedDatagram? = null
            if (!closed) {
                val next = queue.poll()
                if (next == null) {
                    Thread.sleep(2)
                } else {
                    val count = minOf(next.size, buffer.size)
                    next.copyInto(buffer, endIndex = count)
                    result = ReceivedDatagram(count, remoteHost, remotePort)
                }
            }
            return result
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
        folders: List<InventoryFolder> =
            listOf(
                InventoryFolder(rootFolderId, null, "My Inventory", 8, 1),
                InventoryFolder(objectsFolderId, rootFolderId, "Objects", 6, 1),
                InventoryFolder(receivedItemsFolderId, rootFolderId, "Received Items", 50, 1),
            ),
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
                lastName = "Buyer",
                regionX = 0,
                regionY = 0,
                message = "",
                buddies = emptyList(),
                inventoryRootId = rootFolderId.toString(),
                inventorySkeleton = folders,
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
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(
            FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) },
            scope,
            circuitFactory = { _, _, _ -> circuit },
        )
    }

    private fun payPriceReplyPacket(
        seq: Int,
        objId: Uuid,
        defaultPrice: Int,
        buttons: List<Int>,
    ): ByteArray {
        val w = WireWriter().uuid(objId).s32(defaultPrice).u8(buttons.size)
        for (btn in buttons) w.s32(btn)
        return packet(seq, Msg.PayPriceReply, w.toByteArray())
    }

    private fun balanceReplyPacket(
        seq: Int,
        balance: Int,
    ): ByteArray {
        val w =
            WireWriter()
                .uuid(agent)
                .uuid(Uuid.ZERO)
                .bool(true)
                .s32(balance)
                .s32(0)
                .s32(0)
                .str1("")
        return packet(seq, Msg.MoneyBalanceReply, w.toByteArray())
    }

    @Test
    fun `ObjectBuy codec packs Low 102 wire layout matching message template`() {
        val groupId = Uuid(201L, 202L)
        val out =
            Messages.objectBuy(
                agentId = agent,
                sessionId = sessionId,
                localId = 123_456L,
                saleType = 2,
                salePrice = 399,
                categoryId = objectsFolderId,
                groupId = groupId,
            )
        assertEquals(Msg.ObjectBuy, out.id)
        assertTrue(out.reliable)

        val r = WireReader(out.body)
        assertEquals(agent, r.uuid())
        assertEquals(sessionId, r.uuid())
        assertEquals(groupId, r.uuid())
        assertEquals(objectsFolderId, r.uuid())
        assertEquals(1, r.u8())
        assertEquals(123_456L, r.u32())
        assertEquals(2, r.u8())
        assertEquals(399, r.s32())
        assertEquals(0, r.remaining)
    }

    @Test
    fun `RequestPayPrice and PayPriceReply codecs round-trip including PAY_HIDE and PAY_DEFAULT`() {
        val req = Messages.requestPayPrice(objectId)
        assertEquals(Msg.RequestPayPrice, req.id)
        assertTrue(req.reliable)
        val reqReader = WireReader(req.body)
        assertEquals(objectId, reqReader.uuid())
        assertEquals(0, reqReader.remaining)

        val body =
            WireWriter()
                .uuid(objectId)
                .s32(-1)
                .u8(4)
                .s32(25)
                .s32(-2)
                .s32(100)
                .s32(-1)
                .toByteArray()
        val parsed = Messages.parse(Msg.PayPriceReply, body)
        assertEquals(Incoming.PayPriceReply(objectId, -1, listOf(25, -2, 100, -1)), parsed)

        // Truncated button block pads missing entries with PAY_DEFAULT (-2).
        val truncated =
            WireWriter()
                .uuid(objectId)
                .s32(50)
                .u8(2)
                .s32(10)
                .toByteArray()
        val parsedTruncated = Messages.parse(Msg.PayPriceReply, truncated)
        assertEquals(Incoming.PayPriceReply(objectId, 50, listOf(10, -2)), parsedTruncated)
    }

    @Test
    fun `requestObjectPayPrice awaits reply, caches result, times out cleanly, and clears on disconnect`() =
        runBlocking(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val socket = ScriptedSocket()
                val session = newSession(scope, socket)
                assertFalse(session.requestObjectPayPriceAsync(objectId))
                assertNull(session.cachedObjectPayPrice(objectId))

                connect(session, socket)

                // Awaiting without a reply times out cleanly and returns null.
                val timedOut = session.requestObjectPayPrice(objectId, timeoutMs = 40L)
                assertNull(timedOut)
                assertEquals(1, sentPackets(socket, Msg.RequestPayPrice).size)
                socket.sent.clear()

                // Awaiting with a reply returns and caches ObjectPayPriceInfo.
                val deferred = async { session.requestObjectPayPrice(objectId, timeoutMs = 2_000L) }
                await("RequestPayPrice sent") { sentPackets(socket, Msg.RequestPayPrice).isNotEmpty() }
                socket.enqueue(payPriceReplyPacket(2, objectId, 75, listOf(10, 25, 50, -1)))
                val info = deferred.await()
                assertEquals(ObjectPayPriceInfo(objectId, 75, listOf(10, 25, 50, -1)), info)
                assertEquals(info, session.cachedObjectPayPrice(objectId))

                // Pending waiter is cancelled and cache cleared on disconnect.
                val pendingObj = Uuid(301L, 302L)
                val pendingDeferred = async { session.requestObjectPayPrice(pendingObj, timeoutMs = 5_000L) }
                await("second RequestPayPrice sent") { sentPackets(socket, Msg.RequestPayPrice).size >= 2 }

                session.logout()
                assertNull(session.cachedObjectPayPrice(objectId))
                val pendingResult =
                    try {
                        pendingDeferred.await()
                    } catch (_: CancellationException) {
                        null
                    }
                assertNull(pendingResult)
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `buyObjectAsync validates, resolves folders, sends once, and refreshes balance`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val socket = ScriptedSocket()
                val session = newSession(scope, socket)

                // Disconnected returns Disconnected without sending packets.
                assertEquals(BuyObjectResult.Disconnected, session.buyObjectAsync(42L, 2, 100))
                assertTrue(socket.sent.isEmpty())

                connect(session, socket)

                // Seed balance = 250 L$.
                socket.enqueue(balanceReplyPacket(2, 250))
                await("balance updated") { session.balance.value == 250 }
                socket.sent.clear()

                // Invalid saleType or negative price rejected before sending UDP bytes.
                assertTrue(session.buyObjectAsync(42L, 0, 100) is BuyObjectResult.InvalidSale)
                assertTrue(session.buyObjectAsync(42L, 4, 100) is BuyObjectResult.InvalidSale)
                assertTrue(session.buyObjectAsync(42L, 2, -1) is BuyObjectResult.InvalidSale)
                assertTrue(session.buyObjectAsync(0L, 2, 10) is BuyObjectResult.InvalidSale)
                assertTrue(socket.sent.isEmpty())

                // Insufficient balance rejected before sending UDP bytes.
                assertEquals(
                    BuyObjectResult.InsufficientBalance(balance = 250, price = 500),
                    session.buyObjectAsync(42L, 2, 500),
                )
                assertTrue(socket.sent.isEmpty())

                // Copy (2) resolves Objects folder, sends exactly 1 ObjectBuy + 1 MoneyBalanceRequest.
                val copyResult = session.buyObjectAsync(localId = 42L, saleType = 2, salePrice = 100)
                assertEquals(BuyObjectResult.Sent(objectsFolderId), copyResult)
                val copyBuys = sentPackets(socket, Msg.ObjectBuy)
                assertEquals(1, copyBuys.size)
                assertEquals(1, sentPackets(socket, Msg.MoneyBalanceRequest).size)
                val copyReader = WireReader(copyBuys.single().body)
                assertEquals(agent, copyReader.uuid())
                assertEquals(sessionId, copyReader.uuid())
                assertEquals(Uuid.ZERO, copyReader.uuid())
                assertEquals(objectsFolderId, copyReader.uuid())
                assertEquals(1, copyReader.u8())
                assertEquals(42L, copyReader.u32())
                assertEquals(2, copyReader.u8())
                assertEquals(100, copyReader.s32())
                socket.sent.clear()

                // Original (1) with explicit categoryId uses the caller's folder.
                val origResult =
                    session.buyObjectAsync(
                        localId = 43L,
                        saleType = 1,
                        salePrice = 0,
                        categoryId = explicitCategoryId,
                    )
                assertEquals(BuyObjectResult.Sent(explicitCategoryId), origResult)
                assertEquals(1, sentPackets(socket, Msg.ObjectBuy).size)
                assertEquals(1, sentPackets(socket, Msg.MoneyBalanceRequest).size)
                socket.sent.clear()

                // Contents (3) creates a new subfolder under Received Items and sends ObjectBuy to that folder.
                val contentsResult = session.buyObjectAsync(localId = 44L, saleType = 3, salePrice = 50)
                assertTrue(contentsResult is BuyObjectResult.Sent)
                val createdFolderId = (contentsResult as BuyObjectResult.Sent).destinationFolderId
                assertNotEquals(Uuid.ZERO, createdFolderId)
                assertNotEquals(receivedItemsFolderId, createdFolderId)
                assertEquals(1, sentPackets(socket, Msg.CreateInventoryFolder).size)
                assertEquals(1, sentPackets(socket, Msg.ObjectBuy).size)
                assertEquals(1, sentPackets(socket, Msg.MoneyBalanceRequest).size)
            } finally {
                scope.cancel()
            }
        }
}

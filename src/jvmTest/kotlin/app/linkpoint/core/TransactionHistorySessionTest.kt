package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.money.MoneyTransactionType
import app.linkpoint.core.net.Circuit
import app.linkpoint.core.net.Endpoint
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.PacketCodec
import app.linkpoint.core.net.PacketFlags
import app.linkpoint.core.net.ReceivedDatagram
import app.linkpoint.core.net.UdpSocket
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
 * U-21 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): the MoneyBalanceReply confirmations a
 * session observes land in `transactionHistory` from our side of
 * the books — an incoming payment as a credit with the balance the
 * reply carried, our own payment as a debit, a refusal recorded
 * with its status and the unchanged balance — while a pure balance
 * update records nothing.
 */
class TransactionHistorySessionTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val friend = Uuid(55L, 66L)
    private val tid = Uuid(123L, 456L)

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
        await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
        socket.sent.clear()
    }

    private fun newSession(scope: CoroutineScope, socket: ScriptedSocket): ViewerSession {
        val circuit = Circuit(scope, Endpoint("127.0.0.1", 9000), socket)
        return ViewerSession(FakeHttp { _, _ -> HttpResponse(200, ByteArray(0)) }, scope, circuitFactory = { _, _, _ -> circuit })
    }

    /** A MoneyBalanceReply packet in template order; [txnType] < 0 omits the TransactionInfo block. */
    private fun balanceReply(
        seq: Int, success: Boolean, balance: Int, description: String = "",
        txnType: Int = -1, src: Uuid = Uuid.ZERO, dst: Uuid = Uuid.ZERO, amount: Int = 0, item: String = "",
    ): ByteArray {
        val w = WireWriter().uuid(agent).uuid(tid).bool(success).s32(balance).s32(0).s32(0).str1(description)
        if (txnType >= 0) w.s32(txnType).uuid(src).bool(false).uuid(dst).bool(false).s32(amount).str1(item)
        return packet(seq, Msg.MoneyBalanceReply, w.toByteArray())
    }

    @Test fun observedTransactionsLandInTheLedgerFromOurSide() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        connect(session, socket)
        var seq = 1

        // A pure balance update (both transaction ids null) moves
        // the balance and records nothing.
        socket.enqueue(balanceReply(++seq, success = true, balance = 500, txnType = 0))
        await("balance set") { session.balance.value == 500 }
        Thread.sleep(200)
        assertTrue(session.transactionHistory.entries.value.isEmpty())

        // The friend paid us L$250 rent: a credit entry carrying the
        // balance the confirming reply reported.
        socket.enqueue(balanceReply(++seq, success = true, balance = 750, txnType = MoneyTransactionType.GIFT.code, src = friend, dst = agent, amount = 250, item = "rent"))
        await("credit recorded") { session.transactionHistory.entries.value.size == 1 }
        val credit = session.transactionHistory.entries.value[0]
        assertTrue(credit.incoming)
        assertEquals(250, credit.signedAmount)
        assertEquals(friend, credit.counterpartId)
        assertEquals(750, credit.balanceAfter)
        assertEquals("rent", credit.description)
        assertTrue(credit.success)

        // Our own L$100 gift confirms: a debit on top of the ledger,
        // and the totals see both settled movements.
        socket.enqueue(balanceReply(++seq, success = true, balance = 650, txnType = MoneyTransactionType.GIFT.code, src = agent, dst = friend, amount = 100, item = "thanks"))
        await("debit recorded") { session.transactionHistory.entries.value.size == 2 }
        val debit = session.transactionHistory.entries.value[0]
        assertFalse(debit.incoming)
        assertEquals(-100, debit.signedAmount)
        assertEquals(friend, debit.counterpartId)
        assertEquals(650, debit.balanceAfter)
        val totals = session.transactionHistory.totals()
        assertEquals(250, totals.earned)
        assertEquals(100, totals.spent)
        assertEquals(150, totals.net)
        assertEquals(2, totals.count)

        scope.cancel()
    }

    @Test fun refusedPaymentIsRecordedWithTheUnchangedBalance() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val socket = ScriptedSocket()
        val session = newSession(scope, socket)
        connect(session, socket)
        var seq = 1

        socket.enqueue(balanceReply(++seq, success = true, balance = 500, txnType = 0))
        await("balance set") { session.balance.value == 500 }

        socket.enqueue(
            balanceReply(
                ++seq, success = false, balance = 500, description = "insufficient funds",
                txnType = MoneyTransactionType.GIFT.code, src = agent, dst = friend, amount = 9999,
            ),
        )
        await("refusal recorded") { session.transactionHistory.entries.value.size == 1 }
        val refusal = session.transactionHistory.entries.value[0]
        assertFalse(refusal.success)
        assertFalse(refusal.incoming)
        assertEquals(-9999, refusal.signedAmount)
        assertEquals(500, refusal.balanceAfter) // unchanged — the refusal moved nothing
        assertEquals(500, session.balance.value)
        // …and the totals ignore it: no money moved.
        assertEquals(0, session.transactionHistory.totals().count)

        scope.cancel()
    }
}

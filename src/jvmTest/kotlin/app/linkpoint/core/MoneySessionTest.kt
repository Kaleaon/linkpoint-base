package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.money.MoneyTransactionType
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * U-20 end to end over a scripted socket (no real sockets — the
 * standing sandbox rule): paying sends exactly one
 * MoneyTransferRequest in the viewer's `give_money` shape, bad
 * calls are refused before a byte is sent, and the grid's answer —
 * a MoneyBalanceReply with a TransactionInfo block — moves the
 * balance and lands on `moneyTransactions`; a refused payment
 * moves nothing but is still reported.
 */
class MoneySessionTest {
    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val friend = Uuid(55L, 66L)
    private val group = Uuid(77L, 88L)
    private val obj = Uuid(99L, 111L)
    private val tid = Uuid(123L, 456L)

    /** The MoneyData fields of a sent transfer, read back in template order. */
    private data class SentTransfer(
        val dest: Uuid,
        val flags: Int,
        val amount: Int,
        val type: Int,
        val description: String,
    )

    private fun readTransfer(body: ByteArray): SentTransfer {
        val r = WireReader(body)
        assertEquals(agent, r.uuid())
        assertEquals(sessionId, r.uuid()) // AgentData
        assertEquals(agent, r.uuid()) // SourceID
        val dest = r.uuid()
        val flags = r.u8()
        val amount = r.s32()
        assertEquals(0, r.u8())
        assertEquals(0, r.u8()) // AggregatePerm fields: AP_EMPTY
        val type = r.s32()
        val desc = r.str1()
        assertEquals(0, r.remaining)
        return SentTransfer(dest, flags, amount, type, desc)
    }

    /** A MoneyBalanceReply packet in template order; [txnType] < 0 omits the TransactionInfo block. */
    private fun balanceReply(
        seq: Int,
        success: Boolean,
        balance: Int,
        description: String = "",
        txnType: Int = -1,
        src: Uuid = Uuid.ZERO,
        dst: Uuid = Uuid.ZERO,
        amount: Int = 0,
        item: String = "",
    ): ByteArray {
        val w =
            WireWriter()
                .uuid(agent)
                .uuid(tid)
                .bool(success)
                .s32(balance)
                .s32(0)
                .s32(0)
                .str1(description)
        if (txnType >= 0) {
            w
                .s32(txnType)
                .uuid(src)
                .bool(false)
                .uuid(dst)
                .bool(false)
                .s32(amount)
                .str1(item)
        }
        return packet(seq, Msg.MoneyBalanceReply, w.toByteArray())
    }

    @Test fun payResidentSendsExactlyOneGiftTransfer() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket, agent, sessionId)
            // The session asks for its balance on entering the region;
            // that send is the "we are connected" signal for these tests.
            await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
            socket.sent.clear()

            session.payResident(friend, 250, "thanks")
            await("transfer sent") { sentPackets(socket, Msg.MoneyTransferRequest).isNotEmpty() }
            Thread.sleep(200)
            val sent = sentPackets(socket, Msg.MoneyTransferRequest)
            assertEquals(1, sent.size) // sent once — a payment is never retried by the core
            val t = readTransfer(sent[0].body)
            assertEquals(friend, t.dest)
            assertEquals(0, t.flags)
            assertEquals(250, t.amount)
            assertEquals(MoneyTransactionType.GIFT.code, t.type)
            assertEquals("thanks", t.description)
            scope.cancel()
        }

    @Test fun paymentValidationRefusesBadCallsBeforeSending() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket, agent, sessionId)
            // The session asks for its balance on entering the region;
            // that send is the "we are connected" signal for these tests.
            await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
            socket.sent.clear()

            assertThrows(IllegalArgumentException::class.java) { session.payResident(friend, 0) }
            assertThrows(IllegalArgumentException::class.java) { session.payResident(friend, -5) }
            assertThrows(IllegalArgumentException::class.java) { session.payResident(Uuid.ZERO, 10) }
            assertThrows(IllegalArgumentException::class.java) { session.payObject(Uuid.ZERO, 10, "Vendor") }
            Thread.sleep(200)
            assertTrue(sentPackets(socket, Msg.MoneyTransferRequest).isEmpty())
            scope.cancel()
        }

    @Test fun payObjectAndPayGroupCarryTheirShapes() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket, agent, sessionId)
            // The session asks for its balance on entering the region;
            // that send is the "we are connected" signal for these tests.
            await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
            socket.sent.clear()

            session.payObject(obj, 40, "Vendor")
            session.payGroup(group, 60)
            await("both transfers sent") { sentPackets(socket, Msg.MoneyTransferRequest).size == 2 }
            val (objectPay, groupPay) = sentPackets(socket, Msg.MoneyTransferRequest).map { readTransfer(it.body) }
            assertEquals(obj, objectPay.dest)
            assertEquals(MoneyTransactionType.PAY_OBJECT.code, objectPay.type)
            assertEquals(0, objectPay.flags)
            assertEquals("Vendor", objectPay.description) // the object's name rides as the description
            assertEquals(group, groupPay.dest)
            assertEquals(MoneyTransactionType.GIFT.code, groupPay.type)
            assertEquals(2, groupPay.flags) // DestGroup — the only wire difference from a resident gift
            scope.cancel()
        }

    @Test fun balanceReplyConfirmsAndEmits() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket, agent, sessionId)
            // The session asks for its balance on entering the region;
            // that send is the "we are connected" signal for these tests.
            await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
            socket.sent.clear()
            var seq = 1
            val emissions = CopyOnWriteArrayList<app.linkpoint.core.money.MoneyTransaction>()
            val collector =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.moneyTransactions.collect { emissions.add(it) }
                }

            // The friend paid us L$250 rent: balance moves, transaction lands.
            socket.enqueue(
                balanceReply(
                    ++seq,
                    success = true,
                    balance = 750,
                    txnType = MoneyTransactionType.GIFT.code,
                    src = friend,
                    dst = agent,
                    amount = 250,
                    item = "rent",
                ),
            )
            await("balance updated") { session.balance.value == 750 }
            await("transaction emitted") { emissions.size == 1 }
            val txn = emissions[0]
            assertTrue(txn.success)
            assertEquals(MoneyTransactionType.GIFT, txn.type)
            assertEquals(friend, txn.sourceId)
            assertEquals(agent, txn.destId)
            assertEquals(250, txn.amount)
            assertEquals("rent", txn.itemDescription)

            collector.cancel()
            scope.cancel()
        }

    @Test fun failedReplyKeepsTheBalanceAndStillEmits() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val socket = ScriptedSocket()
            val session = newSession(scope, socket)
            connect(session, socket, agent, sessionId)
            // The session asks for its balance on entering the region;
            // that send is the "we are connected" signal for these tests.
            await("connect-time balance request") { sentPackets(socket, Msg.MoneyBalanceRequest).isNotEmpty() }
            socket.sent.clear()
            var seq = 1
            val emissions = CopyOnWriteArrayList<app.linkpoint.core.money.MoneyTransaction>()
            val collector =
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    session.moneyTransactions.collect { emissions.add(it) }
                }

            // A pure balance update (both transaction ids null) moves the
            // balance and emits nothing.
            socket.enqueue(balanceReply(++seq, success = true, balance = 500, txnType = 0))
            await("balance set") { session.balance.value == 500 }
            Thread.sleep(200)
            assertTrue(emissions.isEmpty())

            // A refused payment: success=false, balance unchanged, and
            // the refusal is still reported on the flow.
            socket.enqueue(
                balanceReply(
                    ++seq,
                    success = false,
                    balance = 500,
                    description = "insufficient funds",
                    txnType = MoneyTransactionType.GIFT.code,
                    src = agent,
                    dst = friend,
                    amount = 9999,
                    item = "",
                ),
            )
            await("refusal emitted") { emissions.size == 1 }
            assertFalse(emissions[0].success)
            assertEquals(9999, emissions[0].amount)
            assertEquals(500, session.balance.value)

            collector.cancel()
            scope.cancel()
        }
}

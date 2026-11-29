package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.money.MoneyTransaction
import app.linkpoint.core.money.MoneyTransactionType
import app.linkpoint.core.money.TransactionFlags
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-20 money codecs: MoneyTransferRequest (Low 311) built field by
 * field in message_template.msg's MoneyData order — the shape the
 * official viewer's `give_money` (llviewermessage.cpp) sends and
 * LibreMetaverse's GiveMoney matches — and MoneyBalanceReply
 * (Low 314) parsed including its TransactionInfo block, the payment
 * confirmation (server 1.40 / viewer 2.1 shape, read by the viewer's
 * `process_money_balance_reply_extended`). Transaction-type and flag
 * values are lltransactiontypes.h / lltransactionflags.cpp as
 * mirrored by LibreMetaverse.
 */
class MoneyCodecTest {

    private val agent = Uuid(101L, 202L)
    private val session = Uuid(303L, 404L)
    private val other = Uuid(505L, 606L)
    private val tid = Uuid(707L, 808L)

    @Test fun transactionTypeAndFlagValuesAreTheProtocolValues() {
        assertEquals(0, MoneyTransactionType.NONE.code)
        assertEquals(5000, MoneyTransactionType.OBJECT_SALE.code)
        assertEquals(5001, MoneyTransactionType.GIFT.code)
        assertEquals(5008, MoneyTransactionType.PAY_OBJECT.code)
        assertEquals(1101, MoneyTransactionType.UPLOAD_CHARGE.code)
        assertEquals(MoneyTransactionType.GIFT, MoneyTransactionType.fromCode(5001))
        assertEquals(MoneyTransactionType.PAY_OBJECT, MoneyTransactionType.fromCode(5008))
        assertNull(MoneyTransactionType.fromCode(424242))
        assertEquals(0, TransactionFlags.NONE)
        assertEquals(1, TransactionFlags.SOURCE_GROUP)
        assertEquals(2, TransactionFlags.DEST_GROUP)
        assertEquals(4, TransactionFlags.OWNER_GROUP)
        assertEquals(8, TransactionFlags.SIMULTANEOUS_CONTRIBUTION)
        assertEquals(16, TransactionFlags.CONTRIBUTION_REMOVAL)
        assertTrue(TransactionFlags.isDestGroup(TransactionFlags.DEST_GROUP))
        assertFalse(TransactionFlags.isDestGroup(TransactionFlags.NONE))
    }

    @Test fun transferRequestBuildsTheTemplateShape() {
        val out = Messages.moneyTransferRequest(
            agent, session, other, 250,
            MoneyTransactionType.GIFT.code, TransactionFlags.NONE, "thanks",
        )
        assertEquals(Msg.MoneyTransferRequest, out.id)
        assertTrue(out.reliable) // the viewer sends it reliable
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(session, r.uuid()) // AgentData
        assertEquals(agent, r.uuid()) // SourceID: the payer is the agent itself
        assertEquals(other, r.uuid()) // DestID
        assertEquals(0, r.u8()) // Flags
        assertEquals(250, r.s32()) // Amount
        assertEquals(0, r.u8()) // AggregatePermNextOwner: AP_EMPTY
        assertEquals(0, r.u8()) // AggregatePermInventory: AP_EMPTY
        assertEquals(5001, r.s32()) // TransactionType: Gift
        assertEquals("thanks", r.str1()) // Description
        assertEquals(0, r.remaining)
    }

    @Test fun groupGiftDiffersOnlyInTheDestGroupFlag() {
        val plain = Messages.moneyTransferRequest(agent, session, other, 10, MoneyTransactionType.GIFT.code, TransactionFlags.NONE, "")
        val group = Messages.moneyTransferRequest(agent, session, other, 10, MoneyTransactionType.GIFT.code, TransactionFlags.DEST_GROUP, "")
        assertEquals(plain.body.size, group.body.size)
        val diffs = plain.body.indices.filter { plain.body[it] != group.body[it] }
        assertEquals(1, diffs.size) // exactly the Flags byte
    }

    /** A MoneyBalanceReply body in template order, with or without its TransactionInfo block. */
    private fun balanceReplyBody(success: Boolean, balance: Int, withInfo: Boolean): ByteArray {
        val w = WireWriter()
            .uuid(agent).uuid(tid)
            .bool(success).s32(balance).s32(0).s32(0)
            .str1(if (success) "" else "insufficient funds")
        if (withInfo) {
            w.s32(MoneyTransactionType.GIFT.code)
                .uuid(other).bool(false) // SourceID: the friend paid us
                .uuid(agent).bool(false) // DestID: us
                .s32(250).str1("rent")
        }
        return w.toByteArray()
    }

    @Test fun balanceReplyParsesItsTransactionInfo() {
        val parsed = Messages.parse(Msg.MoneyBalanceReply, balanceReplyBody(success = true, balance = 750, withInfo = true))
        val m = parsed as Incoming.MoneyBalance
        assertEquals(750, m.balance)
        assertTrue(m.success)
        assertEquals(tid, m.transactionId)
        val txn = m.transaction!!
        assertEquals(MoneyTransactionType.GIFT, txn.type)
        assertEquals(other, txn.sourceId)
        assertFalse(txn.isSourceGroup)
        assertEquals(agent, txn.destId)
        assertFalse(txn.isDestGroup)
        assertEquals(250, txn.amount)
        assertEquals("rent", txn.itemDescription)
        assertTrue(txn.success)
        assertFalse(txn.isPureBalanceUpdate)
    }

    @Test fun balanceReplyWithoutTransactionInfoStillParses() {
        val parsed = Messages.parse(Msg.MoneyBalanceReply, balanceReplyBody(success = false, balance = 12, withInfo = false))
        val m = parsed as Incoming.MoneyBalance
        assertEquals(12, m.balance)
        assertFalse(m.success)
        assertEquals("insufficient funds", m.description)
        assertEquals(tid, m.transactionId)
        assertNull(m.transaction)
    }

    @Test fun pureBalanceUpdateNeedsBothIdsNull() {
        val pure = MoneyTransaction(0, Uuid.ZERO, false, Uuid.ZERO, false, 0, "", true)
        assertTrue(pure.isPureBalanceUpdate)
        val real = MoneyTransaction(MoneyTransactionType.GIFT.code, other, false, agent, false, 1, "", true)
        assertFalse(real.isPureBalanceUpdate)
    }
}

package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.money.MoneyTransaction
import app.linkpoint.core.money.MoneyTransactionType
import app.linkpoint.core.money.TransactionHistorySource
import app.linkpoint.core.money.TransactionHistoryStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-21: the transaction-history ledger's own arithmetic — direction
 * and signed amounts from our side of the books, counterpart and
 * group flags, newest-first order, the query filters the
 * Transactions screen maps onto, totals over settled entries only,
 * and the external-ingest path for records obtained outside the
 * viewer protocol.
 */
class TransactionHistoryStoreTest {

    private val agent = Uuid(11L, 22L)
    private val friend = Uuid(55L, 66L)
    private val group = Uuid(77L, 88L)
    private val vendor = Uuid(99L, 111L)

    private fun txn(
        type: Int, src: Uuid, srcGroup: Boolean = false, dst: Uuid, dstGroup: Boolean = false,
        amount: Int, item: String = "", success: Boolean = true,
    ) = MoneyTransaction(type, src, srcGroup, dst, dstGroup, amount, item, success)

    @Test fun outgoingPaymentIsADebitAgainstTheCounterpart() {
        val store = TransactionHistoryStore()
        val e = store.record(
            txn(MoneyTransactionType.GIFT.code, agent, dst = friend, amount = 250, item = "thanks"),
            agent, balanceAfter = 750, atEpochMs = 1_000,
        )
        assertFalse(e.incoming)
        assertEquals(-250, e.signedAmount)
        assertEquals(friend, e.counterpartId)
        assertFalse(e.counterpartIsGroup)
        assertEquals(750, e.balanceAfter)
        assertEquals(1_000L, e.atEpochMs)
        assertEquals(MoneyTransactionType.GIFT, e.type)
        assertEquals("thanks", e.description)
        assertTrue(e.success)
        assertEquals(TransactionHistorySource.SESSION, e.source)
        assertEquals(listOf(e), store.entries.value)
    }

    @Test fun incomingPaymentIsACreditFromTheCounterpart() {
        val store = TransactionHistoryStore()
        val e = store.record(
            txn(MoneyTransactionType.OBJECT_SALE.code, vendor, dst = agent, amount = 1200, item = "Roof Kit"),
            agent, balanceAfter = 1950, atEpochMs = 2_000,
        )
        assertTrue(e.incoming)
        assertEquals(1200, e.signedAmount)
        assertEquals(vendor, e.counterpartId)
        assertEquals(MoneyTransactionType.OBJECT_SALE, e.type)
    }

    @Test fun groupCounterpartCarriesItsGroupFlag() {
        val store = TransactionHistoryStore()
        val paid = store.record(
            txn(MoneyTransactionType.GIFT.code, agent, dst = group, dstGroup = true, amount = 99),
            agent, balanceAfter = null, atEpochMs = 1,
        )
        assertEquals(group, paid.counterpartId)
        assertTrue(paid.counterpartIsGroup)
        val dividend = store.record(
            txn(MoneyTransactionType.GROUP_DIVIDEND.code, group, srcGroup = true, dst = agent, amount = 12),
            agent, balanceAfter = null, atEpochMs = 2,
        )
        assertTrue(dividend.incoming)
        assertTrue(dividend.counterpartIsGroup)
    }

    @Test fun entriesAreNewestFirst() {
        val store = TransactionHistoryStore()
        store.record(txn(MoneyTransactionType.GIFT.code, agent, dst = friend, amount = 1), agent, null, 100)
        store.record(txn(MoneyTransactionType.GIFT.code, friend, dst = agent, amount = 2), agent, null, 200)
        store.record(txn(MoneyTransactionType.GIFT.code, agent, dst = vendor, amount = 3), agent, null, 300)
        assertEquals(listOf(3, 2, 1), store.entries.value.map { it.transaction.amount })
    }

    @Test fun queryFiltersByDirectionCounterpartAndRange() {
        val store = TransactionHistoryStore()
        store.record(txn(MoneyTransactionType.GIFT.code, agent, dst = friend, amount = 10), agent, null, 100)
        store.record(txn(MoneyTransactionType.GIFT.code, friend, dst = agent, amount = 20), agent, null, 200)
        store.record(txn(MoneyTransactionType.PAY_OBJECT.code, agent, dst = vendor, amount = 30), agent, null, 300)

        assertEquals(2, store.query(incoming = false).size)
        assertEquals(1, store.query(incoming = true).size)
        assertEquals(3, store.query().size)
        assertEquals(listOf(20), store.query(counterpartId = friend, incoming = true).map { it.transaction.amount })
        assertEquals(listOf(30, 20), store.query(sinceMs = 200).map { it.transaction.amount })
        assertEquals(listOf(20, 10), store.query(untilMs = 200).map { it.transaction.amount })
        assertEquals(listOf(20), store.query(sinceMs = 150, untilMs = 250).map { it.transaction.amount })
        assertTrue(store.query(counterpartId = group).isEmpty())
    }

    @Test fun totalsSumSettledEntriesOnly() {
        val store = TransactionHistoryStore()
        store.record(txn(MoneyTransactionType.OBJECT_SALE.code, vendor, dst = agent, amount = 1200), agent, null, 100)
        store.record(txn(MoneyTransactionType.GIFT.code, agent, dst = friend, amount = 250), agent, null, 200)
        // A refused payment is listed but moves no money and no totals.
        store.record(txn(MoneyTransactionType.GIFT.code, agent, dst = friend, amount = 9999, success = false), agent, null, 300)
        store.record(txn(MoneyTransactionType.UPLOAD_CHARGE.code, agent, dst = Uuid.ZERO, amount = 10), agent, null, 400)

        val all = store.totals()
        assertEquals(1200, all.earned)
        assertEquals(260, all.spent)
        assertEquals(940, all.net)
        assertEquals(3, all.count)
        assertEquals(4, store.entries.value.size) // the refusal is still a ledger row

        val ranged = store.totals(sinceMs = 150, untilMs = 350)
        assertEquals(0, ranged.earned)
        assertEquals(250, ranged.spent)
        assertEquals(1, ranged.count)
    }

    @Test fun externalEntriesAreForcedExternalAndStayNewestFirst() {
        val store = TransactionHistoryStore()
        val sessionEntry = store.record(
            txn(MoneyTransactionType.GIFT.code, friend, dst = agent, amount = 5), agent, 100, 500,
        )
        val older = sessionEntry.copy(
            transaction = txn(MoneyTransactionType.GIFT.code, agent, dst = friend, amount = 7),
            incoming = false, signedAmount = -7, atEpochMs = 300,
            source = TransactionHistorySource.SESSION, // a shell cannot mint session rows
        )
        store.addExternal(older)
        assertEquals(listOf(500L, 300L), store.entries.value.map { it.atEpochMs })
        assertEquals(TransactionHistorySource.EXTERNAL, store.entries.value[1].source)
        assertEquals(TransactionHistorySource.SESSION, store.entries.value[0].source)
    }

    @Test fun clearEmptiesTheLedger() {
        val store = TransactionHistoryStore()
        store.record(txn(MoneyTransactionType.GIFT.code, agent, dst = friend, amount = 1), agent, null, 1)
        store.clear()
        assertTrue(store.entries.value.isEmpty())
        assertEquals(0, store.totals().count)
    }
}

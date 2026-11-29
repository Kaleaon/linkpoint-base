package app.linkpoint.core.money

import app.linkpoint.base.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Where a [TransactionHistoryEntry] came from. */
enum class TransactionHistorySource {
    /** Observed live by this session, in a MoneyBalanceReply's TransactionInfo block. */
    SESSION,

    /**
     * Supplied by the shell from outside the viewer protocol (see
     * [TransactionHistoryStore.addExternal]).
     */
    EXTERNAL,
}

/**
 * One row of the Transactions screen's ledger (design §14 U-21): a
 * [MoneyTransaction] placed on our side of the books.
 *
 * [incoming] is true when the money came to us (we are the
 * transaction's destination); [signedAmount] is the amount from our
 * point of view — positive when we gained, negative when we paid.
 * [counterpartId] is the other party (the source when incoming, the
 * destination when outgoing) and [counterpartIsGroup] its group flag
 * from the transaction's own flag bits. [balanceAfter] is the balance
 * the confirming reply carried — our balance once this transaction
 * settled, or the unchanged balance when it was refused; null when no
 * balance was known (only possible for [TransactionHistorySource.EXTERNAL]
 * records). [atEpochMs] is when the entry was observed: a
 * MoneyBalanceReply carries no transaction time of its own, so a
 * session entry is stamped with its arrival, never with an invented
 * grid time.
 */
data class TransactionHistoryEntry(
    val transaction: MoneyTransaction,
    val incoming: Boolean,
    val counterpartId: Uuid,
    val counterpartIsGroup: Boolean,
    val signedAmount: Int,
    val balanceAfter: Int?,
    val atEpochMs: Long,
    val source: TransactionHistorySource = TransactionHistorySource.SESSION,
) {
    /** The named transaction type, or null for a code this build does not know. */
    val type: MoneyTransactionType? get() = transaction.type

    /** The transaction's description (a payment memo, an object's name, a fee label). */
    val description: String get() = transaction.itemDescription

    /** Whether the grid settled the transaction (false = refused, balance unchanged). */
    val success: Boolean get() = transaction.success
}

/**
 * Earned / spent / count over a ledger slice (design §14 U-21) —
 * the Transactions screen's summary strip. Only settled
 * ([TransactionHistoryEntry.success]) entries move money, so only
 * they are summed; refused entries stay visible in the list with
 * their status but never reach the totals.
 */
data class TransactionHistoryTotals(val earned: Int, val spent: Int, val count: Int) {
    val net: Int get() = earned - spent
}

/**
 * The transaction-history ledger (design §14 U-21) — the data source
 * behind the Transactions screen.
 *
 * WHY A SESSION LEDGER: the viewer protocol serves no transaction
 * history, on any grid. There is no UDP message for it in
 * message_template.msg and no capability for it in LibreMetaverse's
 * cap list; the official viewer ships no history surface at all (its
 * main menu has no history item — fetched and read this session) and
 * full history exists only on the account website, behind a web
 * login the viewer never performs programmatically; OpenSim's money
 * module keeps no history and serves no route either. The one
 * in-viewer precedent is Firestorm's money tracker: a session-local
 * list fed by the MoneyBalanceReply confirmations a session observes
 * — exactly the [app.linkpoint.core.ViewerSession.moneyTransactions]
 * flow U-20 added. This store is that ledger, kept in the core so
 * every shell renders the same books.
 *
 * Coverage, stated plainly: the ledger holds what this session has
 * observed since login — payments we made or received and every
 * other balance-affecting transaction the grid confirmed to us
 * (fees, stipends, sales) — and nothing from before login. That is a
 * protocol limit, not a backlog item: there is no request a viewer
 * can send that returns older rows. Shells that obtain older records
 * outside the viewer protocol (for example a future verified parser
 * for the account website's export) merge them through
 * [addExternal]; no website format is parsed here, because none
 * could be verified against a primary source — the website needs an
 * authenticated web session, and this core does not invent wire
 * formats.
 *
 * Entries are observations, newest first. Circuit-level duplicate
 * suppression means a retransmitted reply is recorded once; two
 * genuinely separate transactions with identical fields are two
 * entries, as they should be. Pure balance updates (both ids null —
 * the viewer's rule) are not transactions and are never recorded;
 * the session filters them before they reach the store.
 */
class TransactionHistoryStore {

    private val _entries = MutableStateFlow<List<TransactionHistoryEntry>>(emptyList())

    /** Every recorded entry, newest first. */
    val entries: StateFlow<List<TransactionHistoryEntry>> = _entries

    /**
     * Record a transaction this session observed, from our side of
     * the books: [agentId] decides direction and counterpart,
     * [balanceAfter] is the balance the confirming reply left us
     * with (null when none was known), [atEpochMs] the observation
     * time. Returns the entry as recorded.
     */
    fun record(transaction: MoneyTransaction, agentId: Uuid, balanceAfter: Int?, atEpochMs: Long): TransactionHistoryEntry {
        val incoming = transaction.destId == agentId
        val entry = TransactionHistoryEntry(
            transaction = transaction,
            incoming = incoming,
            counterpartId = if (incoming) transaction.sourceId else transaction.destId,
            counterpartIsGroup = if (incoming) transaction.isSourceGroup else transaction.isDestGroup,
            signedAmount = when {
                incoming -> transaction.amount
                transaction.sourceId == agentId -> -transaction.amount
                // A transaction neither to nor from us (not producible
                // by our own balance replies; external data merged
                // out of band can look like this): recorded unsigned,
                // from the destination's side, rather than dropped.
                else -> transaction.amount
            },
            balanceAfter = balanceAfter,
            atEpochMs = atEpochMs,
        )
        _entries.update { listOf(entry) + it }
        return entry
    }

    /**
     * Merge a record the shell obtained outside the viewer protocol.
     * The entry's [TransactionHistoryEntry.source] is forced to
     * [TransactionHistorySource.EXTERNAL] — a shell cannot mint
     * session observations. The merged list stays newest-first by
     * [TransactionHistoryEntry.atEpochMs].
     */
    fun addExternal(entry: TransactionHistoryEntry) {
        val forced = entry.copy(source = TransactionHistorySource.EXTERNAL)
        _entries.update { (it + forced).sortedByDescending { e -> e.atEpochMs } }
    }

    /**
     * A filtered slice of the ledger, newest first. Every filter is
     * optional; [sinceMs]/[untilMs] bound [TransactionHistoryEntry.atEpochMs]
     * inclusively. This is the Transactions screen's shape: its
     * ALL / PAYMENTS / RECEIPTS tabs are [incoming] unset / false /
     * true, its search is [counterpartId] (after a name resolves)
     * plus shell-side text matching over the returned rows, and its
     * summary strip is [totals] over the same range.
     */
    fun query(
        incoming: Boolean? = null,
        counterpartId: Uuid? = null,
        sinceMs: Long? = null,
        untilMs: Long? = null,
    ): List<TransactionHistoryEntry> = _entries.value.filter { e ->
        (incoming == null || e.incoming == incoming) &&
            (counterpartId == null || e.counterpartId == counterpartId) &&
            (sinceMs == null || e.atEpochMs >= sinceMs) &&
            (untilMs == null || e.atEpochMs <= untilMs)
    }

    /** Earned / spent / count over a time range (all time by default); settled entries only. */
    fun totals(sinceMs: Long? = null, untilMs: Long? = null): TransactionHistoryTotals {
        var earned = 0
        var spent = 0
        var count = 0
        for (e in query(sinceMs = sinceMs, untilMs = untilMs)) {
            if (!e.success) continue
            count++
            if (e.signedAmount >= 0) earned += e.signedAmount else spent += -e.signedAmount
        }
        return TransactionHistoryTotals(earned, spent, count)
    }

    /** Drop every entry (the session calls this on each new login). */
    fun clear() {
        _entries.value = emptyList()
    }
}

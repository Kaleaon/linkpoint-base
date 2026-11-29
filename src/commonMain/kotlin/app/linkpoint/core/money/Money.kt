package app.linkpoint.core.money

import app.linkpoint.base.Uuid

/**
 * The transaction-type codes carried by MoneyTransferRequest's
 * TransactionType field and by MoneyBalanceReply's TransactionInfo
 * block (design §14 U-20). The values are the official viewer's
 * lltransactiontypes.h, mirrored one-for-one by LibreMetaverse's
 * MoneyTransactionType; only the ones a viewer *sends* are used by
 * this core's payment surface ([GIFT], [PAY_OBJECT]) — the rest
 * exist so a [MoneyTransaction] reported by the grid can be named.
 */
enum class MoneyTransactionType(val code: Int) {
    NONE(0),
    FAIL_SIMULATOR_TIMEOUT(1),
    FAIL_DATASERVER_TIMEOUT(2),
    OBJECT_CLAIM(1000),
    LAND_CLAIM(1001),
    GROUP_CREATE(1002),
    OBJECT_PUBLIC_CLAIM(1003),
    GROUP_JOIN(1004),
    TELEPORT_CHARGE(1100),
    UPLOAD_CHARGE(1101),
    LAND_AUCTION(1102),
    CLASSIFIED_CHARGE(1103),
    OBJECT_TAX(2000),
    LAND_TAX(2001),
    LIGHT_TAX(2002),
    PARCEL_DIR_FEE(2003),
    GROUP_TAX(2004),
    CLASSIFIED_RENEW(2005),
    GIVE_INVENTORY(3000),
    OBJECT_SALE(5000),
    GIFT(5001),
    LAND_SALE(5002),
    REFER_BONUS(5003),
    INVENTORY_SALE(5004),
    REFUND_PURCHASE(5005),
    LAND_PASS_SALE(5006),
    DWELL_BONUS(5007),
    PAY_OBJECT(5008),
    OBJECT_PAYS(5009),
    GROUP_LAND_DEED(6001),
    GROUP_OBJECT_DEED(6002),
    GROUP_LIABILITY(6003),
    GROUP_DIVIDEND(6004),
    GROUP_MEMBERSHIP_DUES(6005),
    OBJECT_RELEASE(8000),
    LAND_RELEASE(8001),
    OBJECT_DELETE(8002),
    OBJECT_PUBLIC_DECAY(8003),
    OBJECT_PUBLIC_DELETE(8004),
    LINDEN_ADJUSTMENT(9000),
    LINDEN_GRANT(9001),
    LINDEN_PENALTY(9002),
    EVENT_FEE(9003),
    EVENT_PRIZE(9004),
    STIPEND_BASIC(10000),
    STIPEND_DEVELOPER(10001),
    STIPEND_ALWAYS(10002),
    STIPEND_DAILY(10003),
    STIPEND_RATING(10004),
    STIPEND_DELTA(10005);

    companion object {
        fun fromCode(code: Int): MoneyTransactionType? = entries.firstOrNull { it.code == code }
    }
}

/**
 * The flag bits of MoneyTransferRequest's Flags byte — the official
 * viewer's lltransactionflags.cpp TRANSACTION_FLAG_* constants,
 * mirrored by LibreMetaverse's TransactionFlags. A payment between
 * residents carries [NONE]; a group gift differs from a resident
 * gift *only* by the [DEST_GROUP] bit (the viewer's `give_money`
 * packs `pack_transaction_flags(false, is_group)`, and
 * LibreMetaverse's GiveGroupMoney is Gift + DestGroup).
 */
object TransactionFlags {
    const val NONE = 0
    const val SOURCE_GROUP = 1
    const val DEST_GROUP = 2
    const val OWNER_GROUP = 4
    const val SIMULTANEOUS_CONTRIBUTION = 8
    const val CONTRIBUTION_REMOVAL = 16

    fun isDestGroup(flags: Int): Boolean = flags and DEST_GROUP != 0
}

/**
 * One balance-affecting transaction as reported by the grid in a
 * MoneyBalanceReply's TransactionInfo block (server 1.40 / viewer
 * 2.1 and later), together with that reply's TransactionSuccess in
 * [success]. This is how a payment confirms: the grid answers a
 * MoneyTransferRequest not with an ack but with a balance reply to
 * each party — success moves the balance, and a refusal (for
 * example insufficient funds) arrives as [success] = false with the
 * unchanged balance and the reason in the reply's description.
 *
 * A reply whose source and destination are both the null id is a
 * pure balance update, not a transaction — the official viewer's
 * rule in `process_money_balance_reply_extended` — see
 * [isPureBalanceUpdate].
 */
data class MoneyTransaction(
    val transactionType: Int,
    val sourceId: Uuid,
    val isSourceGroup: Boolean,
    val destId: Uuid,
    val isDestGroup: Boolean,
    val amount: Int,
    val itemDescription: String,
    val success: Boolean,
) {
    /** The named [MoneyTransactionType], or null for a code this build does not know. */
    val type: MoneyTransactionType? get() = MoneyTransactionType.fromCode(transactionType)

    /** True when the reply carried no transaction — both ids null (the viewer's rule). */
    val isPureBalanceUpdate: Boolean get() = sourceId == Uuid.ZERO && destId == Uuid.ZERO
}

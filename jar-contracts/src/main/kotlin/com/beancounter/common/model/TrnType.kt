package com.beancounter.common.model

/**
 * Constants that determine the enums foo a type of Transaction.
 *
 * @author mikeh
 * @since 2019-02-07
 */
enum class TrnType {
    SELL, // -ve Trade, +ve Cash
    BUY, // +ve Trade, -ve Cash
    SPLIT,
    DEPOSIT, // +ve Cash Impact
    WITHDRAWAL, // -ve Cash Impact
    DIVI,
    FX_BUY, // FX between Trade and Cash
    IGNORE,
    BALANCE, // absolute impact on MV. No cash impact.
    ADD, // Same as buy but does not impact cash.
    INCOME, // +ve Cash Impact: a return made on the asset itself (interest, rent). Salary is a DEPOSIT.
    DEDUCTION, // -ve Cash Impact (fees, charges, etc.)
    REDUCE, // Same as sell but does not impact cash.
    COST_ADJUST, // Adjusts cost basis only. No quantity or cash impact.
    EXPENSE // -ve Cash Impact for asset-related expenses (maintenance, taxes, etc.)
    ;

    /**
     * A trn has a trade date and no time of day. Trns of one trade date apply in this order:
     * the split, which takes effect before the open, so that day's trades are already in new
     * shares; dividends and income, earned by what was held before that day's purchases; buys and
     * adds; cost adjustments; sells and reduces; the rest; and last a balance, which states the
     * position the day closed on.
     */
    val sameDayOrder: Int
        get() =
            sameDayGroups.indexOfFirst { this in it }.takeIf { it >= 0 }
                ?: if (this == BALANCE) sameDayGroups.size + 1 else sameDayGroups.size

    /** Money in or out by itself, neither for a trade nor a dividend. */
    val movesMoneyAlone: Boolean
        get() = this in moneyAlone

    /** What a holding earned or cost without a unit of it moving. */
    val earnsOrCosts: Boolean
        get() = this in returns

    /** What a holding earned. */
    val isIncome: Boolean
        get() = this in income

    /** What says something of a holding's money and moves no unit of it. */
    val leavesUnitsAlone: Boolean
        get() = earnsOrCosts || this == COST_ADJUST

    /** What the type does to cash: 1 brings it in, -1 takes it out, 0 leaves it alone. */
    val cashSign: Int
        get() =
            when (this) {
                in creditsCash -> 1
                in debitsCash -> -1
                else -> 0
            }

    companion object {
        private val moneyAlone = setOf(DEPOSIT, WITHDRAWAL, INCOME, DEDUCTION, EXPENSE)

        private val income = setOf(DIVI, INCOME)

        private val returns = income + setOf(DEDUCTION, EXPENSE)

        /** The types with a place of their own before the rest of a day, in order. */
        private val sameDayGroups =
            listOf(setOf(SPLIT), income, setOf(BUY, ADD), setOf(COST_ADJUST), setOf(SELL, REDUCE))

        /** Trade date order, and [sameDayOrder] within a trade date. The sort is stable. */
        val inTradeOrder: Comparator<Trn> = compareBy({ it.tradeDate }, { it.trnType.sameDayOrder })

        val creditsCash =
            arrayOf(
                DEPOSIT,
                SELL,
                DIVI,
                INCOME
            )
        val debitsCash =
            arrayOf(
                BUY,
                WITHDRAWAL,
                FX_BUY,
                DEDUCTION,
                EXPENSE
            )

        @JvmStatic
        fun isCashImpacted(trnType: TrnType): Boolean =
            (
                trnType != SPLIT &&
                    trnType != ADD &&
                    trnType != REDUCE &&
                    trnType != BALANCE &&
                    trnType != COST_ADJUST
            )

        @JvmStatic
        fun isCash(trnType: TrnType): Boolean =
            (
                trnType == DEPOSIT ||
                    trnType == WITHDRAWAL ||
                    trnType == DEDUCTION
            )

        @JvmStatic
        fun isCashCredited(trnType: TrnType): Boolean = creditsCash.contains(trnType)

        @JvmStatic
        fun isCashDebited(trnType: TrnType): Boolean = debitsCash.contains(trnType)

        /** Proceeds of a holding: net of their tax and fees, where a purchase costs both on top. */
        @JvmStatic
        fun isProceeds(trnType: TrnType): Boolean = trnType == SELL || trnType == DIVI

        /**
         * Determines if a transaction type builds/enters a position.
         * Used to detect true position re-entry after a sell-out, vs just receiving
         * dividends or other non-position-building events.
         */
        @JvmStatic
        fun isPositionBuilding(trnType: TrnType): Boolean = trnType == BUY || trnType == ADD
    }
}
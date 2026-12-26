package com.beancounter.marketdata.cash.statement

import com.beancounter.common.model.Trn
import com.beancounter.common.model.TrnStatus
import com.beancounter.common.model.TrnType
import com.beancounter.marketdata.cash.CashAutoSettleService
import com.beancounter.marketdata.payslip.PayslipKey
import com.beancounter.marketdata.payslip.PayslipLegs
import java.math.BigDecimal
import java.time.LocalDate

/**
 * One movement of a cash account as a bank would print it. A payslip's cash legs are one entry of
 * its net pay; any other transaction is its own.
 */
internal data class AccountEntry(
    val date: LocalDate,
    val moved: BigDecimal,
    val settled: Boolean,
    val trns: List<Trn>,
    val payslip: PayslipKey? = null
) {
    fun candidate() =
        LineCandidate(
            payslip = payslip?.let { PayslipRef(it.batch, it.payDate) },
            trnId = if (payslip == null) trns.single().id else null,
            date = date,
            amount = moved.abs(),
            settled = settled,
            description = trns.first().comments
        )

    companion object {
        /** Marks a withdrawal svc-retire posts for a month's spend, and alone changes or removes. */
        private const val SPEND_PROVIDER = "SPEND"

        /**
         * The entries of [accountId] a statement line may be, from those of [trns] that move its
         * cash. A month's spend is left out: it is an estimate the statement's own expenses replace,
         * in svc-retire. So is a proposed transfer that settles with the trade it pays for, and
         * never on its own.
         */
        fun of(
            accountId: String,
            trns: Collection<Trn>
        ): List<AccountEntry> {
            val here = trns.filter { inAccount(accountId, it) }
            val (payslips, others) = here.partition { provider(it) == PayslipLegs.PROVIDER }
            return payslips
                .groupBy { PayslipKey.of(it) }
                .mapNotNull { (key, legs) -> key?.let { entry(accountId, legs, it) } } +
                others.filter(::matchable).map { entry(accountId, listOf(it)) }
        }

        private fun matchable(trn: Trn): Boolean =
            when (provider(trn)) {
                SPEND_PROVIDER -> false
                CashAutoSettleService.AUTO_PROVIDER -> trn.status == TrnStatus.SETTLED
                else -> true
            }

        /** What [trn] adds to [accountId]; an FX purchase into it adds the currency bought. */
        fun moved(
            accountId: String,
            trn: Trn
        ): BigDecimal = if (boughtInto(accountId, trn)) trn.quantity else trn.cashAmount

        private fun inAccount(
            accountId: String,
            trn: Trn
        ): Boolean = trn.cashAsset?.id == accountId || boughtInto(accountId, trn)

        private fun boughtInto(
            accountId: String,
            trn: Trn
        ): Boolean = trn.trnType == TrnType.FX_BUY && trn.asset.id == accountId

        private fun entry(
            accountId: String,
            trns: List<Trn>,
            payslip: PayslipKey? = null
        ) = AccountEntry(
            date = trns.first().tradeDate,
            moved = trns.sumOf { moved(accountId, it) },
            settled = trns.none { it.status == TrnStatus.PROPOSED },
            trns = trns,
            payslip = payslip
        )

        private fun provider(trn: Trn): String? = trn.callerRef?.provider
    }
}
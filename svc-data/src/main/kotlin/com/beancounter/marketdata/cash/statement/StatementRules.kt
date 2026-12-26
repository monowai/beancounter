package com.beancounter.marketdata.cash.statement

import com.beancounter.common.exception.BusinessException
import com.beancounter.common.utils.DateUtils
import java.math.BigDecimal
import java.time.LocalDate

/** What a statement must satisfy before it is matched or recorded. */
internal object StatementRules {
    /** @throws BusinessException when a line's id repeats, or its amount is not above zero */
    fun check(
        ids: List<String>,
        amounts: List<BigDecimal>
    ) {
        if (ids.distinct().size != ids.size) throw BusinessException("Each statement line needs an id of its own")
        if (amounts.any { it.signum() <= 0 }) throw BusinessException("A statement line's amount must be above zero")
    }

    /** @throws BusinessException when one of [dates] is still to come: a statement shows what has happened */
    fun checkPast(dates: List<LocalDate>) {
        dates.firstOrNull(DateUtils::isFutureEverywhere)?.let {
            throw BusinessException("A statement cannot be dated $it, which is still to come")
        }
    }

    /** @throws BusinessException when a statement in [shown] is for an account in [account]: there is no FX here */
    fun checkCurrency(
        shown: String,
        account: String
    ) {
        if (!shown.equals(account, ignoreCase = true)) {
            throw BusinessException("The statement is in $shown and the account in $account")
        }
    }

    /** [given], else the latest of [lines]. */
    fun closingDate(
        given: LocalDate?,
        lines: List<LocalDate>
    ): LocalDate =
        given ?: lines.maxOrNull() ?: throw BusinessException("The statement has no lines and no closing date")
}
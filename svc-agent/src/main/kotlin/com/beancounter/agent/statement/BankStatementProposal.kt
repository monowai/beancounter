package com.beancounter.agent.statement

import java.math.BigDecimal
import java.time.LocalDate

/**
 * What a bank account statement shows, as read by a model. A proposal: the user confirms each
 * line before anything is recorded. A null field was not on the statement. Nothing that names
 * the account holder is here: no name, no address.
 *
 * @property issuer the bank's name as printed
 * @property statementDate the last day the statement covers
 */
data class BankStatementProposal(
    val issuer: String? = null,
    val statementDate: LocalDate? = null,
    val accounts: List<BankAccount> = emptyList()
) {
    /** This proposal with each account's lines passed through [change]. */
    fun mapLines(change: (BankLine) -> BankLine): BankStatementProposal =
        copy(accounts = accounts.map { account -> account.copy(lines = account.lines.map(change)) })
}

/**
 * One account's transactions in the order printed, and whether they come to its closing balance.
 *
 * @property lastFour the last four digits of the account number
 * @property accountNumber the whole number as printed, for the user's own record of the account; null when the
 * statement masks it, or prints two that end the same. From a PDF's text it is a number the text prints; from an image
 * it is as the model read it, unchecked. Never logged
 * @property currency ISO code of the account
 * @property closingBalance the printed closing balance, negative when overdrawn; null when none is
 * printed, or when the next page starts with another account, as it may then only be the balance
 * carried over the page. Never the balance after the last line read, which would agree with the lines even when
 * some were missed.
 */
data class BankAccount(
    val lastFour: String? = null,
    val accountNumber: String? = null,
    val currency: String? = null,
    val openingBalance: BigDecimal? = null,
    val closingBalance: BigDecimal? = null,
    val lines: List<BankLine> = emptyList()
) {
    /** The opening balance and every line; null when no opening balance is printed. */
    val read: BigDecimal?
        get() = openingBalance?.let { it + lines.sumOf(BalanceDirections::moved) }

    /** [read] less [closingBalance]: zero when the account was read whole, null when either is missing. */
    val difference: BigDecimal?
        get() = closingBalance?.let { read?.subtract(it) }
}

/**
 * One transaction, numbers as printed.
 *
 * @property date the date in full, or null when the printed one could not be placed in a year
 * @property amount what moved, in the account's currency, never negative
 * @property credit true for money into the account
 * @property balance the account's balance after the line, when printed
 * @property merchantKey [description] without references, phone numbers or country ([MerchantKey])
 * @property merchant the payee's usual name, when the model knew it
 * @property kind what the money was for, as suggested; the user classifies one that is not
 * @property category the caller's category, only for an expense or its refund
 * @property paysCard true for money out that the bank's own words name as a credit card payment, not the model's guess
 */
data class BankLine(
    val date: LocalDate? = null,
    val printedDate: String? = null,
    val description: String = "",
    val amount: BigDecimal? = null,
    val credit: Boolean = false,
    val balance: BigDecimal? = null,
    val merchantKey: String = "",
    val merchant: String? = null,
    val kind: BankLineKind = BankLineKind.UNCLASSIFIED,
    val category: String? = null,
    val paysCard: Boolean = false
)

/** What a bank line's money was for. Only an [EXPENSE] and a [REFUND] of one are spending. */
enum class BankLineKind {
    EXPENSE,
    REFUND,

    /** Between the user's own accounts: a wallet top-up, a card repayment or an investment too. */
    TRANSFER,
    SALARY,

    /** Any other money in, such as interest. */
    INCOME,

    /** Only the user knows: nothing printed says what it was for. */
    UNCLASSIFIED;

    val spending: Boolean
        get() = this == EXPENSE || this == REFUND

    /** Whether money moving in ([credit]) or out can be of this kind. */
    fun fits(credit: Boolean): Boolean = this == TRANSFER || this == UNCLASSIFIED || credit == (this != EXPENSE)

    companion object {
        fun of(name: String?): BankLineKind? = entries.find { it.name.equals(name?.trim(), ignoreCase = true) }
    }
}
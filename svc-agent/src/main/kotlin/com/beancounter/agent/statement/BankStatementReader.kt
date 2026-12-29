package com.beancounter.agent.statement

import com.beancounter.agent.vision.PrintedNumber
import java.math.BigDecimal
import java.time.LocalDate

/** What the model gave for a field; one left blank is not on the statement. */
private fun shown(field: String?): String? = field?.trim()?.ifEmpty { null }

/**
 * Turns a bank account statement into a [BankStatementProposal]. The model copies what is
 * printed; whole dates, the account's number, which way each line moved the balance and
 * the check against the closing balance are worked out here. Stateless: it keeps neither the
 * statement nor the reply, and logs neither.
 */
class BankStatementReader(
    private val model: StatementModel
) {
    /**
     * Each page read on its own, and joined in page order: an account that runs onto the next
     * page goes on there without its number.
     *
     * @throws UnreadableStatementException when it is a card statement, prints no transaction, or
     * the model's reply to a page is not a statement or misses every transaction on it
     */
    fun read(document: StatementDocument): BankStatementProposal {
        val replies = model.readPages(INSTRUCTION, document, Reply::class.java, "bank transactions", Reply::isRead)
        val pages = dated(replies)
        if (pages.firstNotNullOfOrNull { it.account } == CARD) {
            throw UnreadableStatementException("This is a credit card statement, not a bank account statement")
        }
        refuseLostPage(document, replies, Reply::isRead)
        val statementDate = pages.firstNotNullOfOrNull { it.statementDate }
        val accounts = joined(pages.map(::accountsOf)).filter { it.lines.isNotEmpty() }
        if (accounts.isEmpty()) throw UnreadableStatementException("No transactions were found in the statement")
        return BankStatementProposal(
            issuer = shown(pages.firstNotNullOfOrNull { it.issuer }),
            statementDate = statementDate,
            accounts = accounts.map { account(it, statementDate, document.printedNumbers) }
        )
    }

    /** Each line with no date takes the one above it, or the last date heading of the page before. */
    private fun dated(pages: List<Reply>): List<Reply> {
        val heading = DateHeading()
        return pages.map { page ->
            val accounts =
                page.accounts.map { account ->
                    account.copy(lines = account.lines.map { it.copy(date = heading.lineDate(it.date)) })
                }
            heading.endPage(page.lastDate)
            page.copy(accounts = accounts)
        }
    }

    /** The page's accounts, each with its number if shown, and in its own printed currency, else the page's. */
    private fun accountsOf(page: Reply): List<AccountReply> =
        page.accounts.map {
            it.copy(
                accountNumber = shown(it.accountNumber),
                currency = (shown(it.currency) ?: shown(page.currency))?.uppercase()
            )
        }

    /**
     * Accounts with the same number are one account, and so is one with no number at the top of a
     * page with the last of the page before, unless they print different currencies. One with no
     * number further down a page is another account. A page can print the currency of an account
     * that the page before left out, but on one page a balance with a currency is not that of one without.
     */
    private fun joined(pages: List<List<AccountReply>>): List<AccountReply> =
        pages.flatMap { it.withIndex() }.fold(emptyList()) { joined, (place, account) ->
            val last = joined.lastOrNull()
            if (last != null && carriesOn(account, last, topOfPage = place == 0)) {
                joined.dropLast(1) +
                    last.copy(
                        currency = last.currency ?: account.currency,
                        // A balance between two pages of transactions is carried over, not opening or closing.
                        openingBalance = last.openingBalance ?: account.openingBalance.takeIf { last.lines.isEmpty() },
                        closingBalance =
                            account.closingBalance ?: last.closingBalance.takeIf { account.lines.isEmpty() },
                        lines = last.lines + account.lines
                    )
            } else if (last != null && place == 0) {
                // The balance may only be carried over the page, and the rest of the account missed on this one:
                // kept, it would agree with the lines though some are missing.
                joined.dropLast(1) + last.copy(closingBalance = null) + account
            } else {
                joined + account
            }
        }

    private fun carriesOn(
        account: AccountReply,
        last: AccountReply,
        topOfPage: Boolean
    ): Boolean =
        (if (account.accountNumber == null) topOfPage else number(account) == number(last)) &&
            (account.currency in setOf(null, last.currency) || (topOfPage && last.currency == null))

    private fun account(
        account: AccountReply,
        statementDate: LocalDate?,
        printedNumbers: List<String>?
    ): BankAccount {
        val dates = StatementDates.all(account.lines.map { it.date }, statementDate)
        val printed = account.lines.mapIndexed { i, line -> line(line, dates[i]) }
        val opening = account.openingBalance?.let(::balance)
        val known = dates.filterNotNull()
        val newestFirst = known.isNotEmpty() && known.first() > known.last()
        val lines = BalanceDirections.of(if (newestFirst) printed.asReversed() else printed, opening)
        return BankAccount(
            lastFour = lastFour(account),
            accountNumber = account.accountNumber?.let { AccountNumbers.wholeOf(it, printedNumbers) },
            currency = account.currency,
            openingBalance = opening,
            closingBalance = account.closingBalance?.let(::balance),
            lines = if (newestFirst) lines.asReversed() else lines
        )
    }

    private fun line(
        line: LineReply,
        date: LocalDate?
    ): BankLine {
        // An image is read whole: a number the model copies into a description is masked here.
        val description = StatementScrubber.numbersMasked(line.description).trim()
        return BankLine(
            date = date,
            printedDate = line.date,
            description = description,
            merchantKey = MerchantKey.of(description),
            amount = line.amount?.let(PrintedNumber::parse)?.abs(),
            credit = line.credit,
            balance = line.balance?.let(::balance)
        )
    }

    /** What tells the account from another: its last four digits, or a shorter number as printed. */
    private fun number(account: AccountReply): String? = lastFour(account) ?: account.accountNumber

    private fun lastFour(account: AccountReply): String? = account.accountNumber?.let(AccountNumbers::lastFour)

    private fun balance(printed: String): BigDecimal? = PrintedBalance.of(printed, PrintedBalance.OVERDRAWN_MARKS)

    private data class Reply(
        val account: String? = null,
        val issuer: String? = null,
        val statementDate: LocalDate? = null,
        val currency: String? = null,
        val lastDate: String? = null,
        val accounts: List<AccountReply> = emptyList()
    ) {
        /** The page gave a transaction, or is of a card statement, which is refused as one. */
        val isRead get() = account == CARD || accounts.any { it.lines.isNotEmpty() }
    }

    private data class AccountReply(
        val accountNumber: String? = null,
        val currency: String? = null,
        val openingBalance: String? = null,
        val closingBalance: String? = null,
        val lines: List<LineReply> = emptyList()
    )

    private data class LineReply(
        val date: String? = null,
        val description: String = "",
        val amount: String? = null,
        val credit: Boolean = false,
        val balance: String? = null
    )

    companion object {
        private const val CARD = "card"

        val INSTRUCTION =
            """
            You read one page of a bank account statement: a current, savings or deposit account. It may hold several accounts. Reply with JSON only, in this shape:
            {"account": "bank" | "card" | null, "issuer": string | null, "statementDate": "YYYY-MM-DD" | null, "currency": string | null, "lastDate": string | null,
             "accounts": [{"accountNumber": string | null, "currency": string | null, "openingBalance": string | null, "closingBalance": string | null,
                           "lines": [{"date": string, "description": string, "amount": string, "credit": boolean, "balance": string | null}]}]}
            account is "bank" when the page is from a bank account statement, "card" when it is from a credit card statement, and null when the page does not show which.
            issuer is the bank's name. statementDate is the last day the statement covers, or its statement date when no period is printed. currency is the ISO 4217 code, for example "SGD" for S$.
            One account for each account whose transactions are on the page, in the order shown. A balance held in another currency is an account of its own. accountNumber is the number as shown: a page of text shows it masked, XXXX and the last four digits.
            A page may start with transactions that carry on an account from an earlier page: give them as an account with no accountNumber.
            A summary that lists accounts and their balances gives no accounts.
            openingBalance is the balance printed before the account's first transaction on the page, and closingBalance the balance printed after its last, for example beside "BALANCE BROUGHT FORWARD" and "BALANCE CARRIED FORWARD", as printed, with "DR" when it is printed as overdrawn. Give one that is carried from or to another page too.
            One line for each transaction, in the order shown. Never a line for a balance brought or carried forward, or a total.
            date is the transaction date exactly as printed. Where one date heads several transactions, each has that date.
            lastDate is the last date printed for a transaction on the page, as printed. A line at the top of the page, before any date, has no date.
            description is all the text printed for that transaction, on one line, with the lines printed under it: what it was, the payee or payer, and any reference.
            amount is the money moved, as printed. credit is true when it came into the account: a deposit. A withdrawal is not a credit.
            balance is the account balance printed after that transaction; leave it out when none is printed beside it.
            Leave out the account holder's name, address and anything else that is not asked for.
            Give every number as a string, copied exactly as printed. Never calculate, round or guess a number.
            Keep the reply short: leave out a field the statement does not show, and leave out credit when it is false.
            """.trimIndent()
    }
}
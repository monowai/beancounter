package com.beancounter.agent.statement

import com.beancounter.agent.vision.PrintedNumber
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Turns a bank account statement into a [BankStatementProposal]. The model copies what is
 * printed; whole dates, the masked account number, which way each line moved the balance and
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
     * the model's reply to a page is not a statement
     */
    fun read(document: StatementDocument): BankStatementProposal {
        val pages = dated(model.readPages(INSTRUCTION, document, Reply::class.java))
        if (pages.firstNotNullOfOrNull { it.account } == CARD) {
            throw UnreadableStatementException("This is a credit card statement, not a bank account statement")
        }
        val statementDate = pages.firstNotNullOfOrNull { it.statementDate }
        val currency = pages.firstNotNullOfOrNull { it.currency }
        val accounts = joined(pages.flatMap { it.accounts }).filter { it.lines.isNotEmpty() }
        if (accounts.isEmpty()) throw UnreadableStatementException("No transactions were found in the statement")
        return BankStatementProposal(
            issuer = pages.firstNotNullOfOrNull { it.issuer }?.trim()?.ifEmpty { null },
            statementDate = statementDate,
            accounts = accounts.map { account(it, it.currency ?: currency, statementDate) }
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

    /** Accounts with the same number, or with none after one that has, are one account. */
    private fun joined(accounts: List<AccountReply>): List<AccountReply> =
        accounts.fold(emptyList()) { joined, account ->
            val last = joined.lastOrNull()
            val sameNumber = last != null && (account.accountNumber == null || lastFour(account) == lastFour(last))
            val sameCurrency = last != null && (account.currency == null || account.currency == last.currency)
            if (last != null && sameNumber && sameCurrency) {
                joined.dropLast(1) +
                    last.copy(
                        // A balance between two pages of transactions is carried over, not opening or closing.
                        openingBalance = last.openingBalance ?: account.openingBalance.takeIf { last.lines.isEmpty() },
                        closingBalance =
                            account.closingBalance ?: last.closingBalance.takeIf { account.lines.isEmpty() },
                        lines = last.lines + account.lines
                    )
            } else {
                joined + account
            }
        }

    private fun account(
        account: AccountReply,
        currency: String?,
        statementDate: LocalDate?
    ): BankAccount {
        val dates = StatementDates.all(account.lines.map { it.date }, statementDate)
        val printed = account.lines.mapIndexed { i, line -> line(line, dates[i]) }
        val opening = account.openingBalance?.let(::balance)
        val first = dates.firstOrNull { it != null }
        val last = dates.lastOrNull { it != null }
        val newestFirst = first != null && last != null && first > last
        val lines = directed(if (newestFirst) printed.asReversed() else printed, opening)
        return BankAccount(
            lastFour = lastFour(account),
            currency = currency?.uppercase(),
            openingBalance = opening,
            closingBalance = account.closingBalance?.let(::balance) ?: lines.last().balance,
            read = opening?.let { lines.fold(it) { sum, line -> sum + moved(line) } },
            lines = if (newestFirst) lines.asReversed() else lines
        )
    }

    /**
     * [lines], oldest first, each going the way the printed balances say: a page's text does not
     * tell which column an amount was in. A bank can print one balance for several lines, so the
     * lines up to each printed balance are settled together.
     */
    private fun directed(
        lines: List<BankLine>,
        opening: BigDecimal?
    ): List<BankLine> {
        val settled = mutableListOf<BankLine>()
        val waiting = mutableListOf<BankLine>()
        var running = opening
        lines.forEach { line ->
            waiting += line
            if (line.balance != null) {
                settled += settled(waiting, running?.let(line.balance::subtract))
                waiting.clear()
                running = line.balance
            }
        }
        return (settled + waiting).map { it.copy(kind = BankLineKind.unsure(it.credit)) }
    }

    /**
     * [lines] in the one set of directions that moves the balance by [change]. As the model read
     * them when that already does, or when none or several do.
     */
    private fun settled(
        lines: List<BankLine>,
        change: BigDecimal?
    ): List<BankLine> {
        if (change == null || lines.size > MAX_SHARED || lines.sumOf(::moved).compareTo(change) == 0) return lines
        return (0 until (1 shl lines.size))
            .asSequence()
            .map { ways -> lines.mapIndexed { i, line -> line.copy(credit = ways shr i and 1 == 1) } }
            .filter { it.sumOf(::moved).compareTo(change) == 0 }
            .take(2)
            .toList()
            .singleOrNull() ?: lines
    }

    /** What a line adds to the balance; one with no amount adds nothing. */
    private fun moved(line: BankLine): BigDecimal =
        (line.amount ?: BigDecimal.ZERO).let { if (line.credit) it else it.negate() }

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

    private fun lastFour(account: AccountReply): String? = account.accountNumber?.let(StatementScrubber::lastFour)

    /** A balance as the user's money: negative with a minus sign, in brackets, or marked overdrawn. */
    private fun balance(printed: String): BigDecimal? {
        val amount = PrintedNumber.parse(printed) ?: return null
        val overdrawn = OVERDRAWN.any { printed.trim().endsWith(it, ignoreCase = true) }
        return if (overdrawn) amount.abs().negate() else amount
    }

    private data class Reply(
        val account: String? = null,
        val issuer: String? = null,
        val statementDate: LocalDate? = null,
        val currency: String? = null,
        val lastDate: String? = null,
        val accounts: List<AccountReply> = emptyList()
    )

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

        /** More lines than this under one printed balance are left as the model read them. */
        private const val MAX_SHARED = 12
        private val OVERDRAWN = listOf("DR", "OD")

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
            openingBalance is the balance brought forward before the account's first transaction on the statement, and closingBalance the balance carried forward after its last, as printed, with "DR" when it is printed as overdrawn. Leave out a balance carried from one page to the next.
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
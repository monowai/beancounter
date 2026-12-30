package com.beancounter.common.model

import com.beancounter.common.contracts.SplitEvent
import com.beancounter.common.exception.BusinessException
import com.beancounter.common.utils.DateUtils
import com.beancounter.common.utils.convertedAt
import com.fasterxml.jackson.annotation.JsonIgnore
import java.math.BigDecimal
import java.time.LocalDate
import java.util.EnumMap

/**
 * Represents an Asset held in a Portfolio.
 *
 * @author mikeh
 * @since 2019-01-28
 */
class Position(
    val asset: Asset,
    portfolio: Portfolio?,
    tradeCurrency: Currency = Positions.getTradeCurrency(asset)
) {
    constructor(asset: Asset) : this(
        asset,
        null
    )

    // By currency code: views that share a currency share their cash flows.
    @JsonIgnore
    private val cashFlowsByCurrency: MutableMap<String, PeriodicCashFlows> = mutableMapOf()
    var quantityValues: QuantityValues = QuantityValues()
    var dateValues = DateValues()

    // var (not val): Jackson 3 merges into a pre-initialized read-only
    // collection and leaves nested objects unpopulated; a settable property
    // makes it replace the map with the fully-deserialized one.
    var moneyValues: MutableMap<In, MoneyValues> = EnumMap(In::class.java)

    /**
     * Tracks quantity held at each broker: negative where units were sold that the broker did not hold.
     * Key is the broker name, value is the quantity held.
     * Only populated when transactions have broker information.
     */
    var held: MutableMap<String, BigDecimal> = mutableMapOf()

    var subAccounts: MutableMap<String, BigDecimal> = mutableMapOf()

    // Signed net quantity of PROPOSED cash legs (DEPOSIT +, WITHDRAWAL −) in this
    // cash asset's own currency. Accumulation-time scalar; MarketValue mints the
    // per-bucket money figure (MoneyValues.earmarked) from it using the same FX
    // rate as marketValue. @JsonIgnore — only the derived money is serialized.
    @JsonIgnore
    var earmarkedQuantity: BigDecimal = BigDecimal.ZERO

    /**
     * Per-portfolio contribution for aggregated views.
     * Empty for single-portfolio positions; populated only by the aggregated
     * holdings endpoint so the UI can list the underlying portfolios holding
     * this asset.
     */
    var portfolioBreakdown: List<PortfolioBreakdown> = emptyList()

    /** Whether it is held at all: by one of its portfolios, though between them it can cancel out. */
    @get:JsonIgnore
    val isHeld: Boolean
        get() = quantityValues.hasPosition() || portfolioBreakdown.isNotEmpty()

    /** The holding's cash flows in its trade currency. */
    @get:JsonIgnore
    val periodicCashFlows: PeriodicCashFlows
        get() = cashFlowsIn(In.TRADE)

    /** The holding's cash flows in [bucket]'s currency, each at the rate of the day it was paid. */
    fun cashFlowsIn(bucket: In): PeriodicCashFlows =
        cashFlowsByCurrency.getOrPut(getMoneyValues(bucket).currency.code) { PeriodicCashFlows() }

    /** One view per currency the holding is tracked in; TRADE speaks for any that share its currency. */
    fun distinctCurrencies(): List<In> =
        moneyValues.entries
            .sortedBy { it.key }
            .distinctBy { it.value.currency.code }
            .map { it.key }

    /** Records what [trn] paid into or returned from the holding, in every currency it is tracked in. */
    fun recordCashFlow(trn: Trn) {
        val isUnheld = trn.trnType.leavesUnitsAlone && !quantityValues.hasPosition()
        distinctCurrencies().forEach { cashFlowsIn(it).add(trn, trn.rateInto(it, getMoneyValues(it)), isUnheld) }
    }

    /**
     * The units dealt in, in today's units: those since the last price did not see all of its move. That
     * price can be of any day, so all are kept until the holding is valued.
     */
    @JsonIgnore
    var deals: MutableList<DayDeal> = mutableListOf()

    /** Keeps the units and the price of [trn] when it bought, sold or moved any. */
    fun recordDeal(trn: Trn) {
        val direction =
            when (trn.trnType) {
                TrnType.BUY, TrnType.ADD -> BigDecimal.ONE
                TrnType.SELL, TrnType.REDUCE -> BigDecimal.ONE.negate()
                else -> return
            }
        val units = trn.quantity.abs().multiply(direction)
        if (trn.trnType == TrnType.ADD || trn.trnType == TrnType.REDUCE) {
            // What came in was worth the market's price, whatever it had cost. What left can state its value.
            val stated = if (trn.trnType == TrnType.REDUCE && trn.tradeAmount.signum() != 0) worthOf(trn) else null
            deals.add(DayDeal(trn.tradeDate, units, stated?.negate(), isInKind = true))
            return
        }
        val paid = worthOf(trn)?.multiply(direction)
        deals.add(DayDeal(trn.tradeDate, units, paid))
    }

    /**
     * Whether another balance was stated on the day valued, set by valuation. Its change is money and gain of
     * several days together, so what the holding gained on this one is not known. False for cash, and for an
     * account opened that day.
     */
    var restatedOnDay: Boolean = false

    /** The splits its units are restated for: a price from before one is of another unit. */
    @JsonIgnore
    val splits: MutableSet<SplitEvent> = mutableSetOf()

    /** From [date], each unit is [ratio] units. The money of what was dealt in stays. */
    fun applySplit(
        date: LocalDate,
        ratio: BigDecimal
    ) {
        splits.add(SplitEvent(date, ratio))
        quantityValues.applySplit(ratio)
        deals.replaceAll { it.copy(units = it.units.multiply(ratio)) }
    }

    /** Whether it earned or cost anything that was not taken back, before any units of it were recorded. */
    @JsonIgnore
    var hasUnstatedPast: Boolean = false

    /** Whether a balance of it was ever stated, be it nothing: what it holds is known from there. */
    @JsonIgnore
    var wasStated: Boolean = false

    /**
     * Whether what it gained on the day valued is not known: its price is too old to say, see
     * [DateUtils.MAX_CARRIED_DAYS], or it was sold out that day and no price says what it was worth before.
     */
    @JsonIgnore
    var isChangeUnpriced: Boolean = false

    /** Whether units were dealt in on the day valued, set by valuation: its change is then of that day. */
    @JsonIgnore
    var isDealtOnDay: Boolean = false

    /** Whether totals leave it out of the change on the day, and name it. */
    @get:JsonIgnore
    val isChangeLeftOut: Boolean get() = restatedOnDay || isChangeUnpriced

    /** The last day money was paid in or out since a balance was last stated, or since the holding was opened. */
    @JsonIgnore
    var moneyMovedOn: LocalDate? = null

    /**
     * The day its units came. [DateValues.opened] is the day they were paid for, which can be long before it, in a
     * time that they were held elsewhere.
     */
    @JsonIgnore
    var heldFrom: LocalDate? = null

    /** When the holding was held before, each time from its opening to its sell-out. */
    @JsonIgnore
    val soldOutSpans: MutableList<HeldSpan> = mutableListOf()

    /** Close the holding's cash flow cycle after a sell-out; the re-entry starts a new one. */
    fun startNewCycle() {
        spanTo(dateValues.closed)?.let(soldOutSpans::add)
        cashFlowsByCurrency.values.forEach { it.startNewCycle() }
    }

    /**
     * View currencies that cost is tracked in.
     */
    enum class In {
        TRADE,
        PORTFOLIO,
        BASE
    }

    init {
        getMoneyValues(
            In.TRADE,
            tradeCurrency
        )
        if (portfolio != null) {
            getMoneyValues(
                In.PORTFOLIO,
                portfolio.currency
            )
            getMoneyValues(
                In.BASE,
                portfolio.base
            )
        }
    }

    /**
     * MoneyValues are tracked in various currencies.
     *
     * @param reportCurrency hint as to which bucket currency represents
     * @param currency the actual currency for the reportCurrency
     * @return init reportCurrency "moneyValues" as tracking valueCurrency.
     */
    @JsonIgnore
    fun getMoneyValues(
        reportCurrency: In,
        currency: Currency
    ): MoneyValues = moneyValues.getOrPut(reportCurrency) { MoneyValues(currency) }

    @JsonIgnore
    fun getMoneyValues(reportCurrency: In): MoneyValues =
        moneyValues[reportCurrency]
            ?: throw BusinessException("$reportCurrency Position does not exist for ${asset.name}")

    /** Adds [quantity] to what [brokerName] holds; a broker that holds none is not listed. */
    fun addHeld(
        brokerName: String,
        quantity: BigDecimal
    ) {
        val total = (held[brokerName] ?: BigDecimal.ZERO).add(quantity)
        if (total.signum() == 0) held.remove(brokerName) else held[brokerName] = total
    }

    override fun toString(): String = "Position(asset=$asset)"
}

/** The amount of [trn] in the currency this trades in. */
private fun Position.worthOf(trn: Trn): BigDecimal? =
    trn.tradeAmount convertedAt trn.rateInto(Position.In.TRADE, getMoneyValues(Position.In.TRADE))
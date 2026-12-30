-- A day the price or rate of something held is not known has no value, rather than one that counts
-- the holding at its cost or at another day's rate.
ALTER TABLE performance_snapshot ALTER COLUMN market_value DROP NOT NULL;

-- Money that moved at a rate that is not known has no amount in the portfolio's currency.
ALTER TABLE performance_snapshot ALTER COLUMN external_cash_flow DROP NOT NULL;
ALTER TABLE performance_snapshot ALTER COLUMN net_contributions DROP NOT NULL;
ALTER TABLE performance_snapshot ALTER COLUMN cumulative_dividends DROP NOT NULL;

-- What growth is measured on when money moves on such a day.
ALTER TABLE performance_snapshot ADD COLUMN growth_value DECIMAL(38, 12);

-- Accumulation rules changed too: a reversed entry undoes the entry it reverses. Cached snapshots
-- were replayed under the old rules, so drop them all; svc-position rebuilds each portfolio's
-- series on next request.
DELETE FROM performance_snapshot;

-- A combined chart takes a portfolio in the chart's currency, its own chart in the portfolio's.
ALTER TABLE performance_snapshot ADD COLUMN currency VARCHAR(3) NOT NULL;
-- Also one that leaves out what another portfolio in it does.
ALTER TABLE performance_snapshot ADD COLUMN also_left_out VARCHAR(36) NOT NULL DEFAULT '';
ALTER TABLE performance_snapshot DROP CONSTRAINT uk_portfolio_date;
ALTER TABLE performance_snapshot
    ADD CONSTRAINT uk_portfolio_date UNIQUE (portfolio_id, currency, also_left_out, valuation_date);

-- Growth can turn on a day between a chart's dates: such a day is kept but not shown, and is only looked for
-- where a holding was below nothing.
ALTER TABLE performance_snapshot ADD COLUMN owes BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE performance_snapshot ADD COLUMN charted BOOLEAN NOT NULL DEFAULT TRUE;

-- Growth leaves out a holding whose cost is not known, while its value stays in market_value.
ALTER TABLE performance_snapshot ADD COLUMN measured_value DECIMAL(38, 12);

-- Dividends and other income together, null when not known. The rows above are gone, so none has it missing.
ALTER TABLE performance_snapshot ADD COLUMN cumulative_income DECIMAL(38, 12);

-- What the series is about, on its last day alone: tells from which day on a chart leaves out what, and which
-- portfolios hold what another leaves out.
ALTER TABLE performance_snapshot ADD COLUMN assets TEXT NOT NULL DEFAULT '[]';

-- Growth waits while units are held that no money ever came in for.
ALTER TABLE performance_snapshot ADD COLUMN is_unpaid BOOLEAN NOT NULL DEFAULT FALSE;
-- It starts once money came in, though that may be spent by then.
ALTER TABLE performance_snapshot ADD COLUMN is_paid_into BOOLEAN NOT NULL DEFAULT FALSE;
-- With nothing held but what growth leaves out, there is no growth to tell of that day.
ALTER TABLE performance_snapshot ADD COLUMN left_out_held TEXT NOT NULL DEFAULT '';

-- What holdings with an entry of no known rate earned is not in the sums above.
ALTER TABLE performance_snapshot ADD COLUMN income_apart TEXT NOT NULL DEFAULT '[]';

-- Money for a trade in another portfolio stays inside a chart of the two: it needs no rate there, and is not
-- money that came in. The trades are kept on the last day of a series alone.
ALTER TABLE performance_snapshot ADD COLUMN transfers TEXT NOT NULL DEFAULT '';

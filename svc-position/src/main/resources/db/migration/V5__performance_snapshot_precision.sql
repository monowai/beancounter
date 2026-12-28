-- Snapshots are kept at the precision they are calculated at. Growth is chained from them, so
-- rounding each one to four decimals drifted, most on small holdings.
ALTER TABLE performance_snapshot ALTER COLUMN market_value SET DATA TYPE DECIMAL(38,12);
ALTER TABLE performance_snapshot ALTER COLUMN external_cash_flow SET DATA TYPE DECIMAL(38,12);
ALTER TABLE performance_snapshot ALTER COLUMN net_contributions SET DATA TYPE DECIMAL(38,12);
ALTER TABLE performance_snapshot ALTER COLUMN cumulative_dividends SET DATA TYPE DECIMAL(38,12);

-- Whether anything was held that day. Holdings that add up to nothing have no growth to show, while
-- an empty portfolio carries its growth over. V4 emptied the table, so the default labels no row.
ALTER TABLE performance_snapshot ADD COLUMN IF NOT EXISTS holds_units BOOLEAN NOT NULL DEFAULT FALSE;

-- On a day with a cash flow, what was held before it at that day's prices. Growth measures the two
-- parts of such a day apart. Null when the day had no flow.
ALTER TABLE performance_snapshot ADD COLUMN IF NOT EXISTS value_before_flow DECIMAL(38,12);

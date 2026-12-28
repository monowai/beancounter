-- Snapshots are kept at the precision they are calculated at. Growth is chained from them, so
-- rounding each one to four decimals drifted, most on small holdings.
ALTER TABLE performance_snapshot ALTER COLUMN market_value SET DATA TYPE DECIMAL(38,12);
ALTER TABLE performance_snapshot ALTER COLUMN external_cash_flow SET DATA TYPE DECIMAL(38,12);
ALTER TABLE performance_snapshot ALTER COLUMN net_contributions SET DATA TYPE DECIMAL(38,12);
ALTER TABLE performance_snapshot ALTER COLUMN cumulative_dividends SET DATA TYPE DECIMAL(38,12);

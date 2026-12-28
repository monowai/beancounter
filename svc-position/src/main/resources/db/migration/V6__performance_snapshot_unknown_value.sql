-- A day the price of something held is not known has no value, rather than one that counts the
-- holding at its cost.
ALTER TABLE performance_snapshot ALTER COLUMN market_value DROP NOT NULL;

-- Accumulation rules changed too: a reversed entry undoes the entry it reverses. Cached snapshots
-- were replayed under the old rules, so drop them all; svc-position rebuilds each portfolio's
-- series on next request.
DELETE FROM performance_snapshot;

-- Portfolios that only got money from each other have no growth together: it starts when money comes in from
-- outside them all.
ALTER TABLE performance_snapshot ADD COLUMN is_paid_from_outside BOOLEAN NOT NULL DEFAULT FALSE;

-- Cached snapshots do not tell it, so drop them all; svc-position rebuilds each portfolio's series on next request.
DELETE FROM performance_snapshot;

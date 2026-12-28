-- Accumulation rules changed: a split now applies before the trades of its own day, and shares
-- held before a split are valued at the price traded that day. Cached snapshots were replayed
-- under the old rules, so drop them all; svc-position rebuilds each portfolio's series on next
-- request.
DELETE FROM performance_snapshot;

-- Accumulation rules changed: a split now applies before the trades of its own day. Cached
-- snapshots were replayed under the old order, so drop them all; svc-position rebuilds each
-- portfolio's series on next request.
DELETE FROM performance_snapshot;

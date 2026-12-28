-- V70: The cash legs of a trade name the trade they belong to, and are dated on its trade date.
--
-- A leg (provider 'BC-AUTO', batch = the trade's caller_id) was tied to its trade by caller_id
-- alone, which is unique only per provider and batch. settles_trn_id is the id of the trade.
--
-- Auto-settle also dated its pair on the day the trade settled. The trade itself moves cash on its
-- trade date, so for the days between, the portfolio showed the shares and an equal cash debt. Both
-- legs move to the trade date, and the date they had is kept as their settle_date.
--
-- A stored leg is linked and moved only when it is sure whose it is:
--   * exactly one transaction of the leg's owner, not itself 'BC-AUTO', has that caller_id
--   * the owner's legs sit one side in that trade's own portfolio and the other side outside it
-- Left exactly as they are: legs with no trade, legs with more than one possible trade, legs none
-- of which sit in the trade's portfolio, half a pair, and pairs whose two sides have different
-- owners.
--
-- Linked legs are not looked at again, so a re-run changes nothing. Portable SQL: the migration
-- test runs it on H2 in MySQL and PostgreSQL mode.

ALTER TABLE trn ADD COLUMN IF NOT EXISTS settles_trn_id VARCHAR(255);

CREATE INDEX IF NOT EXISTS idx_trn_settles_trn_id ON trn (settles_trn_id);

CREATE TABLE tmp_auto_settle_trade AS
SELECT tp.owner_id         AS owner_id,
       t.caller_id         AS caller_id,
       MIN(t.id)           AS trn_id,
       MIN(t.trade_date)   AS trade_date,
       MIN(t.portfolio_id) AS portfolio_id
FROM trn t
         JOIN portfolio tp ON tp.id = t.portfolio_id
WHERE (t.provider IS NULL OR t.provider <> 'BC-AUTO')
  AND t.caller_id IN (SELECT leg.batch FROM trn leg WHERE leg.provider = 'BC-AUTO' AND leg.settles_trn_id IS NULL)
GROUP BY tp.owner_id, t.caller_id
HAVING COUNT(*) = 1;

CREATE TABLE tmp_auto_settle_leg AS
SELECT leg.id AS id, trade.trn_id AS trn_id, trade.trade_date AS trade_date
FROM trn leg
         JOIN portfolio lp ON lp.id = leg.portfolio_id
         JOIN tmp_auto_settle_trade trade ON trade.owner_id = lp.owner_id AND trade.caller_id = leg.batch
WHERE leg.provider = 'BC-AUTO'
  AND leg.settles_trn_id IS NULL
  AND EXISTS (SELECT 1
              FROM trn own
              WHERE own.provider = 'BC-AUTO'
                AND own.batch = leg.batch
                AND own.portfolio_id = trade.portfolio_id)
  AND EXISTS (SELECT 1
              FROM trn other
                       JOIN portfolio op ON op.id = other.portfolio_id
              WHERE other.provider = 'BC-AUTO'
                AND other.batch = leg.batch
                AND op.owner_id = lp.owner_id
                AND other.portfolio_id <> trade.portfolio_id);

UPDATE trn
SET settles_trn_id = (SELECT leg.trn_id FROM tmp_auto_settle_leg leg WHERE leg.id = trn.id)
WHERE id IN (SELECT id FROM tmp_auto_settle_leg);

UPDATE trn
SET settle_date = trade_date
WHERE settle_date IS NULL
  AND trade_date <> (SELECT leg.trade_date FROM tmp_auto_settle_leg leg WHERE leg.id = trn.id);

UPDATE trn
SET trade_date = (SELECT leg.trade_date FROM tmp_auto_settle_leg leg WHERE leg.id = trn.id)
WHERE id IN (SELECT id FROM tmp_auto_settle_leg);

DROP TABLE tmp_auto_settle_leg;

DROP TABLE tmp_auto_settle_trade;

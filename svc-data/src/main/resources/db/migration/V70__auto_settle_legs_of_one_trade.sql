-- V70: The cash legs of a trade name the trade they belong to, and are dated on its trade date.
--
-- A leg (provider 'BC-AUTO', batch = the trade's caller_id) was tied to its trade by caller_id
-- alone, which is unique only per provider and batch. settles_trn_id is the id of the trade.
--
-- Auto-settle also dated its pair on the day the trade settled. The trade itself moves cash on its
-- trade date, so for the days between, the portfolio showed the shares and an equal cash debt. Both
-- legs move to the trade date, and the date they had is kept as their settle_date.
--
-- A stored leg is linked and moved only when it is sure whose it is, a trade being any transaction
-- that is not itself 'BC-AUTO':
--   * one trade alone has that caller_id: the legs of its owner are its own, when they are two or
--     more, or there is no other leg
--   * or it has one leg of its owner's and one other, and they are the two halves of one pair, the
--     other half in a portfolio that is shared in full with the trade's owner
--   * or one trade alone of the legs' owner has it, and that owner's legs are one pair
-- The trade may have moved to another portfolio since. Left exactly as they are: legs with no
-- trade, and legs with more than one possible trade.
--
-- Linked legs are not looked at again, so a re-run changes nothing. The working tables are indexed
-- so that the time taken grows with the number of legs. Portable SQL: the migration test runs it on
-- H2 in MySQL and PostgreSQL mode.

ALTER TABLE trn ADD COLUMN IF NOT EXISTS settles_trn_id VARCHAR(255);

CREATE INDEX IF NOT EXISTS idx_trn_settles_trn_id ON trn (settles_trn_id);

CREATE TABLE tmp_auto_settle_open AS
SELECT leg.id AS id, leg.batch AS caller_id, leg.trn_type AS trn_type, p.owner_id AS owner_id,
       leg.portfolio_id AS portfolio_id, leg.asset_id AS asset_id, leg.trade_date AS trade_date,
       ABS(leg.trade_amount) AS amount
FROM trn leg
         JOIN portfolio p ON p.id = leg.portfolio_id
WHERE leg.provider = 'BC-AUTO'
  AND leg.settles_trn_id IS NULL;

CREATE TABLE tmp_auto_settle_trade AS
SELECT t.caller_id AS caller_id, p.owner_id AS owner_id, MIN(t.id) AS trn_id, COUNT(*) AS trades
FROM trn t
         JOIN portfolio p ON p.id = t.portfolio_id
WHERE (t.provider IS NULL OR t.provider <> 'BC-AUTO')
  AND t.caller_id IN (SELECT caller_id FROM tmp_auto_settle_open)
GROUP BY t.caller_id, p.owner_id;

CREATE INDEX idx_tmp_auto_settle_open ON tmp_auto_settle_open (caller_id, owner_id);

CREATE INDEX idx_tmp_auto_settle_trade ON tmp_auto_settle_trade (caller_id, owner_id);

CREATE TABLE tmp_auto_settle_leg AS
SELECT leg.id AS id, only_trade.trn_id AS trn_id
FROM tmp_auto_settle_open leg
         JOIN tmp_auto_settle_trade only_trade ON only_trade.caller_id = leg.caller_id AND only_trade.trades = 1
WHERE NOT EXISTS (SELECT 1
                  FROM tmp_auto_settle_trade rival
                  WHERE rival.caller_id = leg.caller_id
                    AND rival.owner_id <> only_trade.owner_id)
  AND leg.owner_id = only_trade.owner_id
  AND ((SELECT COUNT(*)
        FROM tmp_auto_settle_open own
        WHERE own.caller_id = leg.caller_id
          AND own.owner_id = only_trade.owner_id) > 1
    OR (SELECT COUNT(*) FROM tmp_auto_settle_open one WHERE one.caller_id = leg.caller_id) = 1)
UNION
SELECT leg.id AS id, only_trade.trn_id AS trn_id
FROM tmp_auto_settle_open leg
         JOIN tmp_auto_settle_trade only_trade ON only_trade.caller_id = leg.caller_id AND only_trade.trades = 1
WHERE NOT EXISTS (SELECT 1
                  FROM tmp_auto_settle_trade rival
                  WHERE rival.caller_id = leg.caller_id
                    AND rival.owner_id <> only_trade.owner_id)
  AND (SELECT COUNT(*) FROM tmp_auto_settle_open two WHERE two.caller_id = leg.caller_id) = 2
  AND EXISTS (SELECT 1
              FROM tmp_auto_settle_open own
                       JOIN tmp_auto_settle_open half
                            ON half.caller_id = own.caller_id AND half.owner_id <> own.owner_id
                                AND half.trn_type <> own.trn_type AND half.asset_id = own.asset_id
                                AND half.amount = own.amount AND half.trade_date = own.trade_date
                       JOIN portfolio_share share
                            ON share.portfolio_id = half.portfolio_id AND share.shared_with_id = own.owner_id
                                AND share.status = 'ACTIVE' AND share.access_level = 'FULL'
              WHERE own.caller_id = leg.caller_id
                AND own.owner_id = only_trade.owner_id)
UNION
SELECT leg.id AS id, trade.trn_id AS trn_id
FROM tmp_auto_settle_open leg
         JOIN tmp_auto_settle_trade trade
              ON trade.caller_id = leg.caller_id AND trade.owner_id = leg.owner_id AND trade.trades = 1
WHERE (SELECT COUNT(*)
       FROM tmp_auto_settle_open own
       WHERE own.caller_id = leg.caller_id
         AND own.owner_id = leg.owner_id) = 2
  AND EXISTS (SELECT 1
              FROM tmp_auto_settle_open other
              WHERE other.caller_id = leg.caller_id
                AND other.owner_id = leg.owner_id
                AND other.trn_type <> leg.trn_type);

CREATE UNIQUE INDEX idx_tmp_auto_settle_leg ON tmp_auto_settle_leg (id);

UPDATE trn
SET settles_trn_id = (SELECT leg.trn_id FROM tmp_auto_settle_leg leg WHERE leg.id = trn.id)
WHERE id IN (SELECT id FROM tmp_auto_settle_leg);

DROP TABLE tmp_auto_settle_leg;

CREATE TABLE tmp_auto_settle_date AS
SELECT leg.id AS id, t.trade_date AS trade_date
FROM trn leg
         JOIN trn t ON t.id = leg.settles_trn_id
WHERE leg.provider = 'BC-AUTO'
  AND leg.trade_date <> t.trade_date;

CREATE UNIQUE INDEX idx_tmp_auto_settle_date ON tmp_auto_settle_date (id);

UPDATE trn
SET settle_date = COALESCE(settle_date, trade_date),
    trade_date = (SELECT leg.trade_date FROM tmp_auto_settle_date leg WHERE leg.id = trn.id)
WHERE id IN (SELECT id FROM tmp_auto_settle_date);

DROP TABLE tmp_auto_settle_date;

DROP TABLE tmp_auto_settle_trade;

DROP TABLE tmp_auto_settle_open;

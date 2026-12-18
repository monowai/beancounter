-- A bank account is always priced at 1 and stores no price, so the price backfill left it
-- with no valued date. It was last valued on the date of its latest settled transaction,
-- whether it is the transaction's asset or its cash asset. A future-dated transaction counts
-- as today, an account with no settled transaction stays unvalued, and a date already set is
-- left alone, so a re-run changes nothing.
UPDATE asset
SET valued_at = (SELECT LEAST(MAX(t.trade_date), CURRENT_DATE)
                 FROM trn t
                 WHERE t.status = 'SETTLED'
                   AND t.trade_date IS NOT NULL
                   AND (t.asset_id = asset.id OR t.cash_asset_id = asset.id))
WHERE valued_at IS NULL
  AND market_code = 'PRIVATE'
  AND UPPER(category) = 'ACCOUNT'
  AND EXISTS (SELECT 1
              FROM trn t
              WHERE t.status = 'SETTLED'
                AND t.trade_date IS NOT NULL
                AND (t.asset_id = asset.id OR t.cash_asset_id = asset.id));

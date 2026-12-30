-- V76: An automatic cash leg has the rates of the day its money moves.
--
-- V72 dated the legs of a trade that settled later on its trade date, and a balance set in between put
-- some back on the settle date. Either way they kept the rates of the day they had been posted for,
-- while the balance they are in is worth the rate of the day they are on: growth took the difference
-- for a gain or a loss.
--
-- Only legs that auto-settle posted (provider 'BC-AUTO') for a trade it is known to be of, that settled
-- on another day than it was traded. What a person entered stays as it is. A rate into the leg's own
-- currency stays too: it is always one.
--
-- The rate is worked out from the stored ones as the service does: those of the last day that has any,
-- when that is at most 10 days before the leg's, each quoted from USD. Without them it is zero, which is
-- how a rate that is not known is stored, and the service looks for it again every day.
--
-- The outcome depends on the leg's day alone, so a re-run changes nothing. Flyway writes the counts to the
-- log. Portable SQL: the migration test runs it on H2 in MySQL and PostgreSQL mode.

CREATE TABLE tmp_leg_rates AS
SELECT leg.id AS id, leg.trade_date AS moved_on, leg.trade_currency_code AS leg_currency,
       p.currency_code AS portfolio_currency, p.base_code AS base_currency
FROM trn leg
         JOIN trn t ON t.id = leg.settles_trn_id
         JOIN portfolio p ON p.id = leg.portfolio_id
WHERE leg.provider = 'BC-AUTO'
  AND t.trade_date <> COALESCE(leg.settle_date, t.settle_date, t.trade_date)
  AND leg.trade_date <= CURRENT_DATE
  AND (leg.trade_currency_code <> p.currency_code OR leg.trade_currency_code <> p.base_code);

CREATE UNIQUE INDEX idx_tmp_leg_rates ON tmp_leg_rates (id);

CREATE TABLE tmp_leg_rate_source AS
SELECT days.moved_on AS moved_on, MAX(fx.date) AS rated_on
FROM (SELECT DISTINCT moved_on FROM tmp_leg_rates) days
         JOIN fx_rate fx ON fx.date <= days.moved_on AND fx.date >= days.moved_on - INTERVAL '10' DAY
WHERE fx.from_id <> fx.to_id
GROUP BY days.moved_on;

CREATE TABLE tmp_leg_rate AS
SELECT source.moved_on AS moved_on, fx.to_id AS currency, MAX(fx.rate) AS rate
FROM tmp_leg_rate_source source
         JOIN fx_rate fx ON fx.date = source.rated_on AND fx.from_id = 'USD' AND fx.to_id <> 'USD'
    AND fx.rate > 0
WHERE fx.provider = (SELECT MAX(any_of.provider) FROM fx_rate any_of
                     WHERE any_of.date = fx.date AND any_of.from_id = 'USD' AND any_of.to_id = fx.to_id)
GROUP BY source.moved_on, fx.to_id
UNION ALL
SELECT source.moved_on AS moved_on, 'USD' AS currency, 1 AS rate
FROM tmp_leg_rate_source source;

CREATE UNIQUE INDEX idx_tmp_leg_rate ON tmp_leg_rate (moved_on, currency);

UPDATE trn
SET trade_portfolio_rate = COALESCE((SELECT ROUND(CAST(into_rate.rate AS DECIMAL(24, 12)) / from_rate.rate, 6)
                                     FROM tmp_leg_rates leg
                                              JOIN tmp_leg_rate from_rate
                                                   ON from_rate.moved_on = leg.moved_on
                                                       AND from_rate.currency = leg.leg_currency
                                              JOIN tmp_leg_rate into_rate
                                                   ON into_rate.moved_on = leg.moved_on
                                                       AND into_rate.currency = leg.portfolio_currency
                                     WHERE leg.id = trn.id), 0)
WHERE id IN (SELECT id FROM tmp_leg_rates WHERE leg_currency <> portfolio_currency);

UPDATE trn
SET trade_base_rate = COALESCE((SELECT ROUND(CAST(into_rate.rate AS DECIMAL(24, 12)) / from_rate.rate, 6)
                                FROM tmp_leg_rates leg
                                         JOIN tmp_leg_rate from_rate
                                              ON from_rate.moved_on = leg.moved_on
                                                  AND from_rate.currency = leg.leg_currency
                                         JOIN tmp_leg_rate into_rate
                                              ON into_rate.moved_on = leg.moved_on
                                                  AND into_rate.currency = leg.base_currency
                                WHERE leg.id = trn.id), 0)
WHERE id IN (SELECT id FROM tmp_leg_rates WHERE leg_currency <> base_currency);

SELECT COUNT(*) AS cash_legs_at_the_rates_of_their_day,
       COUNT(CASE WHEN trn.trade_portfolio_rate = 0 OR trn.trade_base_rate = 0 THEN 1 END) AS of_a_day_without_a_rate
FROM trn
         JOIN tmp_leg_rates leg ON leg.id = trn.id;

DROP TABLE tmp_leg_rate;

DROP TABLE tmp_leg_rate_source;

DROP TABLE tmp_leg_rates;

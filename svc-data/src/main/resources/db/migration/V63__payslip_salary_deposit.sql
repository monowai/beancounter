-- V63: A payslip's salary leg is a DEPOSIT, not INCOME. Income is a return made on the asset
-- itself, and salary is money paid in.
--
-- 1. Remove the PROPOSED auto-settle pair (provider 'BC-AUTO') of a salary leg that is about to
--    convert. The pair swept the salary to a funding portfolio, and a DEPOSIT is not swept, so
--    nothing would ever settle it. A PROPOSED pair has moved no settled cash. It is tied to its
--    salary leg by batch = the leg's caller_id, the same account, and a portfolio of the same
--    owner, who has one payslip per pay date. A SETTLED pair is left exactly as it is, so no
--    settled balance moves here. svc-data removes it when the payslip is next amended, unsettled
--    or deleted.
-- 2. Convert the salary leg, leg 1 (caller_id ending '-1'). INCOME credited cash with ABS(cash_amount), and a DEPOSIT credits
--    its quantity, so the quantity becomes that amount at price 1. Only a leg that settles to
--    its own account in its own currency converts, so no rate is needed. Any other stays INCOME.
--
-- Converted rows are no longer INCOME, so a re-run changes nothing. Portable SQL: the migration
-- test runs it on H2 in MySQL and PostgreSQL mode.

DELETE FROM trn
WHERE provider = 'BC-AUTO'
  AND status = 'PROPOSED'
  AND EXISTS (SELECT 1
              FROM trn s
                       JOIN portfolio sp ON sp.id = s.portfolio_id
                       JOIN portfolio lp ON lp.owner_id = sp.owner_id
              WHERE lp.id = trn.portfolio_id
                AND s.caller_id = trn.batch
                AND s.asset_id = trn.asset_id
                AND s.provider = 'PAYSLIP'
                AND s.trn_type = 'INCOME'
                AND s.status = 'PROPOSED'
                AND s.cash_amount IS NOT NULL
                AND s.asset_id = s.cash_asset_id
                AND s.trade_currency_code = s.cash_currency_code);

UPDATE trn
SET trn_type = 'DEPOSIT',
    quantity = ABS(cash_amount),
    price    = 1
WHERE provider = 'PAYSLIP'
  AND trn_type = 'INCOME'
  AND caller_id LIKE '%-1'
  AND cash_amount IS NOT NULL
  AND asset_id = cash_asset_id
  AND trade_currency_code = cash_currency_code;

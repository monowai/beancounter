-- V57: Tag manual payslips recorded before payslip history so they list, amend and delete as one
-- payslip. bc-view saved a payslip's legs together with provider 'BC', batch = the entry date and a
-- random caller_id. A group is (portfolio_id, trade_date, batch) under provider 'BC' holding EXACTLY
-- ONE salary leg: INCOME, comments 'Salary', asset_id = cash_asset_id. Its siblings are tagged by
-- kind only when exactly one of that kind is in the group: DEDUCTION 'Employee CPF contribution'
-- (leg 2), DEDUCTION 'Tax' (leg 3), ADD 'CPF contribution' (leg 4).
--
-- Tag: provider 'PAYSLIP', batch = the salary leg's id, caller_id = trade_date (yyyy-MM-dd) - leg.
-- Siblings go first, while their salary leg is still 'BC'. Then the salary legs. Tagged rows are no
-- longer 'BC', so a re-run changes nothing. Portable SQL: the migration test runs it on H2.

UPDATE trn AS t
SET provider = 'PAYSLIP',
    batch = (SELECT s.id FROM trn s
                WHERE s.provider = 'BC'
                  AND s.portfolio_id = t.portfolio_id
                  AND s.trade_date = t.trade_date
                  AND s.batch = t.batch
                  AND s.trn_type = 'INCOME'
                  AND s.comments = 'Salary'
                  AND s.asset_id = s.cash_asset_id),
    caller_id = CONCAT(TO_CHAR(t.trade_date, 'YYYY-MM-DD'), '-2')
WHERE t.provider = 'BC'
  AND t.trn_type = 'DEDUCTION'
  AND t.comments = 'Employee CPF contribution'
  AND (SELECT COUNT(*) FROM trn s
       WHERE s.provider = 'BC'
         AND s.portfolio_id = t.portfolio_id
         AND s.trade_date = t.trade_date
         AND s.batch = t.batch
         AND s.trn_type = 'INCOME'
         AND s.comments = 'Salary'
         AND s.asset_id = s.cash_asset_id) = 1
  AND (SELECT COUNT(*) FROM trn k
       WHERE k.provider = 'BC'
         AND k.portfolio_id = t.portfolio_id
         AND k.trade_date = t.trade_date
         AND k.batch = t.batch
         AND k.trn_type = 'DEDUCTION'
         AND k.comments = 'Employee CPF contribution') = 1;

UPDATE trn AS t
SET provider = 'PAYSLIP',
    batch = (SELECT s.id FROM trn s
                WHERE s.provider = 'BC'
                  AND s.portfolio_id = t.portfolio_id
                  AND s.trade_date = t.trade_date
                  AND s.batch = t.batch
                  AND s.trn_type = 'INCOME'
                  AND s.comments = 'Salary'
                  AND s.asset_id = s.cash_asset_id),
    caller_id = CONCAT(TO_CHAR(t.trade_date, 'YYYY-MM-DD'), '-3')
WHERE t.provider = 'BC'
  AND t.trn_type = 'DEDUCTION'
  AND t.comments = 'Tax'
  AND (SELECT COUNT(*) FROM trn s
       WHERE s.provider = 'BC'
         AND s.portfolio_id = t.portfolio_id
         AND s.trade_date = t.trade_date
         AND s.batch = t.batch
         AND s.trn_type = 'INCOME'
         AND s.comments = 'Salary'
         AND s.asset_id = s.cash_asset_id) = 1
  AND (SELECT COUNT(*) FROM trn k
       WHERE k.provider = 'BC'
         AND k.portfolio_id = t.portfolio_id
         AND k.trade_date = t.trade_date
         AND k.batch = t.batch
         AND k.trn_type = 'DEDUCTION'
         AND k.comments = 'Tax') = 1;

UPDATE trn AS t
SET provider = 'PAYSLIP',
    batch = (SELECT s.id FROM trn s
                WHERE s.provider = 'BC'
                  AND s.portfolio_id = t.portfolio_id
                  AND s.trade_date = t.trade_date
                  AND s.batch = t.batch
                  AND s.trn_type = 'INCOME'
                  AND s.comments = 'Salary'
                  AND s.asset_id = s.cash_asset_id),
    caller_id = CONCAT(TO_CHAR(t.trade_date, 'YYYY-MM-DD'), '-4')
WHERE t.provider = 'BC'
  AND t.trn_type = 'ADD'
  AND t.comments = 'CPF contribution'
  AND (SELECT COUNT(*) FROM trn s
       WHERE s.provider = 'BC'
         AND s.portfolio_id = t.portfolio_id
         AND s.trade_date = t.trade_date
         AND s.batch = t.batch
         AND s.trn_type = 'INCOME'
         AND s.comments = 'Salary'
         AND s.asset_id = s.cash_asset_id) = 1
  AND (SELECT COUNT(*) FROM trn k
       WHERE k.provider = 'BC'
         AND k.portfolio_id = t.portfolio_id
         AND k.trade_date = t.trade_date
         AND k.batch = t.batch
         AND k.trn_type = 'ADD'
         AND k.comments = 'CPF contribution') = 1;

UPDATE trn AS t
SET provider = 'PAYSLIP',
    batch = t.id,
    caller_id = CONCAT(TO_CHAR(t.trade_date, 'YYYY-MM-DD'), '-1')
WHERE t.provider = 'BC'
  AND t.trn_type = 'INCOME'
  AND t.comments = 'Salary'
  AND t.asset_id = t.cash_asset_id
  AND (SELECT COUNT(*) FROM trn s
       WHERE s.provider = 'BC'
         AND s.portfolio_id = t.portfolio_id
         AND s.trade_date = t.trade_date
         AND s.batch = t.batch
         AND s.trn_type = 'INCOME'
         AND s.comments = 'Salary'
         AND s.asset_id = s.cash_asset_id) = 1;

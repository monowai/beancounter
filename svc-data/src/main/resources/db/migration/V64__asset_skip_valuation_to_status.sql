-- "Left out of the valuation list" and "inactive" are one idea: an asset the owner took
-- out of valuation becomes inactive, and the separate flag goes.
-- The ADD COLUMN IF NOT EXISTS only makes the UPDATE safe to run where the column is
-- already gone (a re-run) or was never there, and it is dropped again straight after. Runs
-- unchanged on H2 (tests, MODE=MySQL) and Postgres (prod) - see
-- AssetSkipValuationToStatusMigrationTest.
ALTER TABLE asset ADD COLUMN IF NOT EXISTS skip_valuation BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE asset SET status = 'Inactive' WHERE skip_valuation = TRUE;

ALTER TABLE asset DROP COLUMN IF EXISTS skip_valuation;

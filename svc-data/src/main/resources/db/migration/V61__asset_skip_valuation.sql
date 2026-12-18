-- The owner has said this asset no longer needs its value restated, so it is left
-- out of the valuation list. Existing rows default to FALSE (still listed).
-- IF NOT EXISTS keeps this a no-op where Hibernate ddl-auto added the column first, and
-- runs unchanged on H2 (tests, MODE=MySQL) and Postgres (prod) - see
-- AssetSkipValuationMigrationTest.
ALTER TABLE asset ADD COLUMN IF NOT EXISTS skip_valuation BOOLEAN NOT NULL DEFAULT FALSE;

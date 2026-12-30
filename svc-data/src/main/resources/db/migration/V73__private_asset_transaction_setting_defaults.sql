-- bc-data no longer writes the setting to generate transactions, so a new row relies on the columns'
-- defaults. A table Hibernate (ddl-auto) created has them NOT NULL without one, and V1 skips such a table.
-- The columns stay for the release still running during a rollout. The release after can drop them.
ALTER TABLE private_asset_config ALTER COLUMN transaction_day_of_month SET DEFAULT 1;
ALTER TABLE private_asset_config ALTER COLUMN auto_generate_transactions SET DEFAULT FALSE;

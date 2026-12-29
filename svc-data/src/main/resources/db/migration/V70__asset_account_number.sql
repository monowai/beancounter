-- The bank's own number for a private account. Kept off asset and private_asset_config,
-- which are read by viewers of a shared portfolio, home-screen widgets and other services.
CREATE TABLE IF NOT EXISTS asset_account_number (
    asset_id VARCHAR(255) NOT NULL PRIMARY KEY REFERENCES asset(id) ON DELETE CASCADE,
    account_number VARCHAR(40) NOT NULL
);

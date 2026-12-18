-- A bank or fund manager a user names to group the assets they value themselves.
-- Owned by one user and removed with them, like the other user-scoped tables.
CREATE TABLE IF NOT EXISTS institution
(
    id       VARCHAR(255) NOT NULL PRIMARY KEY,
    name     VARCHAR(255) NOT NULL,
    owner_id VARCHAR(255) NOT NULL,
    CONSTRAINT fk_institution_owner FOREIGN KEY (owner_id) REFERENCES system_user (id) ON DELETE CASCADE,
    CONSTRAINT uk_institution_owner_name UNIQUE (owner_id, name)
);

-- The institution that holds an asset, and the date its owner last stated its value.
-- Deleting an institution leaves its assets without one.
ALTER TABLE asset ADD COLUMN IF NOT EXISTS institution_id VARCHAR(255);
ALTER TABLE asset ADD COLUMN IF NOT EXISTS valued_at DATE;
ALTER TABLE asset DROP CONSTRAINT IF EXISTS fk_asset_institution;
ALTER TABLE asset
    ADD CONSTRAINT fk_asset_institution FOREIGN KEY (institution_id) REFERENCES institution (id) ON DELETE SET NULL;

-- A user-valued asset was last valued on the date of its latest price. An asset with
-- no price stays unvalued, and a date already set is left alone, so a re-run changes nothing.
UPDATE asset
SET valued_at = (SELECT MAX(md.price_date) FROM market_data md WHERE md.asset_id = asset.id)
WHERE valued_at IS NULL
  AND market_code = 'PRIVATE'
  AND EXISTS (SELECT 1 FROM market_data md WHERE md.asset_id = asset.id AND md.price_date IS NOT NULL);

-- Days after which a user-valued asset is due for revaluation. Null takes the server default.
ALTER TABLE user_preferences ADD COLUMN IF NOT EXISTS valuation_stale_days INT;

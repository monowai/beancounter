-- The market a new trade or asset search opens on, by market code. Existing
-- users get US, the default the settings page has always shown them.
ALTER TABLE user_preferences
    ADD COLUMN IF NOT EXISTS default_market VARCHAR(32) NOT NULL DEFAULT 'US';

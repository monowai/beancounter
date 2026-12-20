-- The country the user lives in: ISO 3166 alpha-2, upper case. Null until they pick one.
-- Runs unchanged on H2 (tests, MODE=MySQL) and Postgres (prod).
ALTER TABLE user_preferences ADD COLUMN IF NOT EXISTS country_code VARCHAR(2);

-- The holdings that a portfolio's stored value, return and change on the day leave out, and why, as JSON.
-- Null when they leave out none.
ALTER TABLE portfolio
    ADD COLUMN IF NOT EXISTS left_out TEXT NULL;

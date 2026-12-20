-- The owner's place for a user-valued asset among its institution's assets on Update values.
-- Null until the owner orders it; those come after the ordered ones.
ALTER TABLE asset ADD COLUMN IF NOT EXISTS valuation_order INT;

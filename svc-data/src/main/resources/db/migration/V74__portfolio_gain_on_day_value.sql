-- What a portfolio's gain_on_day is the change of: its market value without the balances stated again that
-- day. Null until the portfolio is next valued.
ALTER TABLE portfolio
    ADD COLUMN IF NOT EXISTS gain_on_day_value NUMERIC(15, 4) NULL;

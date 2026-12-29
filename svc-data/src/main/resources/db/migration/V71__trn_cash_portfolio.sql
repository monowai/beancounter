-- The portfolio whose cash a trade moves, when the person chose one. It comes before the funding
-- portfolio of the trade's own portfolio. Deleting the portfolio clears it.
ALTER TABLE trn
    ADD COLUMN IF NOT EXISTS cash_portfolio_id VARCHAR(255) NULL
    REFERENCES portfolio(id) ON DELETE SET NULL;

CREATE INDEX IF NOT EXISTS idx_trn_cash_portfolio_id ON trn (cash_portfolio_id);

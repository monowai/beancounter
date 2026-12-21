-- The owner's broker preselected for imports and new trades. Deleting the broker
-- clears it (BrokerService also clears it, for databases built by Hibernate).
ALTER TABLE portfolio
    ADD COLUMN IF NOT EXISTS default_broker_id VARCHAR(255) NULL
    REFERENCES broker(id) ON DELETE SET NULL;

-- An institution with no owner is shared: every user may pick it and only an admin
-- maintains it. One with an owner stays private to that user. Existing rows keep their
-- owner, so nothing a user typed becomes visible to anyone else.
-- Dropping NOT NULL twice is a no-op, and runs unchanged on H2 (tests, MODE=MySQL) and
-- Postgres (prod) - see InstitutionSharedCatalogueMigrationTest.
ALTER TABLE institution ALTER COLUMN owner_id DROP NOT NULL;

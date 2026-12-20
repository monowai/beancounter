-- Every institution is in a country: ISO 3166 alpha-2, upper case. Rows that cannot be
-- inferred stay null until someone sets one. Runs unchanged on H2 (tests, MODE=MySQL) and
-- Postgres (prod), and twice - see InstitutionCountryMigrationTest.
ALTER TABLE institution ADD COLUMN IF NOT EXISTS country_code VARCHAR(2);

-- A name is unique per owner and country: the same bank may be listed in two countries.
ALTER TABLE institution DROP CONSTRAINT IF EXISTS uk_institution_owner_name;
ALTER TABLE institution DROP CONSTRAINT IF EXISTS uk_institution_owner_name_country;
ALTER TABLE institution
    ADD CONSTRAINT uk_institution_owner_name_country UNIQUE (owner_id, name, country_code);

-- The currencies that name exactly one country. Must match
-- com.beancounter.marketdata.currency.CountryOfCurrency (CountryOfCurrencyTest checks).
-- EUR and any currency not listed are ambiguous and infer nothing.
DROP TABLE IF EXISTS institution_currency_country;
CREATE TABLE institution_currency_country
(
    currency_code VARCHAR(3) NOT NULL PRIMARY KEY,
    country_code  VARCHAR(2) NOT NULL
);
INSERT INTO institution_currency_country (currency_code, country_code)
VALUES ('SGD', 'SG'),
       ('NZD', 'NZ'),
       ('AUD', 'AU'),
       ('USD', 'US'),
       ('GBP', 'GB'),
       ('HKD', 'HK'),
       ('JPY', 'JP'),
       ('CAD', 'CA'),
       ('CHF', 'CH'),
       ('MYR', 'MY'),
       ('CNY', 'CN'),
       ('INR', 'IN'),
       ('THB', 'TH'),
       ('IDR', 'ID'),
       ('PHP', 'PH'),
       ('KRW', 'KR'),
       ('TWD', 'TW'),
       ('ZAR', 'ZA'),
       ('SEK', 'SE'),
       ('NOK', 'NO'),
       ('DKK', 'DK');

-- An institution takes the country of its assets when every one of them maps to the same
-- country. An asset's currency is its accounting type's. The market fallback the code uses
-- lives in YAML config, not the database, so an asset with no accounting type is unknown
-- and blocks the inference. No assets, mixed or ambiguous countries leave the row null, and
-- a country already set is left alone.
UPDATE institution
SET country_code = (SELECT MIN(cc.country_code)
                    FROM asset a
                             JOIN accounting_type act ON act.id = a.accounting_type_id
                             JOIN institution_currency_country cc ON cc.currency_code = act.currency_code
                    WHERE a.institution_id = institution.id)
WHERE country_code IS NULL
  AND id IN (SELECT a.institution_id
             FROM asset a
                      LEFT JOIN accounting_type act ON act.id = a.accounting_type_id
                      LEFT JOIN institution_currency_country cc ON cc.currency_code = act.currency_code
             WHERE a.institution_id IS NOT NULL
             GROUP BY a.institution_id
             HAVING COUNT(*) = COUNT(cc.country_code)
                AND COUNT(DISTINCT cc.country_code) = 1);

DROP TABLE institution_currency_country;

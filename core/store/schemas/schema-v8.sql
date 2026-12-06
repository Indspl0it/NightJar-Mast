-- NightJar Mast store schema, version 8: the changes on top of version 7 (`schema-v1.sql`, `schema-v2.sql`,
-- `schema-v3.sql`, `schema-v4.sql`, `schema-v5.sql`, `schema-v6.sql`, `schema-v7.sql`).
--
-- The full schema of version 8 is `schema-v1.sql`, then `schema-v2.sql`, then `schema-v3.sql`, then
-- `schema-v4.sql`, then `schema-v5.sql`, then `schema-v6.sql`, then `schema-v7.sql`, then this file. This file
-- adds the `area_learning` table (the calendar days on which a SIM was seen in each area) and the
-- `baseline_held` table (the samples that the baseline store holds aside while an incident is open, so a
-- process kill loses none). The Room entities make the tables column for column, and the exported Room schema
-- JSON (`8.json`) must match it. The migration from version 7 (`StoreMigrations`) only creates the tables: no
-- row of another table changes.
-- ===== area learning =====
CREATE TABLE area_learning (
  iccid_hash  TEXT    NOT NULL,                  -- keyed hash of the SIM card identifier, no foreign key
  area_key    TEXT    NOT NULL,                  -- 'gps:<geohash>' or 'tower:<mcc>-<mnc>:<tac>'
  day         INTEGER NOT NULL,                  -- local calendar day as the epoch day number
  PRIMARY KEY (iccid_hash, area_key, day));
-- ===== held baseline samples =====
CREATE TABLE baseline_held (
  id          INTEGER NOT NULL,                  -- chosen by the baseline store, not generated
  iccid_hash  TEXT    NOT NULL,
  kind        INTEGER NOT NULL,                  -- 0 = count, 1 = ratio, 2 = observed time
  plmn        TEXT    NOT NULL,                  -- 'MCC-MNC'
  metric      TEXT    NOT NULL,                  -- metric key, for example 'rejects_per_hour:cause_5'
  cluster     TEXT,                              -- tower cluster key, NULL = the whole operator
  value_a     INTEGER NOT NULL,                  -- sample time, or start of the observed time
  value_b     INTEGER NOT NULL,                  -- amount, successes, or end of the observed time
  value_c     INTEGER NOT NULL,                  -- trials of a ratio sample, else 0
  tainted     INTEGER NOT NULL,                  -- 1 = an incident closed with a verdict other than information
  waiting_for TEXT    NOT NULL,                  -- comma separated incident IDs that must still close
  PRIMARY KEY (id));

-- NightJar Mast store schema, version 5: the changes on top of version 4 (`schema-v1.sql`, `schema-v2.sql`,
-- `schema-v3.sql`, `schema-v4.sql`).
--
-- The full schema of version 5 is `schema-v1.sql`, then `schema-v2.sql`, then `schema-v3.sql`, then
-- `schema-v4.sql`, then this file. This file adds the `analyzer_history` table: the long-lived memory of the
-- analyzers (places, SIM hashes, the modem build) that must outlive a restart of the phone, kept apart
-- from the checkpoint of the short-lived machine state. The Room entities make the table column for
-- column, and the exported Room schema JSON (`5.json`) must match it. The migration from version 4
-- (`StoreMigrations`) only creates the table: no row of another table changes.
-- ===== analyzer history =====
CREATE TABLE analyzer_history (
  sim_slot       INTEGER NOT NULL,            -- SIM slot, -1 = the device
  analyzer_id    TEXT    NOT NULL,
  codec_version  INTEGER NOT NULL,            -- version of the history format, set by the analyzer
  payload        BLOB    NOT NULL,            -- at most 65536 bytes (the store refuses a larger payload)
  updated_at_ms  INTEGER NOT NULL,
  PRIMARY KEY (sim_slot, analyzer_id));

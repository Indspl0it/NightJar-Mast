-- NightJar Mast store schema, version 4: the changes on top of version 3 (`schema-v1.sql`, `schema-v2.sql`,
-- `schema-v3.sql`).
--
-- The full schema of version 4 is `schema-v1.sql`, then `schema-v2.sql`, then `schema-v3.sql`, then
-- this file. This file removes the `emergency` column of `events`: an event carries no call state,
-- the call context says whether an emergency call is active. The Room entities make the tables
-- column for column and index for index, and the exported Room schema JSON (`4.json`) must match
-- them. The migration from version 3 (`StoreMigrations`) drops the column in place, which leaves the
-- same columns in the same order. This text copies the table instead, so it also runs on an engine
-- without `DROP COLUMN`.

-- ===== emergency tag of events removed =====
CREATE TABLE events_rebuilt (
  id              INTEGER PRIMARY KEY,
  boot_id         TEXT    NOT NULL,
  source          INTEGER NOT NULL,           -- Source enum (F3, META, OTA, QMI, OKL, HAL3, FW, NFW, STK, SYSFS, USB; SUITE is never written)
  seq             INTEGER NOT NULL,           -- per-source monotonic sequence
  ts_elapsed_ns   INTEGER NOT NULL,
  ts_ms           INTEGER NOT NULL,
  sim_id          INTEGER REFERENCES sims(id),
  confidence      INTEGER NOT NULL,           -- HIGH / MEDIUM / LOW
  backend         TEXT    NOT NULL,           -- "qualcomm", "aosp", "oplus", ...
  type            INTEGER NOT NULL,           -- NormalizedEvent body field number
  schema_version  INTEGER NOT NULL,           -- NormalizedEvent schema version
  payload         BLOB    NOT NULL,           -- serialized body message (decoded)
  raw_refs        BLOB,                       -- packed varint list of bridge ring references
  qdb_ref         TEXT,                       -- qdb / F3 map id used to decode (F3 source)
  cell_key        TEXT,                       -- serving cell at event time
  UNIQUE (boot_id, source, seq));
DROP INDEX idx_events_ts;
DROP INDEX idx_events_sim_type_ts;
DROP INDEX idx_events_cell_ts;
DROP TABLE events;
ALTER TABLE events_rebuilt RENAME TO events;
CREATE INDEX idx_events_ts          ON events(ts_ms);
CREATE INDEX idx_events_sim_type_ts ON events(sim_id, type, ts_ms);
CREATE INDEX idx_events_cell_ts     ON events(cell_key, ts_ms);

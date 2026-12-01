-- NightJar Mast store schema, version 3: the changes on top of version 2 (`schema-v1.sql`, `schema-v2.sql`).
--
-- The full schema of version 3 is `schema-v1.sql`, then `schema-v2.sql`, then this file. This file
-- removes trial (shadow) mode and the paging tables. The Room entities make the tables column for column and index for
-- index, and the exported Room schema JSON (`3.json`) must match them. The migration from version 2
-- (`StoreMigrations`) drops the two `shadow` columns in place, which leaves the same columns in the
-- same order. This text copies the two tables instead, so it also runs on an engine without
-- `DROP COLUMN`.

-- ===== shadow mode removed =====
DROP INDEX idx_shadow_signal_ts;
DROP TABLE shadow_verdicts;
DROP TABLE signal_validation;

CREATE TABLE incidents_rebuilt (
  id               INTEGER PRIMARY KEY,
  kind             TEXT    NOT NULL,          -- incident type key: forced_2g, encryption_off, sim_id_asked, untrusted_tower,
                                              -- locked_out, unusual_paging, location_asked, sim_command,
                                              -- forwarding_changed, modem_crashed, service_dropped, device_integrity, info
  verdict          INTEGER NOT NULL,          -- 0 info, 1 worth_a_look, 2 likely_attack (current, after gates)
  verdict_max      INTEGER NOT NULL,          -- highest verdict reached
  verdict_pre_gate INTEGER NOT NULL,          -- verdict before context gates
  state            TEXT    NOT NULL,          -- open | closed
  signature_hash   TEXT    NOT NULL,          -- signal set + tower (folding key)
  primary_cell_key TEXT,
  opened_ms        INTEGER NOT NULL,
  last_ms          INTEGER NOT NULL,
  closed_ms        INTEGER,
  fold_count       INTEGER NOT NULL DEFAULT 1,
  user_verdict     TEXT,                      -- useful | false_alarm
  user_verdict_ms  INTEGER,
  reviewed_ms      INTEGER,
  rule_version     TEXT    NOT NULL); -- correlation rule-set version
DROP TABLE incidents;
ALTER TABLE incidents_rebuilt RENAME TO incidents;
CREATE INDEX idx_incidents_state_verdict ON incidents(state, verdict);
CREATE INDEX idx_incidents_opened        ON incidents(opened_ms);
CREATE INDEX idx_incidents_signature     ON incidents(signature_hash, last_ms);

CREATE TABLE findings_rebuilt (
  id                INTEGER PRIMARY KEY,
  incident_id       INTEGER REFERENCES incidents(id) ON DELETE CASCADE,
  analyzer_id       TEXT    NOT NULL,
  analyzer_version  INTEGER NOT NULL,
  analyzer_origin   TEXT    NOT NULL,         -- bundled | local_plugin (downloaded withdrawn: analyzer bundles ship in the APK)
  signal_id         TEXT    NOT NULL,         -- verdict-model signal key
  severity          TEXT    NOT NULL,         -- analyzer severity; never shown to users
  strength          TEXT    NOT NULL,         -- signal class key: weak | medium | strong | corroboration (corroboration findings are stored too)
  reason_key        TEXT    NOT NULL,
  sim_id            INTEGER REFERENCES sims(id),
  cell_key          TEXT,
  ts_ms             INTEGER NOT NULL,
  gates_evaluated   TEXT    NOT NULL,         -- JSON [{gate, fired}]
  replay_run_id     INTEGER REFERENCES replay_runs(id) ON DELETE CASCADE);  -- NULL = live
DROP TABLE findings;
ALTER TABLE findings_rebuilt RENAME TO findings;
CREATE INDEX idx_findings_incident  ON findings(incident_id);
CREATE INDEX idx_findings_signal_ts ON findings(signal_id, ts_ms);
CREATE INDEX idx_findings_replay    ON findings(replay_run_id);

-- ===== unusual-paging detector removed =====
-- Its two tables go. Old incident rows stay and show as information.
DROP INDEX idx_paging_sim_ts;
DROP TABLE paging_records;
DROP TABLE paging_bins;
UPDATE incidents SET kind = 'info' WHERE kind = 'unusual_paging';

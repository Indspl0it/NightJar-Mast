-- NightJar Mast store schema, version 1.
--
-- This is the frozen schema text. The Room entities make these tables column for column and index
-- for index, and the exported Room schema JSON next to this file must match it. Unit tests in the
-- store module compare both with this file. Change it only together with a schema migration.
--
-- Room cannot write a table-level or column-level UNIQUE constraint. The entities use a unique index
-- on the same columns instead. Room also marks every primary-key column NOT NULL and gives row-id keys
-- AUTOINCREMENT. The tests allow these differences and no others.

-- ===== core =====
CREATE TABLE schema_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);   -- schema_version, created_ms, last_vacuum_ms

CREATE TABLE sims (
  id              INTEGER PRIMARY KEY,
  iccid_hash      TEXT    NOT NULL UNIQUE,
  iccid_tail      TEXT,                       -- last 4 digits, display only
  slot            INTEGER,                    -- last known slot (0/1); NULL when removed
  sub_id          INTEGER,                    -- last Android subscription id
  home_plmn       TEXT,                       -- "001-01"
  operator_name   TEXT,
  chip_color      TEXT    NOT NULL,           -- design-token key; the same SIM colour on every screen
  first_seen_ms   INTEGER NOT NULL,
  last_seen_ms    INTEGER NOT NULL,
  active          INTEGER NOT NULL DEFAULT 1);
CREATE INDEX idx_sims_slot ON sims(slot);

-- ===== events and raw evidence =====
CREATE TABLE events (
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
  emergency       INTEGER NOT NULL DEFAULT 0, -- tagged by the emergency guard
  UNIQUE (boot_id, source, seq));
CREATE INDEX idx_events_ts          ON events(ts_ms);
CREATE INDEX idx_events_sim_type_ts ON events(sim_id, type, ts_ms);
CREATE INDEX idx_events_cell_ts     ON events(cell_key, ts_ms);

CREATE TABLE raw_frames (
  id                 INTEGER PRIMARY KEY,
  boot_id            TEXT    NOT NULL,
  raw_ref            INTEGER NOT NULL,        -- bridge ring reference
  ts_ms              INTEGER NOT NULL,
  codec              TEXT    NOT NULL,        -- diag_hdlc | qmi | okl | hal | fw
  log_code           INTEGER,                 -- DIAG log code or F3 SSID where applicable
  identifier_bearing INTEGER NOT NULL DEFAULT 0,  -- mmgsdi / UIM content: always dropped on export
  available          INTEGER NOT NULL DEFAULT 1,  -- 0 = ring overwritten before copy
  bytes              BLOB,
  UNIQUE (boot_id, raw_ref));
CREATE INDEX idx_raw_frames_ts ON raw_frames(ts_ms);

CREATE TABLE raw_slices (
  id                  INTEGER PRIMARY KEY,
  kind                TEXT    NOT NULL,       -- qmdl | pcap
  from_ms             INTEGER NOT NULL,
  to_ms               INTEGER NOT NULL,
  file_name           TEXT    NOT NULL,       -- under filesDir/slices/, encrypted
  size_bytes          INTEGER NOT NULL,
  sha256              TEXT    NOT NULL,       -- of plaintext
  incident_id         INTEGER REFERENCES incidents(id) ON DELETE SET NULL,
  reason              TEXT    NOT NULL,       -- incident | on_demand
  state               TEXT    NOT NULL,       -- writing | complete | failed
  created_ms          INTEGER NOT NULL);
CREATE INDEX idx_raw_slices_incident ON raw_slices(incident_id);
CREATE INDEX idx_raw_slices_from     ON raw_slices(from_ms);

CREATE TABLE pins (                           -- retention exemptions (incident windows and pinned evidence)
  id              INTEGER PRIMARY KEY,
  incident_id     INTEGER REFERENCES incidents(id) ON DELETE CASCADE,
  from_ms         INTEGER NOT NULL,
  to_ms           INTEGER NOT NULL,
  sim_id          INTEGER REFERENCES sims(id),  -- NULL = all SIMs
  reason          TEXT    NOT NULL,             -- incident_window | user
  created_ms      INTEGER NOT NULL);
CREATE INDEX idx_pins_range    ON pins(from_ms, to_ms);
CREATE INDEX idx_pins_incident ON pins(incident_id);

CREATE TABLE pinned_events (                  -- evidence-only pins (Info incidents)
  incident_id     INTEGER NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
  event_id        INTEGER NOT NULL REFERENCES events(id) ON DELETE CASCADE,
  PRIMARY KEY (incident_id, event_id));
CREATE INDEX idx_pinned_events_event ON pinned_events(event_id);

-- ===== incidents and findings =====
CREATE TABLE incidents (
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
  rule_version     TEXT    NOT NULL,          -- correlation rule-set version
  shadow           INTEGER NOT NULL DEFAULT 0);
CREATE INDEX idx_incidents_state_verdict ON incidents(state, verdict);
CREATE INDEX idx_incidents_opened        ON incidents(opened_ms);
CREATE INDEX idx_incidents_signature     ON incidents(signature_hash, last_ms);

CREATE TABLE incident_sims (
  incident_id INTEGER NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
  sim_id      INTEGER NOT NULL REFERENCES sims(id),
  PRIMARY KEY (incident_id, sim_id));
CREATE INDEX idx_incident_sims_sim ON incident_sims(sim_id);

CREATE TABLE incident_cells (
  incident_id INTEGER NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
  cell_key    TEXT    NOT NULL,
  role        TEXT    NOT NULL,               -- serving | source | target | neighbour
  PRIMARY KEY (incident_id, cell_key, role));
CREATE INDEX idx_incident_cells_cell ON incident_cells(cell_key);

CREATE TABLE incident_gates (
  incident_id INTEGER NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
  gate_id     TEXT    NOT NULL,               -- attach_window | emergency_session | roaming_foreign_plmn | two_g_normal_here |
                                              -- coverage_hole | second_sim_witness | arrival | inflight_maritime
                                              -- home_network | not_recent_long_disconnect | not_emergency | familiar_area (12 gates in all)
  fired_ms    INTEGER NOT NULL,
  detail      TEXT,                           -- e.g. witness SIM or learned-2G place key
  PRIMARY KEY (incident_id, gate_id));

CREATE TABLE incident_actions (
  id           INTEGER PRIMARY KEY,
  incident_id  INTEGER NOT NULL REFERENCES incidents(id) ON DELETE CASCADE,
  feature_id   TEXT    NOT NULL,              -- protection feature id / action plugin id
  journal_txn  TEXT    REFERENCES journal(txn_id),
  initiated_by TEXT    NOT NULL,              -- user | policy | notification
  outcome      TEXT    NOT NULL,              -- applied | failed | vetoed | reverted
  ts_ms        INTEGER NOT NULL);
CREATE INDEX idx_incident_actions_incident ON incident_actions(incident_id);

CREATE TABLE findings (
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
  shadow            INTEGER NOT NULL DEFAULT 0,
  replay_run_id     INTEGER REFERENCES replay_runs(id) ON DELETE CASCADE);  -- NULL = live
CREATE INDEX idx_findings_incident  ON findings(incident_id);
CREATE INDEX idx_findings_signal_ts ON findings(signal_id, ts_ms);
CREATE INDEX idx_findings_replay    ON findings(replay_run_id);

CREATE TABLE finding_evidence (
  finding_id INTEGER NOT NULL REFERENCES findings(id) ON DELETE CASCADE,
  event_id   INTEGER NOT NULL,                -- events.id; no FK because events age out unless pinned
  seq        INTEGER NOT NULL,
  PRIMARY KEY (finding_id, event_id));
CREATE INDEX idx_finding_evidence_event ON finding_evidence(event_id);

CREATE TABLE shadow_verdicts (                -- would-be verdicts of signals in shadow mode
  id               INTEGER PRIMARY KEY,
  ts_ms            INTEGER NOT NULL,
  sim_id           INTEGER REFERENCES sims(id),
  signal_id        TEXT    NOT NULL,
  incident_kind    TEXT    NOT NULL,
  would_be_verdict INTEGER NOT NULL,
  live_verdict     INTEGER NOT NULL,
  live_incident_id INTEGER REFERENCES incidents(id) ON DELETE SET NULL,
  finding_id       INTEGER REFERENCES findings(id) ON DELETE SET NULL);
CREATE INDEX idx_shadow_signal_ts ON shadow_verdicts(signal_id, ts_ms);

CREATE TABLE signal_validation (              -- checks a signal must pass before it is enabled
  signal_id          TEXT PRIMARY KEY,
  state              TEXT    NOT NULL,        -- shadow | enabled | info_only
  parser_captures    INTEGER NOT NULL DEFAULT 0,
  parser_pass_ms     INTEGER,
  fa_days            INTEGER,
  fa_wal_per_week    REAL,                    -- max over SIMs
  fa_likely_count    INTEGER,
  fa_pass_ms         INTEGER,
  replay_state       TEXT,                    -- pass | fail | no_corpus
  replay_pass_ms     INTEGER,
  changed_ms         INTEGER NOT NULL,
  changed_by         TEXT    NOT NULL);       -- bundled | user (download withdrawn: analyzer bundles ship in the APK)

-- ===== radio history =====
CREATE TABLE cells (                          -- one row per cell key (aggregate)
  cell_key         TEXT PRIMARY KEY,
  net_type              TEXT    NOT NULL,
  mcc              INTEGER,
  mnc              INTEGER,
  tac_lac          INTEGER,
  cid              INTEGER,                   -- CI / ECI / NCI
  pci              INTEGER,
  arfcn            INTEGER,
  band             TEXT,
  first_seen_ms    INTEGER NOT NULL,
  last_seen_ms     INTEGER NOT NULL,
  serving_count    INTEGER NOT NULL DEFAULT 0,
  neighbour_count  INTEGER NOT NULL DEFAULT 0,
  approx_lat       REAL,                      -- centroid of own fixes while serving
  approx_lon       REAL,
  approx_acc_m     REAL,
  last_rsrp        REAL,
  incident_count   INTEGER NOT NULL DEFAULT 0,
  tower_listed     INTEGER);                  -- withdrawn (no external tower data): always NULL
CREATE INDEX idx_cells_last_seen ON cells(last_seen_ms);
CREATE INDEX idx_cells_plmn_tac  ON cells(mcc, mnc, tac_lac);
CREATE INDEX idx_cells_pci_arfcn ON cells(pci, arfcn);

CREATE TABLE cell_sightings (
  id          INTEGER PRIMARY KEY,
  ts_ms       INTEGER NOT NULL,
  sim_id      INTEGER REFERENCES sims(id),
  cell_key    TEXT    NOT NULL,
  role        TEXT    NOT NULL,               -- serving | neighbour
  rsrp        REAL,
  lat         REAL,
  lon         REAL,
  acc_m       REAL);
CREATE INDEX idx_cell_sightings_cell_ts ON cell_sightings(cell_key, ts_ms);
CREATE INDEX idx_cell_sightings_ts      ON cell_sightings(ts_ms);

CREATE TABLE cell_samples (                   -- serving cell, 1 Hz / 5 s
  id          INTEGER PRIMARY KEY,
  ts_ms       INTEGER NOT NULL,
  sim_id      INTEGER NOT NULL REFERENCES sims(id),
  net_type         TEXT    NOT NULL,
  band        TEXT,
  arfcn       INTEGER,
  pci         INTEGER,
  cell_key    TEXT,
  tac         INTEGER,
  rsrp        REAL,                           -- NR: SS-RSRP
  rsrq        REAL,                           -- NR: SS-RSRQ
  sinr        REAL,                           -- NR: SS-SINR
  ta          INTEGER,
  nr_state    TEXT,                           -- none | nsa | sa
  screen_on   INTEGER NOT NULL);
CREATE INDEX idx_cell_samples_sim_ts ON cell_samples(sim_id, ts_ms);

CREATE TABLE cell_sample_rollups (
  sim_id        INTEGER NOT NULL REFERENCES sims(id),
  minute_ms     INTEGER NOT NULL,
  cell_key      TEXT,                         -- dominant cell in the minute
  net_type           TEXT,                         -- dominant network type
  net_type_seconds   TEXT    NOT NULL,             -- JSON {"lte":42,"nr":18}
  rsrp_min REAL, rsrp_mean REAL, rsrp_max REAL,
  rsrq_min REAL, rsrq_mean REAL, rsrq_max REAL,
  sinr_min REAL, sinr_mean REAL, sinr_max REAL,
  ta_min INTEGER, ta_max INTEGER,
  sample_count  INTEGER NOT NULL,
  PRIMARY KEY (sim_id, minute_ms));

CREATE TABLE neighbour_reports (
  id               INTEGER PRIMARY KEY,
  ts_ms            INTEGER NOT NULL,
  sim_id           INTEGER NOT NULL REFERENCES sims(id),
  serving_cell_key TEXT,
  neighbours       BLOB    NOT NULL);         -- packed [net_type, arfcn, pci, rsrp, rsrq, cell_key?]
CREATE INDEX idx_neighbour_reports_sim_ts ON neighbour_reports(sim_id, ts_ms);

CREATE TABLE sib_neighbour_lists (
  id               INTEGER PRIMARY KEY,
  ts_ms            INTEGER NOT NULL,
  sim_id           INTEGER NOT NULL REFERENCES sims(id),
  serving_cell_key TEXT    NOT NULL,
  advertised       BLOB    NOT NULL);         -- packed [net_type, arfcn, pci?]; empty = "no neighbours advertised"
CREATE INDEX idx_sib_lists_cell ON sib_neighbour_lists(serving_cell_key, ts_ms);

CREATE TABLE paging_records (
  id              INTEGER PRIMARY KEY,
  ts_ms           INTEGER NOT NULL,
  sim_id          INTEGER NOT NULL REFERENCES sims(id),
  cell_key        TEXT,
  identity_type   TEXT    NOT NULL,           -- tmsi | s_tmsi | 5g_s_tmsi | imsi | unknown
  cause           TEXT,
  matched_to_self INTEGER NOT NULL,
  followed_by     TEXT    NOT NULL,           -- call | sms | data | none | pending
  event_id        INTEGER);
CREATE INDEX idx_paging_sim_ts ON paging_records(sim_id, ts_ms);

CREATE TABLE paging_bins (                    -- 15-minute bins
  sim_id            INTEGER NOT NULL REFERENCES sims(id),
  bin_start_ms      INTEGER NOT NULL,
  count             INTEGER NOT NULL,
  imsi_count        INTEGER NOT NULL,
  matched_count     INTEGER NOT NULL,
  no_followup_count INTEGER NOT NULL,
  PRIMARY KEY (sim_id, bin_start_ms));

CREATE TABLE location_fixes (
  id        INTEGER PRIMARY KEY,
  ts_ms     INTEGER NOT NULL,
  lat       REAL    NOT NULL,
  lon       REAL    NOT NULL,
  acc_m     REAL,
  speed_mps REAL,
  provider  TEXT    NOT NULL,                 -- gps | passive
  moving    INTEGER NOT NULL);
CREATE INDEX idx_location_ts ON location_fixes(ts_ms);

CREATE TABLE modem_rates (                    -- every 10 s
  ts_ms     INTEGER NOT NULL,
  sim_id    INTEGER NOT NULL DEFAULT -1,      -- -1 = modem-wide
  msg_class TEXT    NOT NULL,                 -- e.g. "0x9E:0xB0C0", "diag_total"
  count     INTEGER NOT NULL,
  bytes     INTEGER NOT NULL,
  PRIMARY KEY (ts_ms, msg_class, sim_id));

CREATE TABLE modem_rate_rollups (
  minute_ms INTEGER NOT NULL,
  sim_id    INTEGER NOT NULL DEFAULT -1,
  msg_class TEXT    NOT NULL,
  count     INTEGER NOT NULL,
  bytes     INTEGER NOT NULL,
  PRIMARY KEY (minute_ms, msg_class, sim_id));

CREATE TABLE modem_restarts (
  id               INTEGER PRIMARY KEY,
  ts_ms            INTEGER NOT NULL,
  reason           TEXT,                      -- SSR reason / devcoredump summary
  ssr_count        INTEGER,
  cell_key         TEXT,
  crash_marker_ref INTEGER,                   -- bridge ring crash marker
  event_id         INTEGER);
CREATE INDEX idx_modem_restarts_ts ON modem_restarts(ts_ms);

CREATE TABLE monitoring_gaps (
  id        INTEGER PRIMARY KEY,
  start_ms  INTEGER NOT NULL,
  end_ms    INTEGER,                          -- NULL while open
  cause     TEXT    NOT NULL,                 -- bridge_down | app_killed | reboot | writer_overflow | mask_lost |
                                              -- monitoring_off | qdb_mismatch | db_recovery
  sim_id    INTEGER);
CREATE INDEX idx_gaps_start ON monitoring_gaps(start_ms);

CREATE TABLE net_type_spans (                      -- network-type strip data
  id          INTEGER PRIMARY KEY,
  sim_id      INTEGER NOT NULL REFERENCES sims(id),
  start_ms    INTEGER NOT NULL,
  end_ms      INTEGER,
  net_type         TEXT    NOT NULL,               -- nr | lte | umts | gsm | none
  nr_state    TEXT,
  cipher      TEXT,                           -- on | off | unknown
  cell_key    TEXT);
CREATE INDEX idx_net_type_spans_sim_start ON net_type_spans(sim_id, start_ms);

CREATE TABLE two_g_presence (                 -- learned: is 2G normal for this network at this place
  plmn             TEXT    NOT NULL,          -- serving PLMN, "001-01"
  place_key        TEXT    NOT NULL,          -- same place key as the own-history tower trust
  days_seen        INTEGER NOT NULL DEFAULT 0,  -- separate days this PLMN's 2G cells were used here with no incident
  first_day        INTEGER,                   -- local day number (days since epoch)
  last_day         INTEGER,
  sib_geran_seen   INTEGER NOT NULL DEFAULT 0,  -- 1 = this PLMN's secured LTE cells here broadcast GERAN neighbours
  last_incident_ms INTEGER,
  PRIMARY KEY (plmn, place_key));

CREATE TABLE wifi_familiar (                  -- learned: Wi-Fi networks used on separate days
  bssid_hash   TEXT    PRIMARY KEY,           -- HMAC with the per-install secret; never the raw BSSID
  ssid_hash    TEXT    NOT NULL,              -- HMAC with the per-install secret; never the raw SSID
  days_seen    INTEGER NOT NULL DEFAULT 0,    -- familiar at 3 or more
  first_day    INTEGER NOT NULL,              -- local day number (days since epoch)
  last_day     INTEGER NOT NULL);
CREATE INDEX idx_wifi_familiar_ssid ON wifi_familiar(ssid_hash);

-- ===== public data =====
-- Withdrawn: external tower data (tower_packs, non-own towers sources, tower pack kinds) and the CVE pack kinds.
-- The lines stay because the schema is frozen; removal happens only through a schema-change task.
-- Only towers rows with source own are written.
CREATE TABLE tower_packs (
  id            INTEGER PRIMARY KEY,
  source        TEXT    NOT NULL,             -- withdrawn: ocid_mirror | ocid_direct | beacondb | operator
  mcc           INTEGER NOT NULL,
  version       TEXT    NOT NULL,             -- source export date
  row_count     INTEGER NOT NULL,
  sha256        TEXT    NOT NULL,
  region_filter TEXT,                         -- NULL = whole MCC; else JSON list of tile_boxes ids
  state         TEXT    NOT NULL,             -- importing | active | superseded
  imported_ms   INTEGER NOT NULL);
CREATE INDEX idx_tower_packs_mcc ON tower_packs(mcc, state);

CREATE TABLE towers (
  id             INTEGER PRIMARY KEY,
  pack_id        INTEGER REFERENCES tower_packs(id) ON DELETE CASCADE,   -- NULL for source own
  source         TEXT    NOT NULL,            -- own (withdrawn: ocid_mirror | ocid_direct | beacondb | operator)
  radio          TEXT    NOT NULL,            -- gsm | umts | lte | nr
  mcc            INTEGER NOT NULL,
  mnc            INTEGER NOT NULL,
  area           INTEGER NOT NULL,            -- LAC / TAC
  cid            INTEGER NOT NULL,
  lat            REAL,
  lon            REAL,
  range_m        INTEGER,
  samples        INTEGER,
  src_created_ms INTEGER,
  src_updated_ms INTEGER,
  first_seen_ms  INTEGER,                     -- own history
  last_seen_ms   INTEGER,
  trust          TEXT);                       -- JSON {seen_before, distance, band, neighbours, encryption}; written by detectors (seen_before replaces the withdrawn listed stage)
CREATE UNIQUE INDEX idx_towers_key ON towers(radio, mcc, mnc, area, cid, source);
CREATE INDEX idx_towers_pack ON towers(pack_id);
CREATE INDEX idx_towers_geo ON towers(lat, lon);               -- area queries for the map

CREATE TABLE data_packs (                     -- installed downloaded artifacts
  id            INTEGER PRIMARY KEY,
  kind          TEXT    NOT NULL,             -- tiles_box | city_pack (withdrawn: op2g, analyzers, profiles, cve, tower_mcc; signed data ships in the APK)
  pack_key      TEXT    NOT NULL,             -- e.g. "tiles:box:12" (withdrawn forms: "cve", "tower:404")
  version       INTEGER NOT NULL,             -- monotonic; downgrades refused
  sha256        TEXT    NOT NULL,
  size_bytes    INTEGER NOT NULL,
  signer_key    TEXT,                         -- withdrawn (nothing signed is downloaded): always NULL
  path          TEXT    NOT NULL,
  state         TEXT    NOT NULL,             -- active | previous | rejected
  reject_reason TEXT,
  installed_ms  INTEGER NOT NULL);
CREATE UNIQUE INDEX idx_data_packs_key_version ON data_packs(pack_key, version);

CREATE TABLE tile_boxes (
  id           INTEGER PRIMARY KEY,
  west         REAL    NOT NULL,              -- grid-snapped
  south        REAL    NOT NULL,
  east         REAL    NOT NULL,
  north        REAL    NOT NULL,
  zmin         INTEGER NOT NULL,
  zmax         INTEGER NOT NULL,
  kind         TEXT    NOT NULL,              -- wide | city
  city_key     TEXT,
  tile_count   INTEGER NOT NULL,
  done_count   INTEGER NOT NULL DEFAULT 0,
  bytes        INTEGER NOT NULL DEFAULT 0,
  state        TEXT    NOT NULL,              -- planned | fetching | complete | failed
  created_ms   INTEGER NOT NULL,
  last_used_ms INTEGER);

CREATE TABLE downloads (                      -- request log (download audit; never user data)
  id             INTEGER PRIMARY KEY,
  ts_ms          INTEGER NOT NULL,
  job_id         TEXT    NOT NULL,
  purpose        TEXT    NOT NULL,            -- tiles (withdrawn: op2g, analyzers, profiles, towers, cve)
  host           TEXT    NOT NULL,
  path           TEXT    NOT NULL,            -- secret query values replaced by "•••"
  method         TEXT    NOT NULL,            -- always GET
  bytes_in       INTEGER NOT NULL,
  bytes_out      INTEGER NOT NULL,            -- request body bytes; always 0
  status         INTEGER,                     -- HTTP status; NULL when blocked or failed before a response
  duration_ms    INTEGER,
  region_box     TEXT,                        -- "W,S,E,N" grid box
  blocked_reason TEXT);                       -- NULL = sent
CREATE INDEX idx_downloads_ts ON downloads(ts_ms);

-- ===== control state =====
CREATE TABLE baselines (
  id             INTEGER PRIMARY KEY,
  sim_id         INTEGER NOT NULL REFERENCES sims(id),
  plmn           TEXT    NOT NULL,
  metric         TEXT    NOT NULL,            -- paging_per_hour | identity_exposure_ratio | rejects_per_hour:<class> |
                                              -- meta_rate:<log_code> | si_rereads_per_hour | crashes_per_week | rlf_per_hour
  area_key       TEXT    NOT NULL DEFAULT '', -- optional cell-cluster key; '' = whole operator
  bin            INTEGER NOT NULL,            -- 0..167 weekday x hour; -1 = global
  stats          BLOB    NOT NULL,            -- median, MAD, EWMA, n
  learning_state TEXT    NOT NULL,            -- learning | ready
  learning_days  INTEGER NOT NULL,
  updated_ms     INTEGER NOT NULL,
  UNIQUE (sim_id, plmn, metric, area_key, bin));

CREATE TABLE analyzer_state (
  analyzer_id      TEXT    NOT NULL,
  sim_id           INTEGER NOT NULL,          -- -1 = SIM-independent
  analyzer_version INTEGER NOT NULL,
  state            BLOB    NOT NULL,
  last_seq         INTEGER,
  checkpoint_ms    INTEGER NOT NULL,
  PRIMARY KEY (analyzer_id, sim_id));

CREATE TABLE policy_state (                   -- one row per SIM, plus sim_id = -1 for global
  sim_id              INTEGER PRIMARY KEY,
  level               TEXT    NOT NULL,       -- watch | guard | lockdown
  lockdown_active     INTEGER NOT NULL DEFAULT 0,
  lockdown_end_kind   TEXT,                   -- one_hour | here | until_stop
  lockdown_end_value  TEXT,                   -- end time ms, or place id
  lockdown_started_ms INTEGER,
  updated_ms          INTEGER NOT NULL);

CREATE TABLE policy_overrides (               -- shield overrides
  sim_id      INTEGER NOT NULL,               -- -1 = all SIMs
  feature_id  TEXT    NOT NULL,
  value       TEXT    NOT NULL,               -- JSON
  set_ms      INTEGER NOT NULL,
  PRIMARY KEY (sim_id, feature_id));

CREATE TABLE policy_triggers (
  id             INTEGER PRIMARY KEY,
  kind           TEXT    NOT NULL,            -- schedule | geofence | wifi | incident | manual
  config         TEXT    NOT NULL,            -- JSON
  overlay        TEXT    NOT NULL,            -- JSON feature -> value
  enabled        INTEGER NOT NULL,
  active         INTEGER NOT NULL DEFAULT 0,
  last_change_ms INTEGER);

CREATE TABLE desired_state (                  -- last computed desired state, per SIM
  sim_id      INTEGER NOT NULL,
  feature_id  TEXT    NOT NULL,
  value       TEXT    NOT NULL,
  source      TEXT    NOT NULL,               -- emergency_veto | safety | lockdown | override | trigger:<id> | preset
  computed_ms INTEGER NOT NULL,
  PRIMARY KEY (sim_id, feature_id));

CREATE TABLE journal (                        -- enforcement transactions (write-ahead journal)
  txn_id            TEXT PRIMARY KEY,         -- transaction id: the 64-bit TxnId as unsigned decimal text, as in the IPC and the event schema
  feature_id        TEXT    NOT NULL,
  action_id         TEXT    NOT NULL,
  mechanism         TEXT    NOT NULL,         -- framework | hal | nv | qmi | hook | firewall | research
  target            TEXT    NOT NULL,         -- path / API / item
  sim_id            INTEGER,
  prev_value        BLOB,
  prev_absent       INTEGER NOT NULL DEFAULT 0,  -- 1 = target did not exist before
  new_value         BLOB,
  readback          BLOB,
  state             TEXT    NOT NULL,         -- begun | aborted | committed | failed | reverted
  trigger           TEXT    NOT NULL,         -- preset | override | trigger:<id> | lockdown | research | restore_all
  abort_reason      TEXT,
  risky             INTEGER NOT NULL DEFAULT 0,
  watchdog_until_ms INTEGER,
  revert_of_txn     TEXT REFERENCES journal(txn_id),
  begun_ms          INTEGER NOT NULL,
  committed_ms      INTEGER,
  reverted_ms       INTEGER);
CREATE INDEX idx_journal_state   ON journal(state);
CREATE INDEX idx_journal_feature ON journal(feature_id, begun_ms);

CREATE TABLE backups (
  id           INTEGER PRIMARY KEY,
  partition    TEXT    NOT NULL,              -- modemst1 | modemst2 | fsg | fsc | persist | devinfo | modem_a | modem_b
  sha256       TEXT    NOT NULL,
  size_bytes   INTEGER NOT NULL,
  ts_ms        INTEGER NOT NULL,
  location     TEXT    NOT NULL,              -- app-private path
  modem_build  TEXT,
  verified_ms  INTEGER,
  exported_ms  INTEGER);
CREATE INDEX idx_backups_partition_ts ON backups(partition, ts_ms);

-- ===== activity logs (alerts, exports, research) =====
CREATE TABLE notifications (
  id                INTEGER PRIMARY KEY,
  ts_ms             INTEGER NOT NULL,
  incident_id       INTEGER REFERENCES incidents(id) ON DELETE SET NULL,
  sim_id            INTEGER,
  kind              TEXT    NOT NULL,         -- heads_up | silent | update | back_to_normal | digest | suppressed
  channel           TEXT,
  verdict           INTEGER,
  suppressed_reason TEXT,                     -- rate_limit | muted | frequency | emergency | shadow
  digest_id         INTEGER,                  -- groups items delivered in one digest
  delivered_ms      INTEGER);
CREATE INDEX idx_notifications_sim_kind_ts ON notifications(sim_id, kind, ts_ms);
CREATE INDEX idx_notifications_digest      ON notifications(digest_id);

CREATE TABLE mutes (                          -- per-signal mute log (every mute and unmute is logged)
  id          INTEGER PRIMARY KEY,
  signal_id   TEXT    NOT NULL,               -- verdict-model signal key or incident kind
  sim_id      INTEGER,                        -- NULL = all SIMs
  muted_ms    INTEGER NOT NULL,
  until_ms    INTEGER,                        -- NULL = until unmuted
  source      TEXT    NOT NULL,               -- incident | settings | suggestion
  unmuted_ms  INTEGER);
CREATE INDEX idx_mutes_signal ON mutes(signal_id, unmuted_ms);

CREATE TABLE exports (
  id            INTEGER PRIMARY KEY,
  ts_ms         INTEGER NOT NULL,
  kind          TEXT    NOT NULL,             -- evidence | developer
  incident_ids  TEXT,                         -- JSON list
  from_ms       INTEGER,
  to_ms         INTEGER,
  redaction     TEXT    NOT NULL,             -- default | unredacted
  includes_raw  INTEGER NOT NULL DEFAULT 0,
  chain_head    TEXT,
  file_sha256   TEXT    NOT NULL,
  size_bytes    INTEGER NOT NULL);

CREATE TABLE replay_runs (
  id          INTEGER PRIMARY KEY,
  created_ms  INTEGER NOT NULL,
  source      TEXT    NOT NULL,               -- recorder | qmdl_file | pcap_file | corpus
  source_ref  TEXT,                           -- range or file sha256
  analyzers   TEXT    NOT NULL,               -- JSON [{id, version, origin}]
  state       TEXT    NOT NULL,               -- queued | running | complete | failed | cancelled
  checkpoint  BLOB,
  summary     TEXT,                           -- JSON per version: findings, verdict counts, diff
  finished_ms INTEGER);

CREATE TABLE corpus_traces (                  -- labelled traces for rule testing
  id          INTEGER PRIMARY KEY,
  name        TEXT    NOT NULL,
  origin      TEXT    NOT NULL,               -- srsran | open5gs | devilray | snoopsnitch | rayhunter | other
  file_name   TEXT    NOT NULL,
  sha256      TEXT    NOT NULL UNIQUE,
  labels      TEXT    NOT NULL,               -- JSON [{from_ms, to_ms, attack, signal_ids}]
  imported_ms INTEGER NOT NULL);

CREATE TABLE corpus_results (
  run_id           INTEGER NOT NULL REFERENCES replay_runs(id) ON DELETE CASCADE,
  analyzer_id      TEXT    NOT NULL,
  analyzer_version INTEGER NOT NULL,
  tp               INTEGER NOT NULL,
  fp               INTEGER NOT NULL,
  fn               INTEGER NOT NULL,
  precision        REAL,
  recall           REAL,
  PRIMARY KEY (run_id, analyzer_id, analyzer_version));

CREATE TABLE research_audit (
  id          INTEGER PRIMARY KEY,
  ts_ms       INTEGER NOT NULL,
  tool        TEXT    NOT NULL,               -- nv_explorer | qmi_console | log_mask | capture | plugin_import | probe
  action      TEXT    NOT NULL,
  target      TEXT,
  is_write    INTEGER NOT NULL,
  journal_txn TEXT REFERENCES journal(txn_id),
  result      TEXT);
CREATE INDEX idx_research_audit_ts ON research_audit(ts_ms);

CREATE TABLE wipe_log (                       -- the only record a partial wipe leaves
  id      INTEGER PRIMARY KEY,
  ts_ms   INTEGER NOT NULL,
  scope   TEXT    NOT NULL);                  -- older_than:<days> | incident | all_history

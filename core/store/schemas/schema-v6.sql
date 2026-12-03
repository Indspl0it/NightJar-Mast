-- NightJar Mast store schema, version 6: the changes on top of version 5 (`schema-v1.sql`, `schema-v2.sql`,
-- `schema-v3.sql`, `schema-v4.sql`, `schema-v5.sql`).
--
-- The full schema of version 6 is `schema-v1.sql`, then `schema-v2.sql`, then `schema-v3.sql`, then
-- `schema-v4.sql`, then `schema-v5.sql`, then this file. This file adds the `map_regions` table: one row for
-- each build of a downloaded map region file. The offline map reads these files. The Room entities make the
-- table column for column, and the exported Room schema JSON (`6.json`) must match it. The migration from
-- version 5 (`StoreMigrations`) only creates the table: no row of another table changes.
-- ===== map region files =====
CREATE TABLE map_regions (
  id            TEXT    NOT NULL,                -- region id of the signed manifest: lower-case letters, digits, hyphens
  build         TEXT    NOT NULL,                -- build of the file: digits
  name          TEXT    NOT NULL,
  country       TEXT    NOT NULL,                -- two-letter country code
  west          REAL    NOT NULL,                -- bounds of the region
  south         REAL    NOT NULL,
  east          REAL    NOT NULL,
  north         REAL    NOT NULL,
  bytes         INTEGER NOT NULL,                -- size of the whole file, from the manifest
  done_bytes    INTEGER NOT NULL,                -- bytes of the partial file that are on the phone
  sha256        TEXT    NOT NULL,                -- SHA-256 of the whole file, from the manifest
  etag          TEXT,                            -- validator of the partial file for a resume
  state         TEXT    NOT NULL,                -- 'pending', 'complete' or 'corrupt'
  pinned        INTEGER NOT NULL,                -- 1 = the user chose the region: the size cap never removes it
  created_ms    INTEGER NOT NULL,
  last_used_ms  INTEGER,
  file_name     TEXT    NOT NULL,                -- plain file name in the folder of the region
  PRIMARY KEY (id, build));

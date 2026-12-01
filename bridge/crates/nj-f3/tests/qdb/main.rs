//! Tests of the message database loader, the hash index and acquisition.
//!
//! The real database is never part of the repository. These tests use a
//! synthetic table (`fixtures/table.txt`) and a `.qdb` file built from it by
//! Python's `zlib` in the device layout (`fixtures/synthetic.qdb`). The
//! expected rows (`fixtures/table.rows.tsv`) come from the row rule of the
//! reference decoder, run in Python on the same table.
//!
//! `device.rs` compares against the device database. It is ignored by
//! default and runs with `--ignored` when the environment names the files.

#[cfg(test)]
mod support;

#[cfg(test)]
mod acquire;
#[cfg(test)]
mod device;
#[cfg(test)]
mod index_cache;
#[cfg(test)]
mod properties;
#[cfg(test)]
mod table;

//! Tests of the F3 frame decoder and argument renderer.
//!
//! The real message database and real captures are never part of the repository. The golden
//! files in `golden/` are:
//!
//! * `main.qdb.txt` and `oem.qdb.txt`: database subsets with only the rows that the golden
//!   frames use, plus synthetic edge rows (file `synthetic_edge.c`).
//! * `valid.qmdl`: well-formed frames with synthetic arguments and times. `valid.f3dec.txt` and
//!   `valid.f3dec.counts.txt` are the output of the reference decoder `f3dec.py` on it.
//! * `edges.qmdl`: malformed frames, and frames where this decoder differs from the reference on
//!   purpose (qdb routing by selector, section checks, skipped `0x9D` variants, capped widths).
//! * `expected.jsonl` and `expected.stats.json`: the expected records and counters, from a
//!   Python model of the decoder rules that also reproduces the reference output.
//! * `render_vectors.tsv`: single-conversion formats rendered by Python's `%` operator.
//!
//! `device.rs` runs on real captures. It is ignored by default and runs with `--ignored` when
//! the environment names the files.

#[cfg(test)]
mod support;

#[cfg(test)]
mod device;
#[cfg(test)]
mod frames;
#[cfg(test)]
mod golden;
#[cfg(test)]
mod properties;
#[cfg(test)]
mod render;
#[cfg(test)]
mod tables;

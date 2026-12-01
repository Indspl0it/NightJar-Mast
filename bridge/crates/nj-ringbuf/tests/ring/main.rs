//! Ring buffer tests: file format, records, kill and restart, replay, wipe,
//! corruption and limits.

// Test code: an overflow panic here fails the test, which is wanted.
#![allow(clippy::arithmetic_side_effects)]
#![cfg(any(target_os = "linux", target_os = "android"))]

// Marked as test code so the test lint settings (unwrap allowed) also cover the helper
// functions, which are not #[test] functions themselves.
#[cfg(test)]
mod corruption;
#[cfg(test)]
mod format;
#[cfg(test)]
mod limits;
#[cfg(test)]
mod recovery;
#[cfg(test)]
mod replay;
#[cfg(test)]
mod support;
#[cfg(test)]
mod wipe;

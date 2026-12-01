//! Tests for the DIAG command channel and the outbound allow-list.

mod allow_list;
mod channel;
mod echo;
// Test-only support code, marked so the test lint settings (unwrap allowed) apply to its helpers.
#[cfg(test)]
mod fake;
mod identity;

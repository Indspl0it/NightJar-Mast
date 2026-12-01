//! Tests of the F3 map interpreter.
//!
//! * `golden.rs`: the reference F3 map applied to masked records from five captures of the
//!   reference phone gives exactly the events in `golden/reference.events.jsonl`, byte for byte.
//!   The expected file comes from an independent Python model of the interpreter rules. A
//!   second test runs synthetic frames through the real decoder and then the interpreter.
//! * `parse.rs`: strict loading. Schema breaks refuse the map; unknown event types, fields and
//!   value names skip the rule and count it.
//! * `mapping.rs`: matching, conditions, value tables, enrich windows, pending rules, the SIM,
//!   unmatched counts and the bounds.
//! * `properties.rs`: arbitrary map bytes and arbitrary records never panic.
//!
//! The real message database and real captures are never part of the repository. Tables are
//! built from template text with synthetic hashes.

#[cfg(test)]
mod support;

#[cfg(test)]
mod golden;
#[cfg(test)]
mod mapping;
#[cfg(test)]
mod parse;
#[cfg(test)]
mod properties;

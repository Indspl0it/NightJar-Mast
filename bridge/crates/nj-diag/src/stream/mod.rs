//! The live DIAG log stream: which log transport the bridge uses, where each log frame comes
//! from, and whether another tool holds the modem logs.
//!
//! * [`select`]: picks the log transport from the profile order. The bridge builds only
//!   `mdlog` now. `router_md` and `router_dci` are known names that report "not built yet".
//! * [`source`]: finds the SSID, the log code or the Mtrace client id of one log frame, for the
//!   flood counters. It reads only fixed header bytes.
//! * [`others`]: finds another DIAG logger process, so that the bridge leaves the modem logs
//!   to it and never stops it.

pub mod others;
pub mod select;
pub mod source;

pub use crate::stream::select::{LogTransportKind, Selection, SkipReason, Skipped, select};
pub use crate::stream::source::{CompactResolver, Source, SourceKind, source_of, source_of_with};

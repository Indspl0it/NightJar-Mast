//! The raw health values that the components report.

/// The longest text value (transport name, mask set name, SELinux domain, module version,
/// capability ID), in bytes. Longer text is cut at a character boundary.
pub const MAX_TEXT_LEN: usize = 64;

/// The most capability IDs in one sample. Later IDs are dropped and counted.
pub const MAX_CAPABILITIES: usize = 64;

/// The most entries in the list of unsupported requests of a sample.
pub const MAX_UNSUPPORTED_REQUESTS: usize = 16;

/// The install level of the bridge.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum InstallLevel {
    /// Not reported yet.
    #[default]
    Unknown,
    /// Root bridge started by the app.
    L1,
    /// Root bridge started at boot by the module.
    L2,
}

/// The most sources in the flood counters of a sample.
pub const MAX_FLOOD_SOURCES: usize = 16;

/// One source of log frames in the flood counters.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct FloodSource {
    /// The source number: the id in the low 16 bits and the kind above it.
    pub source_id: u32,
    /// Frames counted.
    pub frames: u64,
    /// Bytes counted.
    pub bytes: u64,
}

/// The counters of the DIAG flood check. They only count: nothing changes the mask or closes the
/// stream because of them.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct DiagFlood {
    /// Frames since the log stream opened.
    pub frames_total: u64,
    /// Bytes since the log stream opened.
    pub bytes_total: u64,
    /// The most frames in one second after the open burst.
    pub peak_frames_per_s: u32,
    /// The most bytes in one second after the open burst.
    pub peak_bytes_per_s: u32,
    /// Old buffered frames right after the stream opened.
    pub open_burst_frames: u64,
    /// Log streams opened since the bridge started.
    pub streams_opened: u32,
    /// The sources with the most frames, most frames first, at most [`MAX_FLOOD_SOURCES`].
    pub top_sources: Vec<FloodSource>,
}

/// Whether the message database matches the modem firmware.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum QdbMatch {
    /// Not reported yet.
    #[default]
    Unknown,
    /// The qdb digest matches the profile.
    Matched,
    /// A qdb is present, but its digest does not match.
    Mismatched,
    /// No qdb is available.
    Missing,
}

/// The modem processor state.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ModemState {
    /// Not reported yet.
    #[default]
    Unknown,
    /// The modem runs.
    Running,
    /// The modem is off.
    Offline,
    /// The modem crashed.
    Crashed,
    /// The modem restarts.
    Restarting,
}

impl ModemState {
    /// A short fixed name, as the health message carries it.
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Unknown => "unknown",
            Self::Running => "running",
            Self::Offline => "offline",
            Self::Crashed => "crashed",
            Self::Restarting => "restarting",
        }
    }
}

/// The boot module state.
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub enum ModuleState {
    /// Not reported yet.
    #[default]
    Unknown,
    /// The module is not installed.
    Absent,
    /// The module is installed.
    Present {
        /// The module version, at most [`MAX_TEXT_LEN`] bytes.
        version: String,
    },
}

/// Every value that the components reported, at one time.
///
/// Counters (`frames_total`, `ring_drops`) only grow. Times are monotonic milliseconds on the
/// clock of the caller of [`crate::Aggregator::report_now`].
#[derive(Debug, Clone, PartialEq, Eq, Default)]
pub struct HealthSample {
    /// The install level.
    pub level: InstallLevel,
    /// The name of the active log transport, for example `mdlog`.
    pub transport: Option<String>,
    /// DIAG frames received since the bridge started.
    pub frames_total: u64,
    /// When the last DIAG frame came.
    pub last_frame_at_ms: Option<u64>,
    /// The name of the applied log mask set. `None` when no mask is applied.
    pub masks_applied: Option<String>,
    /// The flood counters, read from the source that the log stream registered. `None` before
    /// the first log stream opens.
    pub diag_flood: Option<DiagFlood>,
    /// True while another tool holds the modem logs, so the bridge leaves them to it.
    pub log_source_busy: bool,
    /// The qdb match.
    pub qdb: QdbMatch,
    /// The ring buffer fill, 0 to 100.
    pub ring_fill_pct: Option<u8>,
    /// Records the ring buffer dropped since the bridge started.
    pub ring_drops: u64,
    /// Events waiting in the IPC queue.
    pub ipc_queue_depth: Option<u32>,
    /// The SELinux domain of the bridge process.
    pub selinux_domain: Option<String>,
    /// The capability IDs that the bridge offers, sorted, without duplicates.
    pub capabilities: Vec<String>,
    /// Capability IDs dropped because the list was full.
    pub capabilities_dropped: u32,
    /// Requests that this phone or firmware does not support, so the bridge left them out: for
    /// example a NAS subscription that the profile lists as refused. Each entry is a short
    /// text, listed once, in the order the bridge found them, at most
    /// [`MAX_UNSUPPORTED_REQUESTS`].
    pub unsupported_requests: Vec<String>,
    /// The modem state.
    pub modem: ModemState,
    /// The boot module state.
    pub module: ModuleState,
}

/// Gives the current health values. The real source is [`crate::HealthBoard`]. Tests use a
/// fake.
pub trait HealthSource {
    /// The values now.
    fn sample(&self) -> HealthSample;
}

/// `text` cut to at most [`MAX_TEXT_LEN`] bytes at a character boundary. Control characters
/// become `?`, so a value never breaks a log line.
pub fn bounded_text(text: &str) -> String {
    let mut out = String::new();
    for c in text.chars() {
        let c = if c.is_control() { '?' } else { c };
        if out.len().saturating_add(c.len_utf8()) > MAX_TEXT_LEN {
            break;
        }
        out.push(c);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bounded_text_cuts_at_a_character_boundary() {
        assert_eq!(bounded_text("mdlog"), "mdlog");
        let long = "é".repeat(40);
        let cut = bounded_text(&long);
        assert!(cut.len() <= MAX_TEXT_LEN);
        assert_eq!(cut.chars().count(), 32);
        assert_eq!(bounded_text("a\nb\u{7}"), "a?b?");
        assert_eq!(bounded_text(""), "");
    }

    #[test]
    fn defaults_are_unknown() {
        let sample = HealthSample::default();
        assert_eq!(sample.level, InstallLevel::Unknown);
        assert_eq!(sample.modem, ModemState::Unknown);
        assert_eq!(sample.qdb, QdbMatch::Unknown);
        assert_eq!(sample.module, ModuleState::Unknown);
        assert_eq!(ModemState::Running.as_str(), "running");
    }
}

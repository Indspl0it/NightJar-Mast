//! Component registration without a central list.
//!
//! `build.rs` finds every `src/wiring/<name>.rs` file and generates one module and one
//! `register` call for each. A component adds exactly one wiring file and edits nothing else,
//! not `main.rs` and not this file. A wiring file looks like this:
//!
//! ```text
//! use super::{Registry, TransportEntry};
//!
//! pub(crate) fn register(registry: &mut Registry) {
//!     registry.add_transport(TransportEntry {
//!         name: "qrtr",
//!         factory: open_qrtr,          // nj_core::TransportFactory
//!         codec: None,                 // or Some(codec factory) for a byte stream
//!         nominal_ns_per_tick: 1.0,    // length of one modem tick of this source
//!     });
//! }
//! ```
//!
//! The registry checks every entry. It refuses an entry with a bad name, a duplicate name or a
//! bad tick length, and keeps a message for the daemon log. One bad wiring file never stops the
//! other components.

use std::path::{Path, PathBuf};

use nj_core::{BridgeError, ClockFit, Decoder, Normalize, ProtocolCodec, TransportFactory};
use nj_proto::v1::NormalizedEvent;

use crate::runtime::ShutdownHandle;

include!(concat!(env!("OUT_DIR"), "/wiring_gen.rs"));

/// Tests that read or set the process-wide "mdlog is the selected transport" flag run one at a time.
#[cfg(test)]
pub(crate) static MDLOG_FLAG_LOCK: std::sync::Mutex<()> = std::sync::Mutex::new(());

/// The longest component name, in bytes.
pub const MAX_NAME_LEN: usize = 32;

/// Makes a protocol codec that cuts a transport byte stream into frames.
pub type CodecFactory = fn() -> Box<dyn ProtocolCodec>;

/// Makes a decoder. Each decode thread gets its own decoder.
pub type DecoderFactory = fn() -> Result<Box<dyn Decoder>, BridgeError>;

/// Makes a normalizer. Each decode thread gets its own normalizer.
pub type NormalizerFactory = fn() -> Result<Box<dyn Normalize<NormalizedEvent>>, BridgeError>;

/// Makes an event sink, for example the IPC server.
pub type SinkFactory = fn(&SinkContext) -> Result<Box<dyn EventSink>, BridgeError>;

/// A maintenance step that runs with the bridge state directory, for example "restore all
/// changes from the mutation log".
pub type MaintenanceFn = fn(&Path) -> Result<(), BridgeError>;

/// A step that runs once at daemon start, before the sinks open, for example to start the watcher
/// of modem restarts. It must not block for long: work that waits on the modem belongs on its own
/// thread, which ends when the shutdown handle of the context triggers. An error is logged and
/// the daemon starts without that step.
pub type StartFn = fn(&SinkContext) -> Result<(), BridgeError>;

/// Receives normalized events from the writer thread, one at a time, as they come.
///
/// A sink does its own batching. For example, the IPC server collects events and sends a batch
/// when it is full or old enough. Every call runs on the only writer thread, so no call may
/// block for long. An error is counted and logged, and the sink stays registered.
pub trait EventSink: Send {
    /// A short, fixed name for logs.
    fn name(&self) -> &'static str;

    /// Lets the sink add facts to an event before any sink gets it. The writer thread calls it
    /// for every sink, in order, and then gives the changed event to every sink. The default
    /// changes nothing. The crash snapshot sink uses it to put the seq of its crash marker into
    /// a modem crash event, so the app can link the event to the snapshot.
    fn prepare(&mut self, _event: &mut NormalizedEvent) {}

    /// Takes one event.
    fn send(&mut self, event: &NormalizedEvent) -> Result<(), BridgeError>;

    /// Reports that the bridge lost `count` frames and events since the previous report. It
    /// comes before the next event, or when the loss is signalled and no event comes. The sink
    /// adds the count to its next batch.
    fn dropped(&mut self, count: u32) -> Result<(), BridgeError>;

    /// Releases the sink at daemon shutdown.
    fn close(&mut self);
}

/// What a sink factory gets from the runtime.
#[derive(Debug, Clone)]
#[allow(dead_code, reason = "read by the sinks that component tasks add")]
pub struct SinkContext {
    /// The bridge state directory.
    pub state_dir: PathBuf,
    /// Lets the sink stop the daemon, for example when the app asks for a shutdown.
    pub shutdown: ShutdownHandle,
}

/// One transport, as a wiring file describes it.
#[derive(Debug, Clone, Copy)]
pub struct TransportEntry {
    /// A short, unique name: a-z, 0-9, `_` and `-`, at most [`MAX_NAME_LEN`] bytes.
    pub name: &'static str,
    /// Makes the transport. The reader thread calls it again after a lost connection.
    pub factory: TransportFactory,
    /// Cuts the transport byte stream into frames. `None` when each read gives one frame.
    pub codec: Option<CodecFactory>,
    /// The length of one modem tick of this source in nanoseconds, for the clock fit.
    pub nominal_ns_per_tick: f64,
}

/// One transport that the registry accepted.
#[derive(Debug, Clone)]
pub struct RegisteredTransport {
    /// The entry from the wiring file.
    pub entry: TransportEntry,
    /// An empty clock fit for this source. Each decode thread clones it.
    pub clock: ClockFit,
}

/// One decoder entry.
#[derive(Debug, Clone, Copy)]
pub struct DecoderEntry {
    /// A short, unique decoder name.
    pub name: &'static str,
    /// The transports whose frames this decoder gets. Empty means every transport.
    pub transports: &'static [&'static str],
    /// Makes the decoder.
    pub factory: DecoderFactory,
}

/// One named entry of a kind that needs only a name and a function.
#[derive(Debug, Clone, Copy)]
pub struct Named<F> {
    /// A short, unique name within its kind.
    pub name: &'static str,
    /// The function.
    pub func: F,
}

/// Everything that the wiring files registered.
#[derive(Debug, Default)]
pub struct Registry {
    transports: Vec<RegisteredTransport>,
    decoders: Vec<DecoderEntry>,
    normalizers: Vec<Named<NormalizerFactory>>,
    sinks: Vec<Named<SinkFactory>>,
    restores: Vec<Named<MaintenanceFn>>,
    starts: Vec<Named<StartFn>>,
    errors: Vec<String>,
}

// The `add_*` methods are the API for the component wiring files. Until the first component
// lands, only the tests call them.
#[allow(
    dead_code,
    reason = "called from the wiring files that component tasks add"
)]
impl Registry {
    /// Adds a transport. Refuses a bad or duplicate name and a bad tick length.
    pub fn add_transport(&mut self, entry: TransportEntry) {
        let duplicate = self.transports.iter().any(|t| t.entry.name == entry.name);
        if !self.check_name("transport", entry.name, duplicate) {
            return;
        }
        match ClockFit::new(entry.nominal_ns_per_tick) {
            Ok(clock) => self.transports.push(RegisteredTransport { entry, clock }),
            Err(err) => self
                .errors
                .push(format!("transport {} refused: {err}", entry.name)),
        }
    }

    /// Adds a decoder. Refuses a bad or duplicate name, and a transport list with a bad name.
    pub fn add_decoder(&mut self, entry: DecoderEntry) {
        let duplicate = self.decoders.iter().any(|d| d.name == entry.name);
        if !self.check_name("decoder", entry.name, duplicate) {
            return;
        }
        if let Some(bad) = entry.transports.iter().find(|t| !is_valid_name(t)) {
            self.errors.push(format!(
                "decoder {} refused: bad transport name {:?}",
                entry.name,
                shorten(bad)
            ));
            return;
        }
        self.decoders.push(entry);
    }

    /// Adds a normalizer.
    pub fn add_normalizer(&mut self, name: &'static str, func: NormalizerFactory) {
        let duplicate = self.normalizers.iter().any(|n| n.name == name);
        if self.check_name("normalizer", name, duplicate) {
            self.normalizers.push(Named { name, func });
        }
    }

    /// Adds an event sink.
    pub fn add_sink(&mut self, name: &'static str, func: SinkFactory) {
        let duplicate = self.sinks.iter().any(|n| n.name == name);
        if self.check_name("sink", name, duplicate) {
            self.sinks.push(Named { name, func });
        }
    }

    /// Adds a step for the `restore-all` command.
    pub fn add_restore_all(&mut self, name: &'static str, func: MaintenanceFn) {
        let duplicate = self.restores.iter().any(|n| n.name == name);
        if self.check_name("restore", name, duplicate) {
            self.restores.push(Named { name, func });
        }
    }

    /// Adds a step that runs once at daemon start, before the sinks open. See [`StartFn`].
    pub fn add_start(&mut self, name: &'static str, func: StartFn) {
        let duplicate = self.starts.iter().any(|n| n.name == name);
        if self.check_name("start", name, duplicate) {
            self.starts.push(Named { name, func });
        }
    }
}

impl Registry {
    /// The accepted transports, in registration order.
    pub fn transports(&self) -> &[RegisteredTransport] {
        &self.transports
    }

    /// The accepted decoders.
    pub fn decoders(&self) -> &[DecoderEntry] {
        &self.decoders
    }

    /// The accepted normalizers.
    pub fn normalizers(&self) -> &[Named<NormalizerFactory>] {
        &self.normalizers
    }

    /// The accepted sinks.
    pub fn sinks(&self) -> &[Named<SinkFactory>] {
        &self.sinks
    }

    /// The accepted restore steps.
    pub fn restores(&self) -> &[Named<MaintenanceFn>] {
        &self.restores
    }

    /// The accepted start steps, in registration order.
    pub fn starts(&self) -> &[Named<StartFn>] {
        &self.starts
    }

    /// The messages about refused entries.
    pub fn errors(&self) -> &[String] {
        &self.errors
    }

    /// Checks a name and records an error when it is bad or already used in its kind.
    fn check_name(&mut self, kind: &str, name: &str, duplicate: bool) -> bool {
        if !is_valid_name(name) {
            self.errors
                .push(format!("{kind} refused: bad name {:?}", shorten(name)));
            return false;
        }
        if duplicate {
            self.errors.push(format!(
                "{kind} {name} refused: the name is already registered"
            ));
            return false;
        }
        true
    }
}

/// Runs every generated `register` function and returns the registry.
pub fn collect() -> Registry {
    let mut registry = Registry::default();
    for register in REGISTRARS {
        register(&mut registry);
    }
    registry
}

/// The wiring file names that `build.rs` found.
pub fn wiring_files() -> &'static [&'static str] {
    WIRING_FILES
}

/// True for a name of 1 to [`MAX_NAME_LEN`] bytes of a-z, 0-9, `_` and `-`.
pub fn is_valid_name(name: &str) -> bool {
    !name.is_empty()
        && name.len() <= MAX_NAME_LEN
        && name
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_' || b == b'-')
}

/// Keeps a name short enough for a log line.
fn shorten(text: &str) -> String {
    text.chars().take(MAX_NAME_LEN).collect()
}

#[cfg(test)]
mod tests {
    use super::*;
    use nj_core::{Frame, Record, Transport};

    struct NullTransport;

    impl Transport for NullTransport {
        fn name(&self) -> &'static str {
            "null"
        }
        fn open(&mut self) -> Result<(), BridgeError> {
            Ok(())
        }
        fn read(&mut self, _frame: &mut Frame) -> Result<(), BridgeError> {
            Err(BridgeError::Timeout {
                op: "null read",
                limit_ms: 1,
            })
        }
        fn write(&mut self, _frame: &Frame) -> Result<(), BridgeError> {
            Ok(())
        }
        fn close(&mut self) -> Result<(), BridgeError> {
            Ok(())
        }
    }

    fn make_null() -> Result<Box<dyn Transport>, BridgeError> {
        Ok(Box::new(NullTransport))
    }

    struct NullDecoder;

    impl Decoder for NullDecoder {
        fn name(&self) -> &'static str {
            "null"
        }
        fn decode(&mut self, _frame: &Frame, _out: &mut Vec<Record>) -> Result<usize, BridgeError> {
            Ok(0)
        }
    }

    fn make_decoder() -> Result<Box<dyn Decoder>, BridgeError> {
        Ok(Box::new(NullDecoder))
    }

    fn ok_step(_dir: &Path) -> Result<(), BridgeError> {
        Ok(())
    }

    fn entry(name: &'static str, tick: f64) -> TransportEntry {
        TransportEntry {
            name,
            factory: make_null,
            codec: None,
            nominal_ns_per_tick: tick,
        }
    }

    #[test]
    fn generated_list_matches_the_wiring_files_on_disk() {
        let dir = Path::new(env!("CARGO_MANIFEST_DIR"))
            .join("src")
            .join("wiring");
        let mut on_disk: Vec<String> = std::fs::read_dir(&dir)
            .unwrap()
            .map(|e| e.unwrap().path())
            .filter(|p| p.extension().and_then(|e| e.to_str()) == Some("rs"))
            .filter_map(|p| p.file_stem().and_then(|s| s.to_str()).map(str::to_owned))
            .filter(|stem| stem != "mod")
            .collect();
        on_disk.sort();
        let generated: Vec<String> = wiring_files().iter().map(|s| (*s).to_owned()).collect();
        assert_eq!(generated, on_disk);
        assert_eq!(REGISTRARS.len(), WIRING_FILES.len());
    }

    #[test]
    fn collect_runs_without_wiring_errors() {
        let registry = collect();
        assert!(registry.errors().is_empty(), "{:?}", registry.errors());
    }

    #[test]
    fn a_new_transport_registers_through_the_registry_only() {
        let mut registry = Registry::default();
        registry.add_transport(entry("loop", 1.0));
        assert_eq!(registry.transports().len(), 1);
        assert_eq!(registry.transports()[0].entry.name, "loop");
        assert!(registry.errors().is_empty());
    }

    #[test]
    fn duplicate_transport_name_is_refused_and_the_first_stays() {
        let mut registry = Registry::default();
        registry.add_transport(entry("diag", 1.0));
        registry.add_transport(entry("diag", 2.0));
        assert_eq!(registry.transports().len(), 1);
        assert_eq!(registry.transports()[0].entry.nominal_ns_per_tick, 1.0);
        assert_eq!(registry.errors().len(), 1);
    }

    #[test]
    fn bad_names_are_refused() {
        let mut registry = Registry::default();
        registry.add_transport(entry("", 1.0));
        registry.add_transport(entry("Has Space", 1.0));
        registry.add_transport(entry("a-name-that-is-much-too-long-for-a-log", 1.0));
        registry.add_normalizer("UPPER", || Err(BridgeError::Unsupported { what: "test" }));
        assert!(registry.transports().is_empty());
        assert!(registry.normalizers().is_empty());
        assert_eq!(registry.errors().len(), 4);
    }

    #[test]
    fn bad_tick_length_is_refused() {
        let mut registry = Registry::default();
        registry.add_transport(entry("zero", 0.0));
        registry.add_transport(entry("neg", -1.0));
        registry.add_transport(entry("nan", f64::NAN));
        registry.add_transport(entry("inf", f64::INFINITY));
        assert!(registry.transports().is_empty());
        assert_eq!(registry.errors().len(), 4);
    }

    #[test]
    fn decoder_with_a_bad_transport_name_is_refused() {
        let mut registry = Registry::default();
        registry.add_decoder(DecoderEntry {
            name: "f3",
            transports: &["diag", "Bad Name"],
            factory: make_decoder,
        });
        registry.add_decoder(DecoderEntry {
            name: "meta",
            transports: &[],
            factory: make_decoder,
        });
        assert_eq!(registry.decoders().len(), 1);
        assert_eq!(registry.decoders()[0].name, "meta");
        assert_eq!(registry.errors().len(), 1);
    }

    #[test]
    fn names_are_unique_per_kind_only() {
        let mut registry = Registry::default();
        registry.add_restore_all("diag", ok_step);
        registry.add_start("diag", ok_start);
        registry.add_restore_all("diag", ok_step);
        assert_eq!(registry.starts().len(), 1);
        assert_eq!(registry.restores().len(), 1);
        assert_eq!(registry.errors().len(), 1);
    }

    fn ok_start(_ctx: &SinkContext) -> Result<(), BridgeError> {
        Ok(())
    }

    #[test]
    fn start_steps_keep_their_order_and_refuse_a_duplicate() {
        let mut registry = Registry::default();
        registry.add_start("mask", ok_start);
        registry.add_start("other", ok_start);
        registry.add_start("mask", ok_start);
        registry.add_start("Bad Name", ok_start);
        let names: Vec<&str> = registry.starts().iter().map(|step| step.name).collect();
        assert_eq!(names, vec!["mask", "other"]);
        assert_eq!(registry.errors().len(), 2);
    }

    #[test]
    fn the_wiring_registers_the_mask_start_step() {
        let registry = collect();
        assert!(registry.starts().iter().any(|step| step.name == "mask"));
    }

    #[test]
    fn name_rule_boundaries() {
        assert!(is_valid_name("a"));
        assert!(is_valid_name("qrtr_ns-2"));
        assert!(is_valid_name(&"a".repeat(MAX_NAME_LEN)));
        assert!(!is_valid_name(&"a".repeat(MAX_NAME_LEN.saturating_add(1))));
        assert!(!is_valid_name(""));
        assert!(!is_valid_name("diag/../x"));
        assert!(!is_valid_name("é"));
    }
}

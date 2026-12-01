//! Shared helpers: the reference map, database tables built from templates, records and the
//! JSON form of events for golden files.

use std::collections::HashMap;
use std::error::Error;
use std::sync::Arc;

use nj_core::{F3Record, RecordTime};
use nj_f3::decode::{CMD_COMPACT, CMD_MTRACE};
use nj_f3::map::{F3Map, F3Mapper, MapStats};
use nj_f3::qdb::{QdbGuid, QdbIndex, QdbSet};
use nj_proto::v1::{
    CipherAlg, Confidence, IdentityType, IntegrityAlg, Layer, NetType, NormalizedEvent,
    SecurityState, Source, identity_requested, nas_procedure_observed, net_type_changed,
    normalized_event::Body, paging_observed, redirect_observed, registration_state,
    reject_received, rrc_event_observed, security_mode_observed,
};
use serde_json::{Map, Value, json};

/// A frozen copy of the bundled reference F3 map (version 1, 40 rules), byte for byte. The
/// interpreter tests and [`REFERENCE_EVENTS`] are written against this version. The bundled
/// map grows as detectors add rules, and each new rule would change the expected events, so
/// the interpreter tests use this copy. [`SHIPPED_MAP`] is checked separately.
pub const REFERENCE_MAP: &[u8] = include_bytes!("golden/reference-map.json");

/// The F3 map that the profiles bundle ships, read in place. Tests check that it loads with
/// every rule active and lists the main database; its rules have their own tests in the
/// profiles module.
pub const SHIPPED_MAP: &[u8] =
    include_bytes!("../../../../../profiles/src/main/assets/f3maps/mpss-de-7.0.json");

/// Masked F3 records from five captures of the reference phone: capture, time in ms (one per
/// decoded line), source file, raw arguments in frame order, template. A frozen copy of the
/// records that the map's own test used for [`REFERENCE_MAP`]. The map's own test adds records
/// when the captures prove more rules.
pub const REFERENCE_RECORDS: &str = include_str!("golden/reference-records.tsv");

/// The expected events for [`REFERENCE_RECORDS`], one JSON object per line (see
/// [`event_json`]). Written by an independent Python model of the interpreter rules.
pub const REFERENCE_EVENTS: &str = include_str!("golden/reference.events.jsonl");

/// GUID of the main database of the reference modem image.
pub const MAIN_GUID: &str = "8832e367-ca1d-7400-0bd0-3e2fc76d6172";
/// GUID of the OEM protection-domain database of the same image.
pub const OEM_GUID: &str = "45a17203-b31e-55e2-bd71-c37dfaea651f";
/// The main database digest that the reference map lists.
pub const MAIN_SHA256_HEX: &str =
    "5bedca35748ac8cc808aab2f1f7dff50d7aa05300eeca5fec75b17b93ed1473c";
/// A digest that the reference map does not list.
pub const OTHER_SHA256: [u8; 32] = [0x11; 32];

/// The first synthetic hash of rows built by [`TableBuilder`].
pub const FIRST_HASH: u32 = 1_000_000;

/// The result of a test or test helper. Any error fails the test with its message.
pub type TestResult<T = ()> = Result<T, Box<dyn Error>>;

/// Turns a missing value or an error into a test failure that `?` returns.
pub trait Must<T> {
    /// The value, or an error that names what was missing.
    fn must(self) -> TestResult<T>;
}

impl<T> Must<T> for Option<T> {
    fn must(self) -> TestResult<T> {
        self.ok_or_else(|| "expected a value, found none".into())
    }
}

/// A test failure with a message.
pub fn fail<T>(message: impl Into<String>) -> TestResult<T> {
    Err(message.into().into())
}

/// The main database digest as bytes.
pub fn main_sha256() -> TestResult<[u8; 32]> {
    let mut digest = [0u8; 32];
    let (pairs, _) = MAIN_SHA256_HEX.as_bytes().as_chunks::<2>();
    for (slot, pair) in digest.iter_mut().zip(pairs) {
        *slot = u8::from_str_radix(std::str::from_utf8(pair)?, 16)?;
    }
    Ok(digest)
}

/// The reference map, loaded.
pub fn reference_map() -> TestResult<Arc<F3Map>> {
    Ok(Arc::new(F3Map::parse(REFERENCE_MAP)?))
}

/// Builds a database table from (file, template) pairs. Each new pair gets the next hash from
/// [`FIRST_HASH`], in both the `Content` section (for `0x99` records) and the `MtraceContent`
/// section (for `0x9D` records).
#[derive(Debug, Default)]
pub struct TableBuilder {
    rows: Vec<(String, String)>,
    positions: HashMap<(String, String), usize>,
}

impl TableBuilder {
    /// The hash of a pair, added when it is new.
    pub fn hash(&mut self, file: &str, template: &str) -> TestResult<u32> {
        let key = (file.to_owned(), template.to_owned());
        let position = match self.positions.get(&key) {
            Some(position) => *position,
            None => {
                let position = self.rows.len();
                self.rows.push(key.clone());
                self.positions.insert(key, position);
                position
            }
        };
        row_hash(position)
    }

    /// The hash of a pair that is already in the table.
    pub fn find(&self, file: &str, template: &str) -> TestResult<u32> {
        let key = (file.to_owned(), template.to_owned());
        row_hash(*self.positions.get(&key).must()?)
    }

    /// The table text with the given GUID.
    pub fn text(&self, guid: &str) -> TestResult<Vec<u8>> {
        let mut text = String::new();
        text.push_str(&format!("<GUID> {guid} <\\GUID> \n"));
        text.push_str("<Version> 00.10.00 <\\Version> \n");
        text.push_str("<Content> \n");
        for (position, (file, template)) in self.rows.iter().enumerate() {
            let hash = row_hash(position)?;
            let line = position.saturating_add(1);
            text.push_str(&format!("{hash}:8:0:{line}:{file}:{template}\n"));
        }
        text.push_str("<\\Content> \n");
        text.push_str("<MtraceContent> \n");
        for (position, (file, template)) in self.rows.iter().enumerate() {
            let hash = row_hash(position)?;
            let line = position.saturating_add(1);
            text.push_str(&format!("{hash}:{line}:2:MM:{file}:MM:{template}\n"));
        }
        text.push_str("<\\MtraceContent> \n");
        Ok(text.into_bytes())
    }

    /// A one-database set with the given digest.
    pub fn set(&self, sha256: [u8; 32]) -> TestResult<Arc<QdbSet>> {
        let index = QdbIndex::from_text(QdbGuid::parse(MAIN_GUID)?, sha256, self.text(MAIN_GUID)?)?;
        Ok(Arc::new(QdbSet::new(vec![index])?))
    }
}

/// The synthetic hash of the row at `position`.
fn row_hash(position: usize) -> TestResult<u32> {
    FIRST_HASH.checked_add(u32::try_from(position)?).must()
}

/// Milliseconds as nanoseconds.
pub fn ms(t_ms: i64) -> i64 {
    t_ms.saturating_mul(1_000_000)
}

/// A decoded `0x99` record as the decoder gives it: 4-byte arguments, database digest set.
pub fn compact_record(hash: u32, sha256: [u8; 32], args: &[i64]) -> F3Record {
    let mut record = F3Record::new(RecordTime::received(0));
    record.frame_type = CMD_COMPACT;
    record.hash = hash;
    record.format_id = Some(hash);
    record.arg_width = 4;
    record.args = args.iter().map(|arg| u64::from(*arg as u32)).collect();
    record.qdb_sha256 = Some(sha256);
    record
}

/// The same as [`compact_record`] for a `0x9D` record.
pub fn mtrace_record(hash: u32, sha256: [u8; 32], args: &[i64]) -> F3Record {
    let mut record = compact_record(hash, sha256, args);
    record.frame_type = CMD_MTRACE;
    record
}

/// A test bench: a map, a table and one interpreter.
pub struct Bench {
    pub table: TableBuilder,
    pub sha256: [u8; 32],
    pub stats: Arc<MapStats>,
    pub mapper: F3Mapper,
}

impl Bench {
    /// A bench for `map` whose table holds `templates` ((file, template) pairs).
    pub fn new(map: Arc<F3Map>, templates: &[(&str, &str)]) -> TestResult<Self> {
        let mut table = TableBuilder::default();
        for (file, template) in templates {
            table.hash(file, template)?;
        }
        let sha256 = main_sha256()?;
        let stats = Arc::new(MapStats::default());
        let mapper = F3Mapper::new(map, table.set(sha256)?, Arc::clone(&stats))?;
        Ok(Self {
            table,
            sha256,
            stats,
            mapper,
        })
    }

    /// A bench for a map given as JSON text. The map lists [`MAIN_SHA256_HEX`].
    pub fn from_json(map: &str, templates: &[(&str, &str)]) -> TestResult<Self> {
        Self::new(Arc::new(F3Map::parse(map.as_bytes())?), templates)
    }

    /// Maps one `0x99` record of a template given to [`Bench::new`] at `t_ms`. Returns the
    /// events that went out.
    pub fn feed(
        &mut self,
        file: &str,
        template: &str,
        args: &[i64],
        t_ms: i64,
    ) -> TestResult<Vec<NormalizedEvent>> {
        let hash = self.table.find(file, template)?;
        let record = compact_record(hash, self.sha256, args);
        let mut out = Vec::new();
        self.mapper.map_record(&record, ms(t_ms), &mut out);
        Ok(out)
    }

    /// Sends the waiting events.
    pub fn flush(&mut self) -> Vec<NormalizedEvent> {
        let mut out = Vec::new();
        self.mapper.flush(&mut out);
        out
    }
}

/// A small valid map with the given rules (a JSON list body, without brackets).
pub fn map_json(rules: &str) -> String {
    format!(
        "{{\"schemaVersion\":1,\"map\":\"test-map\",\"version\":1,\
         \"qdb_match\":{{\"build_prefix\":\"TEST\",\"qdb_sha256\":[\"{MAIN_SHA256_HEX}\"]}},\
         \"rules\":[{rules}]}}"
    )
}

/// One masked reference record.
#[derive(Clone, Debug)]
pub struct RefRecord {
    pub capture: String,
    pub t_ms: i64,
    pub file: String,
    pub args: Vec<i64>,
    pub template: String,
}

/// The records of [`REFERENCE_RECORDS`] in file order.
pub fn reference_records() -> TestResult<Vec<RefRecord>> {
    let mut records = Vec::new();
    for line in REFERENCE_RECORDS.split('\n') {
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let columns: Vec<&str> = line.split('\t').collect();
        let [capture, t_ms, file, args, template] = columns.as_slice() else {
            return fail(format!("record line has {} columns, not 5", columns.len()));
        };
        let args = if args.is_empty() {
            Vec::new()
        } else {
            args.split(',')
                .map(str::parse::<i64>)
                .collect::<Result<Vec<_>, _>>()?
        };
        records.push(RefRecord {
            capture: (*capture).to_owned(),
            t_ms: t_ms.parse()?,
            file: (*file).to_owned(),
            args,
            template: (*template).to_owned(),
        });
    }
    Ok(records)
}

/// The JSON form of an event for golden files: one object, keys in alphabetical order, no
/// spaces. `fields` holds the body fields that are set (proto3 rules: a plain field at its
/// zero value is not set, an optional field is set when present), enums by value name.
pub fn event_json(stream: &str, event: &NormalizedEvent) -> TestResult<String> {
    let (body, fields) = body_fields(event.body.as_ref().must()?)?;
    let mut top = Map::new();
    top.insert("backend".into(), json!(event.backend));
    top.insert("body".into(), json!(body));
    let confidence = Confidence::try_from(event.confidence).ok().must()?;
    top.insert("confidence".into(), json!(confidence.as_str_name()));
    top.insert("fields".into(), Value::Object(sorted(fields)));
    top.insert("schema_minor".into(), json!(event.schema_minor));
    top.insert("seq".into(), json!(event.seq));
    top.insert("sim".into(), json!(event.sim));
    let source = Source::try_from(event.source).ok().must()?;
    top.insert("source".into(), json!(source.as_str_name()));
    top.insert("stream".into(), json!(stream));
    top.insert("ts_elapsed_ns".into(), json!(event.ts_elapsed_ns));
    Ok(serde_json::to_string(&Value::Object(top))?)
}

fn sorted(mut fields: Vec<(String, Value)>) -> Map<String, Value> {
    fields.sort_by(|a, b| a.0.cmp(&b.0));
    let mut map = Map::new();
    for (key, value) in fields {
        map.insert(key, value);
    }
    map
}

/// Collects the set fields of a body.
#[derive(Default)]
struct Fields(Vec<(String, Value)>);

impl Fields {
    fn enumeration(&mut self, name: &str, value: i32, label: Option<&'static str>) -> TestResult {
        if value != 0 {
            self.0.push((name.to_owned(), json!(label.must()?)));
        }
        Ok(())
    }

    fn flag(&mut self, name: &str, value: bool) {
        if value {
            self.0.push((name.to_owned(), json!(true)));
        }
    }

    fn optional_flag(&mut self, name: &str, value: Option<bool>) {
        if let Some(value) = value {
            self.0.push((name.to_owned(), json!(value)));
        }
    }

    fn number(&mut self, name: &str, value: i64) {
        if value != 0 {
            self.0.push((name.to_owned(), json!(value)));
        }
    }

    fn optional_number(&mut self, name: &str, value: Option<u32>) {
        if let Some(value) = value {
            self.0.push((name.to_owned(), json!(value)));
        }
    }

    fn text(&mut self, name: &str, value: &str) {
        if !value.is_empty() {
            self.0.push((name.to_owned(), json!(value)));
        }
    }
}

fn net(value: i32) -> Option<&'static str> {
    NetType::try_from(value).ok().map(|v| v.as_str_name())
}

fn identity(value: i32) -> Option<&'static str> {
    IdentityType::try_from(value).ok().map(|v| v.as_str_name())
}

fn layer(value: i32) -> Option<&'static str> {
    Layer::try_from(value).ok().map(|v| v.as_str_name())
}

/// The body type name and its set fields.
pub fn body_fields(body: &Body) -> TestResult<(&'static str, Vec<(String, Value)>)> {
    let mut f = Fields::default();
    let name = match body {
        Body::NetTypeChanged(b) => {
            f.enumeration("from_net_type", b.from_net_type, net(b.from_net_type))?;
            f.enumeration("to_net_type", b.to_net_type, net(b.to_net_type))?;
            let reason = net_type_changed::Reason::try_from(b.reason).ok();
            f.enumeration("reason", b.reason, reason.map(|v| v.as_str_name()))?;
            let domain = net_type_changed::Domain::try_from(b.domain).ok();
            f.enumeration("domain", b.domain, domain.map(|v| v.as_str_name()))?;
            "NetTypeChanged"
        }
        Body::IdentityRequested(b) => {
            f.enumeration("identity_type", b.identity_type, identity(b.identity_type))?;
            f.flag("protected", b.protected);
            let state = SecurityState::try_from(b.security_state).ok();
            f.enumeration(
                "security_state",
                b.security_state,
                state.map(|v| v.as_str_name()),
            )?;
            f.enumeration("net_type", b.net_type, net(b.net_type))?;
            f.enumeration("layer", b.layer, layer(b.layer))?;
            let context = identity_requested::ProcedureContext::try_from(b.procedure_context).ok();
            f.enumeration(
                "procedure_context",
                b.procedure_context,
                context.map(|v| v.as_str_name()),
            )?;
            f.flag("responded", b.responded);
            f.optional_number("suci_scheme_id", b.suci_scheme_id);
            f.optional_number("suci_len", b.suci_len);
            "IdentityRequested"
        }
        Body::SecurityModeObserved(b) => {
            f.enumeration("layer", b.layer, layer(b.layer))?;
            f.enumeration("net_type", b.net_type, net(b.net_type))?;
            let enc = CipherAlg::try_from(b.enc_alg).ok();
            f.enumeration("enc_alg", b.enc_alg, enc.map(|v| v.as_str_name()))?;
            let int = IntegrityAlg::try_from(b.int_alg).ok();
            f.enumeration("int_alg", b.int_alg, int.map(|v| v.as_str_name()))?;
            f.optional_flag("ciphering_on", b.ciphering_on);
            f.flag("cs_domain", b.cs_domain);
            f.flag("accepted", b.accepted);
            f.flag("imeisv_requested", b.imeisv_requested);
            f.optional_flag("aka_completed", b.aka_completed);
            let anomaly = security_mode_observed::Anomaly::try_from(b.anomaly).ok();
            f.enumeration("anomaly", b.anomaly, anomaly.map(|v| v.as_str_name()))?;
            f.flag("emergency_bearer", b.emergency_bearer);
            "SecurityModeObserved"
        }
        Body::RejectReceived(b) => {
            let procedure = reject_received::Procedure::try_from(b.procedure).ok();
            f.enumeration("procedure", b.procedure, procedure.map(|v| v.as_str_name()))?;
            f.number("cause", i64::from(b.cause));
            f.flag("protected", b.protected);
            f.enumeration("net_type", b.net_type, net(b.net_type))?;
            f.optional_flag("reattach_required", b.reattach_required);
            f.optional_number("t3402_s", b.t3402_s);
            "RejectReceived"
        }
        Body::RedirectObserved(b) => {
            f.enumeration("source_net_type", b.source_net_type, net(b.source_net_type))?;
            f.enumeration("target_net_type", b.target_net_type, net(b.target_net_type))?;
            f.flag("pre_security", b.pre_security);
            let kind = redirect_observed::Kind::try_from(b.kind).ok();
            f.enumeration("kind", b.kind, kind.map(|v| v.as_str_name()))?;
            if !b.target_arfcns.is_empty() {
                f.0.push(("target_arfcns".to_owned(), json!(b.target_arfcns)));
            }
            f.optional_number("release_reason", b.release_reason);
            "RedirectObserved"
        }
        Body::PagingObserved(b) => {
            f.enumeration("net_type", b.net_type, net(b.net_type))?;
            f.enumeration("id_type", b.id_type, identity(b.id_type))?;
            f.flag("matched_self", b.matched_self);
            let followed = paging_observed::FollowedBy::try_from(b.followed_by).ok();
            f.enumeration(
                "followed_by",
                b.followed_by,
                followed.map(|v| v.as_str_name()),
            )?;
            f.optional_number("aggregate_count", b.aggregate_count);
            f.optional_flag("no_dds", b.no_dds);
            "PagingObserved"
        }
        Body::RegistrationState(b) => {
            let state = registration_state::State::try_from(b.state).ok();
            f.enumeration("state", b.state, state.map(|v| v.as_str_name()))?;
            f.enumeration("net_type", b.net_type, net(b.net_type))?;
            f.text("plmn_mcc", &b.plmn_mcc);
            f.text("plmn_mnc", &b.plmn_mnc);
            f.flag("roaming", b.roaming);
            f.flag("sim_present", b.sim_present);
            f.flag("data_registered", b.data_registered);
            f.number("duration_in_prev_ms", b.duration_in_prev_ms);
            f.optional_number("detach_cause", b.detach_cause);
            "RegistrationState"
        }
        Body::NasProcedureObserved(b) => {
            let procedure = nas_procedure_observed::Procedure::try_from(b.procedure).ok();
            f.enumeration("procedure", b.procedure, procedure.map(|v| v.as_str_name()))?;
            f.enumeration("net_type", b.net_type, net(b.net_type))?;
            f.enumeration("layer", b.layer, layer(b.layer))?;
            f.flag("protected", b.protected);
            let cause =
                nas_procedure_observed::AuthFailureCause::try_from(b.auth_failure_cause).ok();
            f.enumeration(
                "auth_failure_cause",
                b.auth_failure_cause,
                cause.map(|v| v.as_str_name()),
            )?;
            f.optional_flag("new_temp_id_assigned", b.new_temp_id_assigned);
            f.optional_flag("paging_triggered", b.paging_triggered);
            if let Some(sor) = b.sor_result {
                let label = nas_procedure_observed::SorResult::try_from(sor).ok();
                let label = label.map(|v| v.as_str_name()).must()?;
                f.0.push(("sor_result".to_owned(), json!(label)));
            }
            "NasProcedureObserved"
        }
        Body::RrcEventObserved(b) => {
            let kind = rrc_event_observed::Kind::try_from(b.kind).ok();
            f.enumeration("kind", b.kind, kind.map(|v| v.as_str_name()))?;
            f.enumeration("net_type", b.net_type, net(b.net_type))?;
            f.flag("pre_security", b.pre_security);
            f.optional_flag("include_location_info", b.include_location_info);
            f.optional_number("release_reason", b.release_reason);
            "RrcEventObserved"
        }
        Body::GenericEvent(b) => {
            f.text("type", &b.r#type);
            if !b.fields.is_empty() {
                let mut entries = Map::new();
                for (key, value) in &b.fields {
                    entries.insert(key.clone(), json!(value));
                }
                f.0.push(("fields".to_owned(), Value::Object(entries)));
            }
            "GenericEvent"
        }
        _ => return fail("the interpreter made a body type it does not support"),
    };
    Ok((name, f.0))
}

/// The set fields of an event body as a JSON object, for short assertions.
pub fn fields_of(event: &NormalizedEvent) -> TestResult<Value> {
    let (_, fields) = body_fields(event.body.as_ref().must()?)?;
    Ok(Value::Object(sorted(fields)))
}

/// The body type name of an event.
pub fn body_name(event: &NormalizedEvent) -> TestResult<&'static str> {
    Ok(body_fields(event.body.as_ref().must()?)?.0)
}

/// `CONFIDENCE_MEDIUM` as the event field holds it.
pub fn medium() -> i32 {
    i32::from(Confidence::Medium)
}

/// `CONFIDENCE_LOW` as the event field holds it.
pub fn low() -> i32 {
    i32::from(Confidence::Low)
}

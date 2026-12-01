//! The F3 map interpreter: decoded F3 records to normalized events.
//!
//! The F3 map is data. It comes inside the verified profile bundle, so a new map needs no bridge
//! code change. [`F3Map::parse`] loads it strictly (see [`model`] for what is refused and what is
//! skipped). [`F3Mapper`] applies it to each [`F3Record`] and implements [`Normalize`].
//!
//! # Matching
//!
//! * A rule matches a record when its `file` matches the whole source file name and its
//!   `pattern` matches the whole template text (the format string from the message database,
//!   not the rendered text). A `*` matches any characters, also none. The interpreter finds the
//!   template from the record's database digest, frame type (`0x99` uses the `Content` section,
//!   `0x9D` the `MtraceContent` section) and hash.
//! * Rules are tried in map order. The first rule that matches, whose `when` condition holds
//!   and whose `sim` filter fits takes the record. No other rule sees it.
//! * A record that no rule takes emits nothing and counts as unmatched ([`MapStats`]). A record
//!   without a template (no database digest, a digest that the map does not list, decoding off,
//!   unknown hash) is also unmatched. The map is written for the databases it lists, so a
//!   template from another database (for example a second database of the set) never matches.
//!
//! # Arguments
//!
//! `args` names argument positions. A raw argument has two readings: signed (sign-extended
//! from the frame's argument width) and unsigned. A condition `x == n` holds when either
//! reading is `n`, so `redir == -1` holds for `0xFFFFFFFF`. A value table key matches the signed
//! reading first, then the unsigned one. A raw value without a table goes into a numeric field
//! as the signed reading (a negative value leaves an unsigned field unknown). A missing
//! argument leaves the field unknown, and a condition on it is false. A raw value that is not in
//! the value table leaves the field unknown. Unknown is never filled with a default.
//!
//! # Emit and enrich
//!
//! An emit rule makes exactly one event of its body type with its fields. An enrich rule adds
//! its fields to the newest waiting event of rule `of` with the same SIM as the enrich line,
//! when that event is at most `within_ms` older than the line. Otherwise the line is counted as
//! a dropped enrich and changes nothing. So a line of SIM 1 never changes an event of SIM 0,
//! and a line whose SIM is known never changes an event whose SIM is not known (or the
//! reverse).
//!
//! An enrich where both SIMs are unknown (-1 on both sides) is applied. RRC lines carry no SIM,
//! and the RRC security mode enrich (ciphering and integrity algorithm) needs them. The risk:
//! on a dual-SIM phone with both stacks active in the same window, an RRC line of one stack
//! can fill an RRC event of the other stack. The window is short (`within_ms`) and only the
//! newest waiting event of the target rule takes the line, so this needs two RRC procedures of
//! the same kind within one window.
//!
//! So that the one event carries the enrich fields, an event whose rule has enrich rules waits
//! for the longest of their windows before it is sent. Other events go out at once. Waiting
//! events go out when a later record or a [`F3Mapper::poll`] shows that their window has
//! passed, when the wait queue is full (oldest first, counted), or on [`F3Mapper::flush`]. Each
//! event gets its sequence number when it goes out, so sequence numbers always rise.
//!
//! # Wiring
//!
//! The decode loop calls [`F3Mapper::poll`] at least once per second, also when no record
//! comes, so that a waiting event goes out at most about one second after its window ends.
//! It calls [`F3Mapper::flush`] when the stream stops and when the modem restarts, so no event
//! waits across a restart and no line after the restart enriches an event from before it.
//!
//! # Proven and pending rules
//!
//! An event from a proven rule has confidence `CONFIDENCE_MEDIUM`, the default for F3. An event
//! from a pending rule has `CONFIDENCE_LOW`, so it never counts as verdict-grade. An enrich by
//! a pending rule lowers the target event to `CONFIDENCE_LOW` too.
//!
//! # SIM
//!
//! The event SIM is the record's subscription ID when the frame carries one. Otherwise, for a
//! template that starts with the Qualcomm dual-SIM prefix `DS: SUB %d`, it is the first
//! argument when that is 0 to 7. Otherwise it is -1. A rule `sim` filter compares with this
//! value, so a numeric filter never takes a record whose SIM is not known.
//!
//! # Bounds
//!
//! Templates over [`MAX_TEMPLATE_BYTES`] and file names over [`MAX_FILE_BYTES`] match no rule
//! (counted). The match result per template is cached, at most [`MAX_CACHE_ENTRIES`] entries
//! (the cache starts again when full, counted). At most [`MAX_HELD`] events wait. Wildcard
//! matching has a step cap per rule ([`glob::MAX_GLOB_STEPS`]) and a total step cap per
//! template over all rules ([`MAX_TEMPLATE_GLOB_STEPS`]). When a cap stops a rule, the whole
//! template matches no rule (counted once, and cached): the stopped rule might have matched, and
//! a later rule must never take a record that an earlier rule could own. So a crafted map costs
//! bounded work per new template and never changes the first-match order.

pub mod fields;
pub mod glob;
pub mod json;
pub mod model;

pub use crate::map::fields::{BodyKind, EnumKind, FieldValue, Kind};
pub use crate::map::model::{F3Map, MapError, SkipReason, SkippedRule};

use std::collections::{HashMap, VecDeque};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, Ordering};

use nj_core::{BridgeError, F3Record, Normalize, NormalizeContext, Record};
use nj_proto::v1::{Confidence, NormalizedEvent, Source, normalized_event};

use crate::decode::{CMD_COMPACT, CMD_MTRACE};
use crate::map::fields::apply;
use crate::map::glob::{GlobMatch, MAX_GLOB_STEPS, glob_within};
use crate::map::model::{Action, FieldSpec, MAX_SIM, Rule, ValueSource};
use crate::qdb::{QdbSet, Section};

/// The backend name of every event this interpreter makes.
pub const BACKEND: &str = "qualcomm";
/// The minor version of the event schema this interpreter writes.
pub const SCHEMA_MINOR: u32 = 1;
/// The longest template text, in bytes, that rules are matched against.
pub const MAX_TEMPLATE_BYTES: usize = 4096;
/// The longest source file name, in bytes, that rules are matched against.
pub const MAX_FILE_BYTES: usize = 256;
/// The most cached match results.
pub const MAX_CACHE_ENTRIES: usize = 16_384;
/// The most events that wait for enrich lines.
pub const MAX_HELD: usize = 256;
/// The most wildcard steps that matching all rules against one template may take.
pub const MAX_TEMPLATE_GLOB_STEPS: u32 = 16_000_000;
/// The template prefix of Qualcomm dual-SIM messages. Its `%d` is the subscription index.
pub const SUB_PREFIX: &[u8] = b"DS: SUB %d";

const NS_PER_MS: i64 = 1_000_000;

/// Counters of the interpreter. One instance can be shared by the interpreters of all decode
/// threads, and the health report reads it. All counters only rise (they wrap at `u64::MAX`).
#[derive(Debug, Default)]
pub struct MapStats {
    records: AtomicU64,
    unmatched: AtomicU64,
    no_template: AtomicU64,
    taken: AtomicU64,
    events: AtomicU64,
    pending_events: AtomicU64,
    enrich_applied: AtomicU64,
    enrich_dropped: AtomicU64,
    skipped_rule_hits: AtomicU64,
    held_overflow: AtomicU64,
    cache_resets: AtomicU64,
    glob_budget: AtomicU64,
    too_long: AtomicU64,
    field_errors: AtomicU64,
}

/// A copy of the [`MapStats`] counters at one time.
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct MapCounters {
    /// F3 records seen.
    pub records: u64,
    /// Records that no rule took (the unmatched-string count). Includes `no_template`.
    pub unmatched: u64,
    /// Records without a template: no database digest, a digest of no loaded database, an
    /// unknown frame type, or a hash that the database does not have.
    pub no_template: u64,
    /// Records that a rule took.
    pub taken: u64,
    /// Events sent.
    pub events: u64,
    /// Events made by pending rules (sent with low confidence).
    pub pending_events: u64,
    /// Enrich lines that added fields to an event.
    pub enrich_applied: u64,
    /// Enrich lines with no waiting target event of the same SIM in their window.
    pub enrich_dropped: u64,
    /// Records taken by skipped rules (no event).
    pub skipped_rule_hits: u64,
    /// Waiting events sent early because the wait queue was full.
    pub held_overflow: u64,
    /// Times the match cache was full and started again.
    pub cache_resets: u64,
    /// Wildcard matches stopped by the step cap per rule or per template.
    pub glob_budget: u64,
    /// Templates or file names over the length caps.
    pub too_long: u64,
    /// Field values that could not be written. Always 0 unless there is a bug.
    pub field_errors: u64,
}

fn bump(counter: &AtomicU64) {
    counter.fetch_add(1, Ordering::Relaxed);
}

fn read(counter: &AtomicU64) -> u64 {
    counter.load(Ordering::Relaxed)
}

impl MapStats {
    /// A copy of the counters.
    pub fn snapshot(&self) -> MapCounters {
        MapCounters {
            records: read(&self.records),
            unmatched: read(&self.unmatched),
            no_template: read(&self.no_template),
            taken: read(&self.taken),
            events: read(&self.events),
            pending_events: read(&self.pending_events),
            enrich_applied: read(&self.enrich_applied),
            enrich_dropped: read(&self.enrich_dropped),
            skipped_rule_hits: read(&self.skipped_rule_hits),
            held_overflow: read(&self.held_overflow),
            cache_resets: read(&self.cache_resets),
            glob_budget: read(&self.glob_budget),
            too_long: read(&self.too_long),
            field_errors: read(&self.field_errors),
        }
    }

    /// The unmatched-string count for `DecoderStats.f3_unmatched`, capped at `u32::MAX`.
    pub fn unmatched_u32(&self) -> u32 {
        u32::try_from(read(&self.unmatched)).unwrap_or(u32::MAX)
    }
}

/// The rules that can take records of one template, and how the template gives the SIM.
#[derive(Debug)]
struct CacheEntry {
    /// Positions of the rules whose `file` and `pattern` match, in map order.
    candidates: Box<[u16]>,
    /// True when the template starts with [`SUB_PREFIX`].
    sub_from_first_arg: bool,
}

/// (database position in the set, section, hash).
type CacheKey = (usize, Section, u32);

/// An event that waits for enrich lines.
#[derive(Debug)]
struct Held {
    /// The position of the rule that made the event.
    rule: usize,
    /// The event SIM, -1 when it is not known.
    sim: i32,
    ts_ns: i64,
    deadline_ns: i64,
    event: NormalizedEvent,
}

/// One enrich line: the record, its event SIM and its time.
#[derive(Clone, Copy)]
struct Line<'a> {
    record: &'a F3Record,
    sim: i32,
    now_ns: i64,
}

/// Applies an F3 map to F3 records. See the module documentation.
#[derive(Debug)]
pub struct F3Mapper {
    map: Arc<F3Map>,
    set: Arc<QdbSet>,
    stats: Arc<MapStats>,
    cache: HashMap<CacheKey, CacheEntry>,
    /// Waiting events in arrival order, oldest first.
    held: VecDeque<Held>,
    seq: u64,
    high_water_ns: Option<i64>,
}

impl F3Mapper {
    /// Makes an interpreter for `map` over the databases of `set`. Refuses an empty set, and a
    /// map that does not list the SHA-256 of the set's main (first) database.
    pub fn new(map: Arc<F3Map>, set: Arc<QdbSet>, stats: Arc<MapStats>) -> Result<Self, MapError> {
        let main = set.iter().next().ok_or(MapError::NoDatabase)?;
        if !map.lists_qdb(main.sha256()) {
            return Err(MapError::QdbNotListed);
        }
        Ok(Self {
            map,
            set,
            stats,
            cache: HashMap::new(),
            held: VecDeque::new(),
            seq: 0,
            high_water_ns: None,
        })
    }

    /// The map.
    pub fn map(&self) -> &F3Map {
        &self.map
    }

    /// The shared counters.
    pub fn stats(&self) -> &Arc<MapStats> {
        &self.stats
    }

    /// The number of events that wait for enrich lines.
    pub fn waiting(&self) -> usize {
        self.held.len()
    }

    /// Maps one record that happened at `now_ns` (`CLOCK_BOOTTIME`). Appends the events that
    /// go out now to `out` (events of earlier records whose wait ended, then this record's
    /// event when it does not wait) and returns how many it appended.
    pub fn map_record(
        &mut self,
        record: &F3Record,
        now_ns: i64,
        out: &mut Vec<NormalizedEvent>,
    ) -> usize {
        let start = out.len();
        bump(&self.stats.records);
        self.advance(now_ns, out);
        match self.take(record) {
            Some((index, sim)) => self.run_rule(index, sim, record, now_ns, out),
            None => bump(&self.stats.unmatched),
        }
        out.len().saturating_sub(start)
    }

    /// Tells the interpreter that the time is `now_ns` (`CLOCK_BOOTTIME`) when no record came.
    /// Sends the waiting events whose window ended before the newest time seen, oldest first,
    /// and returns how many it appended. A time older than one seen before changes nothing, so
    /// a clock step back never holds an event longer. The decode loop calls it at least once
    /// per second (see the module documentation).
    pub fn poll(&mut self, now_ns: i64, out: &mut Vec<NormalizedEvent>) -> usize {
        let start = out.len();
        self.advance(now_ns, out);
        out.len().saturating_sub(start)
    }

    /// Sends every waiting event, oldest first. Call it when the stream stops and when the
    /// modem restarts: afterwards no waiting event is left, so no later enrich line can change
    /// an event from before. Returns how many it appended.
    pub fn flush(&mut self, out: &mut Vec<NormalizedEvent>) -> usize {
        let start = out.len();
        while let Some(held) = self.held.pop_front() {
            self.send(held.event, out);
        }
        out.len().saturating_sub(start)
    }

    /// Raises the newest time seen to `now_ns` and sends the waiting events that are due.
    fn advance(&mut self, now_ns: i64, out: &mut Vec<NormalizedEvent>) {
        let high = self.high_water_ns.map_or(now_ns, |high| high.max(now_ns));
        self.high_water_ns = Some(high);
        self.release_due(high, out);
    }

    /// The first rule that takes `record`, and the event SIM.
    fn take(&mut self, record: &F3Record) -> Option<(usize, i32)> {
        let Some(key) = self.cache_key(record) else {
            bump(&self.stats.no_template);
            return None;
        };
        if !self.cache.contains_key(&key) {
            let Some(entry) = self.build_entry(key) else {
                bump(&self.stats.no_template);
                return None;
            };
            if self.cache.len() >= MAX_CACHE_ENTRIES {
                self.cache.clear();
                bump(&self.stats.cache_resets);
            }
            self.cache.insert(key, entry);
        }
        let entry = self.cache.get(&key)?;
        let sim = event_sim(record, entry.sub_from_first_arg);
        let rules = &self.map.rules;
        entry
            .candidates
            .iter()
            .map(|&index| usize::from(index))
            .find(|&index| {
                rules
                    .get(index)
                    .is_some_and(|rule| rule_holds(rule, record, sim))
            })
            .map(|index| (index, sim))
    }

    fn cache_key(&self, record: &F3Record) -> Option<CacheKey> {
        let digest = record.qdb_sha256?;
        // The map is written for the databases it lists; a template of any other database
        // could reuse a hash with another meaning.
        if !self.map.lists_qdb(&digest) {
            return None;
        }
        let member = self
            .set
            .iter()
            .position(|index| *index.sha256() == digest)?;
        let section = match record.frame_type {
            CMD_COMPACT => Section::Content,
            CMD_MTRACE => Section::Mtrace,
            _ => return None,
        };
        Some((member, section, record.hash))
    }

    /// Matches every rule against the template of `key`. `None` when the database has no row.
    fn build_entry(&self, (member, section, hash): CacheKey) -> Option<CacheEntry> {
        let index = self.set.iter().nth(member)?;
        let row = index.lookup(section, hash)?;
        let sub_from_first_arg = row.text.starts_with(SUB_PREFIX);
        if row.text.len() > MAX_TEMPLATE_BYTES || row.file.len() > MAX_FILE_BYTES {
            bump(&self.stats.too_long);
            return Some(CacheEntry {
                candidates: Box::new([]),
                sub_from_first_arg,
            });
        }
        let mut candidates = Vec::new();
        // One budget for all rules of this template, so a map of many costly patterns still
        // costs bounded work. Each rule also keeps its own cap.
        let mut total = MAX_TEMPLATE_GLOB_STEPS;
        for (position, rule) in self.map.rules.iter().enumerate() {
            let mut steps = total.min(MAX_GLOB_STEPS);
            let before = steps;
            let matched = match glob_within(rule.file.as_bytes(), row.file, &mut steps) {
                GlobMatch::Yes => glob_within(rule.pattern.as_bytes(), row.text, &mut steps),
                other => other,
            };
            total = total.saturating_sub(before.saturating_sub(steps));
            match matched {
                GlobMatch::Yes => {
                    if let Ok(position) = u16::try_from(position) {
                        candidates.push(position);
                    }
                }
                GlobMatch::No => {}
                GlobMatch::Budget => {
                    // The stopped rule might have matched. A later rule must not take records
                    // that an earlier rule could own, so the whole template matches no rule
                    // (cached, so the cost is paid once).
                    bump(&self.stats.glob_budget);
                    return Some(CacheEntry {
                        candidates: Box::new([]),
                        sub_from_first_arg,
                    });
                }
            }
        }
        Some(CacheEntry {
            candidates: candidates.into_boxed_slice(),
            sub_from_first_arg,
        })
    }

    fn run_rule(
        &mut self,
        index: usize,
        sim: i32,
        record: &F3Record,
        now_ns: i64,
        out: &mut Vec<NormalizedEvent>,
    ) {
        bump(&self.stats.taken);
        let map = Arc::clone(&self.map);
        let Some(rule) = map.rules.get(index) else {
            return;
        };
        match &rule.action {
            Action::Skip(_) => bump(&self.stats.skipped_rule_hits),
            Action::Emit {
                body,
                fields,
                hold_ms,
            } => {
                let mut payload = body.empty_body();
                set_fields(&mut payload, fields, record, &self.stats);
                if !rule.proven {
                    bump(&self.stats.pending_events);
                }
                let event = NormalizedEvent {
                    ts_elapsed_ns: now_ns,
                    sim,
                    source: i32::from(Source::F3),
                    confidence: confidence(rule.proven),
                    backend: BACKEND.to_owned(),
                    schema_minor: SCHEMA_MINOR,
                    body: Some(payload),
                    ..NormalizedEvent::default()
                };
                if *hold_ms == 0 {
                    self.send(event, out);
                } else {
                    self.hold(index, sim, now_ns, *hold_ms, event, out);
                }
            }
            Action::Enrich {
                target,
                within_ms,
                fields,
            } => {
                let line = Line {
                    record,
                    sim,
                    now_ns,
                };
                self.enrich(*target, *within_ms, rule.proven, fields, line);
            }
        }
    }

    fn hold(
        &mut self,
        rule: usize,
        sim: i32,
        ts_ns: i64,
        hold_ms: u32,
        event: NormalizedEvent,
        out: &mut Vec<NormalizedEvent>,
    ) {
        if self.held.len() >= MAX_HELD
            && let Some(oldest) = self.held.pop_front()
        {
            bump(&self.stats.held_overflow);
            self.send(oldest.event, out);
        }
        let deadline_ns = ts_ns.saturating_add(i64::from(hold_ms).saturating_mul(NS_PER_MS));
        self.held.push_back(Held {
            rule,
            sim,
            ts_ns,
            deadline_ns,
            event,
        });
    }

    fn enrich(
        &mut self,
        target: usize,
        within_ms: u32,
        proven: bool,
        fields: &[FieldSpec],
        line: Line<'_>,
    ) {
        let Line {
            record,
            sim,
            now_ns,
        } = line;
        let window_ns = i64::from(within_ms).saturating_mul(NS_PER_MS);
        // The newest waiting event of the target rule with the same SIM. A known SIM never
        // pairs with an unknown one: either side could be the other SIM.
        let held = self
            .held
            .iter_mut()
            .rev()
            .find(|held| held.rule == target && held.sim == sim);
        let Some(held) = held else {
            bump(&self.stats.enrich_dropped);
            return;
        };
        let in_window = now_ns
            .checked_sub(held.ts_ns)
            .is_some_and(|age| (0..=window_ns).contains(&age));
        if !in_window {
            bump(&self.stats.enrich_dropped);
            return;
        }
        if let Some(body) = held.event.body.as_mut() {
            set_fields(body, fields, record, &self.stats);
        }
        if !proven {
            held.event.confidence = confidence(false);
        }
        bump(&self.stats.enrich_applied);
    }

    /// Sends the waiting events whose window ended before `now_ns`, oldest first.
    fn release_due(&mut self, now_ns: i64, out: &mut Vec<NormalizedEvent>) {
        let mut position: usize = 0;
        while let Some(held) = self.held.get(position) {
            if held.deadline_ns < now_ns {
                if let Some(held) = self.held.remove(position) {
                    self.send(held.event, out);
                }
            } else {
                position = position.saturating_add(1);
            }
        }
    }

    fn send(&mut self, mut event: NormalizedEvent, out: &mut Vec<NormalizedEvent>) {
        self.seq = self.seq.wrapping_add(1);
        event.seq = self.seq;
        bump(&self.stats.events);
        out.push(event);
    }
}

impl Normalize<NormalizedEvent> for F3Mapper {
    fn normalize(
        &mut self,
        record: &Record,
        ctx: &NormalizeContext<'_>,
        out: &mut Vec<NormalizedEvent>,
    ) -> Result<usize, BridgeError> {
        let Record::F3(record) = record else {
            return Ok(0);
        };
        let now_ns = ctx.elapsed_ns(&record.time);
        Ok(self.map_record(record, now_ns, out))
    }
}

/// The database text that [`map_untrusted`] matches against: a few templates of the reference
/// modem with synthetic hashes 1 to 8, in both the `Content` and `MtraceContent` sections.
const UNTRUSTED_TABLE: &str = "<GUID> 8832e367-ca1d-7400-0bd0-3e2fc76d6172 <\\GUID> \n\
<Version> 00.10.00 <\\Version> \n\
<Content> \n\
1:8:0:1:rr_l1_send.c:gs%d:Starting L1 (gsm_only: %d, x2g_resel: %d, x2g_cco: %d, x2g_ho: %d, x2g_redir: %d)\n\
2:8:0:2:mm5g_security.c:DS: SUB %d =MM5G= Received IDENTITY_REQUEST message. type=%d, switching_off=%d\n\
3:8:0:3:mm5g_security.c:DS: SUB %d =MM5G= Sending IDENTITY RESPONSE type %d\n\
4:8:0:4:nr5g_rrc_crp.c:CRP: Sent NR5G_RRC_CONN_REL_IND to NAS, rel_reason %d, redir_net_type %d\n\
5:8:0:5:nr5g_rrc_paging.c:RRC PAGING: UE ID (5G-S-TMSI), amf_pointer = %d, amf_set_id = %d, tmsi_5g = %d\n\
6:8:0:6:lte_rrc_sec.c:Initial Security Activation: copy comp K-RRC-enc. Ciphering Algo = %d\n\
7:8:0:7:cmss_c.c:REG_REJECT_IND: domain %d, cause %d, net_type %d, tac %d, stack2_oper %d, sub %d\n\
8:8:0:8:a.c:x %d\n\
<\\Content> \n\
<MtraceContent> \n\
1:1:2:MM:rr_l1_send.c:MM:gs%d:Starting L1 (gsm_only: %d, x2g_resel: %d, x2g_cco: %d, x2g_ho: %d, x2g_redir: %d)\n\
2:2:2:MM:mm5g_security.c:MM:DS: SUB %d =MM5G= Received IDENTITY_REQUEST message. type=%d, switching_off=%d\n\
3:3:2:MM:mm5g_security.c:MM:DS: SUB %d =MM5G= Sending IDENTITY RESPONSE type %d\n\
<\\MtraceContent> \n";

/// The bytes of one record in [`map_untrusted`] input.
pub const UNTRUSTED_RECORD_LEN: usize = 12;

/// Loads untrusted map bytes and maps untrusted records with them. It never panics and is the
/// entry point for fuzzing. Returns the counters, or `None` when the map is refused.
///
/// The input is the map JSON, one `0x00` byte, then records of [`UNTRUSTED_RECORD_LEN`] bytes:
/// hash (low 4 bits; 1 to 8 name table rows), frame type (low bit: `0x99` or `0x9D`), argument
/// width, flags (high 4 bits: argument count; bit 3: a frame SIM of bits 0 to 2), a signed time
/// step in milliseconds (i32 LE) and an argument seed (u32 LE). The table digest is the first
/// digest that the map lists, so the interpreter accepts the map.
pub fn map_untrusted(bytes: &[u8]) -> Option<MapCounters> {
    let split = bytes
        .iter()
        .position(|byte| *byte == 0)
        .unwrap_or(bytes.len());
    let map_bytes = bytes.get(..split)?;
    let record_bytes = bytes
        .get(split..)
        .and_then(|rest| rest.get(1..))
        .unwrap_or_default();
    let map = Arc::new(F3Map::parse(map_bytes).ok()?);
    let digest = *map.qdb_sha256().first()?;
    let guid = crate::qdb::QdbGuid::parse("8832e367-ca1d-7400-0bd0-3e2fc76d6172").ok()?;
    let index =
        crate::qdb::QdbIndex::from_text(guid, digest, UNTRUSTED_TABLE.as_bytes().to_vec()).ok()?;
    let set = Arc::new(QdbSet::new(vec![index]).ok()?);
    let stats = Arc::new(MapStats::default());
    let mut mapper = F3Mapper::new(map, set, Arc::clone(&stats)).ok()?;
    let (chunks, _) = record_bytes.as_chunks::<UNTRUSTED_RECORD_LEN>();
    let mut now_ns: i64 = 0;
    let mut out = Vec::new();
    for [hash, frame, width, flags, s0, s1, s2, s3, a0, a1, a2, a3] in chunks {
        let mut record = F3Record::new(nj_core::RecordTime::received(now_ns));
        record.hash = u32::from(hash & 0x0F);
        record.frame_type = if frame & 1 == 0 {
            CMD_COMPACT
        } else {
            CMD_MTRACE
        };
        record.arg_width = *width;
        record.qdb_sha256 = Some(digest);
        if flags & 0x08 != 0 {
            record.sub_id = Some(flags & 0x07);
        }
        let seed = u32::from_le_bytes([*a0, *a1, *a2, *a3]);
        let count = flags.wrapping_shr(4);
        record.args = (0..count)
            .map(|n| u64::from(seed.rotate_left(u32::from(n))))
            .collect();
        let step_ms = i32::from_le_bytes([*s0, *s1, *s2, *s3]);
        now_ns = now_ns.saturating_add(i64::from(step_ms).saturating_mul(NS_PER_MS));
        mapper.map_record(&record, now_ns, &mut out);
        out.clear();
    }
    mapper.flush(&mut out);
    Some(stats.snapshot())
}

fn confidence(proven: bool) -> i32 {
    if proven {
        i32::from(Confidence::Medium)
    } else {
        i32::from(Confidence::Low)
    }
}

/// The signed reading of a raw argument: sign-extended from the argument width. Widths other
/// than 1, 2 and 4 read all 64 bits as two's complement (a value below 2^63 stays the same).
pub fn signed_view(raw: u64, width: u8) -> i64 {
    let bytes = raw.to_le_bytes();
    let [b0, b1, b2, b3, _, _, _, _] = bytes;
    match width {
        1 => i64::from(i8::from_le_bytes([b0])),
        2 => i64::from(i16::from_le_bytes([b0, b1])),
        4 => i64::from(i32::from_le_bytes([b0, b1, b2, b3])),
        _ => i64::from_le_bytes(bytes),
    }
}

/// True when the signed or the unsigned reading of `raw` is `value`.
fn reads_as(raw: u64, width: u8, value: i64) -> bool {
    signed_view(raw, width) == value || i128::from(raw) == i128::from(value)
}

fn rule_holds(rule: &Rule, record: &F3Record, sim: i32) -> bool {
    let terms_hold = rule.terms.iter().all(|term| {
        record
            .args
            .get(usize::from(term.position))
            .is_some_and(|&raw| reads_as(raw, record.arg_width, term.value) == term.equal)
    });
    terms_hold && rule.sim.is_none_or(|want| i32::from(want) == sim)
}

fn event_sim(record: &F3Record, sub_from_first_arg: bool) -> i32 {
    if let Some(sub) = record.sub_id
        && i64::from(sub) <= MAX_SIM
    {
        return i32::from(sub);
    }
    if sub_from_first_arg && let Some(&raw) = record.args.first() {
        let value = signed_view(raw, record.arg_width);
        if (0..=MAX_SIM).contains(&value)
            && let Ok(sim) = i32::try_from(value)
        {
            return sim;
        }
    }
    -1
}

/// The value of one field for a record, or `None` when it stays unknown.
fn resolve(source: &ValueSource, record: &F3Record) -> Option<FieldValue> {
    match source {
        ValueSource::Const(value) => Some(value.clone()),
        ValueSource::Arg {
            position,
            kind,
            table,
        } => {
            let raw = *record.args.get(usize::from(*position))?;
            let signed = signed_view(raw, record.arg_width);
            match table {
                Some(rows) => rows
                    .iter()
                    .find(|(key, _)| *key == signed)
                    .or_else(|| {
                        rows.iter()
                            .find(|(key, _)| i128::from(*key) == i128::from(raw))
                    })
                    .map(|(_, value)| value.clone()),
                None => match kind {
                    Kind::U32 => u32::try_from(signed).ok().map(|_| FieldValue::Int(signed)),
                    Kind::I64 => Some(FieldValue::Int(signed)),
                    Kind::GenericEntry => Some(FieldValue::Str(signed.to_string())),
                    _ => None,
                },
            }
        }
    }
}

fn set_fields(
    body: &mut normalized_event::Body,
    fields: &[FieldSpec],
    record: &F3Record,
    stats: &MapStats,
) {
    for spec in fields {
        if let Some(value) = resolve(&spec.source, record)
            && !apply(body, &spec.name, &value)
        {
            bump(&stats.field_errors);
        }
    }
}

//! The stock snapshot: one record of the value that each setting held before NightJar changed it.
//!
//! The record has one global section, one section for each SIM (named by the SIM key, see
//! [`super::hmac`]) and one section for each modem firmware build. Each item holds a state and a
//! source. An item that holds a value or "absent" is never replaced; only an "unknown" item can be
//! filled in later ([`Item::fill`]).
//!
//! Item keys and item values use the text form of the mutation log: the key is the journal target
//! and a value is `ABSENT` or lower case hexadecimal for a journal item, and plain text for an
//! item that the app reads from the framework. The model only stores them.

use std::collections::BTreeMap;

use serde_json::{Map, Value as Json, json};

use super::hmac::{is_sim_key, sha256, to_hex};

/// The schema number that this build reads and writes.
pub const SCHEMA: u64 = 1;
/// The most SIM sections.
pub const MAX_SIM_SECTIONS: usize = 16;
/// The most firmware sections.
pub const MAX_FIRMWARE_SECTIONS: usize = 4;
/// The most items in one section.
pub const MAX_ITEMS_PER_SECTION: usize = 512;
/// The longest item key, in bytes. It equals the longest journal target.
pub const MAX_KEY_LEN: usize = 512;
/// The longest item value, in bytes: hexadecimal text of the largest journal value.
pub const MAX_VALUE_LEN: usize = 131_072;
/// The longest reason text, in bytes.
pub const MAX_REASON_LEN: usize = 64;
/// The longest firmware build text, in bytes.
pub const MAX_BUILD_LEN: usize = 128;
/// The largest snapshot file, in bytes.
pub const MAX_FILE_BYTES: usize = 1_048_576;

/// What a snapshot item says about its setting.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum State {
    /// The setting had this value.
    Value(String),
    /// The setting or the file did not exist.
    Absent,
    /// The read failed or timed out. The text is a short machine-readable reason.
    Unknown(String),
}

/// Where an item value came from.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Source {
    /// Read from the phone.
    Live,
    /// Taken from a prior value that the journal already held.
    Journal,
}

impl Source {
    fn text(self) -> &'static str {
        match self {
            Self::Live => "live",
            Self::Journal => "journal",
        }
    }

    fn parse(text: &str) -> Option<Self> {
        match text {
            "live" => Some(Self::Live),
            "journal" => Some(Self::Journal),
            _ => None,
        }
    }
}

/// One setting in a snapshot.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Item {
    /// The state.
    pub state: State,
    /// The source.
    pub source: Source,
    /// When the value was read, in Unix milliseconds. 0 when unknown.
    pub read_ms: u64,
}

impl Item {
    /// A live item with `state`.
    pub fn live(state: State, read_ms: u64) -> Self {
        Self {
            state,
            source: Source::Live,
            read_ms,
        }
    }

    /// True when the item holds a value or "absent". Such an item is final.
    pub fn is_final(&self) -> bool {
        !matches!(self.state, State::Unknown(_))
    }

    /// Takes `new` when this item is still unknown. True when it changed. A final item is never
    /// replaced, and an unknown `new` never replaces anything.
    pub fn fill(&mut self, new: Self) -> bool {
        if self.is_final() || !new.is_final() {
            return false;
        }
        *self = new;
        true
    }

    /// The item with every text inside its bound, so that the file always parses again. A value
    /// that is too long becomes unknown, and a reason is cut to machine-readable characters.
    fn bounded(mut self) -> Self {
        match &self.state {
            State::Value(value) if value.len() > MAX_VALUE_LEN => {
                self.state = State::Unknown("value_too_large".to_owned());
            }
            State::Unknown(reason) if reason.len() > MAX_REASON_LEN => {
                let cut: String = reason
                    .chars()
                    .filter(char::is_ascii_graphic)
                    .take(MAX_REASON_LEN)
                    .collect();
                self.state = State::Unknown(cut);
            }
            State::Value(_) | State::Absent | State::Unknown(_) => {}
        }
        self
    }

    fn to_json(&self) -> Json {
        let (state, value, reason) = match &self.state {
            State::Value(value) => ("value", Some(value.as_str()), None),
            State::Absent => ("absent", None, None),
            State::Unknown(reason) => ("unknown", None, Some(reason.as_str())),
        };
        let mut map = Map::new();
        map.insert("state".to_owned(), json!(state));
        if let Some(value) = value {
            map.insert("value".to_owned(), json!(value));
        }
        if let Some(reason) = reason {
            map.insert("reason".to_owned(), json!(reason));
        }
        map.insert("source".to_owned(), json!(self.source.text()));
        map.insert("read_ms".to_owned(), json!(self.read_ms));
        Json::Object(map)
    }

    fn from_json(json: &Json) -> Option<Self> {
        let state = match json.get("state")?.as_str()? {
            "value" => {
                let value = json.get("value")?.as_str()?;
                if value.len() > MAX_VALUE_LEN {
                    return None;
                }
                State::Value(value.to_owned())
            }
            "absent" => State::Absent,
            "unknown" => {
                let reason = json.get("reason").and_then(Json::as_str).unwrap_or("");
                if reason.len() > MAX_REASON_LEN {
                    return None;
                }
                State::Unknown(reason.to_owned())
            }
            _ => return None,
        };
        Some(Self {
            state,
            source: Source::parse(json.get("source")?.as_str()?)?,
            read_ms: json.get("read_ms").and_then(Json::as_u64).unwrap_or(0),
        })
    }
}

/// A map of items by key.
pub type Items = BTreeMap<String, Item>;

/// Puts `new` into `items` under `key`: a new key is added, an unknown item is filled in, a final
/// item stays. False when the section is full and the key is new.
pub fn put_item(items: &mut Items, key: &str, new: Item) -> bool {
    let new = new.bounded();
    if let Some(old) = items.get_mut(key) {
        old.fill(new);
        return true;
    }
    if items.len() >= MAX_ITEMS_PER_SECTION || key.is_empty() || key.len() > MAX_KEY_LEN {
        return false;
    }
    items.insert(key.to_owned(), new);
    true
}

/// The section of one SIM.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SimSection {
    /// The slot that held the SIM when the section was made.
    pub first_slot: u32,
    /// When the section was made, in Unix milliseconds.
    pub captured_ms: u64,
    /// The items.
    pub items: Items,
}

/// The section of one modem firmware build.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct FirmwareSection {
    /// When the section was made, in Unix milliseconds.
    pub captured_ms: u64,
    /// The items.
    pub items: Items,
}

/// How the snapshot began.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Origin {
    /// The first snapshot of a clean phone.
    Fresh,
    /// An earlier install left state that this install found and kept.
    CarriedOver,
    /// An earlier install left changes but no state folder.
    AfterEarlierInstall,
    /// An install from before the snapshot existed was upgraded.
    Upgraded,
}

impl Origin {
    fn text(self) -> &'static str {
        match self {
            Self::Fresh => "fresh",
            Self::CarriedOver => "carried_over",
            Self::AfterEarlierInstall => "after_earlier_install",
            Self::Upgraded => "upgraded",
        }
    }

    fn parse(text: &str) -> Option<Self> {
        match text {
            "fresh" => Some(Self::Fresh),
            "carried_over" => Some(Self::CarriedOver),
            "after_earlier_install" => Some(Self::AfterEarlierInstall),
            "upgraded" => Some(Self::Upgraded),
            _ => None,
        }
    }
}

/// Why a snapshot file cannot be used.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ParseError {
    /// The schema number is higher than [`SCHEMA`]. Nothing else is read.
    NewerSchema,
    /// The file is not valid JSON, has a wrong field, breaks a bound or has a wrong hash.
    Damaged,
}

/// The stock snapshot.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Snapshot {
    /// Counter of the generation. It grows by one at each write.
    pub generation: u64,
    /// When the first generation was made, in Unix milliseconds.
    pub created_ms: u64,
    /// How the snapshot began.
    pub origin: Origin,
    /// The phone model.
    pub device_model: String,
    /// SHA-256 of the Android build fingerprint, as hexadecimal. Empty when unknown.
    pub fingerprint_sha256: String,
    /// Items that are not tied to a SIM or to a firmware build.
    pub global: Items,
    /// The SIM sections, by SIM key.
    pub sims: BTreeMap<String, SimSection>,
    /// The firmware sections, by modem build.
    pub firmware: BTreeMap<String, FirmwareSection>,
    /// Chains found at snapshot time that carry a Mast name. NightJar did not make them.
    pub chains_before: Vec<String>,
    /// Properties found at snapshot time that carry a Mast name. NightJar did not make them.
    pub props_before: Vec<String>,
}

impl Snapshot {
    /// An empty snapshot of generation 0.
    pub fn new(origin: Origin, created_ms: u64, device_model: &str) -> Self {
        Self {
            generation: 0,
            created_ms,
            origin,
            device_model: device_model
                .chars()
                .filter(char::is_ascii_graphic)
                .take(MAX_BUILD_LEN)
                .collect(),
            fingerprint_sha256: String::new(),
            global: Items::new(),
            sims: BTreeMap::new(),
            firmware: BTreeMap::new(),
            chains_before: Vec::new(),
            props_before: Vec::new(),
        }
    }

    /// The items that are still unknown, as `(section, key, reason)`. The section is `global`,
    /// `sim:<first 4 digits of the key>` or `firmware`.
    pub fn unknown_items(&self) -> Vec<(String, String, String)> {
        let mut out = Vec::new();
        let mut collect = |section: String, items: &Items| {
            for (key, item) in items {
                if let State::Unknown(reason) = &item.state {
                    out.push((section.clone(), key.clone(), reason.clone()));
                }
            }
        };
        collect("global".to_owned(), &self.global);
        for (key, sim) in &self.sims {
            collect(format!("sim:{}", super::hmac::key_prefix(key)), &sim.items);
        }
        for section in self.firmware.values() {
            collect("firmware".to_owned(), &section.items);
        }
        out
    }

    /// The item for `key`: the first match in the SIM section named `sim`, the firmware section
    /// named `build`, then the global section.
    pub fn find(&self, key: &str, sim: Option<&str>, build: Option<&str>) -> Option<&Item> {
        if let Some(item) = sim
            .and_then(|sim| self.sims.get(sim))
            .and_then(|section| section.items.get(key))
        {
            return Some(item);
        }
        if let Some(item) = build
            .and_then(|build| self.firmware.get(build))
            .and_then(|section| section.items.get(key))
        {
            return Some(item);
        }
        self.global.get(key)
    }

    /// True when the snapshot breaks no bound of the model.
    pub fn within_bounds(&self) -> bool {
        self.sims.len() <= MAX_SIM_SECTIONS
            && self.firmware.len() <= MAX_FIRMWARE_SECTIONS
            && self.global.len() <= MAX_ITEMS_PER_SECTION
            && self
                .sims
                .values()
                .all(|s| s.items.len() <= MAX_ITEMS_PER_SECTION)
            && self
                .firmware
                .values()
                .all(|s| s.items.len() <= MAX_ITEMS_PER_SECTION)
    }

    fn body(&self) -> Json {
        let items_json = |items: &Items| -> Json {
            Json::Object(
                items
                    .iter()
                    .map(|(k, v)| (k.clone(), v.to_json()))
                    .collect(),
            )
        };
        let sims: Map<String, Json> = self
            .sims
            .iter()
            .map(|(key, sim)| {
                (
                    key.clone(),
                    json!({
                        "first_slot": sim.first_slot,
                        "captured_ms": sim.captured_ms,
                        "items": items_json(&sim.items),
                    }),
                )
            })
            .collect();
        let firmware: Map<String, Json> = self
            .firmware
            .iter()
            .map(|(build, section)| {
                (
                    build.clone(),
                    json!({
                        "captured_ms": section.captured_ms,
                        "items": items_json(&section.items),
                    }),
                )
            })
            .collect();
        json!({
            "schema": SCHEMA,
            "generation": self.generation,
            "created_ms": self.created_ms,
            "origin": self.origin.text(),
            "device": {
                "model": self.device_model,
                "android_fingerprint_sha256": self.fingerprint_sha256,
            },
            "global": items_json(&self.global),
            "sims": Json::Object(sims),
            "firmware": Json::Object(firmware),
            "namespace_check": {
                "chains_before": self.chains_before,
                "props_before": self.props_before,
            },
        })
    }

    /// The hash of the canonical body, as hexadecimal.
    pub fn body_sha256(&self) -> String {
        to_hex(&sha256(self.body().to_string().as_bytes()))
    }

    /// The file text: the body and its hash.
    pub fn to_file_text(&self) -> String {
        let mut body = self.body();
        if let Some(map) = body.as_object_mut() {
            map.insert("body_sha256".to_owned(), json!(self.body_sha256()));
        }
        body.to_string()
    }

    /// Parses the file text. The schema is checked first: a higher schema gives
    /// [`ParseError::NewerSchema`] and nothing else is read. Every bound is checked, and the hash
    /// must match the body that this build builds from the parsed fields.
    pub fn from_file_text(text: &str) -> Result<Self, ParseError> {
        if text.len() > MAX_FILE_BYTES {
            return Err(ParseError::Damaged);
        }
        let json: Json = serde_json::from_str(text).map_err(|_| ParseError::Damaged)?;
        let schema = json
            .get("schema")
            .and_then(Json::as_u64)
            .ok_or(ParseError::Damaged)?;
        if schema > SCHEMA {
            return Err(ParseError::NewerSchema);
        }
        // An older schema is migrated here when one exists. Schema 1 is the first.
        if schema != SCHEMA {
            return Err(ParseError::Damaged);
        }
        let snapshot = Self::parse_body(&json).ok_or(ParseError::Damaged)?;
        let stored = json
            .get("body_sha256")
            .and_then(Json::as_str)
            .ok_or(ParseError::Damaged)?;
        if stored != snapshot.body_sha256() {
            return Err(ParseError::Damaged);
        }
        Ok(snapshot)
    }

    fn parse_body(json: &Json) -> Option<Self> {
        let origin = Origin::parse(json.get("origin")?.as_str()?)?;
        let device = json.get("device")?;
        let model = device.get("model")?.as_str()?;
        let fingerprint = device.get("android_fingerprint_sha256")?.as_str()?;
        if model.len() > MAX_BUILD_LEN || fingerprint.len() > 64 {
            return None;
        }
        let mut snapshot = Self::new(origin, json.get("created_ms")?.as_u64()?, model);
        snapshot.device_model = model.to_owned();
        // The model text is only checked for length: the body hash covers its exact text.
        snapshot.fingerprint_sha256 = fingerprint.to_owned();
        snapshot.generation = json.get("generation")?.as_u64()?;
        snapshot.global = parse_items(json.get("global")?)?;
        let sims = json.get("sims")?.as_object()?;
        if sims.len() > MAX_SIM_SECTIONS {
            return None;
        }
        for (key, section) in sims {
            if !is_sim_key(key) {
                return None;
            }
            snapshot.sims.insert(
                key.clone(),
                SimSection {
                    first_slot: u32::try_from(section.get("first_slot")?.as_u64()?).ok()?,
                    captured_ms: section.get("captured_ms")?.as_u64()?,
                    items: parse_items(section.get("items")?)?,
                },
            );
        }
        let firmware = json.get("firmware")?.as_object()?;
        if firmware.len() > MAX_FIRMWARE_SECTIONS {
            return None;
        }
        for (build, section) in firmware {
            if build.is_empty() || build.len() > MAX_BUILD_LEN {
                return None;
            }
            snapshot.firmware.insert(
                build.clone(),
                FirmwareSection {
                    captured_ms: section.get("captured_ms")?.as_u64()?,
                    items: parse_items(section.get("items")?)?,
                },
            );
        }
        let check = json.get("namespace_check")?;
        snapshot.chains_before = parse_names(check.get("chains_before")?)?;
        snapshot.props_before = parse_names(check.get("props_before")?)?;
        Some(snapshot)
    }
}

fn parse_items(json: &Json) -> Option<Items> {
    let map = json.as_object()?;
    if map.len() > MAX_ITEMS_PER_SECTION {
        return None;
    }
    let mut items = Items::new();
    for (key, value) in map {
        if key.is_empty() || key.len() > MAX_KEY_LEN {
            return None;
        }
        items.insert(key.clone(), Item::from_json(value)?);
    }
    Some(items)
}

fn parse_names(json: &Json) -> Option<Vec<String>> {
    let list = json.as_array()?;
    if list.len() > MAX_ITEMS_PER_SECTION {
        return None;
    }
    list.iter()
        .map(|name| {
            let text = name.as_str()?;
            (text.len() <= MAX_KEY_LEN).then(|| text.to_owned())
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn key(n: u8) -> String {
        to_hex(&[n; 16])
    }

    fn sample() -> Snapshot {
        let mut snapshot = Snapshot::new(Origin::Fresh, 1_764_140_000_000, "CPH2649");
        snapshot.generation = 3;
        put_item(
            &mut snapshot.global,
            "airplane",
            Item::live(State::Value("0".to_owned()), 5),
        );
        put_item(
            &mut snapshot.global,
            "setting:global:x",
            Item::live(State::Absent, 5),
        );
        let mut sim = SimSection {
            first_slot: 1,
            captured_ms: 9,
            items: Items::new(),
        };
        put_item(
            &mut sim.items,
            "oplus_sa_mode",
            Item::live(State::Unknown("timeout".to_owned()), 0),
        );
        snapshot.sims.insert(key(1), sim);
        snapshot.firmware.insert(
            "MPSS.DE.7.0".to_owned(),
            FirmwareSection {
                captured_ms: 11,
                items: Items::new(),
            },
        );
        snapshot.chains_before.push("njmast_x".to_owned());
        snapshot
    }

    #[test]
    fn the_file_text_round_trips() {
        let snapshot = sample();
        assert_eq!(
            Snapshot::from_file_text(&snapshot.to_file_text()),
            Ok(snapshot)
        );
    }

    #[test]
    fn a_changed_byte_breaks_the_hash() {
        let text = sample().to_file_text().replace("\"0\"", "\"1\"");
        assert_eq!(Snapshot::from_file_text(&text), Err(ParseError::Damaged));
    }

    #[test]
    fn a_higher_schema_is_reported_and_nothing_else_is_read() {
        assert_eq!(
            Snapshot::from_file_text("{\"schema\":2,\"other\":[1,2]}"),
            Err(ParseError::NewerSchema)
        );
    }

    #[test]
    fn garbage_is_damaged() {
        for text in [
            "",
            "{",
            "[]",
            "{\"schema\":1}",
            "null",
            "{\"schema\":\"1\"}",
        ] {
            assert_eq!(Snapshot::from_file_text(text), Err(ParseError::Damaged));
        }
    }

    #[test]
    fn a_final_item_is_never_replaced_and_an_unknown_one_is_filled() {
        let mut item = Item::live(State::Value("a".to_owned()), 1);
        assert!(!item.fill(Item::live(State::Value("b".to_owned()), 2)));
        assert_eq!(item.state, State::Value("a".to_owned()));
        let mut absent = Item::live(State::Absent, 1);
        assert!(!absent.fill(Item::live(State::Value("b".to_owned()), 2)));
        let mut unknown = Item::live(State::Unknown("timeout".to_owned()), 1);
        assert!(!unknown.fill(Item::live(State::Unknown("other".to_owned()), 2)));
        assert!(unknown.fill(Item::live(State::Value("b".to_owned()), 2)));
        assert_eq!(unknown.state, State::Value("b".to_owned()));
    }

    #[test]
    fn put_item_respects_the_section_bound() {
        let mut items = Items::new();
        for n in 0..MAX_ITEMS_PER_SECTION {
            assert!(put_item(
                &mut items,
                &format!("k{n}"),
                Item::live(State::Absent, 0)
            ));
        }
        assert!(!put_item(&mut items, "extra", Item::live(State::Absent, 0)));
        assert!(put_item(&mut items, "k0", Item::live(State::Absent, 0)));
    }

    #[test]
    fn a_section_key_that_is_not_a_sim_key_is_damaged() {
        let mut snapshot = sample();
        snapshot.sims.insert(
            "not-a-key".to_owned(),
            SimSection {
                first_slot: 0,
                captured_ms: 0,
                items: Items::new(),
            },
        );
        assert_eq!(
            Snapshot::from_file_text(&snapshot.to_file_text()),
            Err(ParseError::Damaged)
        );
    }

    #[test]
    fn unknown_items_are_listed_with_a_short_sim_name() {
        let list = sample().unknown_items();
        assert_eq!(list.len(), 1);
        assert_eq!(list.first().map(|e| e.0.as_str()), Some("sim:0101"));
    }

    #[test]
    fn find_prefers_the_sim_then_the_firmware_then_global() {
        let mut snapshot = sample();
        put_item(
            &mut snapshot.global,
            "k",
            Item::live(State::Value("g".to_owned()), 0),
        );
        if let Some(section) = snapshot.firmware.get_mut("MPSS.DE.7.0") {
            put_item(
                &mut section.items,
                "k",
                Item::live(State::Value("f".to_owned()), 0),
            );
        }
        let found = |sim: Option<&str>, build: Option<&str>| {
            snapshot.find("k", sim, build).map(|i| i.state.clone())
        };
        assert_eq!(
            found(None, Some("MPSS.DE.7.0")),
            Some(State::Value("f".to_owned()))
        );
        assert_eq!(found(None, None), Some(State::Value("g".to_owned())));
    }
}

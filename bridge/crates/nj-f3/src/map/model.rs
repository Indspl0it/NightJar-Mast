//! Loading an F3 map: strict parse, checks and compiled rules.
//!
//! Two kinds of problem are kept apart:
//!
//! * A map that breaks the F3 map schema (bad JSON, a duplicate key, an unknown key, a wrong
//!   type, a value out of range, a duplicate rule id, a condition that does not parse) is
//!   refused as a whole with a [`MapError`]. The profile linter refuses such a map before it is
//!   signed, so this only happens with a damaged or foreign file.
//! * A rule that is valid by the schema but that this bridge cannot carry out (an event type it
//!   does not emit, a field the body does not have, an enum value name it does not know, a value
//!   form it does not support, an enrich rule whose target is not an emit rule) is skipped and
//!   counted in [`F3Map::skipped`]. A newer map then still works for the rules this bridge
//!   knows. A skipped rule still takes the records it matches (and emits nothing), so a later
//!   rule never sees records that the map author meant for the skipped one.

use thiserror::Error;

use crate::map::fields::{BodyKind, FieldValue, Kind, field_kind};
use crate::map::json::{self, Node, get};

/// The F3 map schema version this interpreter reads.
pub const SCHEMA_VERSION: i64 = 1;
/// The largest map, in bytes.
pub const MAX_MAP_BYTES: usize = 1024 * 1024;
/// The most rules in one map.
pub const MAX_RULES: usize = 1024;
/// The highest argument position a rule can name (zero-based).
pub const MAX_ARG_POSITION: i64 = 31;
/// The longest `enrich.within_ms`.
pub const MAX_WITHIN_MS: i64 = 60_000;
/// The highest SIM index a rule can filter on.
pub const MAX_SIM: i64 = 7;

const MAX_ID_LEN: usize = 64;
const MAX_FILE_LEN: usize = 64;
const MAX_PATTERN_CHARS: usize = 512;
/// The longest `provenance` text of a rule, in characters. The interpreter does not read it.
const MAX_PROVENANCE_CHARS: usize = 1_024;
const MAX_WHEN_CHARS: usize = 256;
const MAX_SCALAR_CHARS: usize = 256;
const MAX_TABLE_TEXT_CHARS: usize = 64;
const MAX_ARGS: usize = 16;
const MAX_TABLES: usize = 16;
const MAX_TABLE_ENTRIES: usize = 64;
const MAX_FIELDS: usize = 32;
const MAX_EXPR_ENTRIES: usize = 16;
const MAX_EXPR_LIST: usize = 32;
const MAX_EXPR_KEY_CHARS: usize = 64;
const MAX_BUILD_PREFIX_CHARS: usize = 128;
const MAX_QDB_DIGESTS: usize = 64;
const MAX_SCHEMA_URI_CHARS: usize = 256;
const MAX_VERSION: i64 = 1_000_000;

const MAP_KEYS: [&str; 6] = [
    "$schema",
    "schemaVersion",
    "map",
    "version",
    "qdb_match",
    "rules",
];
const RULE_KEYS: [&str; 11] = [
    "id",
    "file",
    "pattern",
    "args",
    "values",
    "when",
    "sim",
    "emit",
    "enrich",
    "verified",
    "provenance",
];

/// Why a map was refused. The details are fixed text: they never quote the input.
#[derive(Clone, Debug, Error, PartialEq, Eq)]
pub enum MapError {
    /// The map is larger than [`MAX_MAP_BYTES`].
    #[error("F3 map is {len} bytes, the limit is {limit} bytes")]
    TooLarge {
        /// The map size.
        len: usize,
        /// The limit.
        limit: usize,
    },
    /// The map is not valid JSON, has a duplicate key, or has a list or object over the size
    /// caps.
    #[error("F3 map is not valid strict JSON at line {line}, column {column}")]
    Syntax {
        /// The line of the problem (1-based).
        line: usize,
        /// The column of the problem (1-based).
        column: usize,
    },
    /// The map header breaks the schema.
    #[error("F3 map {what}: {detail}")]
    Invalid {
        /// The member.
        what: &'static str,
        /// What is wrong.
        detail: &'static str,
    },
    /// A rule breaks the schema.
    #[error("F3 map rule {index}, {what}: {detail}")]
    InvalidRule {
        /// The zero-based rule position.
        index: usize,
        /// The member.
        what: &'static str,
        /// What is wrong.
        detail: &'static str,
    },
    /// The message database set is empty, so no record can be matched.
    #[error("F3 map needs a message database")]
    NoDatabase,
    /// The map does not list the SHA-256 of the main message database, so it was written for
    /// another modem build.
    #[error("F3 map does not list the main message database of this modem")]
    QdbNotListed,
}

/// Why a rule is skipped.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum SkipReason {
    /// `emit.type` names a body type that this bridge does not emit.
    UnknownEventType,
    /// A field name is not a field of the body (or cannot be set from a map).
    UnknownField,
    /// A value has the wrong type for its field, for example text for a boolean, a negative
    /// number for an unsigned field, or a raw argument for an enum field without a value table.
    ValueType,
    /// An enum value name is not a value of the field's enum.
    UnknownEnumValue,
    /// A field value is an object form that this bridge does not know.
    UnsupportedExpression,
    /// A `GenericEvent` rule has no constant `type`.
    GenericWithoutType,
    /// `enrich.of` names no rule, a skipped rule, or another enrich rule.
    EnrichTargetMissing,
}

/// A rule that the interpreter skips.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct SkippedRule {
    /// The zero-based rule position.
    pub index: usize,
    /// The rule id.
    pub id: String,
    /// Why it is skipped.
    pub reason: SkipReason,
}

/// One comparison of a `when` condition.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct Term {
    /// The argument position.
    pub(crate) position: u8,
    /// True for `==`, false for `!=`.
    pub(crate) equal: bool,
    /// The number to compare with.
    pub(crate) value: i64,
}

/// Where a field value comes from.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) enum ValueSource {
    /// A constant from the map.
    Const(FieldValue),
    /// An argument of the record.
    Arg {
        /// The argument position.
        position: u8,
        /// The field type, for a raw value without a table.
        kind: Kind,
        /// The value table: raw value to result. A raw value that is not in the table leaves
        /// the field unknown.
        table: Option<Vec<(i64, FieldValue)>>,
    },
}

/// One field that a rule sets.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct FieldSpec {
    /// The field name.
    pub(crate) name: String,
    /// The value.
    pub(crate) source: ValueSource,
}

/// What a rule does with a record it takes.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) enum Action {
    /// Make one event.
    Emit {
        /// The body type.
        body: BodyKind,
        /// The fields.
        fields: Vec<FieldSpec>,
        /// How long the event waits for enrich lines, in milliseconds: the longest
        /// `within_ms` of the enrich rules that name this rule. 0 sends it at once.
        hold_ms: u32,
    },
    /// Add fields to the newest event of rule `target`.
    Enrich {
        /// The rule position of the emit rule.
        target: usize,
        /// The longest age of the target event, in milliseconds.
        within_ms: u32,
        /// The fields.
        fields: Vec<FieldSpec>,
    },
    /// Take the record and do nothing.
    Skip(SkipReason),
}

/// One compiled rule.
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct Rule {
    pub(crate) id: String,
    pub(crate) file: String,
    pub(crate) pattern: String,
    pub(crate) terms: Vec<Term>,
    pub(crate) sim: Option<u8>,
    pub(crate) proven: bool,
    pub(crate) action: Action,
}

/// A loaded F3 map. See the module documentation.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct F3Map {
    id: String,
    version: u32,
    build_prefix: String,
    qdb_sha256: Vec<[u8; 32]>,
    pub(crate) rules: Vec<Rule>,
    skipped: Vec<SkippedRule>,
}

impl F3Map {
    /// Parses and checks a map: the `f3_map` object of a verified profile bundle, as JSON
    /// bytes. See the module documentation for what is refused and what is skipped.
    pub fn parse(bytes: &[u8]) -> Result<Self, MapError> {
        if bytes.len() > MAX_MAP_BYTES {
            return Err(MapError::TooLarge {
                len: bytes.len(),
                limit: MAX_MAP_BYTES,
            });
        }
        let root = json::parse(bytes).map_err(|error| MapError::Syntax {
            line: error.line(),
            column: error.column(),
        })?;
        compile(&root)
    }

    /// The map id.
    pub fn id(&self) -> &str {
        &self.id
    }

    /// The map revision.
    pub fn version(&self) -> u32 {
        self.version
    }

    /// The modem build prefix the map fits.
    pub fn build_prefix(&self) -> &str {
        &self.build_prefix
    }

    /// The SHA-256 digests of the main message databases the map fits.
    pub fn qdb_sha256(&self) -> &[[u8; 32]] {
        &self.qdb_sha256
    }

    /// True when the map lists this main database digest.
    pub fn lists_qdb(&self, sha256: &[u8; 32]) -> bool {
        self.qdb_sha256.contains(sha256)
    }

    /// The number of rules, skipped rules included.
    pub fn rule_count(&self) -> usize {
        self.rules.len()
    }

    /// The rule ids in map order.
    pub fn rule_ids(&self) -> impl Iterator<Item = &str> {
        self.rules.iter().map(|rule| rule.id.as_str())
    }

    /// The rules that the interpreter skips, in map order.
    pub fn skipped(&self) -> &[SkippedRule] {
        &self.skipped
    }
}

fn invalid(what: &'static str, detail: &'static str) -> MapError {
    MapError::Invalid { what, detail }
}

fn compile(root: &Node) -> Result<F3Map, MapError> {
    let entries = root
        .as_object()
        .ok_or(invalid("document", "is not an object"))?;
    if entries
        .iter()
        .any(|(key, _)| !MAP_KEYS.contains(&key.as_str()))
    {
        return Err(invalid("document", "has an unknown member"));
    }
    if let Some(uri) = get(entries, "$schema") {
        let ok = uri
            .as_str()
            .is_some_and(|text| text.chars().count() <= MAX_SCHEMA_URI_CHARS);
        if !ok {
            return Err(invalid("$schema", "is not a short string"));
        }
    }
    match get(entries, "schemaVersion").and_then(Node::as_int) {
        Some(SCHEMA_VERSION) => {}
        Some(_) => {
            return Err(invalid(
                "schemaVersion",
                "is not a version this bridge reads",
            ));
        }
        None => return Err(invalid("schemaVersion", "is missing or not a whole number")),
    }
    let id = get(entries, "map")
        .and_then(Node::as_str)
        .filter(|text| is_map_id(text))
        .ok_or(invalid("map", "is missing or not a valid id"))?
        .to_owned();
    let version = get(entries, "version")
        .and_then(Node::as_int)
        .filter(|value| (1..=MAX_VERSION).contains(value))
        .and_then(|value| u32::try_from(value).ok())
        .ok_or(invalid("version", "is missing or out of range"))?;
    let (build_prefix, qdb_sha256) = qdb_match(get(entries, "qdb_match"))?;
    let rule_nodes = match get(entries, "rules") {
        Some(Node::List(items)) => items,
        Some(_) => return Err(invalid("rules", "is not a list")),
        None => return Err(invalid("rules", "is missing")),
    };
    if rule_nodes.len() > MAX_RULES {
        return Err(invalid("rules", "has more than 1024 rules"));
    }

    let mut parsed: Vec<ParsedRule> = Vec::with_capacity(rule_nodes.len());
    for (index, node) in rule_nodes.iter().enumerate() {
        let rule = parse_rule(index, node)?;
        if parsed.iter().any(|other| other.id == rule.id) {
            return Err(MapError::InvalidRule {
                index,
                what: "id",
                detail: "is the id of an earlier rule",
            });
        }
        parsed.push(rule);
    }
    let rules = resolve(&parsed);
    let skipped = rules
        .iter()
        .enumerate()
        .filter_map(|(index, rule)| match rule.action {
            Action::Skip(reason) => Some(SkippedRule {
                index,
                id: rule.id.clone(),
                reason,
            }),
            _ => None,
        })
        .collect();
    Ok(F3Map {
        id,
        version,
        build_prefix,
        qdb_sha256,
        rules,
        skipped,
    })
}

fn qdb_match(node: Option<&Node>) -> Result<(String, Vec<[u8; 32]>), MapError> {
    let entries = node
        .and_then(Node::as_object)
        .ok_or(invalid("qdb_match", "is missing or not an object"))?;
    if entries
        .iter()
        .any(|(key, _)| key != "build_prefix" && key != "qdb_sha256")
    {
        return Err(invalid("qdb_match", "has an unknown member"));
    }
    let build_prefix = get(entries, "build_prefix")
        .and_then(Node::as_str)
        .filter(|text| !text.is_empty() && text.chars().count() <= MAX_BUILD_PREFIX_CHARS)
        .ok_or(invalid(
            "qdb_match.build_prefix",
            "is missing or not 1 to 128 characters",
        ))?
        .to_owned();
    let items = match get(entries, "qdb_sha256") {
        Some(Node::List(items)) if !items.is_empty() && items.len() <= MAX_QDB_DIGESTS => items,
        _ => {
            return Err(invalid(
                "qdb_match.qdb_sha256",
                "is missing or not a list of 1 to 64 digests",
            ));
        }
    };
    let mut digests: Vec<[u8; 32]> = Vec::with_capacity(items.len());
    for item in items {
        let digest = item.as_str().and_then(parse_sha256).ok_or(invalid(
            "qdb_match.qdb_sha256",
            "has an item that is not 64 lower case hexadecimal characters",
        ))?;
        if digests.contains(&digest) {
            return Err(invalid("qdb_match.qdb_sha256", "has a duplicate digest"));
        }
        digests.push(digest);
    }
    Ok((build_prefix, digests))
}

/// A rule after the first pass: everything checked except the enrich target.
struct ParsedRule {
    id: String,
    file: String,
    pattern: String,
    terms: Vec<Term>,
    sim: Option<u8>,
    proven: bool,
    kind: ParsedAction,
}

enum ParsedAction {
    /// An emit rule, compiled, or skipped.
    Emit(Result<(BodyKind, Vec<FieldSpec>), SkipReason>),
    /// An enrich rule. Fields are compiled against the target body in the second pass.
    Enrich {
        of: String,
        within_ms: u32,
        fields: Vec<(String, Node)>,
        args: Vec<(String, u8)>,
        tables: Vec<(String, Vec<(i64, Node)>)>,
    },
}

fn parse_rule(index: usize, node: &Node) -> Result<ParsedRule, MapError> {
    let bad = |what: &'static str, detail: &'static str| MapError::InvalidRule {
        index,
        what,
        detail,
    };
    let entries = node.as_object().ok_or(bad("rule", "is not an object"))?;
    if entries
        .iter()
        .any(|(key, _)| !RULE_KEYS.contains(&key.as_str()))
    {
        return Err(bad("rule", "has an unknown member"));
    }
    let id = get(entries, "id")
        .and_then(Node::as_str)
        .filter(|text| is_rule_id(text))
        .ok_or(bad("id", "is missing or not a valid rule id"))?
        .to_owned();
    let file = get(entries, "file")
        .and_then(Node::as_str)
        .filter(|text| is_file_pattern(text))
        .ok_or(bad("file", "is missing or not a valid file pattern"))?
        .to_owned();
    let pattern = get(entries, "pattern")
        .and_then(Node::as_str)
        .filter(|text| !text.is_empty() && text.chars().count() <= MAX_PATTERN_CHARS)
        .ok_or(bad("pattern", "is missing or not 1 to 512 characters"))?
        .to_owned();
    let proven = match get(entries, "verified").and_then(Node::as_str) {
        Some("proven") => true,
        Some("pending") => false,
        _ => return Err(bad("verified", "is not proven or pending")),
    };
    // Free text for people: the capture evidence for the rule. Only its shape is checked.
    if let Some(provenance) = get(entries, "provenance") {
        provenance
            .as_str()
            .filter(|text| !text.is_empty() && text.chars().count() <= MAX_PROVENANCE_CHARS)
            .ok_or(bad("provenance", "is not 1 to 1024 characters of text"))?;
    }
    let args = parse_args(get(entries, "args")).map_err(|detail| bad("args", detail))?;
    let tables =
        parse_tables(get(entries, "values"), &args).map_err(|detail| bad("values", detail))?;
    let terms = match get(entries, "when") {
        None => Vec::new(),
        Some(when) => {
            let text = when
                .as_str()
                .filter(|text| !text.is_empty() && text.chars().count() <= MAX_WHEN_CHARS)
                .ok_or(bad("when", "is not 1 to 256 characters"))?;
            parse_condition(text, &args).map_err(|detail| bad("when", detail))?
        }
    };
    let sim = match get(entries, "sim") {
        None => None,
        Some(Node::Str(text)) if text == "any" => None,
        Some(Node::Int(value)) if (0..=MAX_SIM).contains(value) => u8::try_from(*value).ok(),
        Some(_) => return Err(bad("sim", "is not any or a number from 0 to 7")),
    };
    let kind = match (get(entries, "emit"), get(entries, "enrich")) {
        (Some(emit), None) => {
            let (type_name, fields) = parse_emit(emit).map_err(|detail| bad("emit", detail))?;
            check_arg_refs(fields, &args).map_err(|detail| bad("emit", detail))?;
            ParsedAction::Emit(compile_emit(type_name, fields, &args, &tables))
        }
        (None, Some(enrich)) => {
            let (of, within_ms, fields) =
                parse_enrich(enrich).map_err(|detail| bad("enrich", detail))?;
            check_arg_refs(&fields, &args).map_err(|detail| bad("enrich", detail))?;
            ParsedAction::Enrich {
                of,
                within_ms,
                fields,
                args,
                tables,
            }
        }
        _ => return Err(bad("rule", "needs exactly one of emit and enrich")),
    };
    Ok(ParsedRule {
        id,
        file,
        pattern,
        terms,
        sim,
        proven,
        kind,
    })
}

fn parse_args(node: Option<&Node>) -> Result<Vec<(String, u8)>, &'static str> {
    let Some(node) = node else {
        return Ok(Vec::new());
    };
    let entries = node.as_object().ok_or("is not an object")?;
    if entries.len() > MAX_ARGS {
        return Err("has more than 16 arguments");
    }
    let mut args = Vec::with_capacity(entries.len());
    for (name, value) in entries {
        if !is_arg_name(name) {
            return Err("has a name that is not a valid argument name");
        }
        let position = value
            .as_int()
            .filter(|position| (0..=MAX_ARG_POSITION).contains(position))
            .and_then(|position| u8::try_from(position).ok())
            .ok_or("has a position that is not a number from 0 to 31")?;
        args.push((name.clone(), position));
    }
    Ok(args)
}

type RawTable = Vec<(i64, Node)>;

fn parse_tables(
    node: Option<&Node>,
    args: &[(String, u8)],
) -> Result<Vec<(String, RawTable)>, &'static str> {
    let Some(node) = node else {
        return Ok(Vec::new());
    };
    let entries = node.as_object().ok_or("is not an object")?;
    if entries.len() > MAX_TABLES {
        return Err("has more than 16 tables");
    }
    let mut tables = Vec::with_capacity(entries.len());
    for (name, table) in entries {
        if !is_arg_name(name) {
            return Err("has a name that is not a valid argument name");
        }
        if !args.iter().any(|(arg, _)| arg == name) {
            return Err("has a table for a name that args does not declare");
        }
        let rows = table
            .as_object()
            .ok_or("has a table that is not an object")?;
        if rows.len() > MAX_TABLE_ENTRIES {
            return Err("has a table with more than 64 entries");
        }
        let mut parsed: RawTable = Vec::with_capacity(rows.len());
        for (key, result) in rows {
            let raw = parse_table_key(key).ok_or("has a key that is not a decimal number")?;
            if parsed.iter().any(|(other, _)| *other == raw) {
                return Err("has two keys with the same number");
            }
            let ok = match result {
                Node::Str(text) => text.chars().count() <= MAX_TABLE_TEXT_CHARS,
                Node::Int(_) | Node::Bool(_) => true,
                _ => false,
            };
            if !ok {
                return Err("has a result that is not short text, a whole number or a boolean");
            }
            parsed.push((raw, result.clone()));
        }
        tables.push((name.clone(), parsed));
    }
    Ok(tables)
}

/// A table key: `-?[0-9]{1,10}`.
fn parse_table_key(key: &str) -> Option<i64> {
    let digits = key.strip_prefix('-').unwrap_or(key);
    if digits.is_empty() || digits.len() > 10 || !digits.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    key.parse::<i64>().ok()
}

/// A `when` condition: comparisons `<arg> == <int>` or `<arg> != <int>`, joined by `&&`, with
/// white space between the three parts of each comparison.
fn parse_condition(text: &str, args: &[(String, u8)]) -> Result<Vec<Term>, &'static str> {
    let mut terms = Vec::new();
    for part in text.split("&&") {
        let mut tokens = part.split_whitespace();
        let (Some(name), Some(op), Some(number), None) =
            (tokens.next(), tokens.next(), tokens.next(), tokens.next())
        else {
            return Err("has a comparison that is not <argument> <operator> <number>");
        };
        let position = args
            .iter()
            .find(|(arg, _)| arg == name)
            .map(|(_, position)| *position)
            .ok_or("names an argument that args does not declare")?;
        let equal = match op {
            "==" => true,
            "!=" => false,
            _ => return Err("has an operator that is not == or !="),
        };
        let value = number
            .parse::<i64>()
            .map_err(|_| "has a value that is not a whole number")?;
        terms.push(Term {
            position,
            equal,
            value,
        });
    }
    Ok(terms)
}

/// A parsed `emit`: the body type name and its field entries.
type ParsedEmit<'a> = (&'a str, &'a [(String, Node)]);

/// A parsed `enrich`: the target rule ID, the window in ms and the field entries.
type ParsedEnrich = (String, u32, Vec<(String, Node)>);

fn parse_emit(node: &Node) -> Result<ParsedEmit<'_>, &'static str> {
    let entries = node.as_object().ok_or("is not an object")?;
    if entries
        .iter()
        .any(|(key, _)| key != "type" && key != "fields")
    {
        return Err("has an unknown member");
    }
    let type_name = get(entries, "type")
        .and_then(Node::as_str)
        .filter(|text| is_type_name(text))
        .ok_or("has no valid type name")?;
    let fields = parse_fields(get(entries, "fields"))?;
    Ok((type_name, fields))
}

fn parse_enrich(node: &Node) -> Result<ParsedEnrich, &'static str> {
    let entries = node.as_object().ok_or("is not an object")?;
    if entries
        .iter()
        .any(|(key, _)| key != "of" && key != "within_ms" && key != "fields")
    {
        return Err("has an unknown member");
    }
    let of = get(entries, "of")
        .and_then(Node::as_str)
        .filter(|text| is_rule_id(text))
        .ok_or("has no valid rule id in of")?
        .to_owned();
    let within_ms = get(entries, "within_ms")
        .and_then(Node::as_int)
        .filter(|value| (1..=MAX_WITHIN_MS).contains(value))
        .and_then(|value| u32::try_from(value).ok())
        .ok_or("has a within_ms that is not a number from 1 to 60000")?;
    let fields = parse_fields(get(entries, "fields"))?;
    if fields.is_empty() {
        return Err("has no fields");
    }
    Ok((of, within_ms, fields.to_vec()))
}

/// Checks the shape of a `fields` object: at most 32 valid names, each value a scalar or a
/// small object of scalars and short lists.
fn parse_fields(node: Option<&Node>) -> Result<&[(String, Node)], &'static str> {
    let entries = node
        .and_then(Node::as_object)
        .ok_or("has no fields object")?;
    if entries.len() > MAX_FIELDS {
        return Err("has more than 32 fields");
    }
    for (name, value) in entries {
        if !is_field_name(name) {
            return Err("has a field name that is not valid");
        }
        if !is_field_value_shape(value) {
            return Err("has a field value that is not a scalar or a small object");
        }
    }
    Ok(entries)
}

fn is_valid_scalar(node: &Node) -> bool {
    match node {
        Node::Str(text) => text.chars().count() <= MAX_SCALAR_CHARS,
        Node::List(_) | Node::Object(_) => false,
        _ => true,
    }
}

fn is_field_value_shape(node: &Node) -> bool {
    match node {
        Node::Object(entries) => {
            entries.len() <= MAX_EXPR_ENTRIES
                && entries.iter().all(|(key, value)| {
                    key.chars().count() <= MAX_EXPR_KEY_CHARS
                        && match value {
                            Node::List(items) => {
                                items.len() <= MAX_EXPR_LIST && items.iter().all(is_valid_scalar)
                            }
                            other => is_valid_scalar(other),
                        }
                })
        }
        other => is_valid_scalar(other),
    }
}

/// Compiles the fields of an emit rule.
fn compile_emit(
    type_name: &str,
    fields: &[(String, Node)],
    args: &[(String, u8)],
    tables: &[(String, RawTable)],
) -> Result<(BodyKind, Vec<FieldSpec>), SkipReason> {
    let body = BodyKind::from_type_name(type_name).ok_or(SkipReason::UnknownEventType)?;
    let specs = compile_fields(body, fields, args, tables)?;
    if body == BodyKind::GenericEvent {
        let has_type = specs.iter().any(|spec| {
            spec.name == "type"
                && matches!(&spec.source, ValueSource::Const(FieldValue::Str(text)) if !text.is_empty())
        });
        if !has_type {
            return Err(SkipReason::GenericWithoutType);
        }
    }
    Ok((body, specs))
}

/// Compiles fields against a body type. The schema pass already checked the field names and
/// that every `{"arg": name}` value names a declared argument ([`check_arg_refs`]).
fn compile_fields(
    body: BodyKind,
    fields: &[(String, Node)],
    args: &[(String, u8)],
    tables: &[(String, RawTable)],
) -> Result<Vec<FieldSpec>, SkipReason> {
    let mut specs = Vec::with_capacity(fields.len());
    for (name, value) in fields {
        let kind = field_kind(body, name).ok_or(SkipReason::UnknownField)?;
        let source = compile_value(kind, value, args, tables)?;
        if let Some(source) = source {
            specs.push(FieldSpec {
                name: name.clone(),
                source,
            });
        }
    }
    Ok(specs)
}

/// The argument name of a `{"arg": name}` value, or `None` for any other value.
fn arg_ref(value: &Node) -> Option<&Node> {
    match value.as_object() {
        Some([(key, name)]) if key == "arg" => Some(name),
        _ => None,
    }
}

/// Checks that every `{"arg": name}` value names a declared argument. An undeclared name is a
/// schema error (the map is refused), not a skip.
fn check_arg_refs(fields: &[(String, Node)], args: &[(String, u8)]) -> Result<(), &'static str> {
    for (_, value) in fields {
        if let Some(name) = arg_ref(value) {
            let declared = name
                .as_str()
                .is_some_and(|name| args.iter().any(|(arg, _)| arg == name));
            if !declared {
                return Err("has an arg value that names an argument args does not declare");
            }
        }
    }
    Ok(())
}

/// Compiles one field value. `Ok(None)` means `null`: the field stays unknown.
fn compile_value(
    kind: Kind,
    value: &Node,
    args: &[(String, u8)],
    tables: &[(String, RawTable)],
) -> Result<Option<ValueSource>, SkipReason> {
    if let Some(name) = arg_ref(value) {
        let name = name.as_str().ok_or(SkipReason::UnsupportedExpression)?;
        let position = args
            .iter()
            .find(|(arg, _)| arg == name)
            .map(|(_, position)| *position)
            .ok_or(SkipReason::UnsupportedExpression)?;
        let table = match tables.iter().find(|(table, _)| table == name) {
            None => {
                // A raw argument fits only numeric fields and generic text entries.
                if !matches!(kind, Kind::U32 | Kind::I64 | Kind::GenericEntry) {
                    return Err(SkipReason::ValueType);
                }
                None
            }
            Some((_, rows)) => {
                let mut typed = Vec::with_capacity(rows.len());
                for (raw, result) in rows {
                    match typed_value(kind, result)? {
                        Some(result) => typed.push((*raw, result)),
                        None => return Err(SkipReason::ValueType),
                    }
                }
                Some(typed)
            }
        };
        return Ok(Some(ValueSource::Arg {
            position,
            kind,
            table,
        }));
    }
    if kind == Kind::GenericFields {
        let entries = value.as_object().ok_or(SkipReason::ValueType)?;
        let mut pairs = Vec::with_capacity(entries.len());
        for (key, item) in entries {
            if key.is_empty() {
                return Err(SkipReason::ValueType);
            }
            if let Some(text) = generic_text(item)? {
                pairs.push((key.clone(), text));
            }
        }
        return Ok(Some(ValueSource::Const(FieldValue::Entries(pairs))));
    }
    if !value.is_scalar() {
        return Err(SkipReason::UnsupportedExpression);
    }
    Ok(typed_value(kind, value)?.map(ValueSource::Const))
}

/// A scalar as text for a `GenericEvent` entry. `Ok(None)` for `null`.
fn generic_text(value: &Node) -> Result<Option<String>, SkipReason> {
    match value {
        Node::Null => Ok(None),
        Node::Str(text) => Ok(Some(text.clone())),
        Node::Int(number) => Ok(Some(number.to_string())),
        Node::Bool(flag) => Ok(Some(flag.to_string())),
        Node::List(_) | Node::Object(_) => Err(SkipReason::UnsupportedExpression),
        Node::BigInt | Node::Float => Err(SkipReason::ValueType),
    }
}

/// A scalar typed for a field. `Ok(None)` for `null`.
fn typed_value(kind: Kind, value: &Node) -> Result<Option<FieldValue>, SkipReason> {
    if *value == Node::Null {
        return Ok(None);
    }
    let typed = match (kind, value) {
        (Kind::Enum(enum_kind), Node::Str(name)) => FieldValue::Enum(
            enum_kind
                .value_of(name)
                .ok_or(SkipReason::UnknownEnumValue)?,
        ),
        (Kind::Bool, Node::Bool(flag)) => FieldValue::Bool(*flag),
        (Kind::U32, Node::Int(number)) if u32::try_from(*number).is_ok() => {
            FieldValue::Int(*number)
        }
        (Kind::I64, Node::Int(number)) => FieldValue::Int(*number),
        (Kind::Str | Kind::GenericType, Node::Str(text)) => FieldValue::Str(text.clone()),
        (Kind::GenericEntry, scalar) => match generic_text(scalar)? {
            Some(text) => FieldValue::Str(text),
            None => return Ok(None),
        },
        _ => return Err(SkipReason::ValueType),
    };
    Ok(Some(typed))
}

/// Second pass: resolves enrich targets, compiles enrich fields against the target body and
/// sets the hold time of each emit rule.
fn resolve(parsed: &[ParsedRule]) -> Vec<Rule> {
    let mut rules: Vec<Rule> = parsed
        .iter()
        .map(|rule| {
            let action = match &rule.kind {
                ParsedAction::Emit(Ok((body, fields))) => Action::Emit {
                    body: *body,
                    fields: fields.clone(),
                    hold_ms: 0,
                },
                ParsedAction::Emit(Err(reason)) => Action::Skip(*reason),
                ParsedAction::Enrich {
                    of,
                    within_ms,
                    fields,
                    args,
                    tables,
                } => enrich_action(parsed, of, *within_ms, fields, args, tables),
            };
            Rule {
                id: rule.id.clone(),
                file: rule.file.clone(),
                pattern: rule.pattern.clone(),
                terms: rule.terms.clone(),
                sim: rule.sim,
                proven: rule.proven,
                action,
            }
        })
        .collect();
    let holds: Vec<(usize, u32)> = rules
        .iter()
        .filter_map(|rule| match rule.action {
            Action::Enrich {
                target, within_ms, ..
            } => Some((target, within_ms)),
            _ => None,
        })
        .collect();
    for (target, within_ms) in holds {
        if let Some(Rule {
            action: Action::Emit { hold_ms, .. },
            ..
        }) = rules.get_mut(target)
        {
            *hold_ms = (*hold_ms).max(within_ms);
        }
    }
    rules
}

fn enrich_action(
    parsed: &[ParsedRule],
    of: &str,
    within_ms: u32,
    fields: &[(String, Node)],
    args: &[(String, u8)],
    tables: &[(String, RawTable)],
) -> Action {
    let Some(target) = parsed.iter().position(|rule| rule.id == of) else {
        return Action::Skip(SkipReason::EnrichTargetMissing);
    };
    let Some(ParsedRule {
        kind: ParsedAction::Emit(Ok((body, _))),
        ..
    }) = parsed.get(target)
    else {
        return Action::Skip(SkipReason::EnrichTargetMissing);
    };
    match compile_fields(*body, fields, args, tables) {
        Ok(fields) => Action::Enrich {
            target,
            within_ms,
            fields,
        },
        Err(reason) => Action::Skip(reason),
    }
}

fn is_map_id(text: &str) -> bool {
    let mut bytes = text.bytes();
    let first_ok = bytes
        .next()
        .is_some_and(|b| b.is_ascii_lowercase() || b.is_ascii_digit());
    first_ok
        && text.len() <= MAX_ID_LEN
        && bytes.all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b"._-".contains(&b))
}

fn is_rule_id(text: &str) -> bool {
    let mut bytes = text.bytes();
    let first_ok = bytes.next().is_some_and(|b| b.is_ascii_lowercase());
    first_ok
        && text.len() <= MAX_ID_LEN
        && bytes.all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
}

fn is_arg_name(text: &str) -> bool {
    is_rule_id(text) && text.len() <= 32
}

fn is_field_name(text: &str) -> bool {
    is_rule_id(text)
}

fn is_file_pattern(text: &str) -> bool {
    !text.is_empty()
        && text.len() <= MAX_FILE_LEN
        && text
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_*.-".contains(&b))
}

fn is_type_name(text: &str) -> bool {
    let mut bytes = text.bytes();
    let first_ok = bytes.next().is_some_and(|b| b.is_ascii_uppercase());
    first_ok && text.len() <= MAX_ID_LEN && bytes.all(|b| b.is_ascii_alphanumeric())
}

fn parse_sha256(text: &str) -> Option<[u8; 32]> {
    let bytes = text.as_bytes();
    if bytes.len() != 64 {
        return None;
    }
    let (pairs, rest) = bytes.as_chunks::<2>();
    if !rest.is_empty() {
        return None;
    }
    let mut digest = [0u8; 32];
    for (slot, [high, low]) in digest.iter_mut().zip(pairs) {
        *slot = lower_hex(*high)?
            .checked_mul(16)?
            .checked_add(lower_hex(*low)?)?;
    }
    Some(digest)
}

fn lower_hex(byte: u8) -> Option<u8> {
    match byte {
        b'0'..=b'9' => byte.checked_sub(b'0'),
        b'a'..=b'f' => byte.checked_sub(b'a')?.checked_add(10),
        _ => None,
    }
}

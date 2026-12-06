//! SELinux context report of the bridge.
//!
//! The bridge runs in the domain of the root provider that started it. On the stock domains of
//! Magisk, KernelSU and APatch the domain may use every class and is permissive, and those
//! providers already let apps connect to a Unix stream socket of that domain. So the bridge needs
//! no extra SELinux rule for its modem sockets, the uevent netlink socket, its files under
//! `/data/adb` or the abstract app socket.
//!
//! A user can move root to a custom domain (a KernelSU App Profile, an APatch per-app context).
//! Then rules can be missing. The bridge does not guess rules for a domain it does not know: it
//! reports [`DomainClass::Custom`] so the health report and the log say so.
//!
//! The provider facts come from the data file `root_providers.txt`, not from code.

mod providers;

use std::fmt;
use std::fs::File;
use std::io::Read;
use std::path::Path;

pub use providers::{ProviderRow, ProviderTable};

/// The file that holds the SELinux context of the calling process.
pub const OWN_CONTEXT_PATH: &str = "/proc/self/attr/current";
/// The file that holds the SELinux mode: `1` enforcing, `0` permissive.
pub const ENFORCE_PATH: &str = "/sys/fs/selinux/enforce";
/// Longest SELinux context text that is read or accepted, in bytes.
pub const MAX_CONTEXT_LEN: usize = 255;
/// Longest domain name accepted, in bytes.
pub const MAX_DOMAIN_LEN: usize = 64;

/// One SELinux context, `user:role:domain:level`. The level can hold more `:` characters, for
/// example `s0:c512,c768`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SelinuxContext {
    /// The SELinux user, for example `u`.
    pub user: String,
    /// The role, for example `r`.
    pub role: String,
    /// The type of the process, for example `magisk`.
    pub domain: String,
    /// The MLS level, for example `s0`.
    pub level: String,
}

/// Why a context text was refused.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ContextError {
    /// The text is empty after the trailing NUL and line end are removed.
    Empty,
    /// The text is longer than [`MAX_CONTEXT_LEN`].
    TooLong,
    /// The text is not UTF-8 or has a character that a context never has.
    BadCharacter,
    /// The text does not have the four fields.
    BadShape,
}

impl fmt::Display for ContextError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        let text = match self {
            Self::Empty => "the context is empty",
            Self::TooLong => "the context is too long",
            Self::BadCharacter => "the context has a bad character",
            Self::BadShape => "the context does not have four fields",
        };
        f.write_str(text)
    }
}

impl SelinuxContext {
    /// Parses the raw content of `/proc/<pid>/attr/current`: the context, then maybe a NUL or a
    /// line end.
    pub fn parse(raw: &[u8]) -> Result<Self, ContextError> {
        let trimmed = trim_end(raw);
        if trimmed.is_empty() {
            return Err(ContextError::Empty);
        }
        if trimmed.len() > MAX_CONTEXT_LEN {
            return Err(ContextError::TooLong);
        }
        let text = std::str::from_utf8(trimmed).map_err(|_| ContextError::BadCharacter)?;
        if !text.bytes().all(is_context_byte) {
            return Err(ContextError::BadCharacter);
        }
        let mut parts = text.splitn(4, ':');
        let (Some(user), Some(role), Some(domain), Some(level)) =
            (parts.next(), parts.next(), parts.next(), parts.next())
        else {
            return Err(ContextError::BadShape);
        };
        if user.is_empty()
            || role.is_empty()
            || level.is_empty()
            || !is_name(domain, MAX_DOMAIN_LEN)
        {
            return Err(ContextError::BadShape);
        }
        Ok(Self {
            user: user.to_owned(),
            role: role.to_owned(),
            domain: domain.to_owned(),
            level: level.to_owned(),
        })
    }
}

impl fmt::Display for SelinuxContext {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(
            f,
            "{}:{}:{}:{}",
            self.user, self.role, self.domain, self.level
        )
    }
}

/// What the domain of the bridge is.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum DomainClass {
    /// The stock domain of one or more known root providers. No extra rule is needed.
    Stock {
        /// The providers that use this domain, in table order.
        providers: Vec<&'static str>,
    },
    /// A domain that no known provider uses as its stock domain. Rules can be missing.
    Custom,
    /// The context could not be read.
    Unknown,
}

/// The SELinux facts of the bridge process, for the log and the health report.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ContextReport {
    /// The own context, when it could be read.
    pub context: Option<SelinuxContext>,
    /// The class of the domain.
    pub class: DomainClass,
    /// True for enforcing, false for permissive, `None` when unknown.
    pub enforcing: Option<bool>,
    /// What could not be read, for the log.
    pub problems: Vec<String>,
}

impl ContextReport {
    /// Builds the report from the raw file contents. An `Err` means the file could not be read;
    /// its text says why.
    pub fn from_raw(
        context: Result<Vec<u8>, String>,
        enforce: Result<Vec<u8>, String>,
        table: &ProviderTable,
    ) -> Self {
        let mut problems = Vec::new();
        let parsed = match context {
            Ok(raw) => match SelinuxContext::parse(&raw) {
                Ok(ctx) => Some(ctx),
                Err(err) => {
                    problems.push(format!("own context: {err}"));
                    None
                }
            },
            Err(err) => {
                problems.push(format!("own context: {err}"));
                None
            }
        };
        let enforcing = match enforce {
            Ok(raw) => {
                let mode = parse_enforce(&raw);
                if mode.is_none() {
                    problems.push("SELinux mode: unknown value".to_owned());
                }
                mode
            }
            Err(err) => {
                problems.push(format!("SELinux mode: {err}"));
                None
            }
        };
        let class = classify(parsed.as_ref(), table);
        Self {
            context: parsed,
            class,
            enforcing,
            problems,
        }
    }

    /// One log line, for example
    /// `context u:r:magisk:s0 (stock domain of magisk, apatch), SELinux enforcing`.
    pub fn describe(&self) -> String {
        let context = self
            .context
            .as_ref()
            .map_or_else(|| "unknown".to_owned(), ToString::to_string);
        let class = match &self.class {
            DomainClass::Stock { providers } => {
                format!("stock domain of {}", providers.join(", "))
            }
            DomainClass::Custom => "custom domain, rules can be missing".to_owned(),
            DomainClass::Unknown => "domain unknown".to_owned(),
        };
        let mode = match self.enforcing {
            Some(true) => "enforcing",
            Some(false) => "permissive",
            None => "unknown",
        };
        format!("context {context} ({class}), SELinux {mode}")
    }
}

/// Reads the report of the calling process from [`OWN_CONTEXT_PATH`] and [`ENFORCE_PATH`].
pub fn read_report(table: &ProviderTable) -> ContextReport {
    ContextReport::from_raw(
        read_small(Path::new(OWN_CONTEXT_PATH)),
        read_small(Path::new(ENFORCE_PATH)),
        table,
    )
}

/// The class of `context` against the provider table.
pub fn classify(context: Option<&SelinuxContext>, table: &ProviderTable) -> DomainClass {
    let Some(context) = context else {
        return DomainClass::Unknown;
    };
    let providers = table.providers_of(&context.domain);
    if providers.is_empty() {
        DomainClass::Custom
    } else {
        DomainClass::Stock { providers }
    }
}

/// The SELinux mode from the content of [`ENFORCE_PATH`]: `1` enforcing, `0` permissive.
pub fn parse_enforce(raw: &[u8]) -> Option<bool> {
    match trim_end(raw) {
        b"1" => Some(true),
        b"0" => Some(false),
        _ => None,
    }
}

/// Reads at most [`MAX_CONTEXT_LEN`] + 1 bytes, so a long file is seen as too long and never
/// read whole.
fn read_small(path: &Path) -> Result<Vec<u8>, String> {
    let file = File::open(path).map_err(|err| format!("cannot open {}: {err}", path.display()))?;
    let mut out = Vec::new();
    let limit = u64::try_from(MAX_CONTEXT_LEN)
        .unwrap_or(u64::MAX)
        .saturating_add(1);
    file.take(limit)
        .read_to_end(&mut out)
        .map_err(|err| format!("cannot read {}: {err}", path.display()))?;
    Ok(out)
}

/// `raw` without trailing NUL, line end and space bytes.
fn trim_end(raw: &[u8]) -> &[u8] {
    let mut end = raw.len();
    while let Some(byte) = end.checked_sub(1).and_then(|i| raw.get(i)) {
        if matches!(byte, 0 | b'\n' | b'\r' | b' ') {
            end = end.saturating_sub(1);
        } else {
            break;
        }
    }
    raw.get(..end).unwrap_or_default()
}

/// A byte that can appear in a context: letters, digits, `_`, `.`, `,`, `:` and `-`.
fn is_context_byte(byte: u8) -> bool {
    byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'.' | b',' | b':' | b'-')
}

/// 1 to `max` bytes of a-z, 0-9 and `_`.
pub(crate) fn is_name(text: &str, max: usize) -> bool {
    !text.is_empty()
        && text.len() <= max
        && text
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_')
}

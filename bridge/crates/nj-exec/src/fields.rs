//! Typed argument fields for the fixed commands.
//!
//! Every field checks its value when it is built and keeps the value private,
//! so code outside this crate cannot make a field that skips the checks.
//! Command lines are built only from these fields, never from caller strings.

use crate::error::FieldError;

/// Highest SIM slot index the runner accepts. `cmd phone -s` takes a slot index.
pub const MAX_SIM_SLOT: u8 = 3;

/// A SIM slot index, 0 to [`MAX_SIM_SLOT`].
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct SimSlot(u8);

impl SimSlot {
    /// Checks the slot index.
    pub fn new(index: u32) -> Result<Self, FieldError> {
        match u8::try_from(index) {
            Ok(slot) if slot <= MAX_SIM_SLOT => Ok(Self(slot)),
            _ => Err(FieldError::SimSlotOutOfRange(index)),
        }
    }

    /// The slot index.
    pub const fn index(self) -> u8 {
        self.0
    }
}

/// Count of network type bits Android defines for the allowed network types
/// bitmask (bit n is network type n + 1, up to NR).
pub const NETWORK_TYPE_BIT_COUNT: u32 = 20;
/// Highest valid allowed network types bitmask: every known network type.
pub const NETWORK_TYPE_BITMASK_MAX: u32 = 0x000F_FFFF;
const MAX_BINARY_DIGITS: usize = 64;

/// An allowed network types bitmask. It is never zero and sets no bit above
/// the known network types.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct NetworkTypeBitmask(u32);

impl NetworkTypeBitmask {
    /// Checks the bitmask. Zero is refused because it allows no network type.
    pub fn new(bits: u64) -> Result<Self, FieldError> {
        if bits == 0 {
            return Err(FieldError::EmptyNetworkTypeBitmask);
        }
        match u32::try_from(bits) {
            Ok(value) if value <= NETWORK_TYPE_BITMASK_MAX => Ok(Self(value)),
            _ => Err(FieldError::NetworkTypeBitmaskOutOfRange(bits)),
        }
    }

    /// Parses the binary digit form that `cmd phone` takes, for example
    /// `1000000000000011` (GSM, GPRS and EDGE).
    pub fn from_binary_str(text: &str) -> Result<Self, FieldError> {
        if text.is_empty()
            || text.len() > MAX_BINARY_DIGITS
            || !text.bytes().all(|byte| byte == b'0' || byte == b'1')
        {
            return Err(FieldError::InvalidBinaryBitmask);
        }
        let bits = u64::from_str_radix(text, 2).map_err(|_| FieldError::InvalidBinaryBitmask)?;
        Self::new(bits)
    }

    /// The bitmask value.
    pub const fn bits(self) -> u32 {
        self.0
    }

    /// The binary digit form, with no leading zeros.
    pub fn to_binary_string(self) -> String {
        format!("{:b}", self.0)
    }
}

/// Smallest `diag_mdlog` file size, in MB.
pub const MDLOG_FILE_SIZE_MIN_MB: u16 = 1;
/// Largest `diag_mdlog` file size, in MB.
pub const MDLOG_FILE_SIZE_MAX_MB: u16 = 1024;

/// The size of one `diag_mdlog` output file, in MB.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct MdlogFileSizeMb(u16);

impl MdlogFileSizeMb {
    /// The size the reference captures used.
    pub const DEFAULT: Self = Self(50);

    /// Checks the size against [`MDLOG_FILE_SIZE_MIN_MB`] and [`MDLOG_FILE_SIZE_MAX_MB`].
    pub fn new(megabytes: u32) -> Result<Self, FieldError> {
        match u16::try_from(megabytes) {
            Ok(size) if (MDLOG_FILE_SIZE_MIN_MB..=MDLOG_FILE_SIZE_MAX_MB).contains(&size) => {
                Ok(Self(size))
            }
            _ => Err(FieldError::MdlogFileSizeOutOfRange(megabytes)),
        }
    }

    /// The size in MB.
    pub const fn megabytes(self) -> u16 {
        self.0
    }
}

/// Every NightJar firewall chain name starts with this prefix.
pub const NJ_CHAIN_PREFIX: &str = "njmast_";
/// Longest chain name iptables accepts.
pub const MAX_CHAIN_NAME_LEN: usize = 28;

/// A NightJar firewall chain: `njmast_` and then lower-case letters, digits or `_`.
/// Chains that netd or the system own can never be named.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct NjChain(String);

impl NjChain {
    /// Checks the chain name.
    pub fn new(name: &str) -> Result<Self, FieldError> {
        let Some(rest) = name.strip_prefix(NJ_CHAIN_PREFIX) else {
            return Err(FieldError::InvalidChainName);
        };
        if name.len() > MAX_CHAIN_NAME_LEN
            || rest.is_empty()
            || !rest.bytes().all(is_lower_word_byte)
        {
            return Err(FieldError::InvalidChainName);
        }
        Ok(Self(name.to_owned()))
    }

    /// The chain name.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// Uid range of one Android user.
pub const PER_USER_UID_RANGE: u32 = 100_000;
/// First app id Android gives to an installed app.
pub const FIRST_APPLICATION_UID: u32 = 10_000;
/// Last app id Android gives to an installed app.
pub const LAST_APPLICATION_UID: u32 = 19_999;
/// Highest Android user id the runner accepts in a uid.
pub const MAX_USER_ID: u32 = 999;

/// The uid of an installed app, for any user. System, radio and root uids are
/// refused, so a firewall rule can never cut off a system service.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct AppUid(u32);

impl AppUid {
    /// Checks that the uid is an app uid.
    pub fn new(uid: u32) -> Result<Self, FieldError> {
        let app_id = uid.checked_rem(PER_USER_UID_RANGE);
        let user_id = uid.checked_div(PER_USER_UID_RANGE);
        match (app_id, user_id) {
            (Some(app), Some(user))
                if (FIRST_APPLICATION_UID..=LAST_APPLICATION_UID).contains(&app)
                    && user <= MAX_USER_ID =>
            {
                Ok(Self(uid))
            }
            _ => Err(FieldError::NotAnAppUid(uid)),
        }
    }

    /// The uid.
    pub const fn get(self) -> u32 {
        self.0
    }
}

/// Bits in an IPv4 address.
pub const IPV4_PREFIX_MAX: u8 = 32;
/// Bits in an IPv6 address.
pub const IPV6_PREFIX_MAX: u8 = 128;

/// An IP address for a firewall rule.
///
/// The bridge never opens network sockets, so it does not use the `std::net`
/// address types (the bridge clippy configuration bans them). Every value of
/// this type is a valid address, so it needs no check.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum IpAddress {
    /// An IPv4 address, in network order.
    V4([u8; 4]),
    /// An IPv6 address as eight 16-bit groups, in network order.
    V6([u16; 8]),
}

impl IpAddress {
    /// The IPv6 address from its 16 bytes in network order.
    pub const fn v6_from_octets(octets: [u8; 16]) -> Self {
        let [
            a0,
            a1,
            b0,
            b1,
            c0,
            c1,
            d0,
            d1,
            e0,
            e1,
            f0,
            f1,
            g0,
            g1,
            h0,
            h1,
        ] = octets;
        Self::V6([
            u16::from_be_bytes([a0, a1]),
            u16::from_be_bytes([b0, b1]),
            u16::from_be_bytes([c0, c1]),
            u16::from_be_bytes([d0, d1]),
            u16::from_be_bytes([e0, e1]),
            u16::from_be_bytes([f0, f1]),
            u16::from_be_bytes([g0, g1]),
            u16::from_be_bytes([h0, h1]),
        ])
    }

    /// The iptables program family of the address.
    pub const fn family(self) -> crate::command::IpFamily {
        match self {
            Self::V4(_) => crate::command::IpFamily::V4,
            Self::V6(_) => crate::command::IpFamily::V6,
        }
    }

    /// The longest prefix length of the address family.
    pub const fn max_prefix(self) -> u8 {
        match self {
            Self::V4(_) => IPV4_PREFIX_MAX,
            Self::V6(_) => IPV6_PREFIX_MAX,
        }
    }

    /// The IPv6 address as 16 bytes in network order.
    const fn v6_octets(groups: [u16; 8]) -> [u8; 16] {
        let [a, b, c, d, e, f, g, h] = groups;
        let [a0, a1] = a.to_be_bytes();
        let [b0, b1] = b.to_be_bytes();
        let [c0, c1] = c.to_be_bytes();
        let [d0, d1] = d.to_be_bytes();
        let [e0, e1] = e.to_be_bytes();
        let [f0, f1] = f.to_be_bytes();
        let [g0, g1] = g.to_be_bytes();
        let [h0, h1] = h.to_be_bytes();
        [
            a0, a1, b0, b1, c0, c1, d0, d1, e0, e1, f0, f1, g0, g1, h0, h1,
        ]
    }

    /// The address as one number, IPv4 in the low 32 bits.
    pub const fn to_bits(self) -> u128 {
        match self {
            Self::V4(octets) => u32::from_be_bytes(octets) as u128,
            Self::V6(groups) => u128::from_be_bytes(Self::v6_octets(groups)),
        }
    }

    /// The address of the same family from [`IpAddress::to_bits`] bits.
    const fn with_bits(self, bits: u128) -> Self {
        match self {
            Self::V4(_) => Self::V4((bits as u32).to_be_bytes()),
            Self::V6(_) => Self::v6_from_octets(bits.to_be_bytes()),
        }
    }
}

impl std::fmt::Display for IpAddress {
    /// Dotted IPv4, or the eight IPv6 groups in hex without `::` compression.
    /// iptables accepts both forms.
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::V4([a, b, c, d]) => write!(formatter, "{a}.{b}.{c}.{d}"),
            Self::V6([a, b, c, d, e, f, g, h]) => {
                write!(formatter, "{a:x}:{b:x}:{c:x}:{d:x}:{e:x}:{f:x}:{g:x}:{h:x}")
            }
        }
    }
}

/// A destination network: an address and a prefix length. The host bits are
/// cleared, so the same network always gives the same rule text, and a rule
/// added with it can be deleted with it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct DestNet {
    addr: IpAddress,
    prefix: u8,
}

impl DestNet {
    /// Checks the prefix length against the address family and clears the
    /// host bits.
    pub fn new(addr: IpAddress, prefix: u8) -> Result<Self, FieldError> {
        let max = addr.max_prefix();
        if prefix > max {
            return Err(FieldError::PrefixTooLong { prefix, max });
        }
        let host_bits = u32::from(max.saturating_sub(prefix));
        let family_mask = match addr {
            IpAddress::V4(_) => u128::from(u32::MAX),
            IpAddress::V6(_) => u128::MAX,
        };
        // A shift by the full width (prefix 0) gives no network bits.
        let network_mask = family_mask.checked_shl(host_bits).unwrap_or(0) & family_mask;
        Ok(Self {
            addr: addr.with_bits(addr.to_bits() & network_mask),
            prefix,
        })
    }

    /// One host: the full prefix length of the address family.
    pub fn host(addr: IpAddress) -> Self {
        Self {
            addr,
            prefix: addr.max_prefix(),
        }
    }

    /// The network address, with the host bits cleared.
    pub const fn addr(self) -> IpAddress {
        self.addr
    }

    /// The prefix length.
    pub const fn prefix(self) -> u8 {
        self.prefix
    }

    /// The `-d` value: `address/prefix`.
    pub fn to_arg(self) -> String {
        format!("{}/{}", self.addr, self.prefix)
    }
}

/// The transport protocol a firewall rule matches.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RuleProto {
    /// Every protocol. A rule with no protocol cannot match a port.
    Any,
    /// TCP (`-p tcp`).
    Tcp,
    /// UDP (`-p udp`).
    Udp,
}

/// A destination port, 1 to 65535.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct DestPort(u16);

impl DestPort {
    /// Checks the port. Port 0 is refused: no packet goes to it.
    pub fn new(port: u16) -> Result<Self, FieldError> {
        if port == 0 {
            return Err(FieldError::PortZero);
        }
        Ok(Self(port))
    }

    /// The port.
    pub const fn get(self) -> u16 {
        self.0
    }
}

/// What a firewall rule does with a packet that matches it.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum RuleAction {
    /// Let the packet out (`-j ACCEPT`).
    Accept,
    /// Refuse the packet and tell the sender (`-j REJECT`).
    Reject,
    /// Drop the packet silently (`-j DROP`).
    Drop,
    /// Copy the packet header to an NFLOG group (`-j NFLOG --nflog-group`).
    Nflog {
        /// NFLOG group number.
        group: u16,
    },
    /// Leave the NightJar chain and go on with the next rule of the calling chain
    /// (`-j RETURN`). The packet then still passes the netd chains.
    Return,
}

/// One firewall rule built only from typed fields: app uid, protocol,
/// destination network, destination port and action. No field holds free
/// text, so no rule can carry an extra iptables option.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct FirewallRule {
    uid: Option<AppUid>,
    proto: RuleProto,
    dest: Option<DestNet>,
    dport: Option<DestPort>,
    action: RuleAction,
}

impl FirewallRule {
    /// Checks that a destination port comes with TCP or UDP.
    pub fn new(
        uid: Option<AppUid>,
        proto: RuleProto,
        dest: Option<DestNet>,
        dport: Option<DestPort>,
        action: RuleAction,
    ) -> Result<Self, FieldError> {
        if dport.is_some() && proto == RuleProto::Any {
            return Err(FieldError::PortWithoutProtocol);
        }
        Ok(Self {
            uid,
            proto,
            dest,
            dport,
            action,
        })
    }

    /// The app uid the rule matches, or `None` for every uid.
    pub const fn uid(self) -> Option<AppUid> {
        self.uid
    }

    /// The protocol.
    pub const fn proto(self) -> RuleProto {
        self.proto
    }

    /// The destination network, or `None` for every destination.
    pub const fn dest(self) -> Option<DestNet> {
        self.dest
    }

    /// The destination port, or `None` for every port.
    pub const fn dport(self) -> Option<DestPort> {
        self.dport
    }

    /// The action.
    pub const fn action(self) -> RuleAction {
        self.action
    }

    /// The iptables family the rule needs, or `None` when the rule has no
    /// address and fits both families.
    pub fn family(self) -> Option<crate::command::IpFamily> {
        self.dest.map(|dest| dest.addr().family())
    }
}

/// Longest package name the runner accepts.
pub const MAX_PACKAGE_NAME_LEN: usize = 255;

/// An Android package name: two or more dot-separated parts, each part starts
/// with an ASCII letter and has only ASCII letters, digits and `_`.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct PackageName(String);

impl PackageName {
    /// Checks the package name.
    pub fn new(name: &str) -> Result<Self, FieldError> {
        if name.is_empty() || name.len() > MAX_PACKAGE_NAME_LEN {
            return Err(FieldError::InvalidPackageName);
        }
        let mut parts: usize = 0;
        for part in name.split('.') {
            let mut bytes = part.bytes();
            match bytes.next() {
                Some(first) if first.is_ascii_alphabetic() => {}
                _ => return Err(FieldError::InvalidPackageName),
            }
            if !bytes.all(|byte| byte.is_ascii_alphanumeric() || byte == b'_') {
                return Err(FieldError::InvalidPackageName);
            }
            parts = parts.saturating_add(1);
        }
        if parts < 2 {
            return Err(FieldError::InvalidPackageName);
        }
        Ok(Self(name.to_owned()))
    }

    /// The package name.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// Every property the bridge may set starts with this prefix.
pub const NIGHTJAR_PROP_PREFIX: &str = "persist.nightjar.mast.";
/// Longest property key the runner accepts.
pub const MAX_PROP_KEY_LEN: usize = 92;
/// Longest property value Android stores for a writable property.
pub const MAX_PROP_VALUE_LEN: usize = 91;

/// A `persist.nightjar.mast.*` property key. The part after the prefix is one or
/// more dot-separated names of lower-case letters, digits and `_`.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct NightjarPropKey(String);

impl NightjarPropKey {
    /// Checks the property key.
    pub fn new(key: &str) -> Result<Self, FieldError> {
        let Some(rest) = key.strip_prefix(NIGHTJAR_PROP_PREFIX) else {
            return Err(FieldError::InvalidPropKey);
        };
        if key.len() > MAX_PROP_KEY_LEN || rest.is_empty() {
            return Err(FieldError::InvalidPropKey);
        }
        let parts_valid = rest
            .split('.')
            .all(|part| !part.is_empty() && part.bytes().all(is_lower_word_byte));
        if !parts_valid {
            return Err(FieldError::InvalidPropKey);
        }
        Ok(Self(key.to_owned()))
    }

    /// The property key.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// A NightJar property value: at most [`MAX_PROP_VALUE_LEN`] bytes of ASCII
/// letters, digits and `_ . , : -`, not starting with `-`. An empty value
/// clears the property.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct NightjarPropValue(String);

impl NightjarPropValue {
    /// Checks the property value.
    pub fn new(value: &str) -> Result<Self, FieldError> {
        let charset_ok = value.bytes().all(|byte| {
            byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'.' | b',' | b':' | b'-')
        });
        if value.len() > MAX_PROP_VALUE_LEN || !charset_ok || value.starts_with('-') {
            return Err(FieldError::InvalidPropValue);
        }
        Ok(Self(value.to_owned()))
    }

    /// The property value.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// The properties of the hook kill switch start with this prefix: `.disabled`, `.off` and the
/// per-hook `.off.<hookId>`. The kill switch reset clears every property under it.
pub const HOOK_KILL_SWITCH_PREFIX: &str = "persist.nightjar.mast.hook.";

/// The most kill switch keys one reset clears. A longer list is cut here.
pub const MAX_HOOK_KILL_SWITCH_KEYS: usize = 256;

/// Reads the output of `getprop` (lines of the form `[name]: [value]`) and gives the keys under
/// [`HOOK_KILL_SWITCH_PREFIX`] that hold a value. A key with an empty value is already clear and
/// is left out, and so is a key that [`NightjarPropKey`] refuses. Each key appears once, in
/// the order of the output.
pub fn hook_kill_switch_keys(getprop_output: &[u8]) -> Vec<NightjarPropKey> {
    keys_under(getprop_output, HOOK_KILL_SWITCH_PREFIX)
}

/// Like [`hook_kill_switch_keys`], for every property under [`NIGHTJAR_PROP_PREFIX`] (the exact
/// prefix `persist.nightjar.mast.`): the uninstall clean-up clears all of them. A property of
/// another NightJar app has another prefix and is never listed.
pub fn mast_prop_keys(getprop_output: &[u8]) -> Vec<NightjarPropKey> {
    keys_under(getprop_output, NIGHTJAR_PROP_PREFIX)
}

fn keys_under(getprop_output: &[u8], prefix: &str) -> Vec<NightjarPropKey> {
    let text = String::from_utf8_lossy(getprop_output);
    let mut keys: Vec<NightjarPropKey> = Vec::new();
    for line in text.lines() {
        let Some((name, value)) = line.split_once("]: [") else {
            continue;
        };
        let Some(name) = name.strip_prefix('[') else {
            continue;
        };
        let value = value.strip_suffix(']').unwrap_or(value);
        if value.is_empty() || !name.starts_with(prefix) {
            continue;
        }
        let Ok(key) = NightjarPropKey::new(name) else {
            continue;
        };
        if keys.len() < MAX_HOOK_KILL_SWITCH_KEYS && !keys.contains(&key) {
            keys.push(key);
        }
    }
    keys
}

/// Longest Android setting key the runner accepts.
pub const MAX_SETTING_KEY_LEN: usize = 96;
/// Longest Android setting value the runner accepts.
pub const MAX_SETTING_VALUE_LEN: usize = 256;

/// The table of an Android setting.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SettingNamespace {
    /// `Settings.Global`.
    Global,
    /// `Settings.Secure`.
    Secure,
    /// `Settings.System`.
    System,
}

impl SettingNamespace {
    /// The table from its `settings` command name (`global`, `secure` or `system`).
    pub fn parse(name: &str) -> Option<Self> {
        match name {
            "global" => Some(Self::Global),
            "secure" => Some(Self::Secure),
            "system" => Some(Self::System),
            _ => None,
        }
    }

    /// The `settings` command name of the table.
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Global => "global",
            Self::Secure => "secure",
            Self::System => "system",
        }
    }
}

/// An Android setting key: 1 to [`MAX_SETTING_KEY_LEN`] ASCII letters, digits and `_ . : -`,
/// not starting with `-` (so it is never read as an option).
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct SettingKey(String);

impl SettingKey {
    /// Checks the setting key.
    pub fn new(key: &str) -> Result<Self, FieldError> {
        let first_ok = key.bytes().next().is_some_and(|byte| byte != b'-');
        let charset_ok = key
            .bytes()
            .all(|byte| byte.is_ascii_alphanumeric() || matches!(byte, b'_' | b'.' | b':' | b'-'));
        if key.len() > MAX_SETTING_KEY_LEN || !first_ok || !charset_ok {
            return Err(FieldError::InvalidSettingKey);
        }
        Ok(Self(key.to_owned()))
    }

    /// The setting key.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// The longest provider URI.
pub const MAX_CONTENT_URI_LEN: usize = 160;

/// The longest provider column name.
pub const MAX_CONTENT_COLUMN_LEN: usize = 48;

/// The most values of one provider update.
pub const MAX_CONTENT_BINDS: usize = 8;

/// A content provider URI: `content://` and then 1 to [`MAX_CONTENT_URI_LEN`] ASCII letters,
/// digits and `_ . / -`. No `?`, `#`, `:`, space or quote, so it is one plain argument.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct ContentUri(String);

impl ContentUri {
    /// Checks the URI.
    pub fn new(uri: &str) -> Result<Self, FieldError> {
        let rest = uri.strip_prefix("content://").unwrap_or("");
        let first_ok = rest
            .bytes()
            .next()
            .is_some_and(|b| b.is_ascii_alphanumeric());
        let charset_ok = rest
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'/' | b'-'));
        if uri.len() > MAX_CONTENT_URI_LEN || !first_ok || !charset_ok || rest.contains("..") {
            return Err(FieldError::InvalidContentUri);
        }
        Ok(Self(uri.to_owned()))
    }

    /// The URI.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// A provider column name: 1 to [`MAX_CONTENT_COLUMN_LEN`] of `a-z 0-9 _`, not starting with a
/// digit.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct ContentColumn(String);

impl ContentColumn {
    /// Checks the column name.
    pub fn new(name: &str) -> Result<Self, FieldError> {
        let first_ok = name.bytes().next().is_some_and(|b| b.is_ascii_lowercase());
        let charset_ok = name
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'_');
        if name.len() > MAX_CONTENT_COLUMN_LEN || !first_ok || !charset_ok {
            return Err(FieldError::InvalidContentColumn);
        }
        Ok(Self(name.to_owned()))
    }

    /// The column name.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// One provider row update: set integer columns of the row whose key column holds a package name.
/// `content update --uri <uri> --bind <column>:i:<value> ... --where <key>='<package>'`. All parts
/// are typed, and the values are integers, so no text of a caller reaches the command line.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct ContentUpdate {
    uri: ContentUri,
    binds: Vec<(ContentColumn, i64)>,
    key: ContentColumn,
    package: PackageName,
}

impl ContentUpdate {
    /// Checks the parts. `binds` holds one to [`MAX_CONTENT_BINDS`] column and value pairs.
    pub fn new(
        uri: ContentUri,
        binds: Vec<(ContentColumn, i64)>,
        key: ContentColumn,
        package: PackageName,
    ) -> Result<Self, FieldError> {
        if binds.is_empty() || binds.len() > MAX_CONTENT_BINDS {
            return Err(FieldError::InvalidContentBindCount);
        }
        Ok(Self {
            uri,
            binds,
            key,
            package,
        })
    }

    /// The arguments after the program name.
    pub(crate) fn args(&self) -> Vec<String> {
        let mut args = vec![
            "update".to_owned(),
            "--uri".to_owned(),
            self.uri.as_str().to_owned(),
        ];
        for (column, value) in &self.binds {
            args.push("--bind".to_owned());
            args.push(format!("{}:i:{value}", column.as_str()));
        }
        args.push("--where".to_owned());
        args.push(format!("{}='{}'", self.key.as_str(), self.package.as_str()));
        args
    }
}

/// An Android setting value: at most [`MAX_SETTING_VALUE_LEN`] bytes of printable ASCII
/// (space to `~`). It is one argument of the command, never shell text, so quotes are safe.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct SettingValue(String);

impl SettingValue {
    /// Checks the setting value.
    pub fn new(value: &str) -> Result<Self, FieldError> {
        let printable = value.bytes().all(|byte| (b' '..=b'~').contains(&byte));
        if value.len() > MAX_SETTING_VALUE_LEN || !printable {
            return Err(FieldError::InvalidSettingValue);
        }
        Ok(Self(value.to_owned()))
    }

    /// The setting value.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// Longest SELinux ruleset id.
pub const MAX_RULESET_ID_LEN: usize = 32;

/// The id of a NightJar SELinux ruleset file: a lower-case letter, then
/// lower-case letters, digits or `_`.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct SepolicyRulesetId(String);

impl SepolicyRulesetId {
    /// Checks the ruleset id.
    pub fn new(id: &str) -> Result<Self, FieldError> {
        let starts_with_letter = id
            .bytes()
            .next()
            .is_some_and(|byte| byte.is_ascii_lowercase());
        if id.len() > MAX_RULESET_ID_LEN
            || !starts_with_letter
            || !id.bytes().all(is_lower_word_byte)
        {
            return Err(FieldError::InvalidRulesetId);
        }
        Ok(Self(id.to_owned()))
    }

    /// The ruleset id.
    pub fn as_str(&self) -> &str {
        &self.0
    }
}

/// Folder that holds module zips staged for install.
pub const STAGING_DIR: &str = "/data/adb/nightjar-mast/staging";
/// Longest staged zip file name.
pub const MAX_ZIP_NAME_LEN: usize = 64;

/// The file name of a module zip in [`STAGING_DIR`]: lower-case letters,
/// digits, `_` or `-`, starting with a letter or digit, ending in `.zip`.
/// It is a bare file name, so it can never point outside the staging folder.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct StagedZip(String);

impl StagedZip {
    /// Checks the zip file name.
    pub fn new(name: &str) -> Result<Self, FieldError> {
        let Some(stem) = name.strip_suffix(".zip") else {
            return Err(FieldError::InvalidZipName);
        };
        let first_ok = stem
            .bytes()
            .next()
            .is_some_and(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit());
        let rest_ok = stem
            .bytes()
            .all(|byte| is_lower_word_byte(byte) || byte == b'-');
        if name.len() > MAX_ZIP_NAME_LEN || !first_ok || !rest_ok {
            return Err(FieldError::InvalidZipName);
        }
        Ok(Self(name.to_owned()))
    }

    /// The file name.
    pub fn file_name(&self) -> &str {
        &self.0
    }

    /// The absolute path of the zip in the staging folder.
    pub fn path(&self) -> String {
        format!("{STAGING_DIR}/{}", self.0)
    }
}

/// The copy of the app package that the bridge keeps for the root binder helper, so that the
/// framework settings that the app changed can be put back after the app is uninstalled.
pub const ROOTBINDER_APK: &str = "/data/adb/nightjar-mast/rootbinder/base.apk";

/// The class whose `main` the root binder helper runs.
pub const ROOTBINDER_MAIN_CLASS: &str =
    "dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderMain";

/// The longest root binder request message, in bytes (the frame limit of the helper).
pub const MAX_ROOTBINDER_MESSAGE: usize = 256;

/// One encoded request of the root binder helper, 1 to [`MAX_ROOTBINDER_MESSAGE`] bytes. The app
/// made it; the helper decodes it and runs only its fixed calls. On the command line it is lower
/// case hexadecimal, so no byte of it can be read as an option or a shell character.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub struct RootBinderMessage(Vec<u8>);

impl RootBinderMessage {
    /// Checks the length.
    pub fn new(bytes: &[u8]) -> Result<Self, FieldError> {
        if bytes.is_empty() || bytes.len() > MAX_ROOTBINDER_MESSAGE {
            return Err(FieldError::InvalidRootBinderMessage);
        }
        Ok(Self(bytes.to_vec()))
    }

    /// The message bytes.
    pub fn bytes(&self) -> &[u8] {
        &self.0
    }

    /// The message as lower case hexadecimal.
    pub fn hex(&self) -> String {
        const DIGITS: &[u8; 16] = b"0123456789abcdef";
        let mut out = String::with_capacity(self.0.len().saturating_mul(2));
        for byte in &self.0 {
            for nibble in [byte.checked_shr(4).unwrap_or(0), byte & 0x0F] {
                let digit = DIGITS.get(usize::from(nibble)).copied().unwrap_or(b'0');
                out.push(char::from(digit));
            }
        }
        out
    }
}

fn is_lower_word_byte(byte: u8) -> bool {
    byte.is_ascii_lowercase() || byte.is_ascii_digit() || byte == b'_'
}

#[cfg(test)]
mod tests {
    use super::*;

    type TestResult = Result<(), FieldError>;

    #[test]
    fn sim_slot_accepts_zero_to_max() -> TestResult {
        assert_eq!(SimSlot::new(0)?.index(), 0);
        assert_eq!(SimSlot::new(u32::from(MAX_SIM_SLOT))?.index(), MAX_SIM_SLOT);
        assert_eq!(SimSlot::new(4), Err(FieldError::SimSlotOutOfRange(4)));
        assert_eq!(SimSlot::new(256), Err(FieldError::SimSlotOutOfRange(256)));
        assert_eq!(
            SimSlot::new(u32::MAX),
            Err(FieldError::SimSlotOutOfRange(u32::MAX))
        );
        Ok(())
    }

    #[test]
    fn bitmask_refuses_zero_and_unknown_bits() -> TestResult {
        assert_eq!(
            NetworkTypeBitmask::new(0),
            Err(FieldError::EmptyNetworkTypeBitmask)
        );
        assert_eq!(NetworkTypeBitmask::new(1)?.bits(), 1);
        assert_eq!(
            NetworkTypeBitmask::new(u64::from(NETWORK_TYPE_BITMASK_MAX))?.bits(),
            NETWORK_TYPE_BITMASK_MAX
        );
        assert_eq!(
            NetworkTypeBitmask::new(0x10_0000),
            Err(FieldError::NetworkTypeBitmaskOutOfRange(0x10_0000))
        );
        assert_eq!(
            NetworkTypeBitmask::new(u64::MAX),
            Err(FieldError::NetworkTypeBitmaskOutOfRange(u64::MAX))
        );
        Ok(())
    }

    #[test]
    fn bitmask_binary_form_round_trips_the_reference_values() -> TestResult {
        let gsm_only = NetworkTypeBitmask::from_binary_str("1000000000000011")?;
        assert_eq!(gsm_only.bits(), 0b1000_0000_0000_0011);
        assert_eq!(gsm_only.to_binary_string(), "1000000000000011");

        let restore = NetworkTypeBitmask::from_binary_str("11011111101111111111")?;
        assert_eq!(restore.to_binary_string(), "11011111101111111111");

        let padded = NetworkTypeBitmask::from_binary_str("0001")?;
        assert_eq!(padded.to_binary_string(), "1");
        Ok(())
    }

    #[test]
    fn bitmask_binary_form_refuses_bad_text() {
        for text in ["", "2", "10a1", " 101", "101 ", "-101", "+101", "0", "000"] {
            assert!(
                NetworkTypeBitmask::from_binary_str(text).is_err(),
                "accepted {text:?}"
            );
        }
        let too_long = "1".repeat(65);
        assert_eq!(
            NetworkTypeBitmask::from_binary_str(&too_long),
            Err(FieldError::InvalidBinaryBitmask)
        );
        let above_known = format!("1{}", "0".repeat(20));
        assert!(matches!(
            NetworkTypeBitmask::from_binary_str(&above_known),
            Err(FieldError::NetworkTypeBitmaskOutOfRange(_))
        ));
    }

    #[test]
    fn mdlog_size_range() -> TestResult {
        assert_eq!(MdlogFileSizeMb::new(1)?.megabytes(), 1);
        assert_eq!(MdlogFileSizeMb::new(1024)?.megabytes(), 1024);
        assert_eq!(
            MdlogFileSizeMb::new(0),
            Err(FieldError::MdlogFileSizeOutOfRange(0))
        );
        assert_eq!(
            MdlogFileSizeMb::new(1025),
            Err(FieldError::MdlogFileSizeOutOfRange(1025))
        );
        assert_eq!(
            MdlogFileSizeMb::new(70_000),
            Err(FieldError::MdlogFileSizeOutOfRange(70_000))
        );
        assert_eq!(MdlogFileSizeMb::DEFAULT.megabytes(), 50);
        Ok(())
    }

    #[test]
    fn chain_names_are_nightjar_only() -> TestResult {
        assert_eq!(NjChain::new("njmast_out")?.as_str(), "njmast_out");
        assert_eq!(
            NjChain::new("njmast_egress_log2")?.as_str(),
            "njmast_egress_log2"
        );
        let longest = format!("njmast_{}", "a".repeat(21));
        assert_eq!(longest.len(), MAX_CHAIN_NAME_LEN);
        assert_eq!(NjChain::new(&longest)?.as_str(), longest);
        for name in [
            "",
            "njmast_",
            "nj_out",
            "nj_app_allow",
            "oem_out",
            "OUTPUT",
            "fw_OUTPUT",
            "NJMAST_out",
            "njmast_Out",
            "njmast_out ",
            "njmast_out;",
            "njmast-out",
            "xnjmast_out",
            "njmast_out\0",
        ] {
            assert_eq!(
                NjChain::new(name),
                Err(FieldError::InvalidChainName),
                "accepted {name:?}"
            );
        }
        let too_long = format!("njmast_{}", "a".repeat(22));
        assert_eq!(NjChain::new(&too_long), Err(FieldError::InvalidChainName));
        Ok(())
    }

    #[test]
    fn app_uid_accepts_only_app_ids() -> TestResult {
        assert_eq!(AppUid::new(10_000)?.get(), 10_000);
        assert_eq!(AppUid::new(19_999)?.get(), 19_999);
        assert_eq!(AppUid::new(1_010_123)?.get(), 1_010_123);
        assert_eq!(AppUid::new(99_919_999)?.get(), 99_919_999);
        for uid in [
            0,
            1000,
            1001,
            2000,
            9_999,
            20_000,
            99_999,
            100_000,
            109_999,
            100_019_999,
            u32::MAX,
        ] {
            assert_eq!(
                AppUid::new(uid),
                Err(FieldError::NotAnAppUid(uid)),
                "accepted {uid}"
            );
        }
        Ok(())
    }

    #[test]
    fn setting_fields_follow_their_rules() -> TestResult {
        assert_eq!(
            SettingKey::new("assisted_gps_enabled")?.as_str(),
            "assisted_gps_enabled"
        );
        assert_eq!(SettingKey::new("a.b-c_1")?.as_str(), "a.b-c_1");
        assert_eq!(
            SettingKey::new("_oem:upload.on")?.as_str(),
            "_oem:upload.on"
        );
        for key in ["", "-x", "a b", "a;b", "a/b", "a\nb"] {
            assert_eq!(
                SettingKey::new(key),
                Err(FieldError::InvalidSettingKey),
                "{key:?}"
            );
        }
        assert!(SettingKey::new(&"k".repeat(MAX_SETTING_KEY_LEN + 1)).is_err());
        assert_eq!(SettingValue::new("")?.as_str(), "");
        assert_eq!(
            SettingValue::new("a 'quoted' value;")?.as_str(),
            "a 'quoted' value;"
        );
        for value in ["a\nb", "a\tb", "\u{7f}", "é"] {
            assert_eq!(
                SettingValue::new(value),
                Err(FieldError::InvalidSettingValue),
                "{value:?}"
            );
        }
        assert!(SettingValue::new(&"v".repeat(MAX_SETTING_VALUE_LEN + 1)).is_err());
        assert_eq!(
            SettingNamespace::parse("global"),
            Some(SettingNamespace::Global)
        );
        assert_eq!(
            SettingNamespace::parse("secure").map(SettingNamespace::as_str),
            Some("secure")
        );
        assert_eq!(SettingNamespace::parse("System"), None);
        Ok(())
    }

    #[test]
    fn package_names_follow_android_rules() -> TestResult {
        assert_eq!(
            PackageName::new("com.example.app")?.as_str(),
            "com.example.app"
        );
        assert_eq!(PackageName::new("a.b")?.as_str(), "a.b");
        assert_eq!(
            PackageName::new("Com.Example_1.X2")?.as_str(),
            "Com.Example_1.X2"
        );
        for name in [
            "",
            "android",
            "com",
            ".com.example",
            "com.example.",
            "com..example",
            "1com.example",
            "com.1example",
            "com.example app",
            "com.example;rm",
            "-com.example",
            "com/example",
            "com.exämple",
            "com.example\n",
        ] {
            assert_eq!(
                PackageName::new(name),
                Err(FieldError::InvalidPackageName),
                "accepted {name:?}"
            );
        }
        let longest = format!("a.{}", "b".repeat(253));
        assert!(PackageName::new(&longest).is_ok());
        let too_long = format!("a.{}", "b".repeat(254));
        assert_eq!(
            PackageName::new(&too_long),
            Err(FieldError::InvalidPackageName)
        );
        Ok(())
    }

    #[test]
    fn prop_keys_are_nightjar_only() -> TestResult {
        assert_eq!(
            NightjarPropKey::new("persist.nightjar.mast.hook.disabled")?.as_str(),
            "persist.nightjar.mast.hook.disabled"
        );
        assert!(NightjarPropKey::new("persist.nightjar.mast.hook.off").is_ok());
        for key in [
            "",
            "persist.nightjar.mast.",
            "persist.nightjar",
            "persist.sys.timezone",
            "sys.boot_completed",
            "ro.nightjar.mast.x",
            "persist.nightjar.mast..x",
            "persist.nightjar.mast.x.",
            "persist.nightjar.mast.Hook",
            "persist.nightjar.mast.hook-off",
            "persist.nightjar.mast.hook off",
            "persist.nightjar.mast.hook\0",
            "xpersist.nightjar.hook",
            // The old shared name of the other NightJar app.
            "persist.nightjar.hook.disabled",
        ] {
            assert_eq!(
                NightjarPropKey::new(key),
                Err(FieldError::InvalidPropKey),
                "accepted {key:?}"
            );
        }
        let filler = MAX_PROP_KEY_LEN.saturating_sub(NIGHTJAR_PROP_PREFIX.len());
        let longest = format!("{NIGHTJAR_PROP_PREFIX}{}", "a".repeat(filler));
        assert!(NightjarPropKey::new(&longest).is_ok());
        let too_long = format!("{longest}a");
        assert_eq!(
            NightjarPropKey::new(&too_long),
            Err(FieldError::InvalidPropKey)
        );
        Ok(())
    }

    #[test]
    fn prop_values_use_the_strict_charset() -> TestResult {
        assert_eq!(NightjarPropValue::new("1")?.as_str(), "1");
        assert_eq!(NightjarPropValue::new("")?.as_str(), "");
        assert!(NightjarPropValue::new("oplus_keylog,stk_menu").is_ok());
        assert!(NightjarPropValue::new("a-b.c:d_e").is_ok());
        for value in [
            "-1", "a b", "a;b", "a$b", "a`b", "a'b", "a\"b", "a\nb", "a\0b", "ä", "a/b", "a|b",
        ] {
            assert_eq!(
                NightjarPropValue::new(value),
                Err(FieldError::InvalidPropValue),
                "accepted {value:?}"
            );
        }
        assert!(NightjarPropValue::new(&"a".repeat(MAX_PROP_VALUE_LEN)).is_ok());
        assert_eq!(
            NightjarPropValue::new(&"a".repeat(92)),
            Err(FieldError::InvalidPropValue)
        );
        Ok(())
    }

    #[test]
    fn ruleset_ids_are_strict() -> TestResult {
        assert_eq!(SepolicyRulesetId::new("diag_guard")?.as_str(), "diag_guard");
        assert!(SepolicyRulesetId::new(&"a".repeat(MAX_RULESET_ID_LEN)).is_ok());
        for id in [
            "", "1abc", "_abc", "Abc", "a-b", "a.b", "a/b", "../x", "a b",
        ] {
            assert_eq!(
                SepolicyRulesetId::new(id),
                Err(FieldError::InvalidRulesetId),
                "accepted {id:?}"
            );
        }
        assert_eq!(
            SepolicyRulesetId::new(&"a".repeat(33)),
            Err(FieldError::InvalidRulesetId)
        );
        Ok(())
    }

    #[test]
    fn staged_zip_names_stay_in_the_staging_folder() -> TestResult {
        let zip = StagedZip::new("nightjar-mast-1_2.zip")?;
        assert_eq!(zip.file_name(), "nightjar-mast-1_2.zip");
        assert_eq!(
            zip.path(),
            "/data/adb/nightjar-mast/staging/nightjar-mast-1_2.zip"
        );
        for name in [
            "",
            ".zip",
            "module",
            "module.ZIP",
            "-module.zip",
            "_module.zip",
            "../module.zip",
            "a/b.zip",
            "a.b.zip",
            "Module.zip",
            "module.zip ",
            "mod ule.zip",
        ] {
            assert_eq!(
                StagedZip::new(name),
                Err(FieldError::InvalidZipName),
                "accepted {name:?}"
            );
        }
        let longest = format!("{}.zip", "a".repeat(60));
        assert!(StagedZip::new(&longest).is_ok());
        let too_long = format!("{}.zip", "a".repeat(61));
        assert_eq!(StagedZip::new(&too_long), Err(FieldError::InvalidZipName));
        Ok(())
    }

    #[test]
    fn dest_net_checks_the_prefix_per_family() -> TestResult {
        let v4 = IpAddress::V4([192, 0, 2, 9]);
        let v6 = IpAddress::V6([0x2001, 0xdb8, 0, 0, 0, 0, 0, 9]);
        assert_eq!(DestNet::new(v4, 32)?.prefix(), 32);
        assert_eq!(DestNet::new(v6, 128)?.prefix(), 128);
        assert_eq!(
            DestNet::new(v4, 33),
            Err(FieldError::PrefixTooLong {
                prefix: 33,
                max: 32
            })
        );
        assert_eq!(
            DestNet::new(v6, 129),
            Err(FieldError::PrefixTooLong {
                prefix: 129,
                max: 128
            })
        );
        Ok(())
    }

    #[test]
    fn dest_net_clears_the_host_bits() -> TestResult {
        let v4 = IpAddress::V4([192, 0, 2, 200]);
        assert_eq!(DestNet::new(v4, 24)?.to_arg(), "192.0.2.0/24");
        assert_eq!(DestNet::new(v4, 25)?.to_arg(), "192.0.2.128/25");
        assert_eq!(DestNet::new(v4, 0)?.to_arg(), "0.0.0.0/0");
        assert_eq!(DestNet::new(v4, 32)?.to_arg(), "192.0.2.200/32");
        let v6 = IpAddress::V6([0x2001, 0xdb8, 0x1234, 0x5678, 0, 0, 0, 0xff]);
        assert_eq!(DestNet::new(v6, 32)?.to_arg(), "2001:db8:0:0:0:0:0:0/32");
        assert_eq!(DestNet::new(v6, 40)?.to_arg(), "2001:db8:1200:0:0:0:0:0/40");
        assert_eq!(DestNet::new(v6, 0)?.to_arg(), "0:0:0:0:0:0:0:0/0");
        assert_eq!(
            DestNet::host(v6).to_arg(),
            "2001:db8:1234:5678:0:0:0:ff/128"
        );
        Ok(())
    }

    #[test]
    fn ipv6_octets_keep_network_order() {
        let addr = IpAddress::v6_from_octets([
            0x20, 0x01, 0x0d, 0xb8, 0, 1, 0, 2, 0, 3, 0, 4, 0, 5, 0xab, 0xcd,
        ]);
        assert_eq!(addr, IpAddress::V6([0x2001, 0xdb8, 1, 2, 3, 4, 5, 0xabcd]));
        assert_eq!(addr.max_prefix(), IPV6_PREFIX_MAX);
        assert_eq!(IpAddress::V4([10, 0, 0, 1]).max_prefix(), IPV4_PREFIX_MAX);
    }

    #[test]
    fn ports_and_rules_check_their_values() -> TestResult {
        assert_eq!(DestPort::new(0), Err(FieldError::PortZero));
        assert_eq!(DestPort::new(1)?.get(), 1);
        assert_eq!(DestPort::new(u16::MAX)?.get(), u16::MAX);
        let port = DestPort::new(443)?;
        assert_eq!(
            FirewallRule::new(None, RuleProto::Any, None, Some(port), RuleAction::Drop),
            Err(FieldError::PortWithoutProtocol)
        );
        for proto in [RuleProto::Tcp, RuleProto::Udp] {
            let rule = FirewallRule::new(None, proto, None, Some(port), RuleAction::Drop)?;
            assert_eq!(rule.dport(), Some(port));
            assert_eq!(rule.family(), None);
        }
        let dest = DestNet::host(IpAddress::V4([192, 0, 2, 1]));
        let rule = FirewallRule::new(None, RuleProto::Any, Some(dest), None, RuleAction::Reject)?;
        assert_eq!(rule.family(), Some(crate::command::IpFamily::V4));
        Ok(())
    }
}

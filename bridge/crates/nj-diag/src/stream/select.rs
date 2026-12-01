//! Log transport selection from the profile order.
//!
//! The profile field `transports.log_order` lists log transports, best first. The bridge
//! takes the first name that it knows and has built. A known name that is not built yet is
//! skipped with [`SkipReason::NotBuiltYet`]. An unknown name is skipped with
//! [`SkipReason::Unknown`]. An empty order uses [`DEFAULT_ORDER`], so an unknown phone with
//! the generic profile still gets `mdlog`. A profile that says the phone has no DIAG gets no
//! log transport.

/// A log transport that the bridge knows by name.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum LogTransportKind {
    /// `diag_mdlog` writes the log stream to files, and the bridge reads the files.
    Mdlog,
    /// A memory-device session with the DIAG router. Not built yet.
    RouterMd,
    /// A DCI session with the DIAG router: logs and events, no F3. Not built yet.
    RouterDci,
}

impl LogTransportKind {
    /// Every known transport.
    pub const ALL: [Self; 3] = [Self::Mdlog, Self::RouterMd, Self::RouterDci];

    /// The profile name.
    pub const fn name(self) -> &'static str {
        match self {
            Self::Mdlog => "mdlog",
            Self::RouterMd => "router_md",
            Self::RouterDci => "router_dci",
        }
    }

    /// The transport of a profile name, or `None` for an unknown name.
    pub fn from_name(name: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|kind| kind.name() == name)
    }

    /// True when this bridge build has the transport.
    pub const fn is_built(self) -> bool {
        matches!(self, Self::Mdlog)
    }
}

/// The order used when the profile gives none.
pub const DEFAULT_ORDER: [LogTransportKind; 1] = [LogTransportKind::Mdlog];

/// The `transports.diag` value of a profile for a phone without DIAG.
pub const NO_DIAG: &str = "none";

/// Why a name of the order was not used.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SkipReason {
    /// A known transport that this bridge build does not have yet.
    NotBuiltYet,
    /// A name that the bridge does not know.
    Unknown,
}

impl SkipReason {
    /// A short text for the bridge log.
    pub const fn text(self) -> &'static str {
        match self {
            Self::NotBuiltYet => "not built yet",
            Self::Unknown => "not a known log transport",
        }
    }
}

/// One name of the order that was not used.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Skipped {
    /// The name from the profile, cut to [`MAX_NAME_LEN`] bytes.
    pub name: String,
    /// Why it was not used.
    pub reason: SkipReason,
}

/// The longest profile name kept in a [`Skipped`] entry.
pub const MAX_NAME_LEN: usize = 32;

/// Most names of the order that the selection looks at.
pub const MAX_ORDER: usize = 8;

/// The result of the selection.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Selection {
    /// The transport to use, or `None` when no name of the order can be used.
    pub chosen: Option<LogTransportKind>,
    /// The names before the chosen one (or all names) that were not used, in order.
    pub skipped: Vec<Skipped>,
    /// True when the profile gave no order and [`DEFAULT_ORDER`] was used.
    pub default_order: bool,
    /// True when the profile says the phone has no DIAG.
    pub no_diag: bool,
}

fn cut(name: &str) -> String {
    let mut end = name.len().min(MAX_NAME_LEN);
    while !name.is_char_boundary(end) {
        end = end.saturating_sub(1);
    }
    name.get(..end).unwrap_or_default().to_owned()
}

/// Selects the log transport. `diag` is the profile `transports.diag` value, `order` the
/// profile `transports.log_order`. Only the first [`MAX_ORDER`] names are used.
pub fn select<S: AsRef<str>>(diag: Option<&str>, order: &[S]) -> Selection {
    if diag == Some(NO_DIAG) {
        return Selection {
            chosen: None,
            skipped: Vec::new(),
            default_order: false,
            no_diag: true,
        };
    }
    if order.is_empty() {
        return Selection {
            chosen: DEFAULT_ORDER.into_iter().find(|kind| kind.is_built()),
            skipped: Vec::new(),
            default_order: true,
            no_diag: false,
        };
    }
    let mut skipped = Vec::new();
    for name in order.iter().take(MAX_ORDER) {
        let name = name.as_ref();
        match LogTransportKind::from_name(name) {
            Some(kind) if kind.is_built() => {
                return Selection {
                    chosen: Some(kind),
                    skipped,
                    default_order: false,
                    no_diag: false,
                };
            }
            Some(_) => skipped.push(Skipped {
                name: cut(name),
                reason: SkipReason::NotBuiltYet,
            }),
            None => skipped.push(Skipped {
                name: cut(name),
                reason: SkipReason::Unknown,
            }),
        }
    }
    Selection {
        chosen: None,
        skipped,
        default_order: false,
        no_diag: false,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn names_round_trip_and_only_mdlog_is_built() {
        for kind in LogTransportKind::ALL {
            assert_eq!(LogTransportKind::from_name(kind.name()), Some(kind));
        }
        assert!(LogTransportKind::Mdlog.is_built());
        assert!(!LogTransportKind::RouterMd.is_built());
        assert!(!LogTransportKind::RouterDci.is_built());
        assert_eq!(LogTransportKind::from_name("MDLOG"), None);
    }

    #[test]
    fn an_empty_order_falls_back_to_mdlog() {
        let order: [&str; 0] = [];
        let s = select(None, &order);
        assert_eq!(s.chosen, Some(LogTransportKind::Mdlog));
        assert!(s.default_order);
        assert!(s.skipped.is_empty());
        let s = select(Some("qrtr"), &order);
        assert_eq!(s.chosen, Some(LogTransportKind::Mdlog));
    }

    #[test]
    fn router_names_are_known_but_not_built_yet() {
        let s = select(Some("qrtr"), &["router_md", "mdlog", "router_dci"]);
        assert_eq!(s.chosen, Some(LogTransportKind::Mdlog));
        assert_eq!(
            s.skipped,
            vec![Skipped {
                name: "router_md".to_owned(),
                reason: SkipReason::NotBuiltYet,
            }]
        );
        assert_eq!(SkipReason::NotBuiltYet.text(), "not built yet");
    }

    #[test]
    fn an_order_without_a_built_transport_selects_none() {
        let s = select(Some("qrtr"), &["router_dci", "dci"]);
        assert_eq!(s.chosen, None);
        assert_eq!(s.skipped.len(), 2);
        assert_eq!(
            s.skipped.first().map(|k| k.reason),
            Some(SkipReason::NotBuiltYet)
        );
        assert_eq!(
            s.skipped.get(1).map(|k| k.reason),
            Some(SkipReason::Unknown)
        );
    }

    #[test]
    fn unknown_names_before_mdlog_are_skipped() {
        let s = select(Some("qrtr"), &["dci", "diag_router", "mdlog"]);
        assert_eq!(s.chosen, Some(LogTransportKind::Mdlog));
        assert_eq!(s.skipped.len(), 2);
    }

    #[test]
    fn a_phone_without_diag_gets_no_log_transport() {
        let s = select(Some(NO_DIAG), &["mdlog"]);
        assert_eq!(s.chosen, None);
        assert!(s.no_diag);
    }

    #[test]
    fn only_the_first_names_are_used_and_long_names_are_cut() {
        let long = "x".repeat(100);
        let mut order: Vec<String> = vec![long; MAX_ORDER];
        order.push("mdlog".to_owned());
        let s = select(None, &order);
        assert_eq!(s.chosen, None);
        assert_eq!(s.skipped.len(), MAX_ORDER);
        assert!(s.skipped.iter().all(|k| k.name.len() == MAX_NAME_LEN));
        assert_eq!(cut("ééé"), "ééé");
        let multibyte = "é".repeat(40);
        assert!(cut(&multibyte).len() <= MAX_NAME_LEN);
    }
}

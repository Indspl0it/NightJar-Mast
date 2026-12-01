//! The one gate that every mutation passes before it runs.
//!
//! [`check`] decides one `WriteRequest`. It runs no write and touches no file. The checks run in
//! this order, and the first refusal is the result:
//!
//! 1. The request shape: exactly one target, a consistent unlink flag, and a network type mask
//!    that is not empty and has no unknown bit. A malformed request is refused as not allowed. An
//!    `expect_prev` that names no exact value (nothing, "any", or "absent" set to false) is
//!    accepted: the executor then applies the change to whatever the value is now.
//! 2. The compiled-in ban ([`crate::bans`]): the IMEI item and the QMI messages that can write
//!    it, `REFUSED_NEVER_TOUCH`. Research mode does not change this.
//! 3. The journal transaction: a `txn_id` of 0 gives `REFUSED_NO_TXN`.
//! 4. The value size: an EFS value, and an expected previous value, of at most
//!    [`MAX_VALUE_BYTES`]. Any EFS path is allowed. QMI messages must be on [`QMI_ALLOW`], and
//!    their TLV area (the request `bytes`) must follow the rule of the message in [`qmi`].
//!    Otherwise `REFUSED_ALLOWLIST`.
//!
//! A research write is a request with the action ID [`RESEARCH_ACTION_ID`] and an EFS or QMI
//! target. It is refused with `REFUSED_ALLOWLIST` (reason `research_mode_off`) while research mode
//! is off ([`GateContext::research_on`]). A research EFS write then follows the rules of step 4.
//! A research QMI write takes another way through step 4: the message must be on
//! [`qmi::RESEARCH_QMI`] and the TLV area is checked for structure only
//! ([`qmi::check_research_tlvs`]), and a PDC `LoadConfig` image is checked against the IMEI ban
//! ([`load_config`]). The rules of [`QMI_ALLOW`] do not apply to it, and they do not change for a
//! request that is not a research write.
//!
//! The backup of the modem files is made by the backup request. The gate does not look at it.
//!
//! Restore-all does not pass this gate: it is always allowed.
//!
//! The gate decides; an executor runs an [`Approved`] request. Every executor must follow these
//! rules, because the gate cannot see what happens after it:
//!
//! - Never follow a symbolic link on the modem file system. An EFS2 path that is a link is
//!   refused, so a link cannot lead a write to a banned item.
//! - A [`MutationKind::ModemReset`] executor sends only the DMS operating mode RESET. No other
//!   operating mode can be sent: raw DMS `SetOperatingMode` messages are not on [`QMI_ALLOW`].

pub(crate) mod key;
pub mod load_config;
pub mod qmi;

use nj_profile::ActiveProfile;
use nj_proto::v1::WriteRequest;
use nj_proto::v1::write_request::network_type_target::Reason;
use nj_proto::v1::write_request::{ExpectPrev, Target};
use nj_proto::v1::write_result::Status;
use nj_qmi::{KNOWN_MUTATING, QmiService};

use crate::bans::{self, Ban};
use crate::log::RESEARCH_ACTION_ID;
use crate::log::entry::MAX_VALUE_BYTES;

/// The reason that the gate gives when a research write comes while research mode is off.
pub const RESEARCH_MODE_OFF: &str = "research_mode_off";

/// The QMI messages that the writer may send: the network-type preference and the selection of
/// a software modem configuration. Every other QMI message is refused with `REFUSED_ALLOWLIST`:
///
/// - DMS `SetOperatingMode`: a raw operating mode could switch the modem to low power, offline
///   or shutdown. A modem restart uses the typed `modem_reset` target, whose executor sends only
///   RESET.
/// - PDC `SetSelectedConfig` is allowed for a software configuration ([`qmi`] checks the TLVs).
///   The PDC executor ([`crate::pdc`]) follows it with `ActivateConfig`; a raw `ActivateConfig`
///   request is refused.
/// - PDC `DeactivateConfig`, `DeleteConfig` and `LoadConfig` have no feature executor, so they are
///   refused here. A research write can send them: see [`qmi::RESEARCH_QMI`].
pub const QMI_ALLOW: &[(QmiService, &str)] = &[
    (QmiService::Nas, "SetSysSelPref"),
    (QmiService::Pdc, "SetSelectedConfig"),
];

/// The most SIM slots a network-type target may name.
pub const MAX_SIM_SLOTS: i32 = 4;

/// Android network type bitmask bits. Each bit is `1 << (NETWORK_TYPE_* - 1)`, the layout of
/// `TelephonyManager.NETWORK_TYPE_BITMASK_*`.
pub mod network_bits {
    /// GPRS (network type 1).
    pub const GPRS: u64 = 1 << 0;
    /// EDGE (network type 2).
    pub const EDGE: u64 = 1 << 1;
    /// UMTS (network type 3).
    pub const UMTS: u64 = 1 << 2;
    /// CDMA (network type 4).
    pub const CDMA: u64 = 1 << 3;
    /// EV-DO rev. 0 (network type 5).
    pub const EVDO_0: u64 = 1 << 4;
    /// EV-DO rev. A (network type 6).
    pub const EVDO_A: u64 = 1 << 5;
    /// 1xRTT (network type 7).
    pub const ONE_X_RTT: u64 = 1 << 6;
    /// HSDPA (network type 8).
    pub const HSDPA: u64 = 1 << 7;
    /// HSUPA (network type 9).
    pub const HSUPA: u64 = 1 << 8;
    /// HSPA (network type 10).
    pub const HSPA: u64 = 1 << 9;
    /// iDEN (network type 11).
    pub const IDEN: u64 = 1 << 10;
    /// EV-DO rev. B (network type 12).
    pub const EVDO_B: u64 = 1 << 11;
    /// LTE (network type 13).
    pub const LTE: u64 = 1 << 12;
    /// eHRPD (network type 14).
    pub const EHRPD: u64 = 1 << 13;
    /// HSPA+ (network type 15).
    pub const HSPAP: u64 = 1 << 14;
    /// GSM (network type 16).
    pub const GSM: u64 = 1 << 15;
    /// TD-SCDMA (network type 17).
    pub const TD_SCDMA: u64 = 1 << 16;
    /// IWLAN (network type 18).
    pub const IWLAN: u64 = 1 << 17;
    /// LTE carrier aggregation (network type 19).
    pub const LTE_CA: u64 = 1 << 18;
    /// 5G NR (network type 20).
    pub const NR: u64 = 1 << 19;

    /// Every bit this bridge knows. A mask with any other bit is refused.
    pub const KNOWN: u64 = 0x000F_FFFF;
}

/// The kind of a mutation, for the mutation log and the executors.
#[derive(Clone, Copy, Debug, PartialEq, Eq, serde::Serialize, serde::Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MutationKind {
    /// A modem file write or unlink.
    Efs2,
    /// A mutating QMI message.
    Qmi,
    /// The allowed network types of one SIM.
    NetworkType,
    /// A modem restart. The executor sends only the DMS operating mode RESET.
    ModemReset,
    /// A fixed system command.
    SystemCommand,
    /// A firewall command.
    Firewall,
    /// A GNSS configuration overlay that the boot module binds at the next boot.
    Overlay,
}

/// Everything the gate needs besides the request.
pub struct GateContext<'a> {
    /// The active profile.
    pub profile: &'a ActiveProfile,
    /// True while research mode is on, read when the request came. A research write is refused
    /// while it is false.
    pub research_on: bool,
}

/// A request that passed the gate.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Approved {
    /// The kind of mutation.
    pub kind: MutationKind,
    /// The target in text form, for the mutation log.
    pub target: String,
}

/// A refused request.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Refusal {
    /// The status for the `WriteResult`.
    pub status: Status,
    /// Why, for the bridge log. A fixed text without request data.
    pub reason: &'static str,
    /// The ban that matched, for `REFUSED_NEVER_TOUCH`.
    pub ban: Option<Ban>,
}

impl Refusal {
    const fn new(status: Status, reason: &'static str) -> Self {
        Self {
            status,
            reason,
            ban: None,
        }
    }

    const fn banned(ban: Ban) -> Self {
        Self {
            status: Status::RefusedNeverTouch,
            reason: "the target is banned",
            ban: Some(ban),
        }
    }
}

/// Decides one request. See the module comment for the order of the checks.
pub fn check(request: &WriteRequest, ctx: &GateContext<'_>) -> Result<Approved, Refusal> {
    let shape = check_shape(request)?;

    if let Some(ban) = shape.ban() {
        return Err(Refusal::banned(ban));
    }
    if request.txn_id == 0 {
        return Err(Refusal::new(
            Status::RefusedNoTxn,
            "the request has no transaction",
        ));
    }
    shape.allow(request, ctx)?;
    Ok(Approved {
        kind: shape.kind,
        target: shape.target,
    })
}

/// True when `request` is a research write of a modem file or of a QMI message: it has the
/// research action ID and an EFS or QMI target.
pub fn is_research_write(request: &WriteRequest) -> bool {
    request.action_id == RESEARCH_ACTION_ID
        && matches!(request.target, Some(Target::EfsPath(_) | Target::QmiMsg(_)))
}

/// The checked request shape.
struct Shape {
    kind: MutationKind,
    target: String,
    /// The EFS path, or the QMI service and message.
    detail: Detail,
}

enum Detail {
    Efs(String),
    Qmi { service: u32, msg_id: u32 },
    Other,
}

impl Shape {
    fn ban(&self) -> Option<Ban> {
        match &self.detail {
            Detail::Efs(path) => bans::check_path(path),
            Detail::Qmi { service, msg_id } => bans::check_qmi(*service, *msg_id),
            Detail::Other => None,
        }
    }

    fn allow(&self, request: &WriteRequest, ctx: &GateContext<'_>) -> Result<(), Refusal> {
        let research = is_research_write(request);
        if research && !ctx.research_on {
            return Err(not_allowed(RESEARCH_MODE_OFF));
        }
        match &self.detail {
            Detail::Efs(_) => allow_efs(request),
            Detail::Qmi { service, msg_id } if research => {
                allow_research_qmi(*service, *msg_id, &request.bytes)
            }
            Detail::Qmi { service, msg_id } => {
                let Some((allowed_service, name)) = qmi_allowed(*service, *msg_id) else {
                    return Err(not_allowed("the QMI message is not on the allow table"));
                };
                qmi::check_tlvs(allowed_service, name, &request.bytes).map_err(not_allowed)
            }
            Detail::Other => Ok(()),
        }
    }
}

/// A research QMI write: the message must be on [`qmi::RESEARCH_QMI`], and the TLV area must be
/// whole TLVs (a `LoadConfig` image is also checked against the IMEI ban).
fn allow_research_qmi(service: u32, msg_id: u32, area: &[u8]) -> Result<(), Refusal> {
    let Some((known, id, _)) = qmi::research_message(service, msg_id) else {
        return Err(not_allowed("the QMI message is not on the research table"));
    };
    qmi::check_research_tlvs(known, id, area).map_err(|refusal| match refusal {
        qmi::ResearchRefusal::NotAllowed(why) => not_allowed(why),
        qmi::ResearchRefusal::Banned(ban) => Refusal::banned(ban),
    })
}

const fn not_allowed(reason: &'static str) -> Refusal {
    Refusal::new(Status::RefusedAllowlist, reason)
}

fn check_shape(request: &WriteRequest) -> Result<Shape, Refusal> {
    let Some(target) = &request.target else {
        return Err(not_allowed("the request has no target"));
    };
    if request.unlink && !matches!(target, Target::EfsPath(_)) {
        return Err(not_allowed("only a modem file can be removed"));
    }
    if request.unlink && !request.bytes.is_empty() {
        return Err(not_allowed("a remove request carries a value"));
    }
    match target {
        Target::EfsPath(path) => Ok(Shape {
            kind: MutationKind::Efs2,
            target: format!("efs:{path}"),
            detail: Detail::Efs(path.clone()),
        }),
        Target::QmiMsg(msg) => {
            let (Some(service), Some(msg_id)) = (msg.service, msg.msg_id) else {
                return Err(not_allowed("the QMI message has no service or message ID"));
            };
            Ok(Shape {
                kind: MutationKind::Qmi,
                target: format!("qmi:{service}:{msg_id:#06x}"),
                detail: Detail::Qmi { service, msg_id },
            })
        }
        Target::NetworkType(net) => {
            if !(0..MAX_SIM_SLOTS).contains(&net.sim) {
                return Err(not_allowed("the SIM slot is out of range"));
            }
            if net.bitmask == 0 {
                return Err(not_allowed("an empty network type mask is not allowed"));
            }
            if net.bitmask & !network_bits::KNOWN != 0 {
                return Err(not_allowed("the network type mask has an unknown bit"));
            }
            match Reason::try_from(net.reason) {
                Ok(Reason::Unspecified) | Err(_) => {
                    return Err(not_allowed("the network type reason is unknown"));
                }
                Ok(_) => {}
            }
            Ok(Shape {
                kind: MutationKind::NetworkType,
                target: format!("network_type:sim{}", net.sim),
                detail: Detail::Other,
            })
        }
        Target::ModemReset(reset) => {
            if !reset {
                return Err(not_allowed(
                    "a modem reset request that is false does nothing",
                ));
            }
            Ok(Shape {
                kind: MutationKind::ModemReset,
                target: String::from("modem_reset"),
                detail: Detail::Other,
            })
        }
    }
}

fn allow_efs(request: &WriteRequest) -> Result<(), Refusal> {
    if request.unlink {
        return Ok(());
    }
    if request.bytes.len() > MAX_VALUE_BYTES {
        return Err(not_allowed("the value is larger than a log entry holds"));
    }
    if let Some(ExpectPrev::PrevBytes(prev)) = &request.expect_prev
        && prev.len() > MAX_VALUE_BYTES
    {
        return Err(not_allowed(
            "the expected previous value is larger than a log entry holds",
        ));
    }
    Ok(())
}

/// The allow-table row of a QMI message, or `None` when it is not on [`QMI_ALLOW`].
fn qmi_allowed(service: u32, msg_id: u32) -> Option<(QmiService, &'static str)> {
    QMI_ALLOW.iter().copied().find(|(allowed_service, name)| {
        KNOWN_MUTATING.iter().any(|(s, id, known)| {
            s == allowed_service && known == name && s.id() == service && u32::from(*id) == msg_id
        })
    })
}

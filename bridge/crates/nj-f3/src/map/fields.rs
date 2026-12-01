//! The event bodies that F3 map rules can emit, their fields and the typed field values.
//!
//! A rule names a body type (`emit.type`) and sets fields by name. This file is the one table
//! of what the interpreter supports: [`BodyKind`] lists the body types, [`field_kind`] gives the
//! type of each field and [`apply`] writes a value into a body. A body type or field that is
//! not in the table is unknown: the rule that uses it is skipped and counted, never guessed.
//!
//! Enum fields take the full prefixed protobuf value name (`NET_TYPE_GSM`,
//! `REASON_REDIRECT`), the same names that JSON event files use.

use nj_proto::v1::{
    CipherAlg, GenericEvent, IdentityRequested, IdentityType, IntegrityAlg, Layer,
    NasProcedureObserved, NetType, NetTypeChanged, PagingObserved, RedirectObserved,
    RegistrationState, RejectReceived, RrcEventObserved, SecurityModeObserved, SecurityState,
    identity_requested, nas_procedure_observed, net_type_changed, normalized_event,
    paging_observed, redirect_observed, registration_state, reject_received, rrc_event_observed,
    security_mode_observed,
};

/// The body types that a rule can emit.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum BodyKind {
    /// `NetTypeChanged`.
    NetTypeChanged,
    /// `IdentityRequested`.
    IdentityRequested,
    /// `SecurityModeObserved`.
    SecurityModeObserved,
    /// `RejectReceived`.
    RejectReceived,
    /// `RedirectObserved`.
    RedirectObserved,
    /// `PagingObserved`.
    PagingObserved,
    /// `RegistrationState`.
    RegistrationState,
    /// `NasProcedureObserved`.
    NasProcedureObserved,
    /// `RrcEventObserved`.
    RrcEventObserved,
    /// `GenericEvent`: a type name and text key-value pairs.
    GenericEvent,
}

impl BodyKind {
    /// Every supported body type.
    pub const ALL: [Self; 10] = [
        Self::NetTypeChanged,
        Self::IdentityRequested,
        Self::SecurityModeObserved,
        Self::RejectReceived,
        Self::RedirectObserved,
        Self::PagingObserved,
        Self::RegistrationState,
        Self::NasProcedureObserved,
        Self::RrcEventObserved,
        Self::GenericEvent,
    ];

    /// The body type for an `emit.type` name, or `None` for a type this bridge does not emit.
    pub fn from_type_name(name: &str) -> Option<Self> {
        Self::ALL.into_iter().find(|kind| kind.type_name() == name)
    }

    /// The protobuf message name of the body.
    pub fn type_name(self) -> &'static str {
        match self {
            Self::NetTypeChanged => "NetTypeChanged",
            Self::IdentityRequested => "IdentityRequested",
            Self::SecurityModeObserved => "SecurityModeObserved",
            Self::RejectReceived => "RejectReceived",
            Self::RedirectObserved => "RedirectObserved",
            Self::PagingObserved => "PagingObserved",
            Self::RegistrationState => "RegistrationState",
            Self::NasProcedureObserved => "NasProcedureObserved",
            Self::RrcEventObserved => "RrcEventObserved",
            Self::GenericEvent => "GenericEvent",
        }
    }

    /// An empty body of this type: every field unknown.
    pub fn empty_body(self) -> normalized_event::Body {
        use normalized_event::Body;
        match self {
            Self::NetTypeChanged => Body::NetTypeChanged(NetTypeChanged::default()),
            Self::IdentityRequested => Body::IdentityRequested(IdentityRequested::default()),
            Self::SecurityModeObserved => {
                Body::SecurityModeObserved(SecurityModeObserved::default())
            }
            Self::RejectReceived => Body::RejectReceived(RejectReceived::default()),
            Self::RedirectObserved => Body::RedirectObserved(RedirectObserved::default()),
            Self::PagingObserved => Body::PagingObserved(PagingObserved::default()),
            Self::RegistrationState => Body::RegistrationState(RegistrationState::default()),
            Self::NasProcedureObserved => {
                Body::NasProcedureObserved(NasProcedureObserved::default())
            }
            Self::RrcEventObserved => Body::RrcEventObserved(RrcEventObserved::default()),
            Self::GenericEvent => Body::GenericEvent(GenericEvent::default()),
        }
    }
}

/// The enum types that body fields use.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum EnumKind {
    /// `NetType`.
    NetType,
    /// `IdentityType`.
    IdentityType,
    /// `Layer`.
    Layer,
    /// `CipherAlg`.
    CipherAlg,
    /// `IntegrityAlg`.
    IntegrityAlg,
    /// `SecurityState`.
    SecurityState,
    /// `NetTypeChanged.Reason`.
    NetTypeChangeReason,
    /// `NetTypeChanged.Domain`.
    NetTypeChangeDomain,
    /// `IdentityRequested.ProcedureContext`.
    ProcedureContext,
    /// `SecurityModeObserved.Anomaly`.
    Anomaly,
    /// `RejectReceived.Procedure`.
    RejectProcedure,
    /// `RedirectObserved.Kind`.
    RedirectKind,
    /// `PagingObserved.FollowedBy`.
    FollowedBy,
    /// `RegistrationState.State`.
    RegistrationState,
    /// `NasProcedureObserved.Procedure`.
    NasProcedure,
    /// `NasProcedureObserved.AuthFailureCause`.
    AuthFailureCause,
    /// `NasProcedureObserved.SorResult`.
    SorResult,
    /// `RrcEventObserved.Kind`.
    RrcKind,
}

impl EnumKind {
    /// The protobuf number of a full prefixed value name, or `None` for a name that the enum
    /// does not have.
    pub fn value_of(self, name: &str) -> Option<i32> {
        match self {
            Self::NetType => NetType::from_str_name(name).map(i32::from),
            Self::IdentityType => IdentityType::from_str_name(name).map(i32::from),
            Self::Layer => Layer::from_str_name(name).map(i32::from),
            Self::CipherAlg => CipherAlg::from_str_name(name).map(i32::from),
            Self::IntegrityAlg => IntegrityAlg::from_str_name(name).map(i32::from),
            Self::SecurityState => SecurityState::from_str_name(name).map(i32::from),
            Self::NetTypeChangeReason => {
                net_type_changed::Reason::from_str_name(name).map(i32::from)
            }
            Self::NetTypeChangeDomain => {
                net_type_changed::Domain::from_str_name(name).map(i32::from)
            }
            Self::ProcedureContext => {
                identity_requested::ProcedureContext::from_str_name(name).map(i32::from)
            }
            Self::Anomaly => security_mode_observed::Anomaly::from_str_name(name).map(i32::from),
            Self::RejectProcedure => reject_received::Procedure::from_str_name(name).map(i32::from),
            Self::RedirectKind => redirect_observed::Kind::from_str_name(name).map(i32::from),
            Self::FollowedBy => paging_observed::FollowedBy::from_str_name(name).map(i32::from),
            Self::RegistrationState => {
                registration_state::State::from_str_name(name).map(i32::from)
            }
            Self::NasProcedure => {
                nas_procedure_observed::Procedure::from_str_name(name).map(i32::from)
            }
            Self::AuthFailureCause => {
                nas_procedure_observed::AuthFailureCause::from_str_name(name).map(i32::from)
            }
            Self::SorResult => {
                nas_procedure_observed::SorResult::from_str_name(name).map(i32::from)
            }
            Self::RrcKind => rrc_event_observed::Kind::from_str_name(name).map(i32::from),
        }
    }
}

/// The value type of one body field.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Kind {
    /// A protobuf enum. The map gives the value name.
    Enum(EnumKind),
    /// A boolean (plain or optional).
    Bool,
    /// An unsigned 32-bit number (plain or optional).
    U32,
    /// A signed 64-bit number.
    I64,
    /// A text field.
    Str,
    /// The `type` of a `GenericEvent`: constant text only.
    GenericType,
    /// The `fields` object of a `GenericEvent`: constant text values only.
    GenericFields,
    /// Any other name on a `GenericEvent`: one entry of its key-value map, as text.
    GenericEntry,
}

/// One typed field value, checked against the field's [`Kind`] when the map is loaded.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum FieldValue {
    /// An enum number.
    Enum(i32),
    /// A boolean.
    Bool(bool),
    /// A whole number. For a [`Kind::U32`] field it is in `0..=u32::MAX`.
    Int(i64),
    /// Text.
    Str(String),
    /// Key-value pairs for the map of a `GenericEvent`.
    Entries(Vec<(String, String)>),
}

/// The type of field `name` on body `body`, or `None` when the body has no such field (or the
/// interpreter cannot set it, like the repeated `target_arfcns`, the hashed `i_rnti_hash` and the
/// signed 32-bit `ta_value` and `target_pci` of `RrcEventObserved`).
pub fn field_kind(body: BodyKind, name: &str) -> Option<Kind> {
    use EnumKind as E;
    use Kind::{Bool, Enum, I64, Str, U32};
    let kind = match (body, name) {
        (BodyKind::NetTypeChanged, "from_net_type" | "to_net_type") => Enum(E::NetType),
        (BodyKind::NetTypeChanged, "reason") => Enum(E::NetTypeChangeReason),
        (BodyKind::NetTypeChanged, "domain") => Enum(E::NetTypeChangeDomain),

        (BodyKind::IdentityRequested, "identity_type") => Enum(E::IdentityType),
        (BodyKind::IdentityRequested, "protected" | "responded") => Bool,
        (BodyKind::IdentityRequested, "security_state") => Enum(E::SecurityState),
        (BodyKind::IdentityRequested, "net_type") => Enum(E::NetType),
        (BodyKind::IdentityRequested, "layer") => Enum(E::Layer),
        (BodyKind::IdentityRequested, "procedure_context") => Enum(E::ProcedureContext),
        (BodyKind::IdentityRequested, "suci_scheme_id" | "suci_len") => U32,

        (BodyKind::SecurityModeObserved, "layer") => Enum(E::Layer),
        (BodyKind::SecurityModeObserved, "net_type") => Enum(E::NetType),
        (BodyKind::SecurityModeObserved, "enc_alg") => Enum(E::CipherAlg),
        (BodyKind::SecurityModeObserved, "int_alg") => Enum(E::IntegrityAlg),
        (
            BodyKind::SecurityModeObserved,
            "ciphering_on" | "cs_domain" | "accepted" | "imeisv_requested" | "aka_completed"
            | "emergency_bearer",
        ) => Bool,
        (BodyKind::SecurityModeObserved, "anomaly") => Enum(E::Anomaly),

        (BodyKind::RejectReceived, "procedure") => Enum(E::RejectProcedure),
        (BodyKind::RejectReceived, "cause" | "t3402_s") => U32,
        (BodyKind::RejectReceived, "protected" | "reattach_required") => Bool,
        (BodyKind::RejectReceived, "net_type") => Enum(E::NetType),

        (BodyKind::RedirectObserved, "source_net_type" | "target_net_type") => Enum(E::NetType),
        (BodyKind::RedirectObserved, "pre_security") => Bool,
        (BodyKind::RedirectObserved, "kind") => Enum(E::RedirectKind),
        (BodyKind::RedirectObserved, "release_reason") => U32,

        (BodyKind::PagingObserved, "net_type") => Enum(E::NetType),
        (BodyKind::PagingObserved, "id_type") => Enum(E::IdentityType),
        (BodyKind::PagingObserved, "matched_self" | "no_dds") => Bool,
        (BodyKind::PagingObserved, "followed_by") => Enum(E::FollowedBy),
        (BodyKind::PagingObserved, "aggregate_count") => U32,

        (BodyKind::RegistrationState, "state") => Enum(E::RegistrationState),
        (BodyKind::RegistrationState, "net_type") => Enum(E::NetType),
        (BodyKind::RegistrationState, "plmn_mcc" | "plmn_mnc") => Str,
        (BodyKind::RegistrationState, "roaming" | "sim_present" | "data_registered") => Bool,
        (BodyKind::RegistrationState, "duration_in_prev_ms") => I64,
        (BodyKind::RegistrationState, "detach_cause") => U32,

        (BodyKind::NasProcedureObserved, "procedure") => Enum(E::NasProcedure),
        (BodyKind::NasProcedureObserved, "net_type") => Enum(E::NetType),
        (BodyKind::NasProcedureObserved, "layer") => Enum(E::Layer),
        (
            BodyKind::NasProcedureObserved,
            "protected" | "new_temp_id_assigned" | "paging_triggered",
        ) => Bool,
        (BodyKind::NasProcedureObserved, "auth_failure_cause") => Enum(E::AuthFailureCause),
        (BodyKind::NasProcedureObserved, "sor_result") => Enum(E::SorResult),

        (BodyKind::RrcEventObserved, "kind") => Enum(E::RrcKind),
        (BodyKind::RrcEventObserved, "net_type") => Enum(E::NetType),
        (BodyKind::RrcEventObserved, "pre_security" | "include_location_info") => Bool,
        (BodyKind::RrcEventObserved, "release_reason") => U32,

        (BodyKind::GenericEvent, "type") => Kind::GenericType,
        (BodyKind::GenericEvent, "fields") => Kind::GenericFields,
        (BodyKind::GenericEvent, _) => Kind::GenericEntry,

        _ => return None,
    };
    Some(kind)
}

/// Every settable field name of the typed bodies, for tests that check [`field_kind`] and
/// [`apply`] against each other. `GenericEvent` takes any name, so it is not listed.
pub const TYPED_FIELDS: &[(BodyKind, &str)] = &[
    (BodyKind::NetTypeChanged, "from_net_type"),
    (BodyKind::NetTypeChanged, "to_net_type"),
    (BodyKind::NetTypeChanged, "reason"),
    (BodyKind::NetTypeChanged, "domain"),
    (BodyKind::IdentityRequested, "identity_type"),
    (BodyKind::IdentityRequested, "protected"),
    (BodyKind::IdentityRequested, "security_state"),
    (BodyKind::IdentityRequested, "net_type"),
    (BodyKind::IdentityRequested, "layer"),
    (BodyKind::IdentityRequested, "procedure_context"),
    (BodyKind::IdentityRequested, "responded"),
    (BodyKind::IdentityRequested, "suci_scheme_id"),
    (BodyKind::IdentityRequested, "suci_len"),
    (BodyKind::SecurityModeObserved, "layer"),
    (BodyKind::SecurityModeObserved, "net_type"),
    (BodyKind::SecurityModeObserved, "enc_alg"),
    (BodyKind::SecurityModeObserved, "int_alg"),
    (BodyKind::SecurityModeObserved, "ciphering_on"),
    (BodyKind::SecurityModeObserved, "cs_domain"),
    (BodyKind::SecurityModeObserved, "accepted"),
    (BodyKind::SecurityModeObserved, "imeisv_requested"),
    (BodyKind::SecurityModeObserved, "aka_completed"),
    (BodyKind::SecurityModeObserved, "anomaly"),
    (BodyKind::SecurityModeObserved, "emergency_bearer"),
    (BodyKind::RejectReceived, "procedure"),
    (BodyKind::RejectReceived, "cause"),
    (BodyKind::RejectReceived, "protected"),
    (BodyKind::RejectReceived, "net_type"),
    (BodyKind::RejectReceived, "reattach_required"),
    (BodyKind::RejectReceived, "t3402_s"),
    (BodyKind::RedirectObserved, "source_net_type"),
    (BodyKind::RedirectObserved, "target_net_type"),
    (BodyKind::RedirectObserved, "pre_security"),
    (BodyKind::RedirectObserved, "kind"),
    (BodyKind::RedirectObserved, "release_reason"),
    (BodyKind::PagingObserved, "net_type"),
    (BodyKind::PagingObserved, "id_type"),
    (BodyKind::PagingObserved, "matched_self"),
    (BodyKind::PagingObserved, "followed_by"),
    (BodyKind::PagingObserved, "aggregate_count"),
    (BodyKind::PagingObserved, "no_dds"),
    (BodyKind::RegistrationState, "state"),
    (BodyKind::RegistrationState, "net_type"),
    (BodyKind::RegistrationState, "plmn_mcc"),
    (BodyKind::RegistrationState, "plmn_mnc"),
    (BodyKind::RegistrationState, "roaming"),
    (BodyKind::RegistrationState, "sim_present"),
    (BodyKind::RegistrationState, "data_registered"),
    (BodyKind::RegistrationState, "duration_in_prev_ms"),
    (BodyKind::RegistrationState, "detach_cause"),
    (BodyKind::NasProcedureObserved, "procedure"),
    (BodyKind::NasProcedureObserved, "net_type"),
    (BodyKind::NasProcedureObserved, "layer"),
    (BodyKind::NasProcedureObserved, "protected"),
    (BodyKind::NasProcedureObserved, "auth_failure_cause"),
    (BodyKind::NasProcedureObserved, "new_temp_id_assigned"),
    (BodyKind::NasProcedureObserved, "paging_triggered"),
    (BodyKind::NasProcedureObserved, "sor_result"),
    (BodyKind::RrcEventObserved, "kind"),
    (BodyKind::RrcEventObserved, "net_type"),
    (BodyKind::RrcEventObserved, "pre_security"),
    (BodyKind::RrcEventObserved, "include_location_info"),
    (BodyKind::RrcEventObserved, "release_reason"),
];

/// Writes `value` into field `name` of `body`. Returns false, and changes nothing, when the
/// body has no such field or the value has the wrong type. The loader checks types first, so a
/// false return means a bug, never bad input.
pub fn apply(body: &mut normalized_event::Body, name: &str, value: &FieldValue) -> bool {
    use FieldValue as V;
    use normalized_event::Body;
    match body {
        Body::NetTypeChanged(b) => match (name, value) {
            ("from_net_type", V::Enum(v)) => b.from_net_type = *v,
            ("to_net_type", V::Enum(v)) => b.to_net_type = *v,
            ("reason", V::Enum(v)) => b.reason = *v,
            ("domain", V::Enum(v)) => b.domain = *v,
            _ => return false,
        },
        Body::IdentityRequested(b) => match (name, value) {
            ("identity_type", V::Enum(v)) => b.identity_type = *v,
            ("protected", V::Bool(v)) => b.protected = *v,
            ("security_state", V::Enum(v)) => b.security_state = *v,
            ("net_type", V::Enum(v)) => b.net_type = *v,
            ("layer", V::Enum(v)) => b.layer = *v,
            ("procedure_context", V::Enum(v)) => b.procedure_context = *v,
            ("responded", V::Bool(v)) => b.responded = *v,
            ("suci_scheme_id", V::Int(v)) => match u32::try_from(*v) {
                Ok(v) => b.suci_scheme_id = Some(v),
                Err(_) => return false,
            },
            ("suci_len", V::Int(v)) => match u32::try_from(*v) {
                Ok(v) => b.suci_len = Some(v),
                Err(_) => return false,
            },
            _ => return false,
        },
        Body::SecurityModeObserved(b) => match (name, value) {
            ("layer", V::Enum(v)) => b.layer = *v,
            ("net_type", V::Enum(v)) => b.net_type = *v,
            ("enc_alg", V::Enum(v)) => b.enc_alg = *v,
            ("int_alg", V::Enum(v)) => b.int_alg = *v,
            ("ciphering_on", V::Bool(v)) => b.ciphering_on = Some(*v),
            ("cs_domain", V::Bool(v)) => b.cs_domain = *v,
            ("accepted", V::Bool(v)) => b.accepted = *v,
            ("imeisv_requested", V::Bool(v)) => b.imeisv_requested = *v,
            ("aka_completed", V::Bool(v)) => b.aka_completed = Some(*v),
            ("anomaly", V::Enum(v)) => b.anomaly = *v,
            ("emergency_bearer", V::Bool(v)) => b.emergency_bearer = *v,
            _ => return false,
        },
        Body::RejectReceived(b) => match (name, value) {
            ("procedure", V::Enum(v)) => b.procedure = *v,
            ("cause", V::Int(v)) => match u32::try_from(*v) {
                Ok(v) => b.cause = v,
                Err(_) => return false,
            },
            ("protected", V::Bool(v)) => b.protected = *v,
            ("net_type", V::Enum(v)) => b.net_type = *v,
            ("reattach_required", V::Bool(v)) => b.reattach_required = Some(*v),
            ("t3402_s", V::Int(v)) => match u32::try_from(*v) {
                Ok(v) => b.t3402_s = Some(v),
                Err(_) => return false,
            },
            _ => return false,
        },
        Body::RedirectObserved(b) => match (name, value) {
            ("source_net_type", V::Enum(v)) => b.source_net_type = *v,
            ("target_net_type", V::Enum(v)) => b.target_net_type = *v,
            ("pre_security", V::Bool(v)) => b.pre_security = *v,
            ("kind", V::Enum(v)) => b.kind = *v,
            ("release_reason", V::Int(v)) => match u32::try_from(*v) {
                Ok(v) => b.release_reason = Some(v),
                Err(_) => return false,
            },
            _ => return false,
        },
        Body::PagingObserved(b) => match (name, value) {
            ("net_type", V::Enum(v)) => b.net_type = *v,
            ("id_type", V::Enum(v)) => b.id_type = *v,
            ("matched_self", V::Bool(v)) => b.matched_self = *v,
            ("followed_by", V::Enum(v)) => b.followed_by = *v,
            ("aggregate_count", V::Int(v)) => match u32::try_from(*v) {
                Ok(v) => b.aggregate_count = Some(v),
                Err(_) => return false,
            },
            ("no_dds", V::Bool(v)) => b.no_dds = Some(*v),
            _ => return false,
        },
        Body::RegistrationState(b) => match (name, value) {
            ("state", V::Enum(v)) => b.state = *v,
            ("net_type", V::Enum(v)) => b.net_type = *v,
            ("plmn_mcc", V::Str(v)) => b.plmn_mcc.clone_from(v),
            ("plmn_mnc", V::Str(v)) => b.plmn_mnc.clone_from(v),
            ("roaming", V::Bool(v)) => b.roaming = *v,
            ("sim_present", V::Bool(v)) => b.sim_present = *v,
            ("data_registered", V::Bool(v)) => b.data_registered = *v,
            ("duration_in_prev_ms", V::Int(v)) => b.duration_in_prev_ms = *v,
            ("detach_cause", V::Int(v)) => match u32::try_from(*v) {
                Ok(v) => b.detach_cause = Some(v),
                Err(_) => return false,
            },
            _ => return false,
        },
        Body::NasProcedureObserved(b) => match (name, value) {
            ("procedure", V::Enum(v)) => b.procedure = *v,
            ("net_type", V::Enum(v)) => b.net_type = *v,
            ("layer", V::Enum(v)) => b.layer = *v,
            ("protected", V::Bool(v)) => b.protected = *v,
            ("auth_failure_cause", V::Enum(v)) => b.auth_failure_cause = *v,
            ("new_temp_id_assigned", V::Bool(v)) => b.new_temp_id_assigned = Some(*v),
            ("paging_triggered", V::Bool(v)) => b.paging_triggered = Some(*v),
            ("sor_result", V::Enum(v)) => b.sor_result = Some(*v),
            _ => return false,
        },
        Body::RrcEventObserved(b) => match (name, value) {
            ("kind", V::Enum(v)) => b.kind = *v,
            ("net_type", V::Enum(v)) => b.net_type = *v,
            ("pre_security", V::Bool(v)) => b.pre_security = *v,
            ("include_location_info", V::Bool(v)) => b.include_location_info = Some(*v),
            ("release_reason", V::Int(v)) => match u32::try_from(*v) {
                Ok(v) => b.release_reason = Some(v),
                Err(_) => return false,
            },
            _ => return false,
        },
        Body::GenericEvent(b) => match (name, value) {
            ("type", V::Str(v)) => b.r#type.clone_from(v),
            ("fields", V::Entries(entries)) => {
                for (key, text) in entries {
                    b.fields.insert(key.clone(), text.clone());
                }
            }
            ("type" | "fields", _) => return false,
            (_, V::Str(v)) => {
                b.fields.insert(name.to_owned(), v.clone());
            }
            _ => return false,
        },
        _ => return false,
    }
    true
}

package dev.nightjar.mast.detection.analyzers.sim_invalid_lockout

/**
 * The descriptor of this analyzer, the same as `assets/analyzers/sim-invalid-lockout.yaml` without the comment
 * lines. The analyzer cannot read its asset, so it keeps this copy. A unit test checks that both
 * decode to the same descriptor.
 */
internal object SimInvalidLockoutDescriptor {
    const val YAML: String = """
id: sim_invalid_lockout
version: 5
feature_id: sim_invalid_lockout
kind: sequence
implementation: kotlin:dev.nightjar.mast.detection.analyzers.sim_invalid_lockout.SimInvalidLockoutAnalyzer
requires:
  all: [obs.reg.state, obs.cell.signal, ctx.journal]
optional: [obs.nas.reject]
unavailable:
  - state: unavailable
    reason: "@string/sim_invalid_lockout_unavailable_no_source"
  - state: needs_permission
    reason: "@string/sim_invalid_lockout_unavailable_permission"
  - state: degraded
    reason: "@string/sim_invalid_lockout_unavailable_reduced"
  - state: unverified
    reason: "@string/sim_invalid_lockout_unavailable_unverified"
min_install_level: L1
tiers: [T1, T2, T3, T4, T5]
states: [idle, sim_invalid_reject, other_reject, locked_out]
transitions:
  - { from: idle, on: RejectReceived, if: "!event.protected && (event.cause == 3 || event.cause == 6 || event.cause == 7 || event.cause == 8)", to: sim_invalid_reject }
  - { from: idle, on: RejectReceived, if: "!event.protected && event.cause != 3 && event.cause != 6 && event.cause != 7 && event.cause != 8", to: other_reject }
  - { from: sim_invalid_reject, on: RegistrationState, if: "(event.state == DENIED || event.state == LIMITED_SERVICE || event.state == EMERGENCY_ONLY) && !seen(SimChanged, 60s) && !seen(RadioPowerChanged, 60s) && !seen(EnforcementEvent, 60s)", emit: { reason: sim_invalid_after_reject, severity: HIGH }, to: locked_out }
  - { from: other_reject, on: RegistrationState, if: "(event.state == DENIED || event.state == LIMITED_SERVICE || event.state == EMERGENCY_ONLY) && !seen(SimChanged, 60s) && !seen(RadioPowerChanged, 60s) && !seen(EnforcementEvent, 60s)", emit: { reason: denied_after_reject, severity: LOW }, to: locked_out }
  - { from: sim_invalid_reject, after: 60s, to: idle }
  - { from: other_reject, after: 60s, to: idle }
  - { from: sim_invalid_reject, on: SimChanged, to: idle }
  - { from: other_reject, on: SimChanged, to: idle }
  - { from: sim_invalid_reject, on: RadioPowerChanged, to: idle }
  - { from: other_reject, on: RadioPowerChanged, to: idle }
  - { from: sim_invalid_reject, on: EnforcementEvent, to: idle }
  - { from: other_reject, on: EnforcementEvent, to: idle }
  - { from: locked_out, on: RegistrationState, if: "event.state == REGISTERED_HOME || event.state == REGISTERED_ROAMING", to: idle }
  - { from: locked_out, on: SimChanged, to: idle }
consumes: [RejectReceived, RegistrationState, CellObserved, SimChanged, RadioPowerChanged, EnforcementEvent]
min_confidence: MEDIUM
default_enabled: true
quiet_during_emergency_call: true
severity_out: [HIGH, LOW]
signals:
  - { key: sim_invalid_after_reject, raw: HIGH, class: MEDIUM, incident_type: LOCKED_OUT }
  - { key: denied_after_reject, raw: LOW, class: WEAK, incident_type: LOCKED_OUT }
gates: [attach_window, roaming_foreign_plmn, second_sim_witness]
fp_note: "@string/sim_invalid_lockout_fp_note"
strings:
  title: "@string/sim_invalid_lockout_title"
  summary: "@string/sim_invalid_lockout_summary"
  innocentCauses: ["@string/sim_invalid_lockout_innocent_1", "@string/sim_invalid_lockout_innocent_2"]
  whatToDo: ["@string/sim_invalid_lockout_todo_1", "@string/sim_invalid_lockout_todo_2"]
  learnMore: "@string/sim_invalid_lockout_learn_more"
sources:
  - ref: "3GPP TS 24.301, EMM cause values and the handling of reject messages without integrity protection"
    url: "https://www.3gpp.org/ftp/Specs/archive/24_series/24.301/"
  - ref: "3GPP TS 24.008, mobility management cause values"
    url: "https://www.3gpp.org/ftp/Specs/archive/24_series/24.008/"
  - ref: "Shaik et al., Practical attacks against privacy and availability in 4G/LTE mobile communication systems"
    url: "https://arxiv.org/abs/1510.07563"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "The analyzer is quiet during an emergency call (quiet_during_emergency_call). It no longer needs the emergency context or the emergency session gate. Detection logic otherwise unchanged. The analyzer gives no time deadline." }
  - { version: 4, date: "2026-12-05", change: "The reason denied_reject_not_seen is removed: a missing reject event is not a lockout, so it gives no finding." }
  - { version: 5, date: "2026-12-11", change: "A number conversion with no effect is removed. Detection logic unchanged." }
budget_ms: 2
"""
}

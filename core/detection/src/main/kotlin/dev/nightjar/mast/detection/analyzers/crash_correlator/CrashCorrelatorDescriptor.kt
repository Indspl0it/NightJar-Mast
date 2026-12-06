package dev.nightjar.mast.detection.analyzers.crash_correlator

/**
 * The descriptor of the crash correlator, the same as `assets/analyzers/crash-correlator.yaml`
 * without the comments. The analyzer cannot read its asset, so it keeps this copy. A unit test
 * checks that both decode to the same descriptor.
 */
internal object CrashCorrelatorDescriptor {
    const val YAML: String = """
id: crash_correlator
version: 4
feature_id: crash_correlator
kind: health
implementation: kotlin:dev.nightjar.mast.detection.analyzers.crash_correlator.CrashCorrelatorAnalyzer
requires:
  all: [obs.cell.serving, ctx.journal]
  any: [obs.modem.remoteproc, obs.modem.crash_ring, obs.modem.devcoredump, obs.process.crash]
optional:
  - obs.nas.reject
  - obs.nas.identity_request
  - obs.rrc.security_mode
  - obs.call.precise_state
  - obs.sim.identity
  - obs.modem.build
consumes:
  - ModemCrash
  - ProcessCrash
  - CellObserved
  - RrcEventObserved
  - NasProcedureObserved
  - RejectReceived
  - IdentityRequested
  - SecurityModeObserved
  - CallStateChanged
  - ImsStatus
  - SimChanged
  - ModemBuildInfo
  - EnforcementEvent
min_confidence: MEDIUM
default_enabled: true
tiers: [T1, T2, T3, T4, T5]
min_install_level: L1
severity_out: [HIGH, LOW, INFO]
signals:
  - { key: modem_restart, raw: LOW, class: MEDIUM, incident_type: MODEM_CRASHED }
  - { key: modem_restart_repeat_same_cell, raw: LOW, class: MEDIUM, incident_type: MODEM_CRASHED }
  - { key: telephony_app_crash, raw: LOW, class: MEDIUM, incident_type: MODEM_CRASHED }
  - { key: restart_rate_high, raw: HIGH, class: MEDIUM, incident_type: MODEM_CRASHED }
  - { key: restart_self, raw: INFO, class: CORROBORATION, incident_type: MODEM_CRASHED }
  - { key: restart_after_update, raw: INFO, class: CORROBORATION, incident_type: MODEM_CRASHED }
  - { key: restart_unseen, raw: INFO, class: CORROBORATION, incident_type: MODEM_CRASHED }
gates: []
unavailable:
  - { state: unavailable, reason: "@string/crash_correlator_unavailable_unsupported" }
  - { state: needs_install, reason: "@string/crash_correlator_unavailable_needs_install" }
  - { state: degraded, reason: "@string/crash_correlator_na_tier" }
strings:
  title: "@string/crash_correlator_title"
  summary: "@string/crash_correlator_summary"
  innocentCauses:
    - "@string/crash_correlator_innocent_bug"
    - "@string/crash_correlator_innocent_update"
    - "@string/crash_correlator_innocent_heat"
  whatToDo:
    - "@string/crash_correlator_todo_avoid"
    - "@string/crash_correlator_todo_update"
    - "@string/crash_correlator_todo_report"
fp_note: "@string/crash_correlator_fp_note"
sources:
  - ref: "Linux remoteproc sysfs state interface and devcoredump uevents"
  - ref: "Android DropBox crash entries for system apps"
  - ref: "Android event log process lines (am_crash, am_anr, am_proc_died) for crashes and kills"
  - ref: "Research on baseband attacks: a malformed message from a fake tower can crash the modem"
changelog:
  - { version: 1, date: "2026-11-23", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "A second restart on the same cell in 24 hours is Low (it was High): the same cell is often the home cell. The modem crash detector is merged into this one." }
  - { version: 4, date: "2026-11-30", change: "A telephony app crash in the 30 s after a NightJar restart action (its start or end marker) gives only the restart_self info row. Other NightJar changes do not suppress it." }
"""
}

package dev.nightjar.mast.detection.analyzers.jamming

/**
 * The descriptor of the jamming analyzer, the same as `assets/analyzers/jamming.yaml` without the
 * comments. The analyzer cannot read its asset, so it keeps this copy. A unit test checks that both
 * decode to the same descriptor.
 */
internal object JammingDescriptor {
    const val YAML: String = """
id: jamming
version: 7
feature_id: jamming
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.jamming.JammingAnalyzer
requires:
  all: [obs.reg.state, obs.cell.signal, obs.cell.serving, obs.radio.power, ctx.journal]
optional: [obs.rrc.rlf, obs.sim.identity]
consumes: [RegistrationState, CellObserved, RrcEventObserved, RadioPowerChanged, EnforcementEvent, SimChanged, MonitoringGap]
min_confidence: MEDIUM
default_enabled: true
tiers: [T1, T2, T3, T4, T5]
min_install_level: L1
severity_out: [HIGH, LOW]
signals:
  - { key: rlf_burst, raw: LOW, class: MEDIUM, incident_type: SERVICE_DROPPED }
  - { key: sinr_collapse_high_rsrp, raw: LOW, class: CORROBORATION, incident_type: SERVICE_DROPPED }
  - { key: all_sims_lost_service_suspect_cell, raw: HIGH, class: CORROBORATION, incident_type: SERVICE_DROPPED }
gates: [coverage_hole, attach_window, second_sim_witness]
unavailable:
  - { state: unavailable, reason: "@string/jamming_unavailable_unsupported" }
  - { state: needs_install, reason: "@string/jamming_unavailable_needs_install" }
  - { state: needs_permission, reason: "@string/jamming_unavailable_needs_permission" }
  - { state: unverified, reason: "@string/jamming_unavailable_unverified" }
  - { state: degraded, reason: "@string/jamming_na_tier" }
strings:
  title: "@string/jamming_title"
  summary: "@string/jamming_summary"
  innocentCauses: ["@string/jamming_innocent_outage", "@string/jamming_innocent_building"]
  whatToDo: ["@string/jamming_todo_move", "@string/jamming_todo_emergency"]
  learnMore: "@string/jamming_learn_more"
fp_note: "@string/jamming_fp_note"
sources:
  - ref: "Public reports of mobile service jamming around a fake base station in a busy shopping district"
  - ref: "3GPP TS 36.331 and TS 38.331, radio link failure"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-27", change: "A SIM change, a monitoring gap (for example a modem restart) and a registration record with no SIM present no longer give a loss of service finding." }
  - { version: 4, date: "2026-11-29", change: "The last reason is renamed from a name with the word emergency to all_sims_lost_service_suspect_cell. The logic is unchanged." }
  - { version: 5, date: "2026-11-30", change: "A 2G or 3G serving cell clears the LTE and NR signal samples, so an old good LTE history no longer explains a loss after a move to 2G or 3G." }
  - { version: 6, date: "2026-12-05", change: "The reason no_service_good_signal is removed: the deregistration analyzer reports a single SIM that lost service, with a 60 s minimum and the other SIM also without service. The reason sinr_collapse_high_rsrp is now corroboration and never raises a verdict alone." }
  - { version: 7, date: "2026-12-05", change: "The reason all_sims_lost_service_suspect_cell needs 60 s without service on every SIM instead of 15 s, and is now corroboration: it supports the deregistration analyzer and never opens an incident alone." }
budget_ms: 2
"""
}

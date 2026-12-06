package dev.nightjar.mast.detection.analyzers.location_mismatch

/**
 * The descriptor of this analyzer, the same as `assets/analyzers/location-mismatch.yaml` without
 * the comment lines. The analyzer cannot read its asset, so it keeps this copy. A unit test checks
 * that both decode to the same descriptor.
 */
internal object LocationMismatchDescriptor {
    const val YAML: String = """
id: location_mismatch
version: 3
feature_id: location_mismatch
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.location_mismatch.LocationMismatchAnalyzer
requires:
  all: [obs.loc.position]
optional: [obs.cell.serving, data.cell_history, obs.loc.nfw]
consumes: [CellObserved, PositionObserved, RadioPowerChanged, LocationRequest]
min_confidence: LOW
default_enabled: true
tiers: [T1, T2, T3, T4, T5]
min_install_level: L1
severity_out: [LOW, INFO]
signals:
  - key: far_from_prior
    raw: LOW
    class: WEAK
    incident_type: UNTRUSTED_TOWER
    gates: [roaming_foreign_plmn]
    strings: { title: "@string/location_mismatch_far_title", summary: "@string/location_mismatch_far_summary" }
  - key: impossible_speed
    raw: LOW
    class: WEAK
    incident_type: UNTRUSTED_TOWER
    gates: [roaming_foreign_plmn]
    strings: { title: "@string/location_mismatch_speed_title", summary: "@string/location_mismatch_speed_summary" }
  - key: position_disagreement
    raw: INFO
    class: WEAK
    incident_type: LOCATION_REQUESTED
    gates: []
    quiet_during_emergency_call: true
    strings: { title: "@string/location_mismatch_position_title", summary: "@string/location_mismatch_position_summary" }
  - key: nfw_position_context
    raw: INFO
    class: WEAK
    incident_type: LOCATION_REQUESTED
    gates: []
    quiet_during_emergency_call: true
    strings: { title: "@string/location_mismatch_nfw_title", summary: "@string/location_mismatch_nfw_summary" }
gates: []
unavailable:
  - { state: unavailable, reason: "@string/location_mismatch_unavailable_data" }
  - { state: needs_install, reason: "@string/location_mismatch_unavailable_needs_install" }
  - { state: needs_permission, reason: "@string/location_mismatch_unavailable_permission" }
  - { state: unverified, reason: "@string/location_mismatch_unavailable_unverified" }
  - { state: degraded, reason: "@string/location_mismatch_unavailable_degraded" }
strings:
  title: "@string/location_mismatch_title"
  summary: "@string/location_mismatch_summary"
  innocentCauses:
    - "@string/location_mismatch_innocent_old_record"
    - "@string/location_mismatch_innocent_moved"
    - "@string/location_mismatch_innocent_indoor"
  whatToDo:
    - "@string/location_mismatch_todo_alone"
    - "@string/location_mismatch_todo_other_alerts"
    - "@string/location_mismatch_todo_check"
    - "@string/location_mismatch_todo_deny"
  learnMore: "@string/location_mismatch_learn_more"
fp_note: "@string/location_mismatch_fp_note"
sources:
  - ref: "EFF Crocodile Hunter: a missing tower record is neither a pass nor a fail"
    url: "https://github.com/EFForg/crocodilehunter"
  - ref: "Research on spoofed positioning reference signals from fake base stations"
  - ref: "3GPP TS 37.355, LTE positioning protocol"
changelog:
  - { version: 1, date: "2026-11-28", change: "The location-inconsistent cell check and the positioning disagreement check are one check with one switch. The reasons and the detection logic are unchanged." }
  - { version: 2, date: "2026-11-30", change: "The places learned by the tower check now stay after a restart of the phone. The reasons and the detection logic are unchanged." }
  - { version: 3, date: "2026-12-05", change: "The places and the age of the last report of each place stay after a lane reset, so a reported place does not report again after a gap. The reasons and the detection logic are unchanged." }
budget_ms: 4
"""
}

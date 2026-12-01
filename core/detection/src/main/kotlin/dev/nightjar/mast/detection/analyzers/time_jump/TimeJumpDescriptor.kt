package dev.nightjar.mast.detection.analyzers.time_jump

/**
 * The descriptor of this analyzer, the same as `assets/analyzers/time-jump.yaml` without the
 * comment lines. The analyzer cannot read its asset, so it keeps this copy. A unit test checks
 * that both decode to the same descriptor.
 */
internal object TimeJumpDescriptor {
    const val YAML: String = """
id: time_jump
version: 1
feature_id: nitz_jump
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.time_jump.TimeJumpAnalyzer
requires:
  all: [obs.time.nitz]
optional: [obs.cell.serving, obs.loc.position]
min_install_level: L1
tiers: [T1, T2, T3, T4, T5]
consumes: [CellObserved, NetworkTimeObserved, PositionObserved]
min_confidence: MEDIUM
default_enabled: true
severity_out: [LOW]
signals:
  - { key: nitz_odd, raw: LOW, class: WEAK, incident_type: UNTRUSTED_TOWER }
gates: []
strings:
  title: "@string/time_jump_title"
  summary: "@string/time_jump_summary"
  innocentCauses:
    - "@string/time_jump_innocent_operator"
  whatToDo:
    - "@string/time_jump_todo_none"
unavailable:
  - { state: unavailable, reason: "@string/time_jump_unavailable_data" }
  - { state: degraded, reason: "@string/time_jump_unavailable_degraded" }
sources:
  - ref: "3GPP TS 22.042, network identity and time zone (NITZ)"
  - ref: "3GPP TS 24.008, MM INFORMATION, network time and time zone"
  - ref: "3GPP TS 24.301, EMM INFORMATION, network time and time zone"
  - ref: "IANA time zone database and ITU-T E.212 country codes"
changelog:
  - { version: 1, date: "2026-11-30", change: "First version. The odd network time reason moves here from the network name detector with the same findings." }
"""
}

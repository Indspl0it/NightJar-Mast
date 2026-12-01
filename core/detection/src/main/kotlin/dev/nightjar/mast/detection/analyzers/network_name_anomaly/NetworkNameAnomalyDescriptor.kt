package dev.nightjar.mast.detection.analyzers.network_name_anomaly

/**
 * The descriptor of this analyzer, the same as `assets/analyzers/network-name-anomaly.yaml`
 * without the comment lines. The analyzer cannot read its asset, so it keeps this copy. A unit
 * test checks that both decode to the same descriptor.
 */
internal object NetworkNameAnomalyDescriptor {
    const val YAML: String = """
id: network_name_anomaly
version: 5
feature_id: network_name_anomaly
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.network_name_anomaly.NetworkNameAnomalyAnalyzer
requires:
  all: [obs.netname]
optional: [obs.time.nitz]
min_install_level: L1
tiers: [T1, T2, T3, T4, T5]
consumes: [CellObserved, NetworkTimeObserved]
min_confidence: MEDIUM
default_enabled: true
severity_out: [LOW]
signals:
  - { key: network_name_malformed, raw: LOW, class: MEDIUM, incident_type: UNTRUSTED_TOWER }
gates: []
strings:
  title: "@string/network_name_anomaly_title"
  summary: "@string/network_name_anomaly_summary"
  innocentCauses:
    - "@string/network_name_anomaly_innocent_operator"
  whatToDo:
    - "@string/network_name_anomaly_todo_update"
    - "@string/network_name_anomaly_todo_avoid"
unavailable:
  - { state: unavailable, reason: "@string/network_name_anomaly_unavailable_phone" }
  - { state: unverified, reason: "@string/network_name_anomaly_unavailable_unverified" }
  - { state: degraded, reason: "@string/network_name_anomaly_unavailable_degraded" }
sources:
  - ref: "3GPP TS 24.008, network name information element (full and short name, coding scheme)"
  - ref: "BaseBridge: remote code execution in the modem through an overlong LTE network name"
  - ref: "Modem message strings of the reference phone: PLMN_NAME lines with SPN and short name lengths and encoding"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-23", change: "An absent time zone offset is kept apart from an offset of 0. A sent offset of 0 is checked against the country." }
  - { version: 3, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 4, date: "2026-11-29", change: "The new name for a known network reason is removed: operators change names, and the finding gave the user nothing to do." }
  - { version: 5, date: "2026-11-30", change: "The odd network time reason moves to the time-jump analyzer with the same findings. This analyzer checks only names." }
"""
}

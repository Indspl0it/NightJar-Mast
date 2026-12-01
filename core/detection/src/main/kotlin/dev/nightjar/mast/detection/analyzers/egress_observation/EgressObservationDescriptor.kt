package dev.nightjar.mast.detection.analyzers.egress_observation

/**
 * The descriptor of the egress observation analyzer, the same as `assets/analyzers/egress-observation.yaml` without the
 * comments. The analyzer cannot read its asset, so it keeps this copy. A unit test checks that
 * both decode to the same descriptor.
 */
internal object EgressObservationDescriptor {
    const val YAML: String = """
id: egress_observation
version: 3
feature_id: carrier_remote_mgmt_log
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.egress_observation.EgressObservationAnalyzer
requires: { all: [obs.egress.nflog, obs.fw.package_permissions] }
consumes: [EgressObserved, CarrierPrivilegeObserved]
min_confidence: MEDIUM
default_enabled: true
tiers: [T1, T2, T3, T4, T5]
min_install_level: L2
severity_out: [INFO]
signals:
  - { key: egress_seen, raw: INFO, class: CORROBORATION, incident_type: INFO_ONLY }
gates: []
unavailable:
  - { state: needs_install, reason: "@string/egress_observation_unavailable_l2" }
  - { state: unverified, reason: "@string/egress_observation_unavailable_unverified" }
strings:
  title: "@string/egress_observation_title"
  summary: "@string/egress_observation_summary"
  innocentCauses: ["@string/egress_observation_innocent_1"]
  whatToDo: ["@string/egress_observation_todo_1"]
  learnMore: "@string/egress_observation_learn_more"
fp_note: "@string/egress_observation_fp_note"
sources:
  - ref: "Linux netfilter NFLOG target"
  - ref: "Android READ_PRIVILEGED_PHONE_STATE permission and carrier privileges"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "The analyzer gives no time deadline, because only an event can change its state. Detection logic unchanged. The analyzer follows the switch of the carrier remote management log." }
"""
}

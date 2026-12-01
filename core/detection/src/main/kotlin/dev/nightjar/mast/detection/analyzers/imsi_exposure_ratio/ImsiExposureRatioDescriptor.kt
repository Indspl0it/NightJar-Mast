package dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio

/**
 * The descriptor of the identity exposure ratio analyzer, the same as
 * `assets/analyzers/imsi-exposure-ratio.yaml` without the comments. The analyzer cannot read its
 * asset, so it keeps this copy. A unit test checks that both decode to the same descriptor.
 */
internal object ImsiExposureRatioDescriptor {
    const val YAML: String = """
id: imsi_exposure_ratio
version: 4
feature_id: identity_request
kind: rate
implementation: kotlin:dev.nightjar.mast.detection.analyzers.imsi_exposure_ratio.ImsiExposureRatioAnalyzer
requires: { all: [obs.nas.identity_request, obs.nas.reject, obs.meta.rrc_nas] }
consumes: [IdentityRequested, RejectReceived, RrcEventObserved, EncryptedLogMeta, RegistrationState, SimChanged, MonitoringGap]
min_confidence: MEDIUM
default_enabled: true
tiers: [T1, T2, T3]
min_install_level: L1
severity_out: [INFO, LOW]
metric: identity_exposure_per_connection
baseline: identity_exposure_per_connection
test: binomial
threshold: 0.05
signals:
  - { key: identity_exposure_ratio, raw: LOW, class: MEDIUM, incident_type: SIM_ID_REQUESTED, baseline_rate: true }
gates: [attach_window, roaming_foreign_plmn]
unavailable:
  - { state: unavailable, reason: "@string/imsi_exposure_ratio_unavailable_data" }
  - { state: unverified, reason: "@string/imsi_exposure_ratio_unavailable_unverified" }
strings:
  title: "@string/imsi_exposure_ratio_title"
  summary: "@string/imsi_exposure_ratio_summary"
  innocentCauses:
    - "@string/imsi_exposure_ratio_innocent_1"
    - "@string/imsi_exposure_ratio_innocent_2"
  whatToDo:
    - "@string/imsi_exposure_ratio_todo_1"
sources:
  - ref: "Marlin: identity exposures per connection, with a baseline median of about 2 to 2.8 percent of LTE connections"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "The test runs at the start of each new hour, so the analyzer gives a time deadline. A header event now counts all frames of its length, not one. The analyzer follows the identity request switch." }
  - { version: 4, date: "2026-11-30", change: "Log code and uplink header length now come from chipset and profile data; detection logic unchanged." }
"""
}

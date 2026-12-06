package dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log

/**
 * The descriptor of this analyzer, the same as `assets/analyzers/carrier-remote-mgmt-log.yaml`
 * without the comment lines. The analyzer cannot read its asset, so it keeps this copy. A unit test
 * checks that both decode to the same descriptor.
 */
internal object CarrierRemoteMgmtLogDescriptor {
    const val YAML: String = """
id: carrier_remote_mgmt_log
version: 6
feature_id: carrier_remote_mgmt_log
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.carrier_remote_mgmt_log.CarrierRemoteMgmtLogAnalyzer
requires:
  all: [obs.carrier.mgmt]
optional: [obs.ims.registration]
min_install_level: L1
tiers: [T1, T2, T3, T4, T5]
consumes: [CarrierMgmtSession, ImsStatus]
min_confidence: MEDIUM
default_enabled: true
severity_out: [LOW, INFO]
signals:
  - { key: carrier_config_changed, raw: INFO, class: WEAK, incident_type: SIM_COMMAND }
  - { key: oma_dm_session, raw: INFO, class: WEAK, incident_type: SIM_COMMAND }
  - { key: rcs_reprovision_untrusted, raw: LOW, class: WEAK, incident_type: SIM_COMMAND }
gates: []
strings:
  title: "@string/carrier_remote_mgmt_log_title"
  summary: "@string/carrier_remote_mgmt_log_summary"
  innocentCauses:
    - "@string/carrier_remote_mgmt_log_innocent_normal"
  whatToDo:
    - "@string/carrier_remote_mgmt_log_todo_review"
unavailable:
  - { state: unavailable, reason: "@string/carrier_remote_mgmt_log_unavailable_phone" }
  - { state: unverified, reason: "@string/carrier_remote_mgmt_log_unavailable_unverified" }
sources:
  - ref: "Android CarrierConfigManager and ACTION_CARRIER_CONFIG_CHANGED"
  - ref: "OMA device management and GSMA RCS auto-configuration"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-23", change: "A carrier config push row keeps each changed key as a tag. The values stay in the event." }
  - { version: 3, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 4, date: "2026-11-29", change: "The analyzer gives no time deadline, because only an event can change its state. Detection logic unchanged." }
  - { version: 5, date: "2026-12-05", change: "The cleartext HTTP reason is removed, with the system traffic input that fed it." }
  - { version: 6, date: "2026-12-05", change: "The de-duplication of rows stays after a lane reset and after a restart of the phone. The reasons and the detection logic are unchanged." }
"""
}

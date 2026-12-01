package dev.nightjar.mast.detection.analyzers.session_cipher_log

/**
 * The descriptor of the session cipher logger, the same as
 * `assets/analyzers/session-cipher-log.yaml` without the comments. The analyzer cannot read its
 * asset, so it keeps this copy. A unit test checks that both decode to the same descriptor.
 */
internal object SessionCipherLogDescriptor {
    const val YAML: String = """
id: session_cipher_log
version: 4
feature_id: session_cipher_log
kind: signature
implementation: kotlin:dev.nightjar.mast.detection.analyzers.session_cipher_log.SessionCipherLogAnalyzer
requires:
  any: [obs.rrc.security_mode, obs.nas.security_mode, obs.nas.cipher_alg, obs.gsm.cipher_state, obs.hal3.security_algorithms]
optional: [obs.ota.plaintext, obs.cell.serving]
min_install_level: L1
tiers: [T1, T2, T3, T4]
consumes: [SecurityModeObserved, CellObserved]
min_confidence: MEDIUM
default_enabled: true
severity_out: [INFO]
signals:
  - key: session_logged
    raw: INFO
    class: WEAK
    incident_type: INFO_ONLY
    gates: []
    quiet_during_emergency_call: true
    strings:
      title: "@string/session_cipher_log_session_title"
      summary: "@string/session_cipher_log_session_summary"
gates: []
strings:
  title: "@string/session_cipher_log_title"
  summary: "@string/session_cipher_log_summary_plain"
  innocentCauses:
    - "@string/session_cipher_log_innocent_emergency"
    - "@string/session_cipher_log_innocent_network"
  whatToDo:
    - "@string/session_cipher_log_todo_lockdown"
    - "@string/session_cipher_log_todo_avoid"
  learnMore: "@string/session_cipher_log_learn_more"
fp_note: "@string/session_cipher_log_fp_note"
unavailable:
  - { state: unavailable, reason: "@string/session_cipher_log_na_tier" }
  - { state: unverified, reason: "@string/session_cipher_log_na_unverified" }
  - { state: degraded, reason: "@string/session_cipher_log_na_5g_alg" }
sources:
  - ref: "3GPP TS 33.401 and TS 33.501, security mode command and the algorithms EEA0 to EEA3, NEA0 to NEA3, EIA0 and NIA0"
  - ref: "3GPP TS 44.018, GSM ciphering mode command and the A5 algorithms"
  - ref: "Android IRadio securityAlgorithmsUpdated (radio HAL 3)"
  - ref: "Modem log research on the reference phone: LTE RRC algorithm lines, NAS cipher codes and the null-security refusal lines"
changelog:
  - { version: 1, date: "2026-11-24", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "The null cipher and weaker cipher reasons are removed: the null cipher and weaker 2G cipher detectors already report them. The detector is a history only: every security activation gives one information record." }
  - { version: 4, date: "2026-11-30", change: "EEA1, EEA2 and EEA3 (and NEA1, NEA2, NEA3) have the same rank for the best value of a network, as in the weaker 2G cipher detector." }
"""
}

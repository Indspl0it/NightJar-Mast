package dev.nightjar.mast.detection.analyzers.weaker_2g_cipher

/**
 * The descriptor of the weaker cipher analyzer, the same as `assets/analyzers/weaker-2g-cipher.yaml`
 * without the comments. The analyzer cannot read its asset, so it keeps this copy. A unit test
 * checks that both decode to the same descriptor.
 */
internal object Weaker2gCipherDescriptor {
    const val YAML: String = """
id: weaker_2g_cipher
version: 4
feature_id: weaker_2g_cipher
kind: signature
implementation: kotlin:dev.nightjar.mast.detection.analyzers.weaker_2g_cipher.Weaker2gCipherAnalyzer
requires:
  all: [data.cell_history]
  any: [obs.gsm.cipher_state, obs.rrc.security_mode]
optional: [obs.nas.cipher_alg, obs.cell.serving]
min_install_level: L1
tiers: [T1, T2, T3]
consumes: [SecurityModeObserved, CellObserved, EnforcementEvent]
min_confidence: LOW
default_enabled: true
quiet_during_emergency_call: true
severity_out: [LOW]
signals:
  - { key: weaker_2g_cipher, raw: LOW, class: MEDIUM, incident_type: ENCRYPTION_OFF }
  - { key: weaker_4g_cipher, raw: LOW, class: MEDIUM, incident_type: ENCRYPTION_OFF }
gates: [attach_window]
strings:
  title: "@string/weaker_2g_cipher_title"
  summary: "@string/weaker_2g_cipher_summary"
  innocentCauses:
    - "@string/weaker_2g_cipher_innocent_1"
  whatToDo:
    - "@string/weaker_2g_cipher_todo_1"
unavailable:
  - { state: unavailable, reason: "@string/weaker_2g_cipher_unavailable_logs" }
  - { state: unverified, reason: "@string/weaker_2g_cipher_unavailable_unverified" }
  - { state: degraded, reason: "@string/weaker_2g_cipher_unavailable_protected" }
sources:
  - ref: "3GPP TS 44.018, GSM ciphering mode command and the A5 algorithms"
  - ref: "3GPP TS 33.401, LTE ciphering algorithms EEA0 to EEA3"
  - ref: "Modem message strings of the reference phone: GSM ciphering on and off lines, LTE algorithm numbers and the internal cipher codes"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-27", change: "A 2G cipher is compared only when the serving cell is a GSM cell, so a call fallback from LTE no longer mixes the history of two cells." }
  - { version: 4, date: "2026-11-30", change: "EEA1, EEA2 and EEA3 have the same rank, so only EEA0 counts as a weaker 4G cipher." }
"""
}

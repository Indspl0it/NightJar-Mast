package dev.nightjar.mast.detection.analyzers.unciphered_call

/**
 * The descriptor of the unciphered call analyzer, the same as `assets/analyzers/unciphered-call.yaml`
 * without the comments. The analyzer cannot read its asset, so it keeps this copy. A unit test
 * checks that both decode to the same descriptor.
 */
internal object UncipheredCallDescriptor {
    const val YAML: String = """
id: unciphered_call
version: 1
feature_id: null_cipher
kind: signature
implementation: kotlin:dev.nightjar.mast.detection.analyzers.unciphered_call.UncipheredCallAnalyzer
requires:
  all: [obs.gsm.cipher_state]
min_install_level: L1
tiers: [T1, T2, T3]
consumes: [CallStateChanged, SecurityModeObserved, NetTypeChanged]
min_confidence: MEDIUM
default_enabled: true
quiet_during_emergency_call: true
severity_out: [HIGH]
signals:
  - { key: unencrypted_call, raw: HIGH, class: STRONG, incident_type: ENCRYPTION_OFF }
gates: []
strings:
  title: "@string/unciphered_call_title"
  summary: "@string/unciphered_call_summary"
  innocentCauses:
    - "@string/unciphered_call_innocent_1"
  whatToDo:
    - "@string/unciphered_call_todo_1"
    - "@string/unciphered_call_todo_2"
unavailable:
  - { state: unavailable, reason: "@string/unciphered_call_unavailable_source" }
  - { state: unverified, reason: "@string/unciphered_call_unavailable_unverified" }
sources:
  - ref: "3GPP TS 24.008 and TS 44.018, the ciphering mode procedure comes before the call set-up"
  - ref: "QMI NAS system information, GSM and WCDMA cipher domain (public NAS definition in libqmi)"
  - ref: "Lab run on the reference phone, 2026-12-02: the cipher domain shows the circuit-switched domain only during a location update or a call"
changelog:
  - { version: 1, date: "2026-12-02", change: "First version." }
"""
}

package dev.nightjar.mast.detection.analyzers.modem_client_audit

/**
 * The descriptor of the modem client audit analyzer, the same as `assets/analyzers/modem-client-audit.yaml` without
 * the comments. The analyzer cannot read its asset, so it keeps this copy. A unit test checks that
 * both decode to the same descriptor.
 */
internal object ModemClientAuditDescriptor {
    const val YAML: String = """
id: modem_client_audit
version: 3
feature_id: modem_client_audit
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.modem_client_audit.ModemClientAuditAnalyzer
requires:
  any: [obs.audit.modem_clients, obs.audit.ril_callers]
min_install_level: L1
tiers: [T1, T2, T3, T4, T5]
consumes: [ModemClientSeen]
min_confidence: MEDIUM
default_enabled: true
severity_out: [INFO]
signals:
  - { key: unexpected_modem_client, raw: INFO, class: WEAK, incident_type: DEVICE_INTEGRITY }
  - key: unexpected_ril_caller
    raw: INFO
    class: WEAK
    incident_type: DEVICE_INTEGRITY
    strings:
      title: "@string/modem_client_audit_ril_title"
      summary: "@string/modem_client_audit_ril_summary"
gates: []
unavailable:
  - { state: degraded, reason: "@string/modem_client_audit_na_lsposed" }
  - { state: unavailable, reason: "@string/modem_client_audit_na_tier" }
  - { state: needs_install, reason: "@string/modem_client_audit_unavailable_needs_install" }
  - { state: unverified, reason: "@string/modem_client_audit_unavailable_unverified" }
strings:
  title: "@string/modem_client_audit_title"
  summary: "@string/modem_client_audit_summary"
  innocentCauses: ["@string/modem_client_audit_innocent_tool"]
  whatToDo: ["@string/modem_client_audit_todo_review", "@string/modem_client_audit_todo_report"]
  learnMore: "@string/modem_client_audit_learn_more"
fp_note: "@string/modem_client_audit_fp_note"
sources:
  - ref: "Linux QRTR sockets (address family 42) and the Qualcomm DIAG and QMI device nodes"
  - ref: "Research on modem access from untrusted apps through the Qualcomm modem interface"
changelog:
  - { version: 1, date: "2026-11-24", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "The finding is an information row for the Device check list, no longer a strong alert: a phone with a generic profile has no full allow-list, so every vendor daemon looked like an intruder." }
"""
}

package dev.nightjar.mast.detection.analyzers.call_forwarding_watchdog

/**
 * The descriptor of this analyzer, the same as `assets/analyzers/call-forwarding-watchdog.yaml` without the comment
 * lines. The analyzer cannot read its asset, so it keeps this copy. A unit test checks that both
 * decode to the same descriptor.
 */
internal object CallForwardingWatchdogDescriptor {
    const val YAML: String = """
id: call_forwarding_watchdog
version: 3
feature_id: call_forwarding_watchdog
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.call_forwarding_watchdog.CallForwardingWatchdogAnalyzer
requires: { all: [obs.ss.forwarding_query, ctx.journal] }
optional: [obs.ims.registration]
consumes: [ForwardingState, EnforcementEvent, SimChanged]
min_confidence: LOW
default_enabled: true
quiet_during_emergency_call: true
tiers: [T1, T2, T3, T4, T5]
min_install_level: L1
severity_out: [HIGH, INFO]
signals:
  - { key: forwarding_changed, raw: HIGH, class: STRONG, incident_type: FORWARDING_CHANGED }
  - { key: forwarding_active_at_baseline, raw: INFO, class: WEAK, incident_type: FORWARDING_CHANGED }
  - { key: forwarding_changed_by_user, raw: INFO, class: WEAK, incident_type: FORWARDING_CHANGED }
gates: []
unavailable:
  - { state: unavailable, reason: "@string/call_forwarding_watchdog_unavailable_query" }
  - { state: needs_permission, reason: "@string/call_forwarding_watchdog_unavailable_permission" }
strings:
  title: "@string/call_forwarding_watchdog_title"
  summary: "@string/call_forwarding_watchdog_summary"
  innocentCauses:
    - "@string/call_forwarding_watchdog_innocent_1"
  whatToDo:
    - "@string/call_forwarding_watchdog_todo_1"
    - "@string/call_forwarding_watchdog_todo_2"
sources:
  - ref: "3GPP TS 24.082, call forwarding supplementary services"
  - ref: "3GPP TS 24.623, XCAP over the Ut interface for supplementary services"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "A forwarding change that the user made in the dialer or settings is an information row (it was no row). The Android source marks a change as made by the user when the screen is on." }
"""
}

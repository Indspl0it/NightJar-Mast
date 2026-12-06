package dev.nightjar.mast.detection.analyzers.sim_swap

/**
 * The descriptor of this analyzer, the same as `assets/analyzers/sim-swap.yaml` without the comment
 * lines. The analyzer cannot read its asset, so it keeps this copy. A unit test checks that both
 * decode to the same descriptor.
 */
internal object SimSwapDescriptor {
    const val YAML: String = """
id: sim_swap
version: 4
feature_id: sim_swap
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.sim_swap.SimSwapAnalyzer
requires:
  all: [obs.sim.identity, obs.esim.profiles]
optional: [obs.reg.state]
unavailable:
  - state: unavailable
    reason: "@string/sim_swap_unavailable_no_source"
  - state: needs_permission
    reason: "@string/sim_swap_unavailable_permission"
  - state: degraded
    reason: "@string/sim_swap_unavailable_reduced"
  - state: unverified
    reason: "@string/sim_swap_unavailable_unverified"
min_install_level: L1
tiers: [T1, T2, T3, T4, T5]
consumes: [SimChanged, RegistrationState]
min_confidence: MEDIUM
default_enabled: true
severity_out: [LOW, INFO]
signals:
  - { key: identity_changed_after_outage, raw: INFO, class: WEAK, incident_type: SIM_COMMAND }
  - { key: identity_changed, raw: INFO, class: WEAK, incident_type: SIM_COMMAND }
  - { key: esim_profile_change, raw: INFO, class: WEAK, incident_type: SIM_COMMAND }
  - { key: esim_profile_change_not_user, raw: LOW, class: MEDIUM, incident_type: SIM_COMMAND }
gates: [attach_window]
fp_note: "@string/sim_swap_fp_note"
strings:
  title: "@string/sim_swap_title"
  summary: "@string/sim_swap_summary"
  innocentCauses: ["@string/sim_swap_innocent_1", "@string/sim_swap_innocent_2"]
  whatToDo: ["@string/sim_swap_todo_1", "@string/sim_swap_todo_2"]
  learnMore: "@string/sim_swap_learn_more"
sources:
  - ref: "MITRE ATT&CK Mobile, SIM card swap detection"
    url: "https://attack.mitre.org/techniques/T1451/"
  - ref: "3GPP TS 24.301, EMM cause values 3 and 6"
    url: "https://www.3gpp.org/ftp/Specs/archive/24_series/24.301/"
  - ref: "Android SubscriptionManager reference"
    url: "https://developer.android.com/reference/android/telephony/SubscriptionManager"
  - ref: "Android EuiccManager reference"
    url: "https://developer.android.com/reference/android/telephony/euicc/EuiccManager"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "A SIM or subscriber identity change is an information row (Was this you?), no longer a strong finding: the user swaps SIMs and multi-IMSI SIMs change identity abroad. The reject after change reason is removed: the SIM lockout detector finds a lockout by its own rules." }
  - { version: 4, date: "2026-11-30", change: "The hashes of each SIM slot now stay after a restart of the phone, so a SIM swapped while the phone is off shows at the next start. The reasons and the detection logic are unchanged." }
budget_ms: 2
"""
}

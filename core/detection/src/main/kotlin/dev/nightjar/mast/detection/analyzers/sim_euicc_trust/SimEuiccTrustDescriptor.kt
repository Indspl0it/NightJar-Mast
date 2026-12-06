package dev.nightjar.mast.detection.analyzers.sim_euicc_trust

/**
 * The descriptor of the SIM and eUICC trust analyzer, the same as `assets/analyzers/sim-euicc-trust.yaml` without
 * the comments. The analyzer cannot read its asset, so it keeps this copy. A unit test checks that
 * both decode to the same descriptor.
 */
internal object SimEuiccTrustDescriptor {
    const val YAML: String = """
id: sim_euicc_trust
version: 4
feature_id: sim_euicc_trust
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.sim_euicc_trust.SimEuiccTrustAnalyzer
requires:
  all: [obs.carrier.privileges, data.carrier_signers]
optional: [obs.sim.identity, obs.esim.profiles, obs.modem.remoteproc, obs.modem.crash_ring, obs.modem.devcoredump]
min_install_level: L1
tiers: [T1, T2, T3, T4, T5]
consumes: [CarrierPrivilegeObserved, SimChanged, ModemCrash]
min_confidence: MEDIUM
default_enabled: true
severity_out: [HIGH, LOW]
signals:
  - { key: carrier_priv_test_key, raw: HIGH, class: STRONG, incident_type: SIM_COMMAND, gates: [] }
  - { key: sim_change_then_crash, raw: HIGH, class: STRONG, incident_type: SIM_COMMAND, gates: [] }
  - { key: euicc_test_profile_enabled, raw: HIGH, class: STRONG, incident_type: SIM_COMMAND, gates: [] }
  - { key: euicc_test_profile_present, raw: LOW, class: MEDIUM, incident_type: SIM_COMMAND, gates: [attach_window] }
gates: [attach_window]
unavailable:
  - { state: degraded, reason: "@string/sim_euicc_trust_na_module" }
  - { state: unavailable, reason: "@string/sim_euicc_trust_unavailable_unsupported" }
  - { state: unverified, reason: "@string/sim_euicc_trust_unavailable_unverified" }
strings:
  title: "@string/sim_euicc_trust_title"
  summary: "@string/sim_euicc_trust_summary"
  innocentCauses: ["@string/sim_euicc_trust_innocent_carrier_app", "@string/sim_euicc_trust_innocent_dev"]
  whatToDo: ["@string/sim_euicc_trust_todo_remove", "@string/sim_euicc_trust_todo_uninstall"]
  learnMore: "@string/sim_euicc_trust_learn_more"
fp_note: "@string/sim_euicc_trust_fp_note"
sources:
  - ref: "Android carrier privileges and UICC access rules (ARA-M)"
  - ref: "GSMA TS.48 eUICC test profiles"
  - ref: "Research on SIM-based attacks through SIM access rules and test keys"
changelog:
  - { version: 1, date: "2026-11-24", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-29", change: "The unknown signer reason is removed: the app has no list of operator signers, so a signer that is not on a list is no evidence. The public test key reason stays." }
  - { version: 4, date: "2026-12-05", change: "A SIM change on any slot followed by a modem crash is reported. Every SIM lane now gets the device-wide crash and checks the SIM change of its own slot, and the finding names that SIM." }
"""
}

package dev.nightjar.mast.detection.analyzers.good_radio_deregistration

/**
 * The descriptor of this analyzer, the same as `assets/analyzers/good-radio-deregistration.yaml`
 * without the comment lines. The analyzer cannot read its asset, so it keeps this copy. A unit test
 * checks that both decode to the same descriptor.
 */
internal object GoodRadioDeregistrationDescriptor {
    const val YAML: String = """
id: good_radio_deregistration
version: 7
feature_id: jamming
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.good_radio_deregistration.GoodRadioDeregistrationAnalyzer
requires:
  all: [obs.reg.state, obs.cell.signal, obs.cell.serving, obs.radio.power, ctx.journal, ctx.enforcement.own_net_type_change]
optional: [obs.nas.reject, obs.sim.identity]
consumes: [CellObserved, RegistrationState, RejectReceived, RadioPowerChanged, SimChanged, EnforcementEvent, NetTypeChanged, ModemCrash, MonitoringGap]
min_confidence: MEDIUM
default_enabled: true
tiers: [T1, T2, T3, T4, T5]
min_install_level: L1
severity_out: [LOW]
signals:
  - { key: dereg_good_radio, raw: LOW, class: MEDIUM, incident_type: SERVICE_DROPPED }
  - { key: dereg_good_radio_suspect_cell, raw: LOW, class: MEDIUM, incident_type: SERVICE_DROPPED }
gates: [attach_window, coverage_hole, second_sim_witness]
unavailable:
  - { state: unavailable, reason: "@string/good_radio_deregistration_unavailable_unsupported" }
  - { state: needs_install, reason: "@string/good_radio_deregistration_unavailable_needs_install" }
  - { state: needs_permission, reason: "@string/good_radio_deregistration_unavailable_needs_permission" }
  - { state: unverified, reason: "@string/good_radio_deregistration_unavailable_unverified" }
  - { state: degraded, reason: "@string/good_radio_deregistration_na_tier" }
strings:
  title: "@string/good_radio_deregistration_title"
  summary: "@string/good_radio_deregistration_summary"
  innocentCauses: ["@string/good_radio_deregistration_innocent_maintenance", "@string/good_radio_deregistration_innocent_billing"]
  whatToDo: ["@string/good_radio_deregistration_todo_reconnect", "@string/good_radio_deregistration_todo_watch"]
  learnMore: "@string/good_radio_deregistration_learn_more"
fp_note: "@string/good_radio_deregistration_fp_note"
sources:
  - ref: "3GPP TS 24.301 and TS 24.501, network-initiated detach and deregistration"
  - ref: "Modem log research on the reference phone: detach indications with no network cause"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-23", change: "Kotlin analyzer: median signal history, the network detach cause in the finding, the suspect cell reason, and a network detach no longer hides the finding." }
  - { version: 3, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 4, date: "2026-11-27", change: "A modem restart, a modem crash or a monitoring gap now clears the signal history and holds back a loss of service finding for a short time, because the loss is then caused by the restart." }
  - { version: 5, date: "2026-11-30", change: "A loss of service counts only when it lasts at least 15 s, judged by event time at the next event of the SIM. A short loss during a normal move between network types gives no finding." }
  - { version: 6, date: "2026-12-05", change: "A loss of service counts only when it lasts at least 60 s. On a phone with two active SIMs the other SIM must be without service too, on any operator. A radio that is off, an open NightJar transaction and a move to a 2G or 3G cell also give no finding. The jamming detector no longer reports a single SIM that lost service." }
  - { version: 7, date: "2026-12-05", change: "The other SIM is also read when it is out of service, so the other_sim_out tag names a state that was read. A phone with one SIM is told from a phone whose second SIM has no service." }
"""
}

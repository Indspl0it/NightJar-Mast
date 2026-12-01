package dev.nightjar.mast.detection.analyzers.lower_layer_loop

/**
 * The descriptor of the lower-layer loop analyzer, the same as `assets/analyzers/lower-layer-loop.yaml`
 * without the comments. The analyzer cannot read its asset, so it keeps this copy. A unit test checks
 * that both decode to the same descriptor.
 */
internal object LowerLayerLoopDescriptor {
    const val YAML: String = """
id: lower_layer_loop
version: 6
feature_id: lower_layer_loop
kind: consistency
implementation: kotlin:dev.nightjar.mast.detection.analyzers.lower_layer_loop.LowerLayerLoopAnalyzer
requires:
  all: [obs.cell.serving, obs.cell.signal]
optional: [obs.rrc.rlf, obs.sib.content, obs.cell.timing_advance, obs.loc.position, obs.radio.power, ctx.journal]
consumes: [CellObserved, RrcEventObserved, PositionObserved, RadioPowerChanged, EnforcementEvent, ModemCrash, MonitoringGap]
min_confidence: MEDIUM
default_enabled: true
tiers: [T1, T2, T3, T4, T5]
min_install_level: L1
severity_out: [LOW]
signals:
  - { key: si_reacq_loop, raw: LOW, class: MEDIUM, incident_type: SERVICE_DROPPED }
  - { key: rach_rlf_loop, raw: LOW, class: MEDIUM, incident_type: SERVICE_DROPPED }
  - key: ta_jump_no_motion
    raw: LOW
    class: WEAK
    incident_type: UNTRUSTED_TOWER
    strings: { title: "@string/lower_layer_loop_ta_title", summary: "@string/lower_layer_loop_reason_ta" }
gates: [coverage_hole, attach_window]
unavailable:
  - { state: unavailable, reason: "@string/lower_layer_loop_unavailable_unsupported" }
  - { state: needs_install, reason: "@string/lower_layer_loop_unavailable_needs_install" }
  - { state: needs_permission, reason: "@string/lower_layer_loop_unavailable_needs_permission" }
  - { state: unverified, reason: "@string/lower_layer_loop_na_unverified" }
  - { state: degraded, reason: "@string/lower_layer_loop_na_tier" }
strings:
  title: "@string/lower_layer_loop_title"
  summary: "@string/lower_layer_loop_summary"
  innocentCauses: ["@string/lower_layer_loop_innocent_load", "@string/lower_layer_loop_innocent_edge"]
  whatToDo: ["@string/lower_layer_loop_todo_move"]
  learnMore: "@string/lower_layer_loop_learn_more"
fp_note: "@string/lower_layer_loop_fp_note"
sources:
  - ref: "Research on battery drain through repeated system information reads from a fake base station"
  - ref: "Research on denial of service through random access responses with a false timing advance"
  - ref: "3GPP TS 36.331 and TS 38.331, system information acquisition and radio link failure"
changelog:
  - { version: 1, date: "2026-11-24", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-27", change: "A modem restart, a modem crash or a monitoring gap now holds back radio loop findings for a short time and clears the short-term failure counts, because the failures after a restart come from the restart." }
  - { version: 4, date: "2026-11-29", change: "The Release 18 cell switch then radio link failure reason is removed: the modem log research found no such event to watch." }
  - { version: 5, date: "2026-11-29", change: "Radio link failures no longer count: the jamming detector already reports a burst of them. The loop reason now counts random access failures only." }
  - { version: 6, date: "2026-11-30", change: "The system information loop finding is no longer rate based: its own per-cell history is its learning period, so the learning cap no longer holds it at Info forever." }
budget_ms: 2
"""
}

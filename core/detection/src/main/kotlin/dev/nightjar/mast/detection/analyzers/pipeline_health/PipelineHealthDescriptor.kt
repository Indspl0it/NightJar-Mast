package dev.nightjar.mast.detection.analyzers.pipeline_health

/**
 * The descriptor of the pipeline health analyzer, the same as `assets/analyzers/pipeline-health.yaml`
 * without the comments. The analyzer cannot read its asset, so it keeps this copy. A unit test
 * checks that both decode to the same descriptor.
 */
internal object PipelineHealthDescriptor {
    const val YAML: String = """
id: pipeline_health
version: 4
feature_id: pipeline_health
kind: health
implementation: kotlin:dev.nightjar.mast.detection.analyzers.pipeline_health.PipelineHealthAnalyzer
requires: { all: [obs.pipeline.health] }
optional: [ctl.diag.mask, sys.lsposed.phone, obs.meta.rrc_nas]
consumes:
  - PipelineHealth
  - MonitoringGap
  - RegistrationState
  - RadioPowerChanged
  - NasProcedureObserved
  - IdentityRequested
  - SecurityModeObserved
  - RejectReceived
  - EncryptedLogMeta
  - CellObserved
  - NetTypeChanged
  - RedirectObserved
  - PagingObserved
  - RrcEventObserved
  - SystemInfoObserved
  - DecoderStats
min_confidence: LOW
default_enabled: true
tiers: [T1, T2, T3, T4, T5]
min_install_level: L1
severity_out: [INFO]
signals:
  - { key: diag_silent, raw: INFO, class: CORROBORATION, incident_type: INFO_ONLY }
  - { key: no_nas_5min, raw: INFO, class: CORROBORATION, incident_type: INFO_ONLY }
  - { key: bridge_down, raw: INFO, class: CORROBORATION, incident_type: INFO_ONLY }
  - { key: lsposed_not_loaded, raw: INFO, class: CORROBORATION, incident_type: INFO_ONLY }
gates: []
unavailable:
  - { state: degraded, reason: "@string/pipeline_health_unavailable_degraded" }
  - { state: unverified, reason: "@string/pipeline_health_unavailable_unverified" }
strings:
  title: "@string/pipeline_health_title"
  summary: "@string/pipeline_health_summary"
  innocentCauses: ["@string/pipeline_health_innocent_1"]
  whatToDo: ["@string/pipeline_health_todo_1"]
  learnMore: "@string/pipeline_health_learn_more"
fp_note: "@string/pipeline_health_fp_note"
sources:
  - ref: "Rayhunter diagnostic and no NAS messages checks"
changelog:
  - { version: 1, date: "2026-11-22", change: "First version." }
  - { version: 2, date: "2026-11-26", change: "Validation and shadow mode removed; detection logic unchanged." }
  - { version: 3, date: "2026-11-27", change: "Any modem log event counts as a live frame for diag_silent and no_nas_5min, so an idle phone with no NAS traffic gives no record." }
  - { version: 4, date: "2026-11-30", change: "A bridge, log stream or hook report with no state set, or an unknown state, is no report and opens no blind spot." }
"""
}

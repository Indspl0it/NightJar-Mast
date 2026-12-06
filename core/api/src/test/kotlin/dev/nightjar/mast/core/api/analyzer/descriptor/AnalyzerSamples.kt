package dev.nightjar.mast.core.api.analyzer.descriptor

/** Analyzer descriptor YAML for the tests in this package. All values are synthetic. */
internal object AnalyzerSamples {

    /** A sequence analyzer for identity requests, version 5, with every optional field. */
    val IDENTITY_REQUEST: String = """
        id: identity_request
        version: 5
        feature_id: identity_request
        kind: sequence
        requires:
          all: [obs.nas.identity_request, obs.nas.identity_type]
        optional: [obs.nas.security_mode, obs.cell.serving]
        unavailable:
          - state: needs_install
            reason: "@string/identity_request_needs_install"
          - state: needs_permission
            reason: "@string/identity_request_needs_permission"
        min_install_level: L1
        consumes: [IdentityRequested, SecurityModeObserved, RegistrationState]
        min_confidence: MEDIUM
        default_enabled: true
        severity_out: [HIGH, LOW, INFO]
        states: [idle, attaching, secured]
        transitions:
          - from: idle
            on: RegistrationState
            to: attaching
          - from: attaching
            on: IdentityRequested
            if: "event.identity_type == IMSI && event.security_state == NONE && !attachWindow()"
            emit: { reason: imsi_before_security, severity: HIGH }
            to: attaching
          - from: attaching
            on: IdentityRequested
            if: "event.identity_type == IMSI && attachWindow() && !homeNetwork()"
            emit: { reason: imsi_in_attach_window_abroad, severity: LOW }
            to: attaching
          - from: attaching
            on: SecurityModeObserved
            to: secured
          - from: secured
            on: IdentityRequested
            if: "event.identity_type == IMEI"
            emit: { reason: imei_after_security, severity: INFO }
            to: secured
          - from: secured
            after: 30m
            to: idle
        signals:
          - { key: imsi_before_security, raw: HIGH, class: STRONG, incident_type: SIM_ID_REQUESTED }
          - { key: imsi_in_attach_window_abroad, raw: LOW, incident_type: SIM_ID_REQUESTED }
          - { key: imei_after_security, raw: INFO, incident_type: SIM_ID_REQUESTED }
        gates: [attach_window, roaming_foreign_plmn]
        fp_note: "@string/identity_request_fp_note"
        strings:
          title: "@string/identity_request_title"
          summary: "@string/identity_request_summary"
          innocentCauses: ["@string/identity_request_cause_first_attach"]
          whatToDo: ["@string/identity_request_do_block_2g"]
          learnMore: "@string/identity_request_learn_more"
        sources:
          - ref: "3GPP TS 24.301, identification procedure"
            url: "https://www.3gpp.org/ftp/Specs/archive/24_series/24.301/"
        changelog:
          - { version: 5, date: "2026-11-01", change: "Add the security-state guard." }
          - { version: 4, date: "2026-10-01", change: "Add the attach-window gate." }
        budget_ms: 2
    """.trimIndent()

    /** The fields that every analyzer descriptor must have, in schema order. */
    val REQUIRED_FIELDS: List<String> = listOf(
        "id",
        "version",
        "feature_id",
        "kind",
        "requires",
        "consumes",
        "min_confidence",
        "default_enabled",
        "severity_out",
        "gates",
        "strings",
        "sources",
        "changelog",
    )

    /** Returns [yaml] without the top-level [key] and its indented block. */
    fun without(yaml: String, key: String): String {
        val out = mutableListOf<String>()
        var skipping = false
        for (line in yaml.lines()) {
            val topLevel = line.isNotEmpty() && !line.first().isWhitespace()
            if (topLevel) skipping = line.startsWith("$key:")
            if (!skipping) out += line
        }
        return out.joinToString(separator = "\n")
    }

    /** Returns [yaml] with the top-level [key] replaced by [block], or [block] added at the end. */
    fun replaced(yaml: String, key: String, block: String): String = without(yaml, key) + "\n" + block.trimIndent()

    /** The decoded identity request sample. */
    fun identityRequest(): AnalyzerDescriptor = AnalyzerDescriptorYaml.decode(IDENTITY_REQUEST)

    /** A minimal signature analyzer that the runtime builds from the file alone. */
    val SIGNATURE: String = """
        id: null_cipher
        version: 1
        feature_id: null_cipher
        kind: signature
        requires: { all: [obs.nas.security_mode] }
        consumes: [SecurityModeObserved]
        min_confidence: HIGH
        default_enabled: true
        severity_out: [HIGH]
        signal_class: STRONG
        incident_type: ENCRYPTION_OFF
        quiet_during_emergency_call: true
        predicate: "event.enc_alg == EEA0 && !roaming()"
        emit: { reason: null_cipher_selected, severity: HIGH }
        gates: []
        strings:
          title: "@string/null_cipher_title"
          summary: "@string/null_cipher_summary"
        sources:
          - ref: "3GPP TS 33.401, security mode command"
        changelog:
          - { version: 1, date: "2026-11-01", change: "First version." }
    """.trimIndent()

    /** A minimal rate analyzer. */
    val RATE: String = """
        id: identity_exposure_rate
        version: 1
        feature_id: identity_exposure_rate
        kind: rate
        requires: { all: [obs.nas.identity_request] }
        consumes: [IdentityRequested]
        min_confidence: LOW
        default_enabled: false
        severity_out: [LOW]
        metric: identity_exposure_per_hour
        baseline: identity_exposure_hourly
        test: poisson
        threshold: 0.001
        emit: { reason: identity_exposure_high, severity: LOW }
        signals:
          - { key: identity_exposure_high, raw: LOW, class: WEAK, incident_type: SIM_ID_REQUESTED, baseline_rate: true }
        tiers: [T1, T2]
        gates: []
        strings:
          title: "@string/identity_exposure_rate_title"
          summary: "@string/identity_exposure_rate_summary"
        sources:
          - ref: "Identity request rate research notes"
        changelog:
          - { version: 1, date: "2026-11-01", change: "First version." }
    """.trimIndent()

    /** A Kotlin consistency analyzer that uses only the signals shorthand. */
    val CONSISTENCY: String = """
        id: cloned_cell
        version: 2
        feature_id: cloned_cell
        kind: consistency
        implementation: kotlin:dev.nightjar.mast.detection.analyzers.cloned_cell.ClonedCellAnalyzer
        requires: { all: [obs.cell.serving], any: [obs.cell.neighbours, obs.cell.timing_advance] }
        consumes: [CellObserved]
        min_confidence: MEDIUM
        default_enabled: true
        severity_out: [HIGH, LOW]
        signal_class: MEDIUM
        incident_type: UNTRUSTED_TOWER
        gates: [familiar_area]
        strings:
          title: "@string/cloned_cell_title"
          summary: "@string/cloned_cell_summary"
        sources:
          - ref: "Cell identity consistency research notes"
        changelog:
          - { version: 2, date: "2026-11-02", change: "Add timing advance." }
          - { version: 1, date: "2026-10-02", change: "First version." }
        budget_ms: 5
    """.trimIndent()
}

package dev.nightjar.mast.detection.runtime.compile

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardEvaluator
import dev.nightjar.mast.detection.dsl.GuardFixtures
import dev.nightjar.mast.detection.dsl.GuardType
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.detection.dsl.MapGuardSchema
import nightjar.contract.v1.NormalizedEvent
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.time.Duration

/** Descriptors, schema and helpers for the loader and compiler tests. All values are synthetic. */
internal object CompileFixtures {
    val IDENTITY_TYPE = GuardType.Enum("IdentityType", setOf("IMSI", "IMEI", "IMEISV", "TMSI", "GUTI"))

    val CIPHER = GuardType.Enum("CipherAlg", setOf("EEA0", "EEA1", "EEA2", "EEA3"))

    val SCHEMA = MapGuardSchema(
        eventFields = mapOf(
            "IdentityRequested" to mapOf(
                listOf("identity_type") to IDENTITY_TYPE,
                listOf("security_state") to GuardType.SECURITY_STATE,
            ),
            "SecurityModeObserved" to mapOf(
                listOf("enc_alg") to CIPHER,
            ),
            "RegistrationState" to emptyMap(),
            "CellObserved" to emptyMap(),
        ),
        metrics = setOf("identity_exposure_per_hour", "identity_exposure_hourly"),
    )

    /**
     * The identity request sequence analyzer, version 5, as the runtime fixture. Its documented
     * outputs, one for each transition:
     *
     * - 0: idle, RegistrationState, to attaching, no finding.
     * - 1: attaching, IdentityRequested for the IMSI before security and outside the attach
     *   window, stays in attaching, finding `imsi_before_security` HIGH.
     * - 2: attaching, IdentityRequested for the IMSI in the attach window while not on the home
     *   network, stays in attaching, finding `imsi_in_attach_window_abroad` LOW.
     * - 3: attaching, SecurityModeObserved, to secured, no finding.
     * - 4: secured, IdentityRequested for the IMEI, stays in secured, finding
     *   `imei_after_security` INFO.
     * - 5: secured, 30 minutes with no transition, to idle, no finding.
     */
    val IDENTITY_REQUEST_SEQUENCE: String = """
        id: identity_request_sequence
        version: 5
        feature_id: identity_request
        kind: sequence
        requires:
          all: [obs.nas.identity_request, obs.nas.identity_type]
        optional: [obs.nas.security_mode, obs.cell.serving]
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

    /** A signature analyzer. */
    val SIGNATURE: String = """
        id: null_cipher
        version: 1
        feature_id: null_cipher
        kind: signature
        requires: { all: [obs.nas.security_mode] }
        consumes: [SecurityModeObserved]
        min_confidence: HIGH
        default_enabled: true
        severity_out: [HIGH, LOW]
        signal_class: STRONG
        incident_type: ENCRYPTION_OFF
        quiet_during_emergency_call: true
        predicate: "event.enc_alg == EEA0 && !roaming()"
        emit: { reason: null_cipher_selected, severity: "homeNetwork() ? HIGH : LOW" }
        gates: [roaming_foreign_plmn]
        strings:
          title: "@string/null_cipher_title"
          summary: "@string/null_cipher_summary"
        sources:
          - ref: "3GPP TS 33.401, security mode command"
        changelog:
          - { version: 1, date: "2026-11-01", change: "First version." }
    """.trimIndent()

    /** A rate analyzer. */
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
        gates: []
        strings:
          title: "@string/identity_exposure_rate_title"
          summary: "@string/identity_exposure_rate_summary"
        sources:
          - ref: "Identity request rate research notes"
        changelog:
          - { version: 1, date: "2026-11-01", change: "First version." }
    """.trimIndent()

    /** A Kotlin consistency analyzer, bound to [ClonedCellTestAnalyzer]. */
    val KOTLIN_CONSISTENCY: String = """
        id: cloned_cell
        version: 2
        feature_id: cloned_cell
        kind: consistency
        implementation: kotlin:dev.nightjar.mast.detection.runtime.compile.ClonedCellTestAnalyzer
        requires: { all: [obs.cell.serving] }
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

    /** A declarative health analyzer. The descriptor format has no declarative fields for it. */
    val DECLARATIVE_HEALTH: String = """
        id: modem_watchdog
        version: 1
        feature_id: modem_watchdog
        kind: health
        requires: { all: [obs.nas.security_mode] }
        consumes: [RegistrationState]
        min_confidence: LOW
        default_enabled: true
        severity_out: [INFO]
        signal_class: WEAK
        incident_type: UNTRUSTED_TOWER
        gates: []
        strings:
          title: "@string/modem_watchdog_title"
          summary: "@string/modem_watchdog_summary"
        sources:
          - ref: "Watchdog research notes"
        changelog:
          - { version: 1, date: "2026-11-01", change: "First version." }
    """.trimIndent()

    /** A sequence with timers: count timers, duration timers, `on` with `after` and a watchdog loop. */
    val TIMERS: String = """
        id: timer_sequence
        version: 1
        feature_id: timer_sequence
        kind: sequence
        requires: { all: [obs.nas.identity_request] }
        consumes: [IdentityRequested, RegistrationState, SecurityModeObserved]
        min_confidence: LOW
        default_enabled: true
        severity_out: [LOW, INFO]
        states: [start, counting, waiting, done]
        transitions:
          - from: start
            on: RegistrationState
            to: counting
          - from: counting
            after: 3 events
            emit: { reason: three_events, severity: INFO }
            to: waiting
          - from: waiting
            on: IdentityRequested
            after: 10s
            emit: { reason: late_request, severity: LOW }
            to: done
          - from: waiting
            on: IdentityRequested
            emit: { reason: early_request, severity: INFO }
            to: waiting
          - from: done
            after: 1m
            emit: { reason: watchdog, severity: INFO }
            to: done
          - from: waiting
            after: 5m
            to: start
        signal_class: WEAK
        incident_type: UNTRUSTED_TOWER
        gates: []
        strings:
          title: "@string/timer_sequence_title"
          summary: "@string/timer_sequence_summary"
        sources:
          - ref: "Synthetic test descriptor"
        changelog:
          - { version: 1, date: "2026-11-01", change: "First version." }
    """.trimIndent()

    /** A sequence whose state has an event self transition and a count timer. */
    val SELF_LOOP_COUNT: String = """
        id: self_loop_count
        version: 1
        feature_id: self_loop_count
        kind: sequence
        requires: { all: [obs.nas.identity_request] }
        consumes: [IdentityRequested, RegistrationState]
        min_confidence: LOW
        default_enabled: true
        severity_out: [LOW, INFO]
        states: [watching, alerted]
        transitions:
          - from: watching
            on: IdentityRequested
            emit: { reason: request_seen, severity: INFO }
            to: watching
          - from: watching
            after: 3 events
            emit: { reason: three_requests, severity: LOW }
            to: alerted
          - from: alerted
            on: RegistrationState
            to: watching
        signal_class: WEAK
        incident_type: UNTRUSTED_TOWER
        gates: []
        strings:
          title: "@string/self_loop_count_title"
          summary: "@string/self_loop_count_summary"
        sources:
          - ref: "Synthetic test descriptor"
        changelog:
          - { version: 1, date: "2026-11-01", change: "First version." }
    """.trimIndent()

    fun decode(yaml: String): AnalyzerDescriptor = AnalyzerDescriptorYaml.decode(yaml)

    /** Returns [yaml] with the first line that starts with [prefix] (after indent) replaced by [line]. */
    fun replaceLine(yaml: String, prefix: String, line: String): String {
        val lines = yaml.lines().toMutableList()
        val index = lines.indexOfFirst { it.trimStart().startsWith(prefix) }
        check(index >= 0) { "No line starts with \"$prefix\"." }
        val indent = lines[index].takeWhile { it == ' ' }
        lines[index] = indent + line
        return lines.joinToString(separator = "\n")
    }

    /**
     * A compiler whose matchers use [GuardFixtures.FROZEN_CLOCK]. With the real clock, the 2 ms
     * default time budget can stop the first evaluation on a cold test JVM, and the finding is
     * then missing for a reason the test does not check.
     */
    fun compiler(): AnalyzerCompiler = AnalyzerCompiler(SCHEMA, GuardEvaluator(nanoTime = GuardFixtures.FROZEN_CLOCK))

    fun compiled(yaml: String, kotlin: Map<String, Analyzer> = emptyMap()): CompiledAnalyzer =
        when (val result = compiler().compile(decode(yaml), "test.yaml", kotlin)) {
            is CompileResult.Ok -> result.analyzer
            is CompileResult.Failed -> throw AssertionError("The descriptor did not compile: ${result.problems}")
        }

    fun sequence(yaml: String): SequenceMatcher = (compiled(yaml) as CompiledSequence).matcher
}

/** An in-memory analyzer folder. Each value is the file content, or null for a file that fails to open. */
internal class MapAssetSource(private val files: Map<String, ByteArray?>) : AnalyzerAssetSource {
    var opened = 0
        private set

    override fun list(): AnalyzerListing = AnalyzerListing(
        files.map { (name, bytes) ->
            AnalyzerAsset("analyzers/$name", name) {
                opened++
                if (bytes == null) throw IOException("synthetic read error")
                ByteArrayInputStream(bytes)
            }
        },
    )

    companion object {
        fun of(vararg files: Pair<String, String>): MapAssetSource =
            MapAssetSource(files.associate { (name, text) -> name to text.toByteArray(Charsets.UTF_8) })
    }
}

/** A stream that never ends. A loader that reads it without a bound never returns. */
internal class EndlessStream : InputStream() {
    var bytesRead = 0L
        private set

    override fun read(): Int {
        bytesRead++
        return 'a'.code
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        b.fill('a'.code.toByte(), off, off + len)
        bytesRead += len
        return len
    }
}

/** A guard context with fixed answers. Null means "not known". */
internal class TestContext(
    var event: Map<List<String>, GuardValue> = emptyMap(),
    var attachWindow: Boolean? = null,
    var homeNetwork: Boolean? = null,
    var roaming: Boolean? = null,
    var tail: Double? = null,
    var ratio: Double? = null,
    var baselineFailure: RuntimeException? = null,
) : GuardContext {
    val baselineQueries = mutableListOf<String>()

    override fun eventField(path: List<String>): GuardValue = event[path] ?: GuardValue.Unknown

    override fun attachWindow(): Boolean? = attachWindow

    override fun homeNetwork(): Boolean? = homeNetwork

    override fun roaming(): Boolean? = roaming

    override fun seen(eventType: String, window: Duration?): Boolean? = null

    override fun baselineTail(metric: String, value: Double): Double? {
        baselineQueries += metric
        baselineFailure?.let { throw it }
        return tail
    }

    override fun baselineRatio(metric: String, value: Double): Double? {
        baselineQueries += metric
        baselineFailure?.let { throw it }
        return ratio
    }

    companion object {
        fun identity(type: String, security: String? = null): TestContext = TestContext(
            event = buildMap {
                put(listOf("identity_type"), GuardValue.Constant(type))
                if (security != null) put(listOf("security_state"), GuardValue.Constant(security))
            },
        )
    }
}

/** The Kotlin analyzer that [CompileFixtures.KOTLIN_CONSISTENCY] names. */
internal class ClonedCellTestAnalyzer(
    private val own: AnalyzerDescriptor = CompileFixtures.decode(CompileFixtures.KOTLIN_CONSISTENCY),
    private val failure: RuntimeException? = null,
) : Analyzer {
    override val meta: PluginMeta = PluginMeta(own.id, own.version, 1..1, emptySet(), emptySet())

    override val descriptor: AnalyzerDescriptor
        get() {
            failure?.let { throw it }
            return own
        }

    override fun initialState(): ByteArray = ByteArray(0)

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep =
        AnalyzerStep(state)

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep(state)

    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null
}

/** A Kotlin analyzer of another class than the descriptor names. */
internal class OtherTestAnalyzer : Analyzer {
    private val own = CompileFixtures.decode(CompileFixtures.KOTLIN_CONSISTENCY)

    override val meta: PluginMeta = PluginMeta(own.id, own.version, 1..1, emptySet(), emptySet())

    override val descriptor: AnalyzerDescriptor = own

    override fun initialState(): ByteArray = ByteArray(0)

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep =
        AnalyzerStep(state)

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep = AnalyzerStep(state)

    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = null
}

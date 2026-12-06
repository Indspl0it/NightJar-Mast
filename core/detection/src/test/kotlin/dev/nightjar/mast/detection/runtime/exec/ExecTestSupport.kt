package dev.nightjar.mast.detection.runtime.exec

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.AnalyzerStep
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.model.detection.DisconnectionHistory
import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.NegotiatedAlgorithms
import dev.nightjar.mast.core.api.model.detection.RawSeverity
import dev.nightjar.mast.core.api.model.detection.SignalClass
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.detection.runtime.compile.CompileFixtures
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.compile.TestContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong

// Synthetic test data only: test network 001-01, made-up cell IDs, no identities.

internal const val MS: Long = 1_000_000L
internal const val SECOND: Long = 1_000L * MS
internal const val BASE_WALL_MS: Long = 1_700_000_000_000L

internal val SIM_0: SimSlot = SimSlot(0)
internal val SIM_1: SimSlot = SimSlot(1)

internal val TEST_CELL: CellKey =
    CellKey(net_type = NetType.NET_TYPE_LTE, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 256)

internal fun envelope(
    seq: Long,
    tsNs: Long,
    sim: Int = 0,
    confidence: Confidence = Confidence.CONFIDENCE_HIGH,
): NormalizedEvent = NormalizedEvent(
    seq = seq,
    ts_elapsed_ns = tsNs,
    sim = sim,
    source = Source.SOURCE_QMI,
    confidence = confidence,
    backend = "qualcomm",
    ts_wall_ms = BASE_WALL_MS + tsNs / MS,
)

internal fun registration(seq: Long, tsNs: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
    envelope(seq, tsNs, sim, confidence).copy(registration_state = RegistrationState())

internal fun identityRequest(seq: Long, tsNs: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
    envelope(seq, tsNs, sim, confidence).copy(identity_requested = IdentityRequested())

internal fun securityMode(seq: Long, tsNs: Long, sim: Int = 0, confidence: Confidence = Confidence.CONFIDENCE_HIGH) =
    envelope(seq, tsNs, sim, confidence).copy(security_mode_observed = SecurityModeObserved())

internal fun servingCell(seq: Long, tsNs: Long, sim: Int = 0) =
    envelope(seq, tsNs, sim).copy(cell_observed = CellObserved(cell = TEST_CELL, serving = true))

internal fun servingCellWith(seq: Long, tsNs: Long, confidence: Confidence) =
    envelope(seq, tsNs, confidence = confidence).copy(cell_observed = CellObserved(cell = TEST_CELL, serving = true))

internal fun netTypeChanged(seq: Long, tsNs: Long, confidence: Confidence) =
    envelope(seq, tsNs, confidence = confidence).copy(net_type_changed = NetTypeChanged())

internal fun enforcement(seq: Long, tsNs: Long, confidence: Confidence) =
    envelope(seq, tsNs, confidence = confidence).copy(enforcement_event = EnforcementEvent())

internal fun modemCrash(seq: Long, tsNs: Long, sim: Int = -1) =
    envelope(seq, tsNs, sim).copy(modem_crash = ModemCrash())

internal fun monitoringGap(seq: Long, tsNs: Long, sim: Int = 0) =
    envelope(seq, tsNs, sim).copy(monitoring_gap = MonitoringGap(start_elapsed_ns = 0, end_elapsed_ns = tsNs))

/**
 * A finding as a Kotlin analyzer makes it, with a wrong ID, version and SIM that the runner must
 * replace.
 */
internal fun kotlinFinding(sim: SimSlot, atNs: Long, seq: Long, reason: String = "clone_seen"): Finding = Finding(
    analyzerId = "wrong_id",
    analyzerVersion = 99,
    sim = sim,
    rawSeverity = RawSeverity.LOW,
    signalClass = SignalClass.MEDIUM,
    incidentType = IncidentType.UNTRUSTED_TOWER,
    reason = reason,
    signalKey = "cloned_cell",
    phenomenon = "cell.cloned",
    tags = emptyList(),
    clusterKey = "from_analyzer",
    evidenceSeqs = listOf(seq),
    gatesEvaluated = emptyList(),
    rateBased = false,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    cellKey = TEST_CELL,
    tsElapsedNs = atNs,
    tsEpochMs = BASE_WALL_MS,
)

/** An event with no body: this app version does not know its type. */
internal fun unknownBody(seq: Long, tsNs: Long, sim: Int = 0) = envelope(seq, tsNs, sim)

/** The guard context for the identity request fixture: an IMSI request before security. */
internal fun imsiBeforeSecurity(): GuardContext =
    TestContext.identity("IMSI", "NONE").apply { attachWindow = false }

/** The guard context for the null cipher fixture: EEA0 selected, not roaming, home network. */
internal fun nullCipherSelected(home: Boolean = true): GuardContext = TestContext(
    event = mapOf(listOf("enc_alg") to GuardValue.Constant("EEA0")),
    roaming = false,
    homeNetwork = home,
)

/**
 * A context source with fixed answers. [guardFor] gives the guard context of each event (null
 * for a tick). [failures] makes the next reads throw.
 */
internal class ScriptedContexts(
    var simContext: SimContext? = null,
    var failures: Int = 0,
    var guardFor: (NormalizedEvent?) -> GuardContext = { event ->
        when {
            event?.identity_requested != null -> imsiBeforeSecurity()
            event?.security_mode_observed != null -> nullCipherSelected()
            else -> GuardContext.NOTHING_KNOWN
        }
    },
) : AnalyzerContextSource {
    override fun simContext(sim: SimSlot): SimContext? {
        if (failures > 0) {
            failures--
            throw IllegalStateException("synthetic context failure")
        }
        return simContext
    }

    override fun guardContext(event: NormalizedEvent?, sim: SimSlot, simContext: SimContext?): GuardContext =
        guardFor(event)
}

/** A clock that tests set by hand. */
internal class TestClock(var nowNs: Long = 0L) : MonotonicClock {
    override fun elapsedNanos(): Long = nowNs
}

/**
 * A thread CPU clock that moves [perReadNs] forward on every read after the first one of a step,
 * so every step costs exactly [perReadNs]. A negative [fixed] value means "cannot measure".
 */
internal class StepCpuClock(var perReadNs: Long = 0L, private val fixed: Long? = null) : ThreadCpuClock {
    private var now = 0L
    private var reads = 0L

    override fun threadCpuNanos(): Long {
        fixed?.let { return it }
        reads++
        // Reads come in pairs: before and after a step. The after read is one step later.
        if (reads % 2 == 0L) now += perReadNs
        return now
    }
}

internal val FIXED_WALL: WallClock = WallClock { BASE_WALL_MS }

/** A SIM context with synthetic values and the serving cell [TEST_CELL]. */
internal fun simContext(sim: SimSlot = SIM_0): SimContext = SimContext(
    sim = sim,
    homePlmn = null,
    servingPlmn = null,
    netType = NetType.NET_TYPE_LTE,
    cellKey = TEST_CELL,
    tac = 1,
    arfcn = null,
    band = null,
    rsrpDbm = null,
    sinrDb = null,
    roaming = false,
    countryMcc = "001",
    twoGPresence = TwoGPresence.NOT_LEARNED,
    securityState = null,
    algorithms = NegotiatedAlgorithms(null, null),
    registrationState = null,
    lastReject = null,
    disconnectionHistory = DisconnectionHistory(null, null, 0),
    familiarity = Familiarity(0, familiarArea = false, familiarWifiInRange = false),
    otherSim = null,
)

internal object Analyzers {
    val identity: CompiledAnalyzer by lazy { CompileFixtures.compiled(CompileFixtures.IDENTITY_REQUEST_SEQUENCE) }
    val nullCipher: CompiledAnalyzer by lazy { CompileFixtures.compiled(CompileFixtures.SIGNATURE) }

    /** The Kotlin descriptor, bound to [ScriptedKotlinAnalyzer]. */
    val KOTLIN_YAML: String = CompileFixtures.replaceLine(
        CompileFixtures.KOTLIN_CONSISTENCY,
        "implementation:",
        "implementation: kotlin:dev.nightjar.mast.detection.runtime.exec.ScriptedKotlinAnalyzer",
    )

    /** The Kotlin descriptor with the three context types added and a high minimum confidence. */
    val CONTEXT_YAML: String = CompileFixtures.replaceLine(
        CompileFixtures.replaceLine(
            KOTLIN_YAML,
            "consumes:",
            "consumes: [CellObserved, NetTypeChanged, EnforcementEvent]",
        ),
        "min_confidence:",
        "min_confidence: HIGH",
    )

    /** The Kotlin descriptor that consumes serving cells and modem restarts. */
    val MODEM_CRASH_YAML: String = CompileFixtures.replaceLine(
        KOTLIN_YAML,
        "consumes:",
        "consumes: [CellObserved, ModemCrash]",
    )

    /**
     * The Kotlin descriptor with one signals entry instead of the shorthand pair: the reason
     * `clone_seen` is weak and informational, and every other reason has no incident type.
     */
    val SIGNALS_YAML: String = CompileFixtures.replaceLine(
        CompileFixtures.replaceLine(
            KOTLIN_YAML,
            "signal_class:",
            "signals: [{ key: clone_seen, raw: LOW, class: WEAK, incident_type: UNTRUSTED_TOWER }]",
        ),
        "incident_type:",
        "# No shorthand incident type.",
    )

    /** The implementation line names the analyzer's own class, so a subclass binds like the base class. */
    fun kotlin(analyzer: ScriptedKotlinAnalyzer, yaml: String = KOTLIN_YAML): CompiledAnalyzer =
        CompileFixtures.compiled(
            CompileFixtures.replaceLine(yaml, "implementation:", "implementation: kotlin:" + analyzer.javaClass.name),
            mapOf(analyzer.descriptor.id to analyzer),
        )
}

/**
 * A Kotlin analyzer that runs [onStep] for each event and tick. Its state is one byte that counts
 * the steps that returned.
 */
internal open class ScriptedKotlinAnalyzer(
    var onStep: (event: NormalizedEvent?, ctx: SimContext, state: ByteArray, nowNs: Long) -> AnalyzerStep =
        { _, _, state, _ -> AnalyzerStep(byteArrayOf(((state.firstOrNull() ?: 0.toByte()) + 1).toByte())) },
) : Analyzer {
    private val own: AnalyzerDescriptor = CompileFixtures.decode(Analyzers.KOTLIN_YAML)

    var events: Int = 0
        private set
    var ticks: Int = 0
        private set

    /** The deadline that [nextDeadlineNs] gives for a state. Null: no time-based work. */
    var deadline: (state: ByteArray, nowNs: Long) -> Long? = { _, _ -> null }

    /** The time of every tick call. */
    val tickTimes: MutableList<Long> = mutableListOf()

    override val meta: PluginMeta = PluginMeta(own.id, own.version, 1..1, emptySet(), emptySet())

    override val descriptor: AnalyzerDescriptor = own

    override fun initialState(): ByteArray = byteArrayOf(0)

    override fun onEvent(event: NormalizedEvent, ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        events++
        return onStep(event, ctx, state, nowNs)
    }

    override fun onTick(ctx: SimContext, state: ByteArray, nowNs: Long): AnalyzerStep {
        ticks++
        tickTimes += nowNs
        return onStep(null, ctx, state, nowNs)
    }

    override fun nextDeadlineNs(state: ByteArray, nowNs: Long): Long? = deadline(state, nowNs)
}

internal fun available(): Availability =
    Availability(AvailabilityStatus.AVAILABLE, "probe_ok", null, AvailabilityConfidence.PROBED)

internal fun withStatus(status: AvailabilityStatus): Availability =
    Availability(status, "test_reason", null, AvailabilityConfidence.PROBED)

internal fun cap(id: String): CapabilityId = CapabilityId(id)

/**
 * Inputs under which the fixtures activate: every capability available, every source high. The
 * identity type capability provides no events of its own. No required capability provides
 * RegistrationState, so it is an optional input of the identity fixture.
 */
internal fun everythingAvailable(): ActivationInputs = ActivationInputs(
    capabilities = listOf(
        "obs.nas.identity_request",
        "obs.nas.identity_type",
        "obs.nas.security_mode",
        "obs.cell.serving",
    ).associate { cap(it) to available() },
    reachableConfidence = listOf("IdentityRequested", "SecurityModeObserved", "RegistrationState", "CellObserved")
        .associateWith { Confidence.CONFIDENCE_HIGH },
    providedEventTypes = mapOf(
        cap("obs.nas.identity_request") to setOf("IdentityRequested"),
        cap("obs.nas.identity_type") to emptySet(),
        cap("obs.nas.security_mode") to setOf("SecurityModeObserved"),
        cap("obs.cell.serving") to setOf("CellObserved"),
    ),
)

/** A call context that a test sets by hand. */
internal class TestCallContext(initial: CallActivity = CallActivity.IDLE) : CallContext {
    private val activity = MutableStateFlow(initial)

    override val state: StateFlow<CallActivity> = activity.asStateFlow()

    private val endedFlow = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    override val ended: kotlinx.coroutines.flow.SharedFlow<Unit> = endedFlow

    fun set(value: CallActivity) {
        val before = activity.value
        activity.value = value
        if (before != CallActivity.IDLE && value == CallActivity.IDLE) endedFlow.tryEmit(Unit)
    }
}

internal fun pipeline(
    analyzers: List<CompiledAnalyzer>,
    sim: SimSlot = SIM_0,
    config: SchedulerConfig = SchedulerConfig(),
    contexts: AnalyzerContextSource = ScriptedContexts(),
    clock: MonotonicClock = TestClock(),
    cpu: ThreadCpuClock = StepCpuClock(),
    factory: FindingFactory = FindingFactory(),
    callContext: CallContext = CallContext.NONE,
    deviceEventsKotlinOnly: Boolean = false,
): SimPipeline = SimPipeline(
    sim,
    config,
    factory,
    contexts,
    clock,
    FIXED_WALL,
    cpu,
    AtomicLong(0),
    callContext,
    deviceEventsKotlinOnly,
).also {
    it.updateActive(analyzers)
}

/** Publishes [event] on the fake bus without waiting, and fails the test when the bus refuses it. */
internal fun FakeEventBus.send(event: NormalizedEvent) {
    check(tryPublish(event)) { "The fake bus refused the event." }
}

/** The pipeline-health events that the bus accepted, in order. */
internal val FakeEventBus.healthEvents: List<NormalizedEvent>
    get() = publishedEvents.filter { it.pipeline_health != null }

/** A [ScriptedKotlinAnalyzer] that reports from device-wide fan-out events, so it gets them on one lane. */
internal class ReportingScriptedAnalyzer : ScriptedKotlinAnalyzer(), DeviceEventReporter

package dev.nightjar.mast.detection.analyzers.network_downgrade

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.analyzer.descriptor.EventTypeNames
import dev.nightjar.mast.core.api.analyzer.descriptor.MinConfidence
import dev.nightjar.mast.core.api.event.EventType
import dev.nightjar.mast.core.api.fixtures.AnalyzerFixture
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.fixtures.FixtureValue
import dev.nightjar.mast.core.api.model.detection.DisconnectionHistory
import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.NegotiatedAlgorithms
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.analyzers.support.TestCalls
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import okio.ByteString.Companion.toByteString
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths

internal const val SECOND_NS: Long = 1_000_000_000L
internal const val BASE_NS: Long = 1_000 * SECOND_NS
internal const val BASE_WALL_MS: Long = 1_795_210_000_000L

/** Synthetic events. The network is the test network 001-01. */
internal class Events(private var seq: Long = 0L) {
    private fun base(atNs: Long, sim: Int, confidence: Confidence) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_FW,
        confidence = confidence,
        backend = "test",
        ts_wall_ms = BASE_WALL_MS + atNs / 1_000_000L,
    )

    fun cell(
        atNs: Long,
        netType: NetType,
        rsrp: Int,
        sim: Int = 0,
        serving: Boolean = true,
        registered: Boolean = true,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = base(atNs, sim, confidence).copy(
        cell_observed = CellObserved(
            cell = CellKey(net_type = netType, mcc = "001", mnc = "01", tac_or_lac = 4660, cell_id = 256L, pci = 17, arfcn = 1300),
            serving = serving,
            registered = registered,
            rsrp = rsrp,
            rsrq = Int.MIN_VALUE,
            sinr = Int.MIN_VALUE,
            rssi = Int.MIN_VALUE,
        ),
    )

    fun netType(
        atNs: Long,
        from: NetType,
        to: NetType,
        reason: NetTypeChanged.Reason = NetTypeChanged.Reason.REASON_UNSPECIFIED,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_HIGH,
    ) = base(atNs, sim, confidence).copy(
        net_type_changed = NetTypeChanged(from_net_type = from, to_net_type = to, reason = reason),
    )

    /** A call-state event of the call [id]. [emergency] marks an emergency call. */
    fun call(
        atNs: Long,
        state: CallStateChanged.State,
        emergency: Boolean = false,
        id: Int = 1,
        sim: Int = 0,
    ) = base(atNs, sim, Confidence.CONFIDENCE_HIGH).copy(
        call_state_changed = CallStateChanged(
            call_hash = IdHash(value_ = ByteArray(16) { id.toByte() }.toByteString()),
            direction = CallStateChanged.Direction.DIRECTION_MO,
            state = state,
            emergency = emergency,
        ),
    )

    fun registration(
        atNs: Long,
        state: RegistrationState.State,
        netType: NetType,
        sim: Int = 0,
        confidence: Confidence = Confidence.CONFIDENCE_MEDIUM,
    ) = base(atNs, sim, confidence).copy(
        registration_state = RegistrationState(state = state, net_type = netType, plmn_mcc = "001", plmn_mnc = "01", sim_present = true),
    )

    fun enforcement(atNs: Long, txn: Long, phase: EnforcementEvent.Phase, sim: Int = 0) = base(atNs, sim, Confidence.CONFIDENCE_HIGH).copy(
        enforcement_event = EnforcementEvent(feature_id = "block_2g", action_id = "block_2g_action", txn_id = txn, phase = phase),
    )
}

/** A SIM context with synthetic values. */
internal fun simContext(sim: Int = 0): SimContext = SimContext(
    sim = SimSlot(sim),
    homePlmn = null,
    servingPlmn = null,
    netType = null,
    cellKey = null,
    tac = null,
    arfcn = null,
    band = null,
    rsrpDbm = null,
    sinrDb = null,
    roaming = false,
    countryMcc = null,
    twoGPresence = TwoGPresence.NOT_LEARNED,
    securityState = null,
    algorithms = NegotiatedAlgorithms(null, null),
    registrationState = null,
    lastReject = null,
    disconnectionHistory = DisconnectionHistory(null, null, 0),
    familiarity = Familiarity(0, familiarArea = false, familiarWifiInRange = false),
    otherSim = null,
)

/**
 * One SIM lane, as the scheduler runs it: events of other SIMs never arrive, device-wide events
 * do, and non-context events below the descriptor minimum confidence are dropped. The call context
 * follows the call-state events of the lane, as the app's call context does.
 *
 * With [followServingCell], the SIM context follows the serving cell records (`CellObserved` with
 * `serving` true) of the lane, as the context stage of the app does before the analyzers run: the
 * serving cell key, its network type, area code and channel. The context changes before the
 * analyzer sees the event, also when the analyzer does not consume it or its confidence is low.
 */
internal class Lane(
    private val analyzer: Analyzer,
    private val sim: Int = 0,
    var context: SimContext = simContext(sim),
    /** True while a call context of an emergency call is set, besides the calls of the events. */
    var emergencyCall: Boolean = false,
    /** True while the call context is any call, ordinary or emergency, besides the calls of the events. */
    var callActive: Boolean = false,
    private val followServingCell: Boolean = false,
) {
    private var state: ByteArray = analyzer.initialState()
    private val calls = TestCalls()
    val findings = mutableListOf<Finding>()

    fun feed(vararg events: NormalizedEvent): List<Finding> = feedAll(events.toList())

    /**
     * Like the runner: the analyzer state always moves on, and the findings of a reason that is
     * quiet during an emergency call are dropped while the call context is an emergency call.
     * The call context sees each call-state event before the analyzer does, as in the app.
     */
    fun feedAll(events: List<NormalizedEvent>): List<Finding> {
        val made = mutableListOf<Finding>()
        for (event in events) {
            // The call context of the app covers every SIM, so it sees the calls of the other SIM too.
            calls.observe(event)
            if (event.sim != sim && event.sim != -1) continue
            if (followServingCell) followServing(event)
            // A call-state event reaches only an analyzer that consumes it, as in the runner.
            if (event.call_state_changed != null && CALL_STATE !in analyzer.descriptor.consumes) continue
            if (!passesConfidence(analyzer.descriptor, event)) continue
            val step = analyzer.onEvent(event, stepContext(), state, event.ts_elapsed_ns)
            state = step.state
            made += quietFiltered(step.findings)
        }
        findings += made
        return made
    }

    /** The serving cell part of the context stage: a serving cell record of this SIM sets the cell. */
    private fun followServing(event: NormalizedEvent) {
        val observed = event.cell_observed ?: return
        if (!observed.serving || event.sim != sim) return
        val key = observed.cell ?: return
        val known = key.net_type.takeUnless { it == NetType.NET_TYPE_UNSPECIFIED || it == NetType.NET_TYPE_NONE }
        context = context.copy(
            cellKey = key,
            netType = known ?: context.netType,
            tac = key.tac_or_lac.toLong() and 0xFFFF_FFFFL,
            arfcn = key.arfcn ?: context.arfcn,
        )
    }

    fun tick(nowNs: Long): List<Finding> {
        val step = analyzer.onTick(stepContext(), state, nowNs)
        state = step.state
        // A tick has no event, so only the call context makes it quiet, as in the runner.
        val made = quietFiltered(step.findings)
        findings += made
        return made
    }

    /** The call activity of this step: the test values and the calls of the events. */
    private fun activity(): CallActivity = calls.activity(
        when {
            emergencyCall -> CallActivity.EMERGENCY_CALL
            callActive -> CallActivity.CALL
            else -> CallActivity.IDLE
        },
    )

    /** The SIM context of this step, with the call activity that the runner sets for every step. */
    private fun stepContext(): SimContext = activity().let { call -> if (context.callActivity == call) context else context.copy(callActivity = call) }

    private fun quietFiltered(found: List<Finding>): List<Finding> {
        val call = activity()
        val quiet = call == CallActivity.EMERGENCY_CALL
        val inCall = call != CallActivity.IDLE
        return found.filterNot {
            (quiet && analyzer.descriptor.quietDuringEmergencyCallFor(it.reason)) ||
                (inCall && analyzer.descriptor.quietDuringCallFor(it.reason))
        }
    }

    fun stateBytes(): ByteArray = state.copyOf()
}

private const val CALL_STATE = "CallStateChanged"

private val CONTEXT_TYPES = setOf(
    "EnforcementEvent", "NetTypeChanged", "SimChanged",
    "RadioPowerChanged", "RegistrationState", "MonitoringGap",
)

private fun passesConfidence(descriptor: AnalyzerDescriptor, event: NormalizedEvent): Boolean {
    val type = EventType.of(event)?.let { EventTypeNames.nameOf(it) } ?: return false
    if (type in CONTEXT_TYPES) return true
    val wanted = when (descriptor.minConfidence) {
        MinConfidence.HIGH -> 3
        MinConfidence.MEDIUM -> 2
        MinConfidence.LOW -> 1
    }
    val rank = when (event.confidence) {
        Confidence.CONFIDENCE_HIGH -> 3
        Confidence.CONFIDENCE_MEDIUM -> 2
        Confidence.CONFIDENCE_LOW -> 1
        else -> 0
    }
    return rank >= wanted
}

/** The asset descriptor of [stem] (the file name without `.yaml`). */
internal fun assetDescriptor(stem: String): AnalyzerDescriptor =
    AnalyzerDescriptorYaml.decode(File("src/main/assets/analyzers/$stem.yaml").readText())

/** The fixture folder of [detector] in the test resources. */
internal fun fixtureDir(detector: String): Path {
    val url = checkNotNull(Lane::class.java.classLoader?.getResource("fixtures/$detector")) { "No fixtures for $detector" }
    return Paths.get(url.toURI())
}

/** Every analyzer fixture in [dir], by name. */
internal fun fixtures(dir: Path): List<AnalyzerFixture> =
    dir.toFile().listFiles().orEmpty()
        .map { it.name }
        .filter { it.endsWith(".expected.yaml") }
        .sorted()
        .map { FixtureReader.readAnalyzer(dir, it.removeSuffix(".expected.yaml")) }

/**
 * The lane of the optional context line of a fixture. Keys: `sim` (number), `emergency_state`
 * (`emergency` starts the run in an emergency call), `roaming` (boolean, the SIM context roaming
 * flag) and `two_g_normal_here` (boolean). A missing `two_g_normal_here` is "not learned", as the
 * app SIM context reads an unknown presence. Other analyzer tests share this helper, so other
 * keys are left to them. With [followServingCell] the lane context follows the serving cell
 * records of the fixture (see [Lane]).
 */
internal fun laneFor(analyzer: Analyzer, fixture: AnalyzerFixture, followServingCell: Boolean = false): Lane {
    val context = fixture.events.context.orEmpty()
    val sim = (context["sim"] as? FixtureValue.Num)?.asLong()?.toInt() ?: 0
    val emergency = (context["emergency_state"] as? FixtureValue.Str)?.value.equals("emergency", ignoreCase = true)
    val roaming = (context["roaming"] as? FixtureValue.Bool)?.value ?: false
    val twoGNormal = (context["two_g_normal_here"] as? FixtureValue.Bool)?.value ?: false
    val sims = simContext(sim).copy(
        roaming = roaming,
        twoGPresence = if (twoGNormal) TwoGPresence.TWO_G_NORMAL_HERE else TwoGPresence.NOT_LEARNED,
    )
    return Lane(analyzer, sim, sims, emergency, followServingCell = followServingCell)
}

/** The events of a reference capture in the replay corpus. */
internal fun corpus(name: String): List<NormalizedEvent> {
    val file = File("../../replay/src/test/resources/corpus/feas/$name.events.jsonl")
    return FixtureReader.parseEvents(file.readText(), file.name).events
}

/** The reference captures of the replay corpus. */
internal val CORPUS: List<String> = listOf(
    "cap2-airplane-cycle",
    "cap2g-sim1-gsm-only",
    "cap3-gsm-then-lte",
    "cap4-full-mask-idle",
    "cap5-full-mask-voice-call",
)

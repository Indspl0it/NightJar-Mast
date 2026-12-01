package dev.nightjar.mast.detection.analyzers.support

import dev.nightjar.mast.core.api.analyzer.Analyzer
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptorYaml
import dev.nightjar.mast.core.api.fixtures.AnalyzerFixture
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.fixtures.FixtureReader
import dev.nightjar.mast.core.api.fixtures.FixtureValue
import dev.nightjar.mast.core.api.model.detection.DisconnectionHistory
import dev.nightjar.mast.core.api.model.detection.Familiarity
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.NegotiatedAlgorithms
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.detection.runtime.compile.AnalyzerCompiler
import dev.nightjar.mast.detection.runtime.compile.CompileResult
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.exec.AnalyzerContextSource
import dev.nightjar.mast.detection.runtime.exec.AnalyzerRunStats
import dev.nightjar.mast.detection.runtime.exec.FindingFactory
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.SchedulerConfig
import dev.nightjar.mast.detection.runtime.exec.SimPipeline
import dev.nightjar.mast.detection.runtime.exec.ThreadCpuClock
import dev.nightjar.mast.detection.runtime.exec.WallClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import java.io.File
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

// Replay support for the analyzer fixture tests. Synthetic data only: test network 001-01,
// made-up cells, no identities.

/** The SIM lane that the replay runs. */
internal val REPLAY_SIM: SimSlot = SimSlot(0)

/** The wall-clock time that a step gets when its event has none. */
internal const val REPLAY_BASE_WALL_MS: Long = 1_700_000_000_000L

/** Nanoseconds in one second. */
internal const val NS_PER_SECOND: Long = 1_000_000_000L

/**
 * Finds a file of this module by its path below the module folder. A unit test runs with the
 * module folder as its working folder; the second candidate covers a run from the repository root.
 */
internal fun moduleFile(relative: String): File {
    val candidates = listOf(File(relative), File("core/detection/$relative"))
    return candidates.firstOrNull { it.exists() }
        ?: throw AssertionError("Cannot find $relative from ${File(".").absolutePath}")
}

/** The bundled analyzer descriptors in `src/main/assets/analyzers`. */
internal object BundledAnalyzers {
    /** The descriptor text of the file `<stem>.yaml`. */
    fun text(stem: String): String = moduleFile("src/main/assets/analyzers/$stem.yaml").readText()

    /** The decoded descriptor of the file `<stem>.yaml`. */
    fun descriptor(stem: String): AnalyzerDescriptor = AnalyzerDescriptorYaml.decode(text(stem))

    /**
     * Compiles the descriptor `<stem>.yaml` against the real contract fields, as the app does.
     * [kotlin] binds the Kotlin analyzer of a descriptor with an implementation. Fails the test
     * with every problem when the descriptor does not compile.
     */
    fun compile(stem: String, kotlin: Map<String, Analyzer> = emptyMap()): CompiledAnalyzer {
        val compiler = AnalyzerCompiler(ContractFields.schema)
        return when (val result = compiler.compile(descriptor(stem), "analyzers/$stem.yaml", kotlin)) {
            is CompileResult.Ok -> result.analyzer
            is CompileResult.Failed -> throw AssertionError("$stem.yaml does not compile: ${result.problems}")
        }
    }

    /** The string resource names of the file `src/main/res/values/strings_<detector>.xml`. */
    fun stringNames(detector: String): Set<String> {
        val xml = moduleFile("src/main/res/values/strings_$detector.xml").readText()
        // A plural is a string resource too: a reason with a count uses one.
        return Regex("""<(?:string|plurals)\s+name="([a-z0-9_]+)"""").findAll(xml).map { it.groupValues[1] }.toSet()
    }
}

/** The analyzer fixtures in `src/test/resources/fixtures/<detector>`. */
internal object AnalyzerFixtures {
    fun dir(detector: String): Path = moduleFile("src/test/resources/fixtures/$detector").toPath()

    fun read(detector: String, name: String): AnalyzerFixture = FixtureReader.readAnalyzer(dir(detector), name)
}

/** A SIM context with synthetic values: home network 001-01, LTE, nothing else known. */
internal fun replaySimContext(sim: SimSlot = REPLAY_SIM): SimContext = SimContext(
    sim = sim,
    homePlmn = Plmn("001", "01"),
    servingPlmn = Plmn("001", "01"),
    netType = NetType.NET_TYPE_LTE,
    cellKey = null,
    tac = null,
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

/**
 * The context that a replay gives the analyzers: the SIM context, the gate functions that the
 * descriptors of this batch call, and the field reader.
 *
 * It follows the rules of the app context functions:
 * - `twoGNormalHere()` and `attachWindow()` are false when not known.
 * - The world is also the call context of the lane: it starts as the fixture context line says,
 *   and the call-state events of every SIM drive it as they drive the app's call context
 *   ([TestCalls]). The lane drops the findings of a rule that is quiet during a call or an
 *   emergency call.
 * - `selfInducedNetTypeChange(seconds)` is null until the first event, then true when a network
 *   type change by the user or by NightJar came within the window before now.
 * - `roaming()` reads the SIM context.
 * - `seen(Type, window)` and `count(Type, window)` read [history]: every event observed before
 *   the checked one (see [ReplayHistory]).
 * Every other function stays unknown.
 *
 * The fixture context line sets the start values. Keys: `two_g_presence` (`two_g_normal_here` or
 * `not_learned`), `emergency_state` (`emergency` is an emergency call, every other value is idle),
 * `roaming` (true or false), `home_plmn` (`<mcc>-<mnc>`) and `attach_window` (true or false). An
 * unknown key fails the test, so a typing error in a fixture never passes quietly.
 */
internal class ReplayWorld(var simContext: SimContext = replaySimContext()) : AnalyzerContextSource, CallContext {
    var attachWindow: Boolean = false

    private val callActivity = MutableStateFlow(CallActivity.IDLE)

    /** The call activity without the calls of the events: what the fixture context line or the test set. */
    private var baseActivity = CallActivity.IDLE

    override val state: StateFlow<CallActivity> = callActivity.asStateFlow()

    override val ended: kotlinx.coroutines.flow.SharedFlow<Unit> = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The calls of the call-state events of every SIM. */
    private val calls = TestCalls()

    /** Sets the call context of the lane, for a test that does not replay a state event. */
    fun setCallActivity(activity: CallActivity) {
        baseActivity = activity
        callActivity.value = calls.activity(activity)
    }

    /**
     * Follows the call-state event [event] of any SIM, as the call context of the app does before
     * the analyzers run.
     */
    fun observeCall(event: NormalizedEvent) {
        calls.observe(event)
        callActivity.value = calls.activity(baseActivity)
    }

    /** The time of the step that runs now. */
    var nowNs: Long = 0L

    /** The events observed so far, for `seen` and `count`. */
    val history: ReplayHistory = ReplayHistory()

    private var sawEvent = false
    private val ownNetTypeChanges = ArrayList<Long>()

    /** Applies the fixture context line [context]. */
    fun apply(context: Map<String, FixtureValue>?) {
        for ((key, value) in context.orEmpty()) {
            when (key) {
                "two_g_presence" -> simContext = simContext.copy(
                    twoGPresence = TwoGPresence.fromId(text(key, value)) ?: badValue(key, value),
                )
                "emergency_state" -> setCallActivity(
                    if (text(key, value) == "emergency") CallActivity.EMERGENCY_CALL else CallActivity.IDLE,
                )
                "roaming" -> simContext = simContext.copy(roaming = bool(key, value))
                "home_plmn" -> {
                    val parts = text(key, value).split('-')
                    if (parts.size != 2) badValue(key, value)
                    simContext = simContext.copy(homePlmn = Plmn(parts[0], parts[1]))
                }
                "attach_window" -> attachWindow = bool(key, value)
                else -> throw AssertionError("Unknown fixture context key \"$key\"")
            }
        }
    }

    /** Updates the context from [event], as the context service does before the analyzers run. */
    fun observe(event: NormalizedEvent) {
        sawEvent = true
        history.record(event)
        callActivity.value = calls.activity(baseActivity)
        event.net_type_changed?.let { change ->
            if (change.reason == NetTypeChanged.Reason.REASON_USER_POLICY ||
                change.reason == NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION
            ) {
                ownNetTypeChanges += event.ts_elapsed_ns
            }
        }
    }

    override fun simContext(sim: SimSlot): SimContext? = if (sim == SimSlot.DEVICE) null else simContext

    override fun guardContext(event: NormalizedEvent?, sim: SimSlot, simContext: SimContext?): GuardContext =
        ReplayGuard(event, simContext, nowNs)

    private inner class ReplayGuard(
        private val event: NormalizedEvent?,
        private val sim: SimContext?,
        private val now: Long,
    ) : GuardContext {
        override fun eventField(path: List<String>): GuardValue =
            event?.let { ContractFields.read(it, path) } ?: GuardValue.Unknown

        override fun seen(eventType: String, window: Duration?): Boolean? = history.seen(eventType, window, now, event?.seq)

        override fun count(eventType: String, window: Duration): Long? = history.count(eventType, window, now, event?.seq)

        override fun twoGNormalHere(): Boolean = sim?.twoGPresence == TwoGPresence.TWO_G_NORMAL_HERE

        override fun attachWindow(): Boolean = this@ReplayWorld.attachWindow

        override fun roaming(): Boolean? = sim?.roaming

        override fun securityState(): GuardValue =
            GuardValue.ofProtoEnum(sim?.securityState?.name, "SECURITY_STATE_")

        override fun selfInducedNetTypeChange(seconds: Long): Boolean? {
            if (!sawEvent || seconds < 0) return null
            val windowNs = seconds * NS_PER_SECOND
            return ownNetTypeChanges.any { now - it <= windowNs }
        }
    }

    private fun text(key: String, value: FixtureValue): String =
        (value as? FixtureValue.Str)?.value ?: badValue(key, value)

    private fun bool(key: String, value: FixtureValue): Boolean =
        (value as? FixtureValue.Bool)?.value ?: badValue(key, value)

    private fun badValue(key: String, value: FixtureValue): Nothing =
        throw AssertionError("Bad value for fixture context key \"$key\": $value")
}

/**
 * The output of one replay.
 *
 * @property findings every finding, in the order the lane made them.
 * @property stats the counters of the analyzer on the lane.
 */
internal data class ReplayResult(val findings: List<Finding>, val stats: AnalyzerRunStats) {
    /** The findings in the expected-file form, for a comparison with a fixture. */
    val asExpected: List<ExpectedFinding>
        get() = findings.map {
            ExpectedFinding(it.analyzerId, it.analyzerVersion, it.reason, it.rawSeverity, it.evidenceSeqs)
        }
}

/**
 * Replays events through the real SIM lane ([SimPipeline]) with one analyzer, on event time:
 *
 * - The lane gets the events of [sim] and the device-wide events, in file order, as the scheduler
 *   routes them. Events of another SIM are skipped.
 * - Before each event the lane gets a timer tick at the event time, so a timer that ran out
 *   between two events fires before the later event, as the periodic tick of the app does.
 * - The context is updated from each event before the analyzers see it.
 * - The thread CPU clock cannot measure, and the clock does not move within a step, so a step
 *   never counts as over its budget.
 */
internal class AnalyzerReplay(
    private val analyzer: CompiledAnalyzer,
    val world: ReplayWorld = ReplayWorld(),
    private val sim: SimSlot = REPLAY_SIM,
) {
    private var wallMs = REPLAY_BASE_WALL_MS

    private val clock = MonotonicClock { world.nowNs }

    private val pipeline = SimPipeline(
        sim = sim,
        config = SchedulerConfig(),
        factory = FindingFactory(),
        contexts = world,
        clock = clock,
        wallClock = WallClock { wallMs },
        cpuClock = ThreadCpuClock { -1L },
        healthSeq = AtomicLong(0),
        callContext = world,
    ).also { it.updateActive(listOf(analyzer)) }

    private val findings = ArrayList<Finding>()

    /** Replays [events]. With [endNs], a last timer tick runs at that time. */
    fun run(events: List<NormalizedEvent>, endNs: Long? = null): ReplayResult {
        for (event in events) {
            // The call context of the app covers every SIM, so it sees the calls of the other SIM too.
            world.observeCall(event)
            if (event.sim != sim.index && event.sim != SimSlot.DEVICE.index) continue
            tick(event.ts_elapsed_ns)
            if (event.ts_wall_ms > 0) wallMs = event.ts_wall_ms
            world.observe(event)
            findings += pipeline.onEvents(listOf(event)).findings
        }
        if (endNs != null) tick(endNs)
        return ReplayResult(findings.toList(), statsOf())
    }

    /** Replays the events of [fixture], after its context line. */
    fun run(fixture: AnalyzerFixture, endNs: Long? = null): ReplayResult {
        world.apply(fixture.events.context)
        return run(fixture.events.events, endNs)
    }

    private fun tick(atNs: Long) {
        if (atNs > world.nowNs) world.nowNs = atNs
        findings += pipeline.onTick(world.nowNs).findings
    }

    private fun statsOf(): AnalyzerRunStats = pipeline.stats().analyzers.first { it.id == analyzer.id }
}

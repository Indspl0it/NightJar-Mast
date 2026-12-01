package dev.nightjar.mast.detection.analyzers.support

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
import dev.nightjar.mast.core.api.fixtures.AnalyzerFixture
import dev.nightjar.mast.core.api.fixtures.ExpectedFinding
import dev.nightjar.mast.core.api.fixtures.FixtureFiles
import dev.nightjar.mast.core.api.fixtures.FixtureValue
import dev.nightjar.mast.core.api.model.detection.Finding
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.GateResult
import dev.nightjar.mast.core.api.model.detection.SimContext
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.detection.dsl.GuardContext
import dev.nightjar.mast.detection.dsl.GuardEvaluator
import dev.nightjar.mast.detection.dsl.GuardFixtures
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.detection.runtime.compile.AnalyzerCompiler
import dev.nightjar.mast.detection.runtime.compile.CompileResult
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.AnalyzerContextSource
import dev.nightjar.mast.detection.runtime.exec.FindingFactory
import dev.nightjar.mast.detection.runtime.exec.GateChecker
import dev.nightjar.mast.detection.runtime.exec.available
import dev.nightjar.mast.detection.runtime.exec.pipeline
import dev.nightjar.mast.detection.runtime.exec.withStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NormalizedEvent
import kotlin.time.Duration
import dev.nightjar.mast.detection.runtime.exec.simContext as syntheticSimContext

/**
 * Replays the fixtures of one detector through its shipped descriptor, the real guard compiler and
 * one scheduler lane, as the app does. The guard schema and the event field values come from the
 * contract messages ([ContractFields]).
 *
 * A fixture context line can set `attach_window`, `home_network`, `roaming`,
 * `familiar_area`, `two_g_normal_here` and `self_induced_net_type_change` (booleans). A value that
 * is not set is "not known". `self_induced_net_type_change` answers for every window length.
 * The lane has a call context: the line `in_emergency` (boolean) or `emergency_state` (`emergency`)
 * keeps the whole run in an emergency call, and the call-state events of the fixture drive it as
 * they drive the app's call context ([TestCalls]). The lane drops the findings of a rule that is
 * quiet during a call or an emergency call. `seen(Type, window)` and `count(Type, window)` read the fixture events
 * before the checked one ([ReplayHistory]).
 *
 * @param stem the descriptor file name without `.yaml`, for example `silent-call`.
 */
internal class FixtureReplay(private val stem: String) {
    private val detector: String = stem.replace('-', '_')

    val descriptor: AnalyzerDescriptor by lazy { BundledAnalyzers.descriptor(stem) }

    val compiled: CompiledAnalyzer by lazy {
        val compiler = AnalyzerCompiler(ContractFields.schema, GuardEvaluator(nanoTime = GuardFixtures.FROZEN_CLOCK))
        when (val result = compiler.compile(descriptor, "$stem.yaml", emptyMap())) {
            is CompileResult.Ok -> result.analyzer
            is CompileResult.Failed -> throw AssertionError("The shipped descriptor does not compile: ${result.problems}")
        }
    }

    /** The English text of each string resource in the strings file of this detector, by name. */
    val strings: Map<String, String> by lazy {
        val text = moduleFile("src/main/res/values/strings_$detector.xml").readText()
        Regex("<string\\s+name=\"([a-z0-9_]+)\"[^>]*>([^<]*)</string>").findAll(text)
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    /** The names of the string resources in the strings file of this detector. */
    val stringNames: Set<String> get() = strings.keys

    fun fixture(name: String): AnalyzerFixture = AnalyzerFixtures.read(detector, name)

    /** Every fixture name in the folder, sorted. */
    fun fixtureNames(): List<String> =
        AnalyzerFixtures.dir(detector).toFile().list().orEmpty()
            .filter { it.endsWith(FixtureFiles.EVENTS) }
            .map { it.removeSuffix(FixtureFiles.EVENTS) }
            .sorted()

    /** The findings of [fixture], in the order that the lane made them. */
    fun run(fixture: AnalyzerFixture): List<Finding> {
        val values = fixture.events.context.orEmpty()
        val contexts = FlagContexts(values)
        val call = MutableStateFlow(CallActivity.IDLE)
        val callContext = object : CallContext {
            override val state: StateFlow<CallActivity> = call.asStateFlow()
            override val ended: kotlinx.coroutines.flow.SharedFlow<Unit> = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        }
        val lane = pipeline(
            listOf(compiled),
            contexts = contexts,
            factory = FindingFactory(gates = FLAG_GATES),
            callContext = callContext,
        )
        val findings = ArrayList<Finding>()
        var lastNs = 0L
        val stickyEmergency = values["in_emergency"] == FixtureValue.Bool(true) ||
            (values["emergency_state"] as? FixtureValue.Str)?.value == "emergency"
        val base = if (stickyEmergency) CallActivity.EMERGENCY_CALL else CallActivity.IDLE
        val calls = TestCalls()
        for (event in fixture.events.events) {
            // The call context sees a call-state event before the analyzers do, as in the app.
            calls.observe(event)
            call.value = calls.activity(base)
            contexts.history.record(event)
            findings += lane.onEvents(listOf(event)).findings
            lastNs = maxOf(lastNs, event.ts_elapsed_ns)
        }
        val endNs = if (lastNs > Long.MAX_VALUE - END_TICK_NS) Long.MAX_VALUE else lastNs + END_TICK_NS
        contexts.tickNs = endNs
        findings += lane.onTick(endNs).findings
        return findings
    }

    fun run(name: String): List<Finding> = run(fixture(name))

    /** [finding] in the form of an expected file entry. */
    fun asExpected(finding: Finding): ExpectedFinding = ExpectedFinding(
        analyzer = finding.analyzerId,
        version = finding.analyzerVersion,
        reason = finding.reason,
        severity = finding.rawSeverity,
        evidenceSeqs = finding.evidenceSeqs,
    )

    /**
     * Activation inputs: every capability of [usable] is available, every one of [missing] has
     * [status], and every consumed event type arrives with high confidence.
     */
    fun inputs(
        usable: Set<CapabilityId>,
        missing: Set<CapabilityId> = emptySet(),
        status: AvailabilityStatus = AvailabilityStatus.UNAVAILABLE,
    ): ActivationInputs = ActivationInputs(
        capabilities = usable.associateWith { available() } + missing.associateWith { withStatus(status) },
        reachableConfidence = descriptor.consumes.associateWith { Confidence.CONFIDENCE_HIGH },
        providedEventTypes = (usable + missing).associateWith { descriptor.consumes.toSet() },
    )

    private companion object {
        /** The end tick comes this long after the last event, so every descriptor timer runs out. */
        const val END_TICK_NS: Long = 24L * 3_600L * 1_000_000_000L

        /** A stand-in for the app gate checker: the attach window gate from the guard context. */
        val FLAG_GATES = GateChecker { gates, _, context ->
            gates.mapNotNull { gate ->
                val fired = when (gate) {
                    GateId.ATTACH_WINDOW -> context.attachWindow()
                    else -> null
                } ?: return@mapNotNull null
                GateResult(gate, fired, "replay_gate_${gate.id}", emptyMap())
            }
        }
    }
}

/**
 * The SIM context is synthetic. The guard context reads the event, the fixture context line and
 * the history of the fixture events before the checked one (for `seen` and `count`).
 */
private class FlagContexts(private val values: Map<String, FixtureValue>) : AnalyzerContextSource {
    val history = ReplayHistory()

    /** The time of a timer tick, the "now" of a step without an event. */
    var tickNs: Long = 0L

    override fun simContext(sim: SimSlot): SimContext = syntheticSimContext(sim)

    override fun guardContext(event: NormalizedEvent?, sim: SimSlot, simContext: SimContext?): GuardContext =
        FlagGuard(event, values, history, event?.ts_elapsed_ns ?: tickNs)
}

private class FlagGuard(
    private val event: NormalizedEvent?,
    private val values: Map<String, FixtureValue>,
    private val history: ReplayHistory,
    private val nowNs: Long,
) : GuardContext {
    override fun eventField(path: List<String>): GuardValue =
        event?.let { ContractFields.read(it, path) } ?: GuardValue.Unknown

    override fun seen(eventType: String, window: Duration?): Boolean? = history.seen(eventType, window, nowNs, event?.seq)

    override fun count(eventType: String, window: Duration): Long? = history.count(eventType, window, nowNs, event?.seq)

    override fun attachWindow(): Boolean? = flag("attach_window")

    override fun homeNetwork(): Boolean? = flag("home_network")

    override fun roaming(): Boolean? = flag("roaming")

    override fun familiarArea(): Boolean? = flag("familiar_area")

    override fun twoGNormalHere(): Boolean? = flag("two_g_normal_here")

    override fun selfInducedNetTypeChange(seconds: Long): Boolean? = flag("self_induced_net_type_change")

    private fun flag(key: String): Boolean? = (values[key] as? FixtureValue.Bool)?.value
}

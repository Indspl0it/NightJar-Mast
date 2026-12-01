package dev.nightjar.mast.detection.analyzers.support

import dev.nightjar.mast.core.api.analyzer.descriptor.AnalyzerDescriptor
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
import dev.nightjar.mast.detection.dsl.GuardValue
import dev.nightjar.mast.detection.runtime.compile.CompiledAnalyzer
import dev.nightjar.mast.detection.runtime.exec.ActivationInputs
import dev.nightjar.mast.detection.runtime.exec.AnalyzerContextSource
import dev.nightjar.mast.detection.runtime.exec.FindingFactory
import dev.nightjar.mast.detection.runtime.exec.GateChecker
import dev.nightjar.mast.detection.runtime.exec.MonotonicClock
import dev.nightjar.mast.detection.runtime.exec.SchedulerConfig
import dev.nightjar.mast.detection.runtime.exec.SimPipeline
import dev.nightjar.mast.detection.runtime.exec.ThreadCpuClock
import dev.nightjar.mast.detection.runtime.exec.WallClock
import dev.nightjar.mast.detection.runtime.exec.available
import dev.nightjar.mast.detection.runtime.exec.withStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

// Synthetic test data only: test network 001-01, made-up cells, no identities.

/**
 * Runs one shipped descriptor through the real SIM lane ([SimPipeline]) on event time, with a
 * test context that the test can set:
 * - `seen(Type, window)` and `count(Type, window)` come from a [ReplayHistory] of every earlier
 *   event of the run. With [historyKnown] false both answers are unknown, as after a gap.
 * - `selfInducedNetTypeChange(seconds)` is true when a network type change by the user policy or
 *   by NightJar came within the window.
 * - [familiarArea], [attachWindow] and [roaming] are the answers of those functions. Null means
 *   not known.
 * - [inEmergency] and the call-state events of every SIM make the call context of the lane. The
 *   lane drops the findings of a rule that is quiet during a call or an emergency call.
 * The gate checker fires the attach window and roaming gates from the same answers.
 *
 * Before each event the lane gets a timer tick at the event time, so a timer that ran out between
 * two events fires first. Events of the other SIM are skipped; device-wide events are kept.
 *
 * @param stem the descriptor file name without `.yaml`, for example `null-cipher`.
 */
internal class DslLane(stem: String, private val sim: SimSlot = SimSlot(0)) {
    val descriptor: AnalyzerDescriptor = BundledAnalyzers.descriptor(stem)

    val compiled: CompiledAnalyzer = BundledAnalyzers.compile(stem)

    var familiarArea: Boolean? = false
    var attachWindow: Boolean? = false
    var roaming: Boolean? = false
    /**
     * True while the lane is in an emergency call besides the calls of the events. The call-state
     * events drive the call context too ([TestCalls]).
     */
    var inEmergency: Boolean = false

    private val calls = TestCalls()
    private val call = MutableStateFlow(CallActivity.IDLE)

    private val callContext = object : CallContext {
        override val state: StateFlow<CallActivity> = call.asStateFlow()
        override val ended: kotlinx.coroutines.flow.SharedFlow<Unit> = kotlinx.coroutines.flow.MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    }

    private val history = ReplayHistory()

    var historyKnown: Boolean
        get() = history.known
        set(value) {
            history.known = value
        }

    private val ownNetTypeChanges = ArrayList<Long>()
    private var nowNs = 0L
    private var wallMs = REPLAY_BASE_WALL_MS

    private val contexts = object : AnalyzerContextSource {
        override fun simContext(sim: SimSlot): SimContext? = if (sim.isDevice) null else replaySimContext(sim)

        override fun guardContext(event: NormalizedEvent?, sim: SimSlot, simContext: SimContext?): GuardContext =
            Guard(event, nowNs)
    }

    private val gates = GateChecker { wanted, _, context ->
        wanted.mapNotNull { gate ->
            val fired = when (gate) {
                GateId.ATTACH_WINDOW -> context.attachWindow()
                GateId.ROAMING_FOREIGN_PLMN -> context.roaming()
                else -> null
            } ?: return@mapNotNull null
            GateResult(gate, fired, "test_gate_${gate.id}", emptyMap())
        }
    }

    private val pipeline = SimPipeline(
        sim = sim,
        config = SchedulerConfig(),
        factory = FindingFactory(gates = gates),
        contexts = contexts,
        clock = MonotonicClock { nowNs },
        wallClock = WallClock { wallMs },
        cpuClock = ThreadCpuClock { -1L },
        healthSeq = AtomicLong(0),
        callContext = callContext,
    ).also { it.updateActive(listOf(compiled)) }

    /** Replays [events] in list order. With [endNs], a last timer tick runs at that time. */
    fun run(events: List<NormalizedEvent>, endNs: Long? = null): List<Finding> {
        val findings = ArrayList<Finding>()
        for (event in events) {
            // The call context of the app covers every SIM, so it sees the calls of the other SIM too.
            calls.observe(event)
            if (event.sim != sim.index && event.sim != SimSlot.DEVICE.index) continue
            tick(event.ts_elapsed_ns, findings)
            if (event.ts_wall_ms > 0) wallMs = event.ts_wall_ms
            history.record(event)
            call.value = calls.activity(if (inEmergency) CallActivity.EMERGENCY_CALL else CallActivity.IDLE)
            findings += pipeline.onEvents(listOf(event)).findings
            // An own change counts for the steps after it, never for its own step.
            val reason = event.net_type_changed?.reason
            if (reason == NetTypeChanged.Reason.REASON_USER_POLICY || reason == NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION) {
                ownNetTypeChanges += event.ts_elapsed_ns
            }
        }
        if (endNs != null) tick(endNs, findings)
        return findings
    }

    /** Activation inputs: [usable] available, [missing] with [status], every source high. */
    fun inputs(
        usable: Set<CapabilityId>,
        missing: Set<CapabilityId> = emptySet(),
        status: AvailabilityStatus = AvailabilityStatus.UNAVAILABLE,
    ): ActivationInputs = ActivationInputs(
        capabilities = usable.associateWith { available() } + missing.associateWith { withStatus(status) },
        reachableConfidence = descriptor.consumes.associateWith { Confidence.CONFIDENCE_HIGH },
        providedEventTypes = (usable + missing).associateWith { descriptor.consumes.toSet() },
    )

    private fun tick(atNs: Long, into: MutableList<Finding>) {
        if (atNs > nowNs) nowNs = atNs
        into += pipeline.onTick(nowNs).findings
    }

    private inner class Guard(private val event: NormalizedEvent?, private val now: Long) : GuardContext {
        override fun eventField(path: List<String>): GuardValue =
            event?.let { ContractFields.read(it, path) } ?: GuardValue.Unknown

        override fun seen(eventType: String, window: Duration?): Boolean? = history.seen(eventType, window, now, event?.seq)

        override fun count(eventType: String, window: Duration): Long? = history.count(eventType, window, now, event?.seq)

        override fun selfInducedNetTypeChange(seconds: Long): Boolean? {
            if (seconds < 0) return null
            val windowNs = seconds * NS_PER_SECOND
            return ownNetTypeChanges.any { it <= now && now - it <= windowNs }
        }

        override fun familiarArea(): Boolean? = this@DslLane.familiarArea

        override fun attachWindow(): Boolean? = this@DslLane.attachWindow

        override fun roaming(): Boolean? = this@DslLane.roaming
    }
}

package dev.nightjar.mast.enforcement.runtime

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.fakes.plugin.FakeEventBus
import dev.nightjar.mast.core.api.fakes.service.FakeClock
import dev.nightjar.mast.core.api.fakes.store.FakeJournalStore
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import nightjar.contract.v1.EnforcementEvent

/** Synthetic values in canonical form. */
internal object Values {
    const val PREV: String = "01"
    const val NEW: String = "02"
    const val OTHER: String = "ff"
}

/** Thrown to stand for a process kill: it is an [Error], so the runtime does not catch it. */
internal class KillSignal(point: String) : Error("killed at $point")

/** One setting on a simulated device. */
internal class FakeDevice(var value: String? = Values.PREV, var absent: Boolean = false) {
    /** False makes every read return "not known". */
    var readable: Boolean = true

    fun state(target: Target): ActualState =
        if (!readable) ActualState.unknown(target) else ActualState(target, if (absent) null else value, absent)

    fun set(newValue: String?) {
        value = newValue
        absent = newValue == null
    }
}

/** How the fake action applies a change. */
internal enum class ApplyMode {
    WRITE,
    WRITE_OTHER,
    REFUSE,
    FAIL,
    UNCERTAIN_WRITTEN,
    UNCERTAIN_NOT_WRITTEN,
    THROW_AFTER_WRITE,
    THROW_BEFORE_WRITE,
    HANG,
    SLOW_WRITE,
    KILL_BEFORE_WRITE,
    KILL_AFTER_WRITE,
}

/** How the fake action reverts a change. */
internal enum class RevertMode { WRITE, FAIL, THROW, KILL_BEFORE_WRITE, KILL_AFTER_WRITE }

/**
 * An action over one [FakeDevice] setting. Like a guarded writer, apply and revert write only while
 * the device holds the expected previous value. [calls] records every step in order.
 */
internal class FakeAction(
    val device: FakeDevice,
    override val featureId: String = "block_2g",
    override val signallingCost: Boolean = false,
    private val risky: Boolean = false,
    id: String = "block_2g_action",
    private val mechanism: String = MECHANISM,
) : ActionPlugin {
    override val meta: PluginMeta = PluginMeta(id, 1, 1..1, emptySet(), emptySet())

    val calls = mutableListOf<String>()
    var applyMode: ApplyMode = ApplyMode.WRITE
    var revertMode: RevertMode = RevertMode.WRITE
    var preflightResult: PreflightResult = PreflightResult.Ready
    var verifyOverride: ((Plan) -> VerifyResult)? = null
    var observeThrows: Boolean = false
    var onApply: (suspend (Plan, TxnId) -> Unit)? = null
    val reverted = mutableListOf<JournalRecord>()

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(mechanism, risky)

    override suspend fun observe(target: Target): ActualState {
        calls += "observe"
        if (observeThrows) error("observe failed")
        return device.state(target)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        calls += "plan"
        return PlanOutcome.of(desired, actual, mechanism, risky)
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        calls += "preflight"
        return preflightResult
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        calls += "apply"
        onApply?.invoke(plan, txn)
        val expected = plan.expects(device.state(plan.target))
        return when (applyMode) {
            ApplyMode.WRITE -> writeIf(expected, plan.newValue) { ApplyResult.Applied(plan.newValue) }
            ApplyMode.WRITE_OTHER -> writeIf(expected, Values.OTHER) { ApplyResult.Applied(Values.OTHER) }
            ApplyMode.REFUSE -> ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "refused")
            ApplyMode.FAIL -> ApplyResult.Failed("failed")
            ApplyMode.UNCERTAIN_WRITTEN -> writeIf(expected, plan.newValue) { ApplyResult.Uncertain("lost") }
            ApplyMode.UNCERTAIN_NOT_WRITTEN -> ApplyResult.Uncertain("lost")
            ApplyMode.THROW_AFTER_WRITE -> {
                if (expected) device.set(plan.newValue)
                error("apply crashed")
            }
            ApplyMode.THROW_BEFORE_WRITE -> error("apply crashed")
            ApplyMode.HANG -> awaitCancellation()
            ApplyMode.SLOW_WRITE -> {
                delay(SLOW_MS)
                writeIf(expected, plan.newValue) { ApplyResult.Applied(plan.newValue) }
            }
            ApplyMode.KILL_BEFORE_WRITE -> throw KillSignal("apply before write")
            ApplyMode.KILL_AFTER_WRITE -> {
                if (expected) device.set(plan.newValue)
                throw KillSignal("apply after write")
            }
        }
    }

    private fun writeIf(expected: Boolean, value: String, result: () -> ApplyResult): ApplyResult {
        if (!expected) return ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "not the previous value")
        device.set(value)
        return result()
    }

    override suspend fun verify(plan: Plan): VerifyResult {
        calls += "verify"
        verifyOverride?.let { return it(plan) }
        return VerifyResult.of(plan, device.state(plan.target))
    }

    override suspend fun revert(record: JournalRecord): RevertResult {
        calls += "revert"
        reverted += record
        val target = Target(record.featureId, record.sim ?: SimSlot.DEVICE)
        RevertResult.precheck(record, device.state(target))?.let { return it }
        return when (revertMode) {
            RevertMode.WRITE -> {
                device.set(if (record.prevAbsent) null else record.prevValue)
                RevertResult.Reverted(record.prevValue)
            }
            RevertMode.FAIL -> RevertResult.Failed("revert failed")
            RevertMode.THROW -> error("revert crashed")
            RevertMode.KILL_BEFORE_WRITE -> throw KillSignal("revert before write")
            RevertMode.KILL_AFTER_WRITE -> {
                device.set(if (record.prevAbsent) null else record.prevValue)
                throw KillSignal("revert after write")
            }
        }
    }

    fun target(sim: Int = 0): Target = Target(featureId, SimSlot(sim))

    fun desired(value: String = Values.NEW, sim: Int = 0): DesiredState = DesiredState(target(sim), value, "test")

    fun request(value: String = Values.NEW, sim: Int = 0, trigger: String = "policy"): EnforcementRequest =
        EnforcementRequest(this, desired(value, sim), trigger)

    companion object {
        const val MECHANISM: String = "allowed_network_types"
        const val SLOW_MS: Long = 1_000L
    }
}

/** A log that keeps every message. */
internal class FakeLog : EnforcementLog {
    val messages = mutableListOf<String>()

    override fun warn(message: String, error: Throwable?) {
        messages += message
    }
}

/** A bound check whose answer a test sets. */
internal class FakeCheck(
    override val name: String,
    var result: PreflightResult = PreflightResult.Ready,
    var onCheck: (suspend (PreflightContext) -> Unit)? = null,
    var down: Boolean = false,
) : PreflightCheck {
    val seen = mutableListOf<PreflightContext>()

    override val systemDown: Boolean get() = down

    override suspend fun check(context: PreflightContext): PreflightResult {
        seen += context
        onCheck?.invoke(context)
        return result
    }
}

/** Everything a runtime test needs, wired together, with the shared fakes of `:core:api`. */
internal class Rig(
    val checks: Set<PreflightCheck> = emptySet(),
    val clock: FakeClock = FakeClock(startElapsedNs = START_NS),
    val journal: FakeJournalStore = FakeJournalStore { clock.wallMs() },
    val bus: FakeEventBus = FakeEventBus(),
    val log: FakeLog = FakeLog(),
    val config: RuntimeConfig = RuntimeConfig.DEFAULT,
    val unsaved: dev.nightjar.mast.enforcement.snapshot.UnsavedPriors = dev.nightjar.mast.enforcement.snapshot.UnsavedPriors(),
    val callContext: dev.nightjar.mast.core.api.service.control.CallContext =
        dev.nightjar.mast.core.api.service.control.CallContext.NONE,
) {
    val runtime: EnforcementRuntime = newRuntime()

    /** A new runtime over the same journal, as after a process restart. */
    fun newRuntime(): EnforcementRuntime =
        EnforcementRuntime(journal, checks, bus, clock, log, config, unsaved = unsaved, calls = callContext)

    /** The only journal record, as persisted. */
    fun only(): JournalRecord = journal.persisted.single()

    /** The phases of the published step events, in order. */
    fun phases(): List<EnforcementEvent.Phase> = bus.publishedEvents.mapNotNull { it.enforcement_event?.phase }

    companion object {
        const val START_NS: Long = 1_000_000_000L
    }
}

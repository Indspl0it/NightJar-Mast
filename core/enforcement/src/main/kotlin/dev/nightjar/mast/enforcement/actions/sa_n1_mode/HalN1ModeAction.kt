package dev.nightjar.mast.enforcement.actions.sa_n1_mode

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
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** The 5G standalone (N1 mode) setting of one SIM through the radio HAL. The app binds it. */
interface N1ModePort {
    /** True when N1 mode is on for [sim], false when off, null when it cannot be read. */
    suspend fun read(sim: SimSlot): Boolean?

    /** Turns N1 mode on or off for [sim] inside the journal transaction [txn]. */
    suspend fun set(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult
}

/** The N1 mode that each SIM had before NightJar turned it on, by SIM index. */
@Serializable
data class N1ModeMemory(val before: Map<String, Boolean> = emptyMap())

/**
 * Prefer 5G standalone on phones without an OEM 5G mode service: `on` turns N1 mode on through
 * the radio HAL ([N1ModePort]). It never removes a network type.
 *
 * Values, in the canonical form of this action: [OFF] (`00`) when NightJar enforces nothing on the
 * SIM, [ON] (`01`) while NightJar enforces N1 mode and the HAL reports it on. Before the first
 * change the action stores the N1 mode that the SIM had; off, and a revert to off, set it again
 * and remove the SIM from the memory. The policy turns the feature on only when the SIM has a
 * concealment key (the capability [SUCI_PROFILE]).
 *
 * Every change runs at once. None waits for a call. Off goes back to the stored mode. A memory that
 * cannot be read counts as empty. A memory that cannot be written never stops a change: it runs, and
 * the result says that the earlier mode was not saved.
 */
class HalN1ModeAction(
    private val port: N1ModePort?,
    private val memory: ActionMemoryStore<N1ModeMemory>,
) : ActionPlugin {
    override val featureId: String = FEATURE_ID
    override val signallingCost: Boolean = true

    override val meta: PluginMeta = PluginMeta(
        id = FEATURE_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(N1_MODE_CONTROL, SUCI_PROFILE),
        provides = emptySet(),
    )

    private val mutex = Mutex()

    /** True when the HAL answers a read of N1 mode on [sim]. */
    suspend fun available(sim: SimSlot): Boolean = port?.read(sim) != null

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM, risky = true)

    override suspend fun observe(target: Target): ActualState {
        val hal = port ?: return ActualState.unknown(target)
        if (target.featureId != featureId || target.sim.isDevice) return ActualState.unknown(target)
        val stored = memory.load() ?: N1ModeMemory()
        val now = hal.read(target.sim) ?: return ActualState.unknown(target)
        return ActualState(target, if (keyOf(target.sim) in stored.before && now) ON else OFF)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != featureId || desired.value !in VALUES) return PlanOutcome.Unknown
        if (!actual.known) return PlanOutcome.Unknown
        if (desired.value == actual.value) {
            // Off while a mode is still stored (a modem restart turned N1 off): clear the memory.
            val leftover = desired.value == OFF && memory.load()?.before?.containsKey(keyOf(desired.target.sim)) == true
            if (!leftover) return PlanOutcome.NoChange
        }
        val previous = actual.value ?: return PlanOutcome.Unknown
        // A plan must change the value. Clearing a stored mode keeps the value (off), so that plan states
        // no item before; its revert goes back to off, the same state.
        val clearsLeftover = previous == desired.value
        return PlanOutcome.Change(
            Plan(desired.target, previous.takeUnless { clearsLeftover }, clearsLeftover, desired.value, MECHANISM, risky = true),
        )
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        port ?: return PreflightResult.Unsupported
        if (plan.newValue !in VALUES) return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "unknown value")
        // An N1 mode that cannot be read does not stop the change: it applies and the old mode is not saved.
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val hal = port ?: return ApplyResult.Unsupported
        if (plan.newValue !in VALUES) return ApplyResult.Failed("unknown value")
        val on = plan.newValue == ON
        return withContext(NonCancellable) {
            mutex.withLock {
                when (val step = transition(hal, plan.target.sim, on, txn)) {
                    is Step.Done -> ApplyResult.Applied(step.value).savedFlag(step.saved)
                    is Step.Failed -> ApplyResult.Failed(step.detail)
                    is Step.Uncertain -> ApplyResult.Uncertain(step.detail)
                    is Step.Refused -> ApplyResult.Refused(step.reason, step.detail)
                }
            }
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult {
        if (record.featureId != featureId || record.mechanism != MECHANISM) return RevertResult.Unsupported
        if (record.state == JournalState.ABORTED || record.state == JournalState.REVERTED) {
            return RevertResult.NothingToRevert("The transaction changed nothing to revert.")
        }
        val hal = port ?: return RevertResult.Unsupported
        val sim = record.sim ?: return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "no SIM in the record")
        val on = (if (record.prevAbsent) OFF else record.prevValue) == ON
        // A memory that cannot be read holds no earlier mode, so nothing is known to revert.
        if (memory.load() == null) return RevertResult.NothingToRevert("The action memory cannot be read, so no earlier N1 mode is known.")
        return withContext(NonCancellable) {
            mutex.withLock {
                when (val step = transition(hal, sim, on, record.txnId)) {
                    is Step.Done -> RevertResult.Reverted(step.value)
                    is Step.Failed -> RevertResult.Failed(step.detail)
                    is Step.Uncertain -> RevertResult.Uncertain(step.detail)
                    is Step.Refused -> RevertResult.Refused(step.reason, step.detail)
                }
            }
        }
    }

    private sealed interface Step {
        data class Done(val value: String, val saved: Boolean = true) : Step
        data class Failed(val detail: String) : Step
        data class Uncertain(val detail: String) : Step
        data class Refused(val reason: RefuseReason, val detail: String) : Step
    }

    /** Turns NightJar's N1 mode on (store the mode, then set it) or off (set the stored mode, then forget it). */
    private suspend fun transition(hal: N1ModePort, sim: SimSlot, on: Boolean, txn: TxnId): Step {
        val stored = memory.load() ?: N1ModeMemory()
        val key = keyOf(sim)
        // A mode that cannot be read is null: the change still runs, and the old mode is not saved.
        val now = hal.read(sim)
        if (on) {
            // The memory goes to disk before the change, so the stored mode is not lost. When it
            // cannot be written, the change still runs and the result says so.
            val saved = key in stored.before || (now != null && memory.save(stored.copy(before = stored.before + (key to now))))
            if (now == true) return Step.Done(ON, saved)
            return setAndCheck(hal, sim, true, txn) ?: Step.Done(ON, saved)
        }
        val back = stored.before[key] ?: return Step.Done(OFF)
        if (now != back) setAndCheck(hal, sim, back, txn)?.let { return it }
        // The earlier mode is back. A memory that cannot be written is no error.
        memory.save(stored.copy(before = stored.before - key))
        return Step.Done(OFF)
    }

    /** Sets [enabled] and reads it back. Null when the HAL reports [enabled] afterwards. */
    private suspend fun setAndCheck(hal: N1ModePort, sim: SimSlot, enabled: Boolean, txn: TxnId): Step? {
        when (val result = hal.set(sim, enabled, txn)) {
            is ControlResult.Done -> Unit
            is ControlResult.Refused -> return Step.Refused(result.reason, result.detail)
            is ControlResult.Failed -> return Step.Failed(result.error)
            ControlResult.Unsupported -> return Step.Failed("unsupported")
        }
        return when (hal.read(sim)) {
            enabled -> null
            null -> Step.Uncertain("read_back_failed")
            else -> Step.Uncertain("read_back_mismatch")
        }
    }

    companion object {
        /** The feature ID, shared with the OEM 5G mode actions. */
        const val FEATURE_ID: String = "sa_n1_mode"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "hal_n1_mode"

        /** NightJar enforces N1 mode. */
        const val ON: String = "01"

        /** NightJar enforces nothing. */
        const val OFF: String = "00"

        val N1_MODE_CONTROL: CapabilityId = CapabilityId("ctl.n1.mode")
        val SUCI_PROFILE: CapabilityId = CapabilityId("obs.sim.suci_profile")

        private val VALUES = setOf(ON, OFF)

        private fun keyOf(sim: SimSlot): String = sim.index.toString()

        /** Encodes a feature value: `on` and `off` only. */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> ON
            "off" -> OFF
            else -> null
        }
    }
}

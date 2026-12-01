package dev.nightjar.mast.oem.oplus.samode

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
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The 5G mode feature on OPLUS phones, per SIM: `on` sets the 5G mode of the profile
 * ([OplusSaModeConfig.onMode]) through the OPLUS 5G mode service.
 *
 * Values, in the canonical form of this action: [OFF] (`00`) when NightJar enforces nothing on the
 * slot, [ON] (`01`) while NightJar enforces the mode and the modem reports it. A modem restart puts
 * back the user mode of the phone; the slot then shows `00` and the reconciler applies the mode
 * again.
 *
 * Record and restore: before NightJar first changes a slot it stores the mode that the modem
 * reports ([SaModeMemoryStore]), and the memory goes to disk before the mode changes. Off, and a
 * revert to off, set the recorded mode again and then remove the slot from the memory.
 *
 * Read-back: the service can answer true and change nothing. After each set the action reads the
 * mode from the modem again. A mode that does not match is a failure.
 *
 * Every change runs at once. None waits for a call. Off goes back to the recorded mode.
 */
class OplusSaModeAction(
    private val port: OplusSaModePort,
    private val source: OplusSaModeConfigSource,
    private val memory: SaModeMemoryStore,
    private val priors: OplusPriorRecorder = OplusPriorRecorder.NONE,
) : ActionPlugin {
    override val featureId: String = FEATURE_ID

    override val signallingCost: Boolean = true

    override val meta: PluginMeta = PluginMeta(
        id = FEATURE_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = REQUIRES,
        provides = emptySet(),
    )

    private val mutex = Mutex()

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM, risky = true)

    override suspend fun observe(target: Target): ActualState {
        if (target.featureId != featureId) return ActualState.unknown(target)
        val slot = slotOf(target.sim) ?: return ActualState.unknown(target)
        return mutex.withLock {
            val recorded = memory.load() ?: return@withLock ActualState.unknown(target)
            val value = valueOf(slot, recorded) ?: return@withLock ActualState.unknown(target)
            ActualState(target, value)
        }
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != featureId || desired.value !in VALUES) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        val slot = slotOf(desired.target.sim) ?: return PlanOutcome.Unknown
        if (desired.value == actual.value) {
            // Off while a mode is still recorded (a modem restart put back the user mode): clear it.
            val leftover = desired.value == OFF && memory.load()?.containsKey(slot) == true
            if (!leftover) return PlanOutcome.NoChange
        }
        val previous = actual.value ?: return PlanOutcome.Unknown
        // A plan must change the value. Clearing a leftover record keeps the value (off), so that
        // plan states no previous value. A revert of it goes back to off, which is the same state.
        val clearsLeftover = previous == desired.value
        return PlanOutcome.Change(
            Plan(
                target = desired.target,
                previousValue = if (clearsLeftover) null else previous,
                previousAbsent = clearsLeftover,
                newValue = desired.value,
                mechanism = MECHANISM,
                risky = true,
            ),
        )
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (plan.target.featureId != featureId || plan.mechanism != MECHANISM) return PreflightResult.Unsupported
        val slot = slotOf(plan.target.sim) ?: return PreflightResult.Unsupported
        if (plan.newValue !in VALUES) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The value ${plan.newValue} is not known.")
        }
        source.config() ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The profile has no 5G mode data.")
        memory.load() ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The action memory cannot be read.")
        port.read(slot) ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The 5G mode cannot be read.")
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val slot = slotOf(plan.target.sim) ?: return ApplyResult.Unsupported
        if (plan.newValue !in VALUES) return ApplyResult.Failed("The value ${plan.newValue} is not known.")
        val on = plan.newValue == ON
        return withContext(NonCancellable) {
            mutex.withLock {
                val recorded = memory.load()
                    ?: return@withLock ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "The action memory cannot be read.")
                val current = valueOf(slot, recorded) ?: return@withLock ApplyResult.Failed("The 5G mode cannot be read.")
                if (!plan.previousAbsent && current != plan.previousValue) {
                    return@withLock ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "Expected ${plan.previousValue}, found $current.")
                }
                when (val step = transition(slot, recorded, on, putBack = false)) {
                    is Step.Done -> ApplyResult.Applied(step.readBack)
                    is Step.Failed -> ApplyResult.Failed(step.detail)
                    is Step.Uncertain -> ApplyResult.Uncertain(step.detail)
                }
            }
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult {
        if (record.featureId != featureId || record.mechanism != MECHANISM) return RevertResult.Unsupported
        val sim = record.sim ?: SimSlot.DEVICE
        val slot = slotOf(sim) ?: return RevertResult.Unsupported
        val back = if (record.prevAbsent) OFF else record.prevValue
        if (back !in VALUES) return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "The earlier value is not known.")
        val on = back == ON
        return withContext(NonCancellable) {
            mutex.withLock {
                val recorded = memory.load() ?: return@withLock RevertResult.Failed("The action memory cannot be read.")
                val current = valueOf(slot, recorded) ?: return@withLock RevertResult.Failed("The 5G mode cannot be read.")
                RevertResult.precheck(record, ActualState(Target(featureId, sim), current))?.let { return@withLock it }
                when (val step = transition(slot, recorded, on, putBack = true)) {
                    is Step.Done -> RevertResult.Reverted(step.readBack)
                    is Step.Failed -> RevertResult.Failed(step.detail)
                    is Step.Uncertain -> RevertResult.Uncertain(step.detail)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------

    private fun slotOf(sim: SimSlot): Int? =
        if (sim.isDevice || sim.index !in 0..OplusSaModeConfig.MAX_SLOT) null else sim.index

    /** The value of [slot]: [ON] while the slot is recorded and the modem reports the mode. */
    private suspend fun valueOf(slot: Int, recorded: Map<Int, Int>): String? {
        val config = source.config() ?: return null
        val mode = port.read(slot) ?: return null
        return if (slot in recorded && mode == config.onMode) ON else OFF
    }

    private sealed interface Step {
        data class Done(val readBack: String) : Step
        data class Failed(val detail: String) : Step
        data class Uncertain(val detail: String) : Step
    }

    /**
     * Moves [slot] to the mode of the profile ([on]) or back to its recorded mode. The caller holds
     * [mutex]. A put-back ([putBack]) never needs a record outside the app.
     */
    private suspend fun transition(slot: Int, recorded: Map<Int, Int>, on: Boolean, putBack: Boolean): Step {
        val config = source.config() ?: return Step.Failed("The profile has no 5G mode data.")
        val mode = port.read(slot) ?: return Step.Failed("The 5G mode cannot be read.")
        return if (on) turnOn(slot, recorded, config.onMode, mode, putBack) else turnOff(slot, recorded, mode)
    }

    private suspend fun turnOn(slot: Int, recorded: Map<Int, Int>, onMode: Int, mode: Int, putBack: Boolean): Step {
        val known = recorded.containsKey(slot)
        // The stock mode also goes outside the app, so that the bridge can put it back after an
        // uninstall. A mode that cannot be kept there is still changed, and the log says so.
        val stock = recorded[slot] ?: mode
        if (!putBack && mode != onMode && !priors.record(slot, stock)) {
            NjLog.w(LOG_TAG, "The 5G mode was not kept outside the app. The change was made, and the old value was not saved.")
        }
        // Write-ahead: the mode before the change is on disk before the modem changes.
        val ahead = if (known) recorded else recorded + (slot to mode)
        if (!known && !memory.save(ahead)) return Step.Failed("The action memory was not stored. Nothing was set.")
        if (mode != onMode) {
            val taken = port.write(slot, onMode)
            val readBack = port.read(slot)
            if (readBack != onMode) {
                // Nothing changed (also a "true" answer that changed nothing): forget the new record.
                if (readBack == mode && !known && !memory.save(recorded)) {
                    return Step.Uncertain("The 5G mode did not change, and the action memory was not restored.")
                }
                return when {
                    readBack == null -> Step.Uncertain("The 5G mode cannot be read back.")
                    taken -> Step.Failed("The service answered true but the modem reports mode $readBack.")
                    else -> Step.Failed("The service did not take mode $onMode.")
                }
            }
        }
        return Step.Done(ON)
    }

    private suspend fun turnOff(slot: Int, recorded: Map<Int, Int>, mode: Int): Step {
        val before = recorded[slot] ?: return Step.Done(OFF)
        if (mode != before) {
            val taken = port.write(slot, before)
            val readBack = port.read(slot)
            if (readBack != before) {
                return when {
                    readBack == null -> Step.Uncertain("The 5G mode cannot be read back.")
                    taken -> Step.Failed("The service answered true but the modem reports mode $readBack.")
                    else -> Step.Failed("The service did not take mode $before.")
                }
            }
        }
        if (!memory.save(recorded - slot)) return Step.Uncertain("The mode is back, but the action memory was not updated.")
        return Step.Done(OFF)
    }

    companion object {
        /** The feature and action ID. */
        const val FEATURE_ID: String = "sa_n1_mode"

        /** NightJar enforces nothing on the slot. */
        const val OFF: String = "00"

        /** NightJar enforces the 5G mode of the profile on the slot. */
        const val ON: String = "01"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "oplus_sa_mode"

        /** The name of the 5G mode of one SIM slot in the stock snapshot: the mode number. */
        const val STOCK_KEY: String = "oplus_sa_mode"

        private const val LOG_TAG: String = "NjOplusSaMode"

        /** The control capability of the 5G mode. */
        val N1_MODE_CONTROL: CapabilityId = CapabilityId("ctl.n1.mode")

        /** The SIM concealment key observation that the feature descriptor needs. */
        val SUCI_PROFILE: CapabilityId = CapabilityId("obs.sim.suci_profile")

        private val REQUIRES: Set<CapabilityId> = setOf(N1_MODE_CONTROL, SUCI_PROFILE)

        private val VALUES: Set<String> = setOf(OFF, ON)

        /** The feature values that select [ON]. */
        private val ON_VALUES: Set<String> = setOf("on", "on_where_available")

        /** The canonical value of a feature value, or null when the action cannot back it. */
        fun encode(featureValue: String): String? = when (featureValue) {
            "off" -> OFF
            in ON_VALUES -> ON
            else -> null
        }
    }
}

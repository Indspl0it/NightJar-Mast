package dev.nightjar.mast.oem.oplus.scene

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
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.oem.oplus.ril.OplusRilCapabilities
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.oem.oplus.ril.OplusScenes
import dev.nightjar.mast.oem.oplus.samode.SaModeMemoryStore
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Ignore network redirections to 2G and 3G on OPLUS phones: `on` enters the modem scene that the
 * device profile names (`oem.oplus.subsys_scenes`) on each SIM slot that answers, through the
 * hook in the OEM subsystem process.
 *
 * The feature is for the whole phone, not one SIM: the target is [SimSlot.DEVICE] and the action
 * works on every slot whose scene state can be read.
 *
 * Values, in the canonical form of this action: [ON] (`01`) while NightJar recorded every
 * answering slot and the modem reports the scene entered on each; else [OFF] (`00`). The OEM scene
 * service sends its own scene state again after each radio power-on. The slot then shows the scene
 * exited, the value is `00`, and the reconciler enters the scene again.
 *
 * Record and restore: before NightJar first changes a slot it stores the scene state that the
 * modem reports ([SaModeMemoryStore], one state per slot), and the memory goes to disk before the
 * scene changes. Off, and a revert to off, set the recorded state again and then remove the slot
 * from the memory.
 *
 * Read-back: after each send the action reads the scene state again (`getSceneMode`). A state that
 * does not match is a failure.
 *
 * Every change runs at once. None waits for a call. Off goes back to the recorded state.
 */
class IgnoreLegacyRedirectAction(
    private val port: OplusScenePort,
    private val memory: SaModeMemoryStore,
) : ActionPlugin {
    override val featureId: String = FEATURE_ID

    override val signallingCost: Boolean = false

    override val meta: PluginMeta = PluginMeta(
        id = FEATURE_ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(OplusRilCapabilities.IGNORE_23G),
        provides = emptySet(),
    )

    private val mutex = Mutex()

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM, risky = true)

    override suspend fun observe(target: Target): ActualState {
        if (target.featureId != featureId || !target.sim.isDevice) return ActualState.unknown(target)
        return mutex.withLock {
            val recorded = memory.load() ?: return@withLock ActualState.unknown(target)
            val states = readAll() ?: return@withLock ActualState.unknown(target)
            ActualState(target, valueOf(states, recorded))
        }
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != featureId || desired.value !in VALUES) return PlanOutcome.Unknown
        if (!desired.target.sim.isDevice || !actual.known || actual.absent) return PlanOutcome.Unknown
        if (desired.value == actual.value) {
            // Off while a state is still recorded (the OEM exited the scene itself): clear it.
            val leftover = desired.value == OFF && memory.load()?.isNotEmpty() == true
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
        if (!plan.target.sim.isDevice) return PreflightResult.Unsupported
        if (plan.newValue !in VALUES) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The value ${plan.newValue} is not known.")
        }
        memory.load() ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The action memory cannot be read.")
        readAll() ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The scene state cannot be read on any SIM slot.")
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        if (!plan.target.sim.isDevice) return ApplyResult.Unsupported
        if (plan.newValue !in VALUES) return ApplyResult.Failed("The value ${plan.newValue} is not known.")
        val on = plan.newValue == ON
        return withContext(NonCancellable) {
            mutex.withLock {
                val recorded = memory.load()
                    ?: return@withLock ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "The action memory cannot be read.")
                val states = readAll() ?: return@withLock ApplyResult.Failed("The scene state cannot be read on any SIM slot.")
                val current = valueOf(states, recorded)
                if (!plan.previousAbsent && current != plan.previousValue) {
                    return@withLock ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "Expected ${plan.previousValue}, found $current.")
                }
                when (val step = transition(states, recorded, on, txn)) {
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
        if (!sim.isDevice) return RevertResult.Unsupported
        val back = if (record.prevAbsent) OFF else record.prevValue
        if (back !in VALUES) return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "The earlier value is not known.")
        val on = back == ON
        return withContext(NonCancellable) {
            mutex.withLock {
                val recorded = memory.load() ?: return@withLock RevertResult.Failed("The action memory cannot be read.")
                val states = readAll() ?: return@withLock RevertResult.Failed("The scene state cannot be read on any SIM slot.")
                RevertResult.precheck(record, ActualState(Target(featureId, sim), valueOf(states, recorded)))?.let { return@withLock it }
                when (val step = transition(states, recorded, on, record.txnId)) {
                    is Step.Done -> RevertResult.Reverted(step.readBack)
                    is Step.Failed -> RevertResult.Failed(step.detail)
                    is Step.Uncertain -> RevertResult.Uncertain(step.detail)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------

    /** The scene state of each slot that answers, or null when no slot answers. */
    private suspend fun readAll(): Map<Int, Int>? {
        val states = LinkedHashMap<Int, Int>()
        for (slot in 0..MAX_SLOT) {
            port.read(slot)?.let { states[slot] = it }
        }
        return states.takeIf { it.isNotEmpty() }
    }

    /** [ON] while every answering slot is recorded and reports the scene entered. */
    private fun valueOf(states: Map<Int, Int>, recorded: Map<Int, Int>): String =
        if (states.all { (slot, state) -> slot in recorded && state == OplusScenes.ENTER }) ON else OFF

    private sealed interface Step {
        data class Done(val readBack: String) : Step
        data class Failed(val detail: String) : Step
        data class Uncertain(val detail: String) : Step
    }

    /** Moves every slot into the scene ([on]) or back to its recorded state. The caller holds [mutex]. */
    private suspend fun transition(states: Map<Int, Int>, recorded: Map<Int, Int>, on: Boolean, txn: TxnId): Step =
        if (on) enter(states, recorded, txn) else restore(states, recorded, txn)

    private suspend fun enter(states: Map<Int, Int>, recorded: Map<Int, Int>, txn: TxnId): Step {
        if (states.values.any { it !in STORABLE }) return Step.Failed("The modem reports a scene state that cannot be recorded.")
        // Write-ahead: the state before the change is on disk before the modem changes.
        val ahead = recorded + states.filterKeys { it !in recorded }
        if (ahead != recorded && !memory.save(ahead)) return Step.Failed("The action memory was not stored. Nothing was set.")
        for ((slot, state) in states) {
            if (state == OplusScenes.ENTER) continue
            val sent = port.send(slot, OplusScenes.ENTER, txn)
            val readBack = port.read(slot)
            if (readBack == OplusScenes.ENTER) continue
            return when {
                readBack == null || sent == SceneSend.UNCERTAIN -> Step.Uncertain("The scene state of SIM slot ${slot + 1} cannot be confirmed.")
                sent == SceneSend.TAKEN -> Step.Failed("The service answered success but SIM slot ${slot + 1} reports scene state $readBack.")
                else -> Step.Failed("The service did not enter the scene on SIM slot ${slot + 1}.")
            }
        }
        return Step.Done(ON)
    }

    private suspend fun restore(states: Map<Int, Int>, recorded: Map<Int, Int>, txn: TxnId): Step {
        var left = recorded
        for ((slot, before) in recorded) {
            val state = states[slot]
            if (state != null && state != before) {
                val sent = port.send(slot, before, txn)
                val readBack = port.read(slot)
                if (readBack != before) {
                    if (left != recorded) memory.save(left)
                    return when {
                        readBack == null || sent == SceneSend.UNCERTAIN -> Step.Uncertain("The scene state of SIM slot ${slot + 1} cannot be confirmed.")
                        else -> Step.Failed("SIM slot ${slot + 1} reports scene state $readBack, not the recorded state $before.")
                    }
                }
            }
            // A slot that no longer answers (SIM removed) has nothing to restore.
            left = left - slot
        }
        if (left != recorded && !memory.save(left)) {
            return Step.Uncertain("The scene state is back, but the action memory was not updated.")
        }
        return Step.Done(OFF)
    }

    companion object {
        /** The feature and action ID. */
        const val FEATURE_ID: String = "ignore_legacy_redirect"

        /** NightJar enforces nothing. */
        const val OFF: String = "00"

        /** NightJar keeps the modem in the redirect-skip scene. */
        const val ON: String = "01"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "oplus_scene_mode"

        /** The highest SIM slot index of the subsys service. */
        private const val MAX_SLOT: Int = 1

        private val VALUES: Set<String> = setOf(OFF, ON)

        // The scene modes that the service takes back on a restore (and the memory file can keep).
        private val STORABLE: IntRange = 0..OplusRilPrimitives.MAX_SCENE_MODE

        /** The canonical value of a feature value, or null when the action cannot back it. */
        fun encode(featureValue: String): String? = when (featureValue) {
            "off" -> OFF
            "on" -> ON
            else -> null
        }
    }
}

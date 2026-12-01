package dev.nightjar.mast.enforcement.actions.radio_kill_switch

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
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The radio kill switch: airplane mode on after a threat, so no radio of the phone talks to
 * the network. It is opt-in: only the Lockdown level turns it on, and only on a threat.
 *
 * Values, in the canonical form of this action (hexadecimal bytes): [ON] (`01`) when airplane mode
 * is on and NightJar holds it (it stored the airplane mode from before its first change), [OFF]
 * (`00`) otherwise. A user who turns airplane mode off reads as off, so the reconciler can apply it
 * again while the trigger lasts.
 *
 * Rules:
 * - Turning it on stores the airplane mode from before, on disk, before the change. Turning it off
 *   and the revert of an "on" put that stored mode back, so airplane mode that the user had on
 *   stays on.
 * - Turning it on, turning it off and every revert run at once. None waits for a call.
 * - Android turns airplane mode off by itself for an emergency call.
 * - It causes signalling (the modem detaches), so the runtime applies the signalling cap.
 * - A memory that cannot be read counts as empty. A memory that cannot be written never stops the
 *   change: it runs, and the result says that the earlier mode was not saved.
 * - Without an [AirplaneModePort] binding the action is not supported.
 */
class RadioKillSwitchAction(
    private val port: AirplaneModePort?,
    private val memory: ActionMemoryStore<KillSwitchMemory>,
) : ActionPlugin {
    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(RADIO_POWER),
        provides = emptySet(),
    )

    override val featureId: String = ID
    override val signallingCost: Boolean = true

    private val mutex = Mutex()

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

    override suspend fun observe(target: Target): ActualState {
        val airplane = port ?: return ActualState.unknown(target)
        val on = read(airplane) ?: return ActualState.unknown(target)
        val state = memory.load() ?: KillSwitchMemory()
        return ActualState(target, valueFor(on, state), absent = false)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != ID || (desired.value != ON && desired.value != OFF)) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        if (desired.value == actual.value) return PlanOutcome.NoChange
        if (desired.value == OFF) {
            val state = memory.load() ?: KillSwitchMemory()
            // NightJar holds nothing: the airplane mode is the user's own.
            if (state.stock == null) return PlanOutcome.NoChange
        }
        return PlanOutcome.of(desired, actual, MECHANISM, risky = false)
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (port == null) return PreflightResult.Unsupported
        if (plan.newValue != ON && plan.newValue != OFF) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val airplane = port ?: return ApplyResult.Unsupported
        if (plan.newValue != ON && plan.newValue != OFF) {
            return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        return mutex.withLock { applyLocked(airplane, plan, txn) }
    }

    @Suppress("ReturnCount")
    private suspend fun applyLocked(airplane: AirplaneModePort, plan: Plan, txn: TxnId): ApplyResult {
        val current = read(airplane) ?: return ApplyResult.Failed("the airplane mode cannot be read")
        val state = memory.load() ?: KillSwitchMemory()
        val value = valueFor(current, state)
        if (value != plan.previousValue) {
            return ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "expected ${plan.previousValue}, found $value")
        }
        val snapshot = KillSwitchSnapshot(txn.toText(), current, state.stock)
        val wanted: Boolean
        val next: KillSwitchMemory
        if (plan.newValue == ON) {
            wanted = true
            next = state.with(snapshot, stock = state.stock ?: current)
        } else {
            // No earlier mode is stored: NightJar changed nothing, so the airplane mode stays as it is.
            wanted = state.stock ?: current
            next = state.with(snapshot, stock = null)
        }
        // The memory goes to disk before the change, so a crash can still be reverted. When it
        // cannot be written, the change still runs and the result says so.
        val saved = memory.save(next)
        if (current != wanted) {
            when (val result = set(airplane, wanted)) {
                is ControlResult.Done -> Unit
                is ControlResult.Refused, is ControlResult.Failed, ControlResult.Unsupported -> {
                    // Nothing changed: the memory goes back too.
                    memory.save(state.with(snapshot, state.stock))
                    return ApplyResult.of(result)
                }
            }
        }
        val after = read(airplane) ?: return ApplyResult.Uncertain("the airplane mode cannot be read back")
        val stored = if (after != wanted) {
            // The command did not take: the memory goes back, and the runtime sees the old value.
            NjLog.w(TAG, "The airplane mode did not change.")
            state.with(snapshot, state.stock).also { memory.save(it) }
        } else {
            next
        }
        return ApplyResult.Applied(valueFor(after, stored)).savedFlag(saved)
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult {
        val airplane = port ?: return RevertResult.Unsupported
        if (record.state == JournalState.ABORTED) return RevertResult.NothingToRevert("The transaction changed nothing.")
        if (record.state == JournalState.REVERTED) return RevertResult.NothingToRevert("The transaction is already reverted.")
        // A memory that cannot be read holds no earlier mode, so nothing is known to revert.
        val state = memory.load()
            ?: return RevertResult.NothingToRevert("The switch memory cannot be read, so no earlier mode is known.")
        val snapshot = state.snapshot(record.txnId.toText())
            ?: return RevertResult.NothingToRevert("No earlier airplane mode is stored for txn ${record.txnId.toText()}.")
        return mutex.withLock {
            // An airplane mode that cannot be read does not stop the revert: the earlier mode is set anyway.
            val current = read(airplane)
            val now = memory.load()
                ?: return@withLock RevertResult.NothingToRevert("The switch memory cannot be read, so no earlier mode is known.")
            val target = Target(ID, record.sim ?: SimSlot.DEVICE)
            val actual = if (current == null) ActualState.unknown(target) else ActualState(target, valueFor(current, now))
            when (val early = revertPrecheck(record, actual)) {
                null -> Unit
                // The airplane mode is already as before: only the memory goes back, so a later
                // airplane mode of the user never reads as held by NightJar.
                is RevertResult.NothingToRevert -> {
                    memory.save(now.copy(stock = snapshot.stock))
                    return@withLock early
                }
                else -> return@withLock early
            }
            // A memory that cannot be written is no reason to keep the earlier mode away.
            val restored = now.copy(stock = snapshot.stock)
            memory.save(restored)
            if (current != snapshot.airplaneOn) {
                when (val result = set(airplane, snapshot.airplaneOn)) {
                    is ControlResult.Done -> Unit
                    is ControlResult.Refused, is ControlResult.Failed, ControlResult.Unsupported -> {
                        memory.save(now)
                        return@withLock RevertResult.of(result)
                    }
                }
            }
            val after = read(airplane) ?: return@withLock RevertResult.Uncertain("the airplane mode cannot be read back")
            if (after != snapshot.airplaneOn) {
                return@withLock RevertResult.Failed("the airplane mode read back is not the earlier mode")
            }
            RevertResult.Reverted(valueFor(after, restored))
        }
    }

    private suspend fun read(airplane: AirplaneModePort): Boolean? = call("read") { airplane.isOn() }

    private suspend fun set(airplane: AirplaneModePort, on: Boolean): ControlResult =
        call("set") { airplane.set(on) } ?: ControlResult.Failed("the airplane mode command failed")

    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> call(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The airplane mode call '$what' failed (${e::class.java.simpleName}).")
        null
    }

    companion object {
        const val ID: String = "radio_kill_switch"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "airplane_mode"

        /** Airplane mode is on and NightJar holds it. */
        const val ON: String = "01"

        /** Airplane mode is off, or NightJar does not hold it. */
        const val OFF: String = "00"

        /** The control capability of the switch. */
        val RADIO_POWER: CapabilityId = CapabilityId("ctl.radio.power")

        private const val TAG = "NjRadioKillSwitch"

        /** The value of airplane mode [on] with the stored [state]. */
        fun valueFor(on: Boolean, state: KillSwitchMemory): String = if (on && state.stock != null) ON else OFF

        /**
         * The canonical value of a feature value: `on` is [ON], `off` is [OFF]. Any other value (the
         * automatic and suggest values of the presets) is not encoded: only the incident overlay
         * turns the switch on.
         */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> ON
            "off" -> OFF
            else -> null
        }
    }
}

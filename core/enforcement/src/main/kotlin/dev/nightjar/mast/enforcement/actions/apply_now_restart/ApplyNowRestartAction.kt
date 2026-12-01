package dev.nightjar.mast.enforcement.actions.apply_now_restart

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
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.core.api.service.control.RestartOutcome
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/**
 * What the apply-now restart remembers.
 *
 * @property ranTxn The journal transaction of the restart since the last "off", in its text form,
 *   or null when no restart ran since then.
 */
@Serializable
data class RestartMemory(val ranTxn: String? = null)

/**
 * Restarts the modem once, so that settings that the modem reads only at its start apply now. It
 * uses the restart actions of the app (fixed root commands, no modem write). A restart is not a
 * persistent change, so there is nothing to undo.
 *
 * Values, in the canonical form of this action (hexadecimal bytes): [RAN] (`01`) after a restart
 * since the feature was last off, [IDLE] (`00`) otherwise. On runs one restart; the restart does
 * not run again while the feature stays on, also not after an app restart. Off clears the mark and
 * restarts nothing. Turn it off and on again for a new restart.
 *
 * Rules:
 * - A restart runs at once. While a call is active the runtime skips it, and the restart action
 *   itself does nothing and reports that a call is active.
 * - The mark goes to disk before the restart, so a crash during the restart never runs a second
 *   restart. When the restart action did nothing, the mark is removed again. A mark that cannot be
 *   written never stops the restart: it runs, and the result says that the mark was not saved.
 *   A memory that cannot be read counts as empty.
 * - It is emergency sensitive and counts against the signalling cap: the modem attaches again.
 * - The revert of a restart removes the mark only. The revert of an "off" is refused: a revert
 *   never runs a restart.
 */
class ApplyNowRestartAction(
    private val restarts: RestartActions?,
    private val memory: ActionMemoryStore<RestartMemory>,
) : ActionPlugin {
    override val featureId: String = ID

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(MODEM_RESTART),
        provides = emptySet(),
    )

    override val signallingCost: Boolean = true

    private val mutex = Mutex()

    override suspend fun changeKind(desired: DesiredState): ChangeKind =
        ChangeKind(MECHANISM, risky = desired.value == RAN)

    override suspend fun observe(target: Target): ActualState {
        if (target.featureId != ID) return ActualState.unknown(target)
        val state = memory.load() ?: RestartMemory()
        return ActualState(target, valueOf(state))
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != ID || (desired.value != RAN && desired.value != IDLE)) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        return PlanOutcome.of(desired, actual, MECHANISM, risky = desired.value == RAN)
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (plan.target.featureId != ID || plan.mechanism != MECHANISM) return PreflightResult.Unsupported
        if (plan.newValue != RAN && plan.newValue != IDLE) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        if (plan.newValue == RAN && restarts == null) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the restart actions are not available")
        }
        return PreflightResult.Ready
    }

    @Suppress("ReturnCount")
    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = mutex.withLock {
        if (plan.target.featureId != ID || plan.mechanism != MECHANISM) return@withLock ApplyResult.Unsupported
        val state = memory.load() ?: RestartMemory()
        val now = valueOf(state)
        if (now != plan.previousValue) {
            return@withLock ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "expected ${plan.previousValue}, found $now")
        }
        when (plan.newValue) {
            IDLE -> {
                ApplyResult.Applied(IDLE).savedFlag(memory.save(RestartMemory()))
            }
            RAN -> restart(txn)
            else -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
    }

    private suspend fun restart(txn: TxnId): ApplyResult {
        val port = restarts ?: return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the restart actions are not available")
        // The mark goes to disk first: a crash during the restart never runs a second one.
        // When the mark cannot be written, the restart still runs and the result says so.
        val saved = memory.save(RestartMemory(txn.toText()))
        val outcome = port.restartModem()
        return when (outcome) {
            RestartOutcome.DONE -> ApplyResult.Applied(RAN).savedFlag(saved)
            // The restart started, but the modem did not report back in time. It ran: keep the mark.
            RestartOutcome.FAILED -> ApplyResult.Uncertain("the modem did not report that it runs again in time")
            RestartOutcome.ALREADY_RUNNING,
            RestartOutcome.NO_ROOT,
            RestartOutcome.NOT_FOUND,
            RestartOutcome.CALL_ACTIVE,
            -> {
                // Nothing was done: remove the mark again.
                memory.save(RestartMemory())
                ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, outcome.name.lowercase())
            }
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult {
        if (record.featureId != ID) return RevertResult.Unsupported
        if (record.state == JournalState.ABORTED) return RevertResult.NothingToRevert("The transaction changed nothing.")
        if (record.state == JournalState.REVERTED) return RevertResult.NothingToRevert("The transaction is already reverted.")
        if (record.newValue != RAN) {
            return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "a revert never runs a restart")
        }
        // A restart changes nothing that stays: the revert removes the mark only, and never waits.
        return mutex.withLock {
            // A mark that cannot be cleared is no error: the restart itself leaves nothing to undo.
            memory.save(RestartMemory())
            RevertResult.Reverted(IDLE)
        }
    }

    companion object {
        /** The feature and action ID. */
        const val ID: String = "apply_now_restart"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "modem_restart"

        /** A restart ran since the feature was last off. */
        const val RAN: String = "01"

        /** No restart ran since the feature was last off. */
        const val IDLE: String = "00"

        /** The control capability of the modem restart. */
        val MODEM_RESTART: CapabilityId = CapabilityId("ctl.modem.restart")

        private fun valueOf(state: RestartMemory): String = if (state.ranTxn != null) RAN else IDLE

        /** The canonical value of a feature value: `on` is [RAN], `off` is [IDLE]. Other values are not encoded. */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> RAN
            "off" -> IDLE
            else -> null
        }
    }
}

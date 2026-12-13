package dev.nightjar.mast.enforcement.actions.block_2g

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
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.network_type.NetworkTypeBlockAction
import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskWriting
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Block 2G per SIM, first through the "enable 2G" reason of the allowed network types, where
 * Android keeps 2G for emergency calls; when the phone has no such reason, through the network
 * type controller ([fallback], the user reason mask).
 *
 * Values are the ones of [fallback]: the blocked 2G bits as 16 hex digits, so the policy encoding
 * stays one. The journal names the path: [MECHANISM] for the reason, the controller mechanism for
 * the fallback. A revert takes the path of its record.
 *
 * - The reason path reads the reason mask, clears or sets only the 2G bits, writes it and reads it
 *   back. It keeps every other bit of the mask as it was.
 * - Every change runs at once. None waits for a call.
 * - A change that blocks more 2G on a SIM first asks the [guard]: 2G goes off only while IMS voice
 *   (VoLTE) is registered, so calls keep working. The guard turns VoLTE on when it is off, and
 *   puts it back when 2G is allowed again.
 */
class Block2gAction(
    private val reason: Enable2gReasonPort?,
    private val fallback: NetworkTypeBlockAction,
    private val guard: VoiceGuard? = null,
) : ActionPlugin {
    override val meta: PluginMeta = fallback.meta
    override val featureId: String = fallback.featureId

    override val signallingCost: Boolean = true

    private val mutex = Mutex()

    /** The canonical value of a feature value, the same as the fallback. */
    fun encode(featureValue: String): String? = fallback.encode(featureValue)

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM, risky = true)

    override suspend fun observe(target: Target): ActualState {
        val port = reason ?: return fallback.observe(target)
        return when (val read = port.read(target.sim.index)) {
            is MaskReading.Mask -> ActualState(target, NetworkTypeBits.toHex(BLOCKABLE and read.bits.inv()))
            is MaskReading.Unavailable ->
                if (Enable2gReasonPort.isMissing(read)) fallback.observe(target) else ActualState.unknown(target)
        }
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        val bits = NetworkTypeBits.fromHex(desired.value) ?: return PlanOutcome.Unknown
        if (desired.target.featureId != featureId || bits and BLOCKABLE.inv() != 0L) return PlanOutcome.Unknown
        // 2G is wanted again, or never blocked: VoLTE goes back to its old value. A revert to stock never waits.
        if (bits == 0L) restoreVoice(desired.target.sim.index)
        val port = reason ?: return fallback.plan(desired, actual)
        if (Enable2gReasonPort.isMissing(port.read(desired.target.sim.index))) return fallback.plan(desired, actual)
        return PlanOutcome.of(desired, actual, MECHANISM, risky = true)
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (plan.mechanism == MECHANISM) phoneDown(plan.target.sim.index)?.let { return it }
        voiceVerdict(plan)?.let { return it }
        return if (plan.mechanism == MECHANISM) PreflightResult.Ready else fallback.preflight(plan)
    }

    /**
     * "Not ready" while the phone service does not run (its process restarts), so no transaction
     * starts and no failed change is shown. The reconciler runs the change again on the event that
     * says the phone is ready. Null while the service answers.
     */
    private suspend fun phoneDown(slot: Int): PreflightResult.Refused? {
        val port = reason ?: return null
        if (slot < 0 || !Enable2gReasonPort.isNotReady(port.read(slot))) return null
        return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, PHONE_SERVICE_DOWN)
    }

    /** The refusal of the voice guard for a plan that blocks more 2G on a SIM, or null when the plan may go on. */
    private suspend fun voiceVerdict(plan: Plan): PreflightResult.Refused? {
        val voice = guard ?: return null
        val slot = plan.target.sim.index
        if (slot < 0) return null
        val blocked = NetworkTypeBits.fromHex(plan.newValue) ?: return null
        val before = NetworkTypeBits.fromHex(plan.previousValue) ?: 0L
        if (blocked and before.inv() == 0L) return null
        return voice.check(slot) as? PreflightResult.Refused
    }

    private suspend fun restoreVoice(slot: Int) {
        if (slot >= 0) guard?.restore(slot)
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val result = applyPlan(plan, txn)
        if (result is ApplyResult.Applied && NetworkTypeBits.fromHex(plan.newValue) == 0L) {
            restoreVoice(plan.target.sim.index)
        }
        return result
    }

    private suspend fun applyPlan(plan: Plan, txn: TxnId): ApplyResult {
        if (plan.mechanism != MECHANISM) return fallback.apply(plan, txn)
        val port = reason ?: return ApplyResult.Unsupported
        val blocked = NetworkTypeBits.fromHex(plan.newValue) ?: return ApplyResult.Failed(NOT_A_VALUE)
        return mutex.withLock { set(port, plan.target.sim.index, blocked).toApply() }
    }

    override suspend fun verify(plan: Plan): VerifyResult =
        if (plan.mechanism == MECHANISM) VerifyResult.of(plan, observe(plan.target)) else fallback.verify(plan)

    override suspend fun revert(record: JournalRecord): RevertResult {
        val result = revertRecord(record)
        val back = if (record.prevAbsent) 0L else NetworkTypeBits.fromHex(record.prevValue) ?: 0L
        val slot = record.sim?.index
        if (result is RevertResult.Reverted && back == 0L && slot != null) restoreVoice(slot)
        return result
    }

    private suspend fun revertRecord(record: JournalRecord): RevertResult {
        if (record.mechanism != MECHANISM) return fallback.revert(record)
        val port = reason ?: return RevertResult.Unsupported
        if (record.state == JournalState.ABORTED) return RevertResult.NothingToRevert(NOTHING_CHANGED)
        val slot = record.sim?.index ?: return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "no SIM in the record")
        val back = if (record.prevAbsent) 0L else NetworkTypeBits.fromHex(record.prevValue) ?: 0L
        return mutex.withLock {
            when (val result = set(port, slot, back)) {
                Outcome.Done -> RevertResult.Reverted(NetworkTypeBits.toHex(back))
                is Outcome.NotWritten -> RevertResult.Failed(result.reason)
                is Outcome.Uncertain -> RevertResult.Uncertain(result.detail)
                Outcome.NotTaken -> RevertResult.Refused(RefuseReason.NOT_AVAILABLE, PHONE_NOT_READY)
                Outcome.PhoneDown -> RevertResult.Refused(RefuseReason.NOT_AVAILABLE, PHONE_SERVICE_DOWN)
            }
        }
    }

    private sealed interface Outcome {
        data object Done : Outcome
        data class NotWritten(val reason: String) : Outcome
        data class Uncertain(val detail: String) : Outcome

        /** The phone service kept its mask: it has not loaded the allowed network types of the SIM. */
        data object NotTaken : Outcome

        /** The phone service did not run when the mask was read (its process restarts). Nothing was written. */
        data object PhoneDown : Outcome
    }

    // A write that the phone did not take is "not available now", not a failed write: the
    // reconciler tries it again on the event that says the phone is ready (the SIM registered
    // again, its carrier configuration loaded, a modem restart, a SIM change), never on a timer.
    private fun Outcome.toApply(): ApplyResult = when (this) {
        Outcome.Done -> ApplyResult.Applied(null)
        is Outcome.NotWritten -> ApplyResult.Failed(reason)
        is Outcome.Uncertain -> ApplyResult.Uncertain(detail)
        Outcome.NotTaken -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, PHONE_NOT_READY)
        Outcome.PhoneDown -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, PHONE_SERVICE_DOWN)
    }

    /** Sets the 2G bits of the reason mask of [slot] so that exactly [blocked] is blocked, and reads it back. */
    private suspend fun set(port: Enable2gReasonPort, slot: Int, blocked: Long): Outcome {
        val current = when (val read = port.read(slot)) {
            is MaskReading.Mask -> read.bits
            // A phone process that restarts is "not ready", never a failed change: the event that
            // says the phone is ready again lets the reconciler run the change.
            is MaskReading.Unavailable ->
                return if (Enable2gReasonPort.isNotReady(read)) {
                    NjLog.i(TAG, "2G mask on slot $slot: the phone is not ready (${read.reason}), nothing changes now.")
                    Outcome.PhoneDown
                } else {
                    Outcome.NotWritten("reason_read_failed: ${read.reason}")
                }
        }
        val next = maskFor(current, blocked)
        if (next != current) {
            when (val written = port.write(slot, next)) {
                MaskWriting.Done -> Unit
                // The phone service kept its mask, or says so: the read below decides.
                is MaskWriting.NotWritten -> if (written.reason != Enable2gReasonPort.NOT_TAKEN) {
                    NjLog.w(TAG, "2G mask write on slot $slot was refused: ${written.reason}.")
                    return Outcome.NotWritten(written.reason)
                }
                is MaskWriting.Uncertain -> {
                    NjLog.w(TAG, "2G mask write on slot $slot is uncertain: ${written.detail}.")
                    return Outcome.Uncertain(written.detail)
                }
            }
        }
        return when (val back = port.read(slot)) {
            is MaskReading.Mask -> when (back.bits) {
                next -> Outcome.Done
                current -> {
                    // Android drops the write while it has not loaded the SIM's allowed network
                    // types (it answers a missing resource). It loads the saved value itself then.
                    NjLog.i(
                        TAG,
                        "2G mask write on slot $slot was not taken: the phone kept ${NetworkTypeBits.toHex(current)} " +
                            "and has not loaded the SIM settings yet.",
                    )
                    Outcome.NotTaken
                }
                else -> {
                    // The phone service took the write but the read gives another mask: the log keeps both.
                    NjLog.w(
                        TAG,
                        "2G mask on slot $slot: wrote ${NetworkTypeBits.toHex(next)}, was ${NetworkTypeBits.toHex(current)}, " +
                            "read back ${NetworkTypeBits.toHex(back.bits)}.",
                    )
                    Outcome.Uncertain(READ_BACK_MISMATCH)
                }
            }
            is MaskReading.Unavailable -> {
                NjLog.w(TAG, "2G mask on slot $slot: the read back failed: ${back.reason}.")
                Outcome.Uncertain("read_back_failed: ${back.reason}")
            }
        }
    }

    companion object {
        /** The mechanism name of the "enable 2G" reason path in the journal. */
        const val MECHANISM: String = "enable_2g_reason"

        /** The bits that the action may block: the 2G types. */
        val BLOCKABLE: Long = NetworkTypeBits.TWO_G

        private const val TAG = "NjBlock2g"
        private const val NOT_A_VALUE = "not a valid value"
        private const val NOTHING_CHANGED = "The transaction changed nothing."
        private const val READ_BACK_MISMATCH = "read_back_mismatch"

        /** The refusal detail of a write that the phone did not take. */
        const val PHONE_NOT_READY: String = "phone_not_ready: the phone has not loaded the SIM settings"

        /**
         * The refusal detail of a change while the mask cannot be trusted: the phone service did not
         * run (its process restarts), or it has not loaded the SIM's saved allowed network types.
         */
        const val PHONE_SERVICE_DOWN: String = PhoneReadiness.DETAIL

        /**
         * The reason mask that blocks exactly [blocked] of the 2G bits of [current] and keeps every
         * other bit. A mask that would allow no type keeps all known types except the blocked ones.
         */
        fun maskFor(current: Long, blocked: Long): Long {
            val base = if (current and NetworkTypeBits.ALL_KNOWN == 0L) NetworkTypeBits.ALL_KNOWN else current
            val next = (base or BLOCKABLE) and blocked.inv() and NetworkTypeBits.ALL_KNOWN
            return if (next == 0L) NetworkTypeBits.ALL_KNOWN and blocked.inv() else next
        }
    }
}

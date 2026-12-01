package dev.nightjar.mast.enforcement.mechanisms.qminas

import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.action.VerifyResult
import dev.nightjar.mast.core.api.action.guardedApply
import dev.nightjar.mast.core.api.action.guardedRevert
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.qminas.SysSelPref.ChangeDuration
import dev.nightjar.mast.enforcement.mechanisms.qminas.SysSelPref.ModeReading
import dev.nightjar.mast.enforcement.runtime.logOldValueNotSaved
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The QMI NAS preference adapter: the network type (mode) preference of the modem system
 * selection, read with `GetSysSelPref` and changed with `SetSysSelPref` through the bridge
 * writer.
 *
 * The value of a plan is the mode preference, two bytes little-endian as hexadecimal text
 * ([SysSelPref.valueOf]). [observe] reads it, so the plan carries the previous mode preference,
 * and the journal keeps it for revert. Every write sends the previous value as the expected
 * previous value, and the bridge reads the mode preference back. When the bridge returns no
 * read-back, this class reads it with `GetSysSelPref`.
 *
 * Rules:
 * - Only a mode preference that the bridge gate allows is sent: known bits only and at least one
 *   of GSM, UMTS, LTE or NR. The previous value must follow the same rule, so that the revert can
 *   always send it back.
 * - Band preferences are not changed: the bridge gate refuses the band TLVs, so a band plan has no
 *   way to the modem.
 * - The bridge NAS client is not bound to a subscription, so the preference is the one of the
 *   default subscription. The adapter works on the device-wide target ([SimSlot.DEVICE]) only.
 * - [duration] says how long a change lasts. The default ends at the next modem power cycle, so a
 *   change never outlives the app by itself; the reconciler applies it again after a restart. A
 *   revert uses the same duration as the change.
 * - The one call check of the apply path decides whether a change runs. This class has no call
 *   logic of its own.
 */
@Singleton
class QmiNasPreference internal constructor(
    private val port: QmiNasPort?,
    private val duration: ChangeDuration,
    private val readTimeout: Duration,
    private val writeTimeout: Duration,
) {
    @Inject
    constructor(port: Optional<QmiNasPort>) :
        this(port.orElse(null), ChangeDuration.POWER_CYCLE, READ_TIMEOUT, WRITE_TIMEOUT)

    /** One write at a time, so a change and a revert never cross on the modem. */
    private val mutex = Mutex()

    /** The mode preference of the modem for [target], or unknown when it cannot be read. */
    suspend fun observe(target: Target): ActualState {
        if (target.sim != SimSlot.DEVICE) return ActualState.unknown(target)
        val bits = readBits() ?: return ActualState.unknown(target)
        return ActualState(target, SysSelPref.valueOf(bits))
    }

    /** The plan from [actual] to [desired]. A modem preference change is always marked risky. */
    fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
        PlanOutcome.of(desired, actual, MECHANISM, risky = true)

    /**
     * The checks before a change: the device-wide target, a new and a previous value that the
     * bridge can send and the planned previous value on the modem.
     */
    @Suppress("ReturnCount")
    suspend fun preflight(plan: Plan): PreflightResult {
        if (plan.mechanism != MECHANISM || plan.target.sim != SimSlot.DEVICE) return PreflightResult.Unsupported
        port ?: return PreflightResult.Unsupported
        sendableRefusal(plan)?.let { return it }
        // A mode preference that cannot be read does not stop the change: it is sent with no expected
        // previous value and the old value is not saved.
        val current = readBits() ?: return PreflightResult.Ready
        if (!plan.previousUnknown && SysSelPref.valueOf(current) != plan.previousValue) {
            return PreflightResult.Refused(RefuseReason.PREV_MISMATCH, "the mode preference changed since the plan")
        }
        return PreflightResult.Ready
    }

    /** Sends the new mode preference of [plan] in the journal transaction [txn] and checks the read-back. */
    @Suppress("ReturnCount")
    suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = mutex.withLock {
        if (plan.mechanism != MECHANISM || plan.target.sim != SimSlot.DEVICE) return@withLock ApplyResult.Unsupported
        val nas = port ?: return@withLock ApplyResult.Unsupported
        sendableRefusal(plan)?.let { return@withLock ApplyResult.Refused(it.reason, it.detail) }
        val next = SysSelPref.bitsOf(plan.newValue) ?: return@withLock ApplyResult.Failed(NOT_A_MODE)
        // No readable previous value: the change is sent with no expected previous value and the result says so.
        val previous = if (plan.previousUnknown || plan.previousAbsent) null else SysSelPref.bitsOf(plan.previousValue)
        val rawResult = guardedApply(writeTimeout) { send(nas, next, previous, txn) }
        val result = if (rawResult is ApplyResult.Applied && previous == null) rawResult.copy(oldValueNotSaved = true) else rawResult
        if (result !is ApplyResult.Applied) return@withLock result
        val seen = result.readBack ?: readBits()?.let(SysSelPref::valueOf)
        when (seen) {
            null -> ApplyResult.Uncertain(NO_READ_BACK)
            plan.newValue -> ApplyResult.Applied(seen, oldValueNotSaved = result.oldValueNotSaved)
            else -> ApplyResult.Uncertain(READ_BACK_DIFFERS)
        }
    }

    /** Reads the mode preference back and compares it with the new value of [plan]. */
    suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    /**
     * Sends the mode preference from before the transaction of [record] again, in the new journal
     * transaction [txn], with the value of the transaction as the expected previous value. It
     * has no wait or rule of its own.
     */
    @Suppress("ReturnCount")
    suspend fun revert(record: JournalRecord, txn: TxnId): RevertResult = mutex.withLock {
        if (record.mechanism != MECHANISM) return@withLock RevertResult.Unsupported
        val nas = port ?: return@withLock RevertResult.Unsupported
        val target = Target(record.featureId, record.sim ?: SimSlot.DEVICE)
        if (target.sim != SimSlot.DEVICE) return@withLock RevertResult.Unsupported
        val current = observe(target)
        revertPrecheck(record, current)?.let { return@withLock it }
        val previous = SysSelPref.bitsOf(record.prevValue)?.takeIf(SysSelPref::isSendable)
            ?: return@withLock RevertResult.Failed("the previous mode preference cannot be sent")
        // A current preference that cannot be read does not stop the revert: no expected value is sent.
        val now = if (current.known) SysSelPref.bitsOf(current.value) ?: return@withLock RevertResult.Failed(NOT_A_MODE) else null
        val result = guardedRevert(writeTimeout) { send(nas, previous, now, txn) }
        if (result !is RevertResult.Reverted) return@withLock result
        val expected = SysSelPref.valueOf(previous)
        val seen = result.readBack ?: readBits()?.let(SysSelPref::valueOf)
        when (seen) {
            null -> RevertResult.Uncertain(NO_READ_BACK)
            expected -> RevertResult.Reverted(seen)
            else -> RevertResult.Uncertain(READ_BACK_DIFFERS)
        }
    }

    private suspend fun send(nas: QmiNasPort, next: Int, previous: Int?, txn: TxnId): ControlResult =
        nas.write(SysSelPref.SET_MSG_ID, SysSelPref.setArea(next, duration), previous?.let(SysSelPref::bytesOf), txn)
            .logOldValueNotSaved(TAG, "the mode preference")

    /** The refusal when the new or the previous value of [plan] cannot be sent, or null. */
    private fun sendableRefusal(plan: Plan): PreflightResult.Refused? {
        val next = SysSelPref.bitsOf(plan.newValue)
        if (next == null || !SysSelPref.isSendable(next)) {
            return PreflightResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "the new mode preference cannot be sent")
        }
        // A previous value that is unknown or cannot be sent back does not stop the change: the old value is not saved.
        return null
    }

    /** The mode preference bits, or null when the modem gives no usable answer in time. */
    private suspend fun readBits(): Int? {
        val nas = port ?: return null
        val reply = safe("read") { withTimeoutOrNull(readTimeout) { nas.read(SysSelPref.GET_MSG_ID, ByteArray(0)) } }
        return when (reply) {
            is NasReply.Tlvs -> when (val mode = SysSelPref.parseMode(reply.area)) {
                is ModeReading.Mode -> mode.bits
                is ModeReading.Unusable -> {
                    NjLog.w(TAG, "The mode preference is not usable: ${mode.reason}")
                    null
                }
            }
            is NasReply.Unavailable, null -> null
        }
    }

    private inline fun <T> safe(what: String, block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The QMI NAS $what failed.", e)
        null
    }

    companion object {
        /** The mechanism name in plans and journal records. */
        const val MECHANISM: String = "qmi_nas_mode_pref"

        private const val TAG = "QmiNasPreference"
        private const val NOT_A_MODE = "the value is not a mode preference"
        private const val NO_READ_BACK = "the mode preference cannot be read back"
        private const val READ_BACK_DIFFERS = "the read-back differs from the planned mode preference"
        private val READ_TIMEOUT: Duration = 5.seconds
        private val WRITE_TIMEOUT: Duration = 10.seconds
    }
}

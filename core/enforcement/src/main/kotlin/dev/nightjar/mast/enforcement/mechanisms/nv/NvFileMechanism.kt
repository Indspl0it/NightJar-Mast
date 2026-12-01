package dev.nightjar.mast.enforcement.mechanisms.nv

import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.CanonicalValue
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
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.profile.NvAllowEntry
import dev.nightjar.mast.dal.api.profile.NvApplies
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.enforcement.runtime.logOldValueNotSaved
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import dev.nightjar.mast.enforcement.safety.ActiveDeviceProfile
import dev.nightjar.mast.enforcement.safety.ProfileState
import dev.nightjar.mast.enforcement.safety.readProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Optional
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The shared base of every enforcement action that changes one modem setting file (EFS2 NV item).
 *
 * Any file can be changed. The code names no path and no value. The bridge refuses the one ban, the IMEI item;
 * the refusal comes back as [RefuseReason.NEVER_TOUCH].
 * When the device profile lists the file, its entry adds information:
 * - `applies`: when the modem uses a new value ([applies], [needsModemRestart]). The caller shows
 *   it, or asks for a modem restart.
 *
 * Every write and delete goes through [NvStore], so through the bridge writer, inside the journal
 * transaction of the enforcement runtime. Each one carries its exact expected previous value, or
 * [ExpectPrev.Any] when the current value cannot be read: then the change is applied and the old
 * value is not saved. The bridge checks the IMEI ban and the previous value, and reads the bytes back.
 * This class compares the read-back with the planned value; when the bridge returns no read-back,
 * it reads the file itself.
 *
 * Values are canonical text: lower-case hexadecimal bytes. A file that does not exist is an absent
 * value.
 *
 * The signalling cap is a step of the enforcement runtime. This class adds no gate of its own.
 */
@Singleton
class NvFileMechanism internal constructor(
    private val store: NvStore?,
    private val profile: ActiveDeviceProfile?,
    private val readTimeout: Duration,
    private val writeTimeout: Duration,
) {
    @Inject
    constructor(
        store: Optional<NvStore>,
        profile: Optional<ActiveDeviceProfile>,
    ) : this(store.orElse(null), profile.orElse(null), READ_TIMEOUT, WRITE_TIMEOUT)

    /** The value of the file [path] for [target]: its bytes, absent, or unknown when it cannot be read. */
    suspend fun observe(target: Target, path: String): ActualState {
        val nv = store ?: return ActualState.unknown(target)
        return when (val read = read(nv, path)) {
            is NvReadResult.Present -> ActualState(target, CanonicalValue.ofBytes(read.bytes))
            NvReadResult.Absent -> ActualState(target, value = null, absent = true)
            is NvReadResult.Error, null -> ActualState.unknown(target)
        }
    }

    /** The plan from [actual] to [desired]. A modem setting change is always marked risky. */
    fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
        PlanOutcome.of(desired, actual, MECHANISM, risky = true)

    /** When the modem uses a new value of [path], or null when the profile does not list the file. */
    suspend fun applies(path: String): NvApplies? = entryOf(path)?.applies

    /**
     * True when a change of [path] needs a modem restart to take effect (`on_modem_restart`, and
     * `unknown`, which counts as a restart), false for `live`, null when the profile does not list
     * the file.
     */
    suspend fun needsModemRestart(path: String): Boolean? = applies(path)?.let { it != NvApplies.LIVE }

    /**
     * The checks before a change of [path]: a new value that is hexadecimal bytes.
     * A current value that cannot be read does not stop the change: it is sent without an expected
     * previous value and the old value is not saved. A planned previous value that the phone no
     * longer holds is refused.
     */
    @Suppress("ReturnCount")
    suspend fun preflight(plan: Plan, path: String): PreflightResult {
        if (plan.mechanism != MECHANISM) return PreflightResult.Unsupported
        store ?: return PreflightResult.Unsupported
        if (NvHex.bytesOf(plan.newValue) == null) return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the new value is not hexadecimal bytes")
        val current = observe(plan.target, path)
        if (current.known && !plan.expects(current)) {
            return PreflightResult.Refused(RefuseReason.PREV_MISMATCH, "$path changed since the plan")
        }
        return PreflightResult.Ready
    }

    /**
     * Writes the new value of [plan] to [path] in the journal transaction [txn], with the planned
     * previous value as the expected previous value, and checks the read-back.
     */
    @Suppress("ReturnCount")
    suspend fun apply(plan: Plan, path: String, txn: TxnId): ApplyResult {
        if (plan.mechanism != MECHANISM) return ApplyResult.Unsupported
        val nv = store ?: return ApplyResult.Unsupported
        val bytes = NvHex.bytesOf(plan.newValue) ?: return ApplyResult.Failed("the new value is not hexadecimal bytes")
        val expectPrev = expectOf(plan.previousValue, plan.previousAbsent) ?: ExpectPrev.Any
        return when (val result = guardedApply(writeTimeout) { nv.write(path, bytes, expectPrev, txn).logOldValueNotSaved(TAG, path) }) {
            is ApplyResult.Applied -> checkWrite(nv, path, plan.newValue, result.readBack)
            else -> result
        }
    }

    /** Reads [path] back and compares it with the new value of [plan]. */
    suspend fun verify(plan: Plan, path: String): VerifyResult = VerifyResult.of(plan, observe(plan.target, path))

    /**
     * Puts back the value of [path] from before the transaction of [record], in the new journal
     * transaction [txn]: a write of the previous bytes, or a delete when the file did not exist
     * before. The expected previous value is the value now on the phone, or [ExpectPrev.Any] when it
     * cannot be read.
     */
    @Suppress("ReturnCount")
    suspend fun revert(record: JournalRecord, path: String, txn: TxnId): RevertResult {
        if (record.mechanism != MECHANISM) return RevertResult.Unsupported
        val nv = store ?: return RevertResult.Unsupported
        val target = Target(record.featureId, record.sim ?: SimSlot.DEVICE)
        val current = observe(target, path)
        revertPrecheck(record, current)?.let { return it }
        val expectPrev = expectOf(current.value, current.absent) ?: ExpectPrev.Any
        if (record.prevAbsent) {
            return when (val result = guardedRevert(writeTimeout) { nv.delete(path, expectPrev, txn).logOldValueNotSaved(TAG, path) }) {
                is RevertResult.Reverted -> checkDelete(nv, path)
                else -> result
            }
        }
        val previous = record.prevValue ?: return RevertResult.Failed("the transaction has no previous value")
        val bytes = NvHex.bytesOf(previous) ?: return RevertResult.Failed("the previous value is not hexadecimal bytes")
        return when (val result = guardedRevert(writeTimeout) { nv.write(path, bytes, expectPrev, txn).logOldValueNotSaved(TAG, path) }) {
            is RevertResult.Reverted -> checkRestore(nv, path, previous, result.readBack)
            else -> result
        }
    }

    private suspend fun checkWrite(nv: NvStore, path: String, expected: String, readBack: String?): ApplyResult {
        val seen = readBack ?: when (val read = read(nv, path)) {
            is NvReadResult.Present -> CanonicalValue.ofBytes(read.bytes)
            NvReadResult.Absent, is NvReadResult.Error, null -> return ApplyResult.Uncertain(NO_READ_BACK)
        }
        return if (seen == expected) ApplyResult.Applied(seen) else ApplyResult.Uncertain(READ_BACK_DIFFERS)
    }

    private suspend fun checkRestore(nv: NvStore, path: String, expected: String, readBack: String?): RevertResult {
        val seen = readBack ?: when (val read = read(nv, path)) {
            is NvReadResult.Present -> CanonicalValue.ofBytes(read.bytes)
            NvReadResult.Absent, is NvReadResult.Error, null -> return RevertResult.Uncertain(NO_READ_BACK)
        }
        return if (seen == expected) RevertResult.Reverted(seen) else RevertResult.Uncertain(READ_BACK_DIFFERS)
    }

    private suspend fun checkDelete(nv: NvStore, path: String): RevertResult = when (read(nv, path)) {
        NvReadResult.Absent -> RevertResult.Reverted(readBack = null)
        is NvReadResult.Present -> RevertResult.Uncertain("$path still exists after the delete")
        is NvReadResult.Error, null -> RevertResult.Uncertain(NO_READ_BACK)
    }

    /** The profile entry of [path], or null when the profile does not list it or there is no usable profile. */
    private suspend fun entryOf(path: String): NvAllowEntry? =
        (readProfile(profile) as? ProfileState.Known)?.profile?.nvEntry(path)

    private suspend fun read(nv: NvStore, path: String): NvReadResult? = safe("read") {
        withTimeoutOrNull(readTimeout) { nv.read(path) }
    }

    private inline fun <T> safe(what: String, block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The modem setting $what failed.", e)
        null
    }

    companion object {
        /** The mechanism name in plans and journal records. */
        const val MECHANISM: String = "efs2_nv"

        private const val TAG = "NvFileMechanism"
        private const val NO_READ_BACK = "the file cannot be read back"
        private const val READ_BACK_DIFFERS = "the read-back differs from the planned value"
        private val READ_TIMEOUT: Duration = 5.seconds
        private val WRITE_TIMEOUT: Duration = 10.seconds

        /** The expected previous value of a write: the bytes of [value], or absent. Null when [value] is not valid. */
        internal fun expectOf(value: String?, absent: Boolean): ExpectPrev? = when {
            absent -> ExpectPrev.Absent
            value == null -> null
            else -> NvHex.bytesOf(value)?.let { ExpectPrev.Value(it) }
        }
    }
}

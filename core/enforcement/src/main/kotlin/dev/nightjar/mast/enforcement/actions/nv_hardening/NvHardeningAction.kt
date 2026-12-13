package dev.nightjar.mast.enforcement.actions.nv_hardening

import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ApplyResult
import dev.nightjar.mast.core.api.action.CanonicalValue
import dev.nightjar.mast.core.api.action.ChangeKind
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
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.model.ExpectPrev
import dev.nightjar.mast.dal.api.model.NvReadResult
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import dev.nightjar.mast.enforcement.runtime.DeviceWideAction
import dev.nightjar.mast.enforcement.runtime.logOldValueNotSaved
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One modem hardening feature whose mechanism is a modem setting file write, for example the
 * Qualcomm fake base station barring or the drive-test (MDT) report block.
 *
 * The device data says which files the feature changes and the value of each while the feature
 * is on ([NvFeatureMapSource]). The code names no path and no value. Every change goes through
 * [NvStore], so through the bridge guarded writer, inside the journal transaction of the
 * enforcement runtime:
 * - [preflight] refuses the change only when a file is the IMEI item. The bridge checks this again.
 * - [apply] reads every file, checks that the feature still has the planned previous value, saves
 *   the values before the change, then writes each file that needs it with its exact previous
 *   value. The bridge checks the previous value and reads the value back.
 * - [revert] puts back the saved values of the transaction, each with its exact current value as
 *   the expected previous value.
 *
 * Values, in the canonical form of this action: [ON] (`01`) when every file has its on value,
 * [OFF] (`00`) when NightJar holds no change or every changed file has its value from before
 * NightJar changed it, [PARTIAL] (`02`) otherwise (some files changed, not all on). A file that
 * cannot be read makes the value unknown, so nothing is planned.
 *
 * The feature is device-wide ([DeviceWideAction]): one transaction writes the file of every SIM, so
 * the runtime runs the targets of the SIMs one after the other. The second one finds the value
 * already set and plans nothing. Before, both planned from the old value and the second aborted
 * with "the value changed before apply".
 *
 * Turning the feature off puts back the values from before NightJar first changed them. When
 * NightJar changed nothing, turning off changes nothing: the files are the phone's own values.
 *
 * A memory that cannot be read counts as empty. A memory that cannot be written never stops a
 * change: it runs, and the result says that the old values were not saved.
 */
class NvHardeningAction internal constructor(
    override val featureId: String,
    private val store: NvStore?,
    private val features: NvFeatureMapSource?,
    private val memory: NvHardeningMemoryStore,
    private val newTxn: () -> TxnId,
    private val writeTimeout: Duration = WRITE_TIMEOUT,
) : ActionPlugin, DeviceWideAction {

    override val meta: PluginMeta = PluginMeta(
        id = featureId,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        // The bridge writer claims these only when the profile has a writable entry.
        requires = setOf(CapabilityId(CAP_NV_WRITE), CapabilityId(CAP_NV_DELETE)),
        provides = emptySet(),
    )

    // A setting file write causes no network signalling.
    override val signallingCost: Boolean = false

    private val mutex = Mutex()

    /** One file write: from the current value to the next value (null: no file). */
    private data class Write(val path: String, val from: String?, val to: String?, val fromUnknown: Boolean = false)

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM, risky = true)

    override suspend fun observe(target: Target): ActualState {
        val nv = store ?: return ActualState.unknown(target)
        val files = files() ?: return ActualState.unknown(target)
        val values = readAll(nv, files.items) ?: return ActualState.unknown(target)
        val state = load() ?: NvHardeningState()
        return ActualState(target, files.valueOf(values, heldFor(state, files.items)), absent = false)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.value != ON && desired.value != OFF) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        if (desired.value == actual.value) return PlanOutcome.NoChange
        if (desired.value == OFF) {
            val items = files()?.items ?: return PlanOutcome.Unknown
            val state = load() ?: NvHardeningState()
            // NightJar changed nothing: the current values are the phone's own.
            if (heldFor(state, items).isEmpty()) return PlanOutcome.NoChange
        }
        return PlanOutcome.Change(
            Plan(
                target = desired.target,
                previousValue = actual.value,
                previousAbsent = false,
                newValue = desired.value,
                mechanism = MECHANISM,
                risky = true,
            ),
        )
    }

    @Suppress("ReturnCount")
    override suspend fun preflight(plan: Plan): PreflightResult {
        if (store == null) return PreflightResult.Unsupported
        val files = files() ?: return PreflightResult.Unsupported
        // A feature that the map no longer names can only go back to its saved values.
        if (!files.mapped && plan.newValue != OFF) return PreflightResult.Unsupported
        if (plan.newValue != ON && plan.newValue != OFF) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        return PreflightResult.Ready
    }

    @Suppress("ReturnCount")
    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = mutex.withLock {
        val nv = store ?: return@withLock ApplyResult.Unsupported
        val files = files() ?: return@withLock ApplyResult.Unsupported
        if (!files.mapped && plan.newValue != OFF) return@withLock ApplyResult.Unsupported
        val items = files.items
        val state = load() ?: NvHardeningState()
        // A file that cannot be read does not stop the change: it is written without an expected
        // old value, its old value is not saved, and the result says so.
        val (values, unreadable) = readKnown(nv, items)
        val held = heldFor(state, items)
        val oldUnknown = plan.previousUnknown || unreadable.isNotEmpty()
        if (!oldUnknown) {
            val value = files.valueOf(values, held)
            if (value != plan.previousValue) {
                return@withLock ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "expected ${plan.previousValue}, found $value")
            }
        }
        val writes: List<Write>
        val nextHeld: Map<String, String?>
        when (plan.newValue) {
            ON -> {
                val changing = items.filter { it.path in unreadable || values[it.path] != it.onValue }
                writes = changing.map { writeOf(it.path, values, unreadable, it.onValue) }
                // Only a known old value is held; an unreadable file has none to put back.
                nextHeld = held + changing
                    .filter { it.path !in held && it.path !in unreadable }
                    .associate { it.path to values[it.path] }
            }
            OFF -> {
                writes = held
                    .filter { (path, before) -> path in unreadable || values[path] != before }
                    .map { (path, before) -> writeOf(path, values, unreadable, before) }
                nextHeld = emptyMap()
            }
            else -> return@withLock ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        // The values before the change go to disk first, so a crash after a write can still be reverted.
        // When they cannot be written, the change still runs and the result says so.
        val snapshot = NvSnapshot(txn.toText(), values, held)
        val saved = memory.save(featureId, state.with(snapshot, nextHeld))
        var done = 0
        for (write in writes) {
            val result = guardedApply(writeTimeout) { send(nv, write, txn) }
            val stop: ApplyResult? = when (result) {
                is ApplyResult.Applied -> if (result.readBack == write.to) null else ApplyResult.Uncertain(READBACK_DIFFERS)
                is ApplyResult.Uncertain -> result
                is ApplyResult.Refused, is ApplyResult.Failed, ApplyResult.Unsupported ->
                    if (done == 0) {
                        // Nothing was written: forget the change again.
                        memory.save(featureId, state)
                        result
                    } else {
                        ApplyResult.Uncertain("stopped after $done of ${writes.size} writes: $result")
                    }
            }
            if (stop != null) return@withLock stop
            done += 1
        }
        // The runtime reads every file back in verify.
        ApplyResult.Applied(readBack = null, oldValueNotSaved = oldUnknown).savedFlag(saved)
    }

    /** The write of [path] to [to]: with its read value as the expected old value, or with none when unreadable. */
    private fun writeOf(path: String, values: Map<String, String?>, unreadable: Set<String>, to: String?): Write =
        if (path in unreadable) Write(path, from = null, to = to, fromUnknown = true) else Write(path, values[path], to)

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    @Suppress("ReturnCount")
    override suspend fun revert(record: JournalRecord): RevertResult = mutex.withLock {
        val nv = store ?: return@withLock RevertResult.Unsupported
        val files = files() ?: return@withLock RevertResult.Unsupported
        val items = files.items
        // A memory that cannot be read holds no saved values, so nothing is known to revert.
        val state = load()
            ?: return@withLock RevertResult.NothingToRevert("The action memory cannot be read, so no saved values are known.")
        val target = Target(record.featureId, record.sim ?: SimSlot.DEVICE)
        val values = readAll(nv, items)
        val current = if (values == null) {
            ActualState.unknown(target)
        } else {
            ActualState(target, files.valueOf(values, heldFor(state, items)), absent = false)
        }
        revertPrecheck(record, current)?.let { return@withLock it }
        // No values are kept for this transaction: nothing is known to put back.
        val snapshot = state.snapshot(record.txnId.toText())
            ?: return@withLock RevertResult.NothingToRevert("No values are kept for txn ${record.txnId.toText()}.")
        val paths = items.mapTo(HashSet()) { it.path }
        // When the files cannot be read, every saved value is written back without an expected current value.
        val writes = if (values == null) {
            snapshot.values.filter { (path, _) -> path in paths }
                .map { (path, before) -> Write(path, from = null, to = before, fromUnknown = true) }
        } else {
            snapshot.values
                .filter { (path, before) -> path in paths && values[path] != before }
                .map { (path, before) -> Write(path, values[path], before) }
        }
        // A revert is its own change for the bridge mutation log, so it has its own transaction.
        val txn = newTxn()
        var done = 0
        for (write in writes) {
            val result = guardedRevert(writeTimeout) { send(nv, write, txn) }
            val stop: RevertResult? = when (result) {
                is RevertResult.Reverted -> if (result.readBack == write.to) null else RevertResult.Uncertain(READBACK_DIFFERS)
                is RevertResult.Uncertain -> result
                is RevertResult.NothingToRevert -> null
                is RevertResult.Refused, is RevertResult.Failed, RevertResult.Unsupported ->
                    if (done == 0) result else RevertResult.Uncertain("stopped after $done of ${writes.size} writes: $result")
            }
            if (stop != null) return@withLock stop
            done += 1
        }
        if (!memory.save(featureId, state.copy(held = snapshot.held))) {
            NjLog.w(TAG, "$featureId: the files are back, but the action memory cannot be written.")
        }
        RevertResult.Reverted(readBack = null)
    }

    /** Sends one write or delete with its exact previous value. */
    private suspend fun send(nv: NvStore, write: Write, txn: TxnId): ControlResult {
        val expectPrev = when {
            write.fromUnknown -> ExpectPrev.Any
            else -> write.from?.let { ExpectPrev.Value(bytesOf(it)) } ?: ExpectPrev.Absent
        }
        val to = write.to
        val result = if (to == null) nv.delete(write.path, expectPrev, txn) else nv.write(write.path, bytesOf(to), expectPrev, txn)
        return result.logOldValueNotSaved(TAG, write.path)
    }

    private suspend fun items(): List<NvFeatureItem>? =
        safe { features?.current() }?.items(featureId)?.takeIf { it.isNotEmpty() }

    /**
     * The files of the feature. [mapped] is false when the profile map no longer names the feature (for
     * example after an update that dropped it for this phone) but the memory still holds values from before a
     * NightJar change. Then [items] are those files, and the feature can only go back to the saved values: off,
     * a revert and Restore everything work, on does not.
     */
    private class Files(val items: List<NvFeatureItem>, val mapped: Boolean) {
        /** The feature value: from the map, or for saved files on when one file is not at its saved value. */
        fun valueOf(values: Map<String, String?>, held: Map<String, String?>): String = when {
            mapped -> NvHardeningAction.valueOf(items, values, held)
            held.all { (path, before) -> values.containsKey(path) && values[path] == before } -> OFF
            else -> ON
        }
    }

    /** The files from the map, else the files with saved values, else null (the feature is absent). */
    private suspend fun files(): Files? {
        items()?.let { return Files(it, mapped = true) }
        val state = load() ?: return null
        // The held files, and the files of the newest change, so the read-back after the last revert still
        // has the files to read.
        val paths = (state.held.keys + state.snapshots.lastOrNull()?.values?.keys.orEmpty()).toSortedSet()
        if (paths.isEmpty()) return null
        return Files(paths.map { NvFeatureItem(it, onValue = "") }, mapped = false)
    }

    private suspend fun load(): NvHardeningState? = safe { memory.load(featureId) }

    /** The value of every file, or null when one cannot be read. */
    private suspend fun readAll(nv: NvStore, items: List<NvFeatureItem>): Map<String, String?>? {
        val out = LinkedHashMap<String, String?>()
        for (item in items) {
            out[item.path] = when (val read = safe { nv.read(item.path) }) {
                is NvReadResult.Present -> CanonicalValue.ofBytes(read.bytes)
                NvReadResult.Absent -> null
                is NvReadResult.Error -> {
                    NjLog.w(TAG, "$featureId: the file ${item.path} cannot be read: ${read.error}")
                    return null
                }
                null -> return null
            }
        }
        return out
    }

    /** The values of the readable files (null: no file), and the paths of the files that cannot be read. */
    private suspend fun readKnown(nv: NvStore, items: List<NvFeatureItem>): Pair<Map<String, String?>, Set<String>> {
        val values = LinkedHashMap<String, String?>()
        val unreadable = LinkedHashSet<String>()
        for (item in items) {
            when (val read = safe { nv.read(item.path) }) {
                is NvReadResult.Present -> values[item.path] = CanonicalValue.ofBytes(read.bytes)
                NvReadResult.Absent -> values[item.path] = null
                is NvReadResult.Error -> {
                    NjLog.w(TAG, "$featureId: the file ${item.path} cannot be read: ${read.error}")
                    unreadable += item.path
                }
                null -> unreadable += item.path
            }
        }
        return values to unreadable
    }

    private inline fun <T> safe(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "$featureId: a read failed.", e)
        null
    }

    companion object {
        /** The value while every file has its on value. */
        const val ON: String = "01"

        /** The value while NightJar holds no change. */
        const val OFF: String = "00"

        /** The value while some files are changed and not all are on. */
        const val PARTIAL: String = "02"

        /** The mechanism name in the journal: a modem setting file change. */
        const val MECHANISM: String = "nv"

        const val QCOM_FAKE_BTS_BARRING: String = "qcom_fake_bts_barring"
        const val DISABLE_MDT: String = "disable_mdt"
        const val LPP_GATING: String = "lpp_gating"
        const val LEGACY_POSITIONING_KNOBS: String = "legacy_positioning_knobs"

        /** The standard T3247 back-off after a reject without integrity protection. */
        const val REJECT_BACKOFF: String = "reject_backoff"

        /* The modem hardening features whose mechanism is a modem setting file write. */
        /** The capability to write a modem setting file through the bridge writer. */
        const val CAP_NV_WRITE: String = "ctl.nv.write"

        /** The capability to delete a modem setting file; a revert of a file that was absent needs it. */
        const val CAP_NV_DELETE: String = "ctl.nv.delete"

        val FEATURES: List<String> = listOf(
            QCOM_FAKE_BTS_BARRING,
            DISABLE_MDT,
            LPP_GATING,
            LEGACY_POSITIONING_KNOBS,
            REJECT_BACKOFF,
        )

        /** The longest wait for one file write, its expected-previous check and its read-back. */
        val WRITE_TIMEOUT: Duration = 20.seconds

        private const val READBACK_DIFFERS = "the read-back is not the written value"
        private const val TAG = "NjNvHardening"

        /**
         * The canonical value of a feature value: `on` and `off`. Any other value is not encoded,
         * so the caller must not plan it.
         */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> ON
            "off" -> OFF
            else -> null
        }

        /** The feature value of [items] with the file [values] and the [held] values. */
        internal fun valueOf(items: List<NvFeatureItem>, values: Map<String, String?>, held: Map<String, String?>): String =
            when {
                items.all { values.containsKey(it.path) && values[it.path] == it.onValue } -> ON
                held.isEmpty() -> OFF
                held.all { (path, before) -> values.containsKey(path) && values[path] == before } -> OFF
                else -> PARTIAL
            }

        /** The held values of the files that the feature still has. */
        internal fun heldFor(state: NvHardeningState, items: List<NvFeatureItem>): Map<String, String?> {
            val paths = items.mapTo(HashSet()) { it.path }
            return state.held.filterKeys { it in paths }
        }

        private fun bytesOf(hex: String): ByteArray = ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(HEX_RADIX).toByte()
        }

        private const val HEX_RADIX = 16
    }
}

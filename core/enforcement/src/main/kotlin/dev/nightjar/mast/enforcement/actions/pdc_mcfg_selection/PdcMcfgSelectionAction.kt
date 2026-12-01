package dev.nightjar.mast.enforcement.actions.pdc_mcfg_selection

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
import dev.nightjar.mast.core.api.action.guardedApply
import dev.nightjar.mast.core.api.action.guardedRevert
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.DeviceReadResult
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigId
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigProvider
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import dev.nightjar.mast.enforcement.runtime.logOldValueNotSaved
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What the modem configuration selection keeps between runs.
 *
 * @property stock The ID (lower-case hexadecimal) of the configuration that was active before
 *   NightJar first selected another one, or null while NightJar holds no change.
 */
@Serializable
data class PdcSelectionMemory(val stock: String? = null)

/**
 * Research mode only: selects one of the signed software (carrier) modem configurations that are
 * already on the modem. It never loads a new or unsigned configuration: the bridge bans that.
 *
 * The research on the reference firmware found that no India configuration turns on the fake base
 * station items, so the feature is off at every level and is a research tool only. The feature
 * descriptor hides it while research mode is off, and the bridge refuses a selection while the app
 * does not report research mode on.
 *
 * Values, in the canonical form of this action: the ID bytes of the active software configuration
 * as lower-case hexadecimal text. A desired value of [STOCK] (the empty text, from `off`) means
 * the configuration that was active before NightJar first changed it; when NightJar holds no
 * change, `off` changes nothing.
 * - [preflight] refuses a configuration that the modem does not list (for example after an update
 *   removed it; the active configuration then stays as it is).
 * - A memory that cannot be read counts as empty. A memory that cannot be written never stops the
 *   selection: it runs, and the result says that the stock ID was not saved.
 * - [apply] keeps the stock ID first, then sends the selection with the planned previous ID. The
 *   bridge guarded writer checks the previous ID, selects and activates the
 *   configuration (activation can restart the modem), reads it back and puts the previous one back
 *   on a mismatch.
 * - [revert] selects the previous ID of the journal record again, in its own transaction.
 */
class PdcMcfgSelectionAction internal constructor(
    private val configs: ModemConfigProvider?,
    private val memory: ActionMemoryStore<PdcSelectionMemory>,
    private val newTxn: () -> TxnId,
    private val writeTimeout: Duration = WRITE_TIMEOUT,
) : ActionPlugin {

    override val featureId: String = ID

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CapabilityId(CAP_SELECT), CapabilityId(CAP_RESTART)),
        provides = emptySet(),
    )

    // The activation restarts the modem, so the phone registers again.
    override val signallingCost: Boolean = true

    private val mutex = Mutex()

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM, risky = true)

    override suspend fun observe(target: Target): ActualState {
        val provider = configs ?: return ActualState.unknown(target)
        return when (val active = safe { provider.activeConfig() }) {
            is DeviceReadResult.Known -> active.value?.let { ActualState(target, it.hex) }
                ?: ActualState(target, value = null, absent = true)
            else -> ActualState.unknown(target)
        }
    }

    @Suppress("ReturnCount")
    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        val current = actual.value ?: return PlanOutcome.Unknown
        val next = if (desired.value == STOCK) {
            val state = safe { memory.load() } ?: PdcSelectionMemory()
            // NightJar changed nothing: the active configuration is the phone's own.
            state.stock ?: return PlanOutcome.NoChange
        } else {
            desired.value.takeIf(::isId) ?: return PlanOutcome.Unknown
        }
        if (next == current) return PlanOutcome.NoChange
        return PlanOutcome.Change(
            Plan(
                target = desired.target,
                previousValue = current,
                previousAbsent = false,
                newValue = next,
                mechanism = MECHANISM,
                risky = true,
            ),
        )
    }

    @Suppress("ReturnCount")
    override suspend fun preflight(plan: Plan): PreflightResult {
        val provider = configs ?: return PreflightResult.Unsupported
        if (!isId(plan.newValue) || (plan.previousValue?.let(::isId) != true && !plan.previousUnknown)) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the plan does not name two configurations")
        }
        when (val listed = safe { provider.configs() }) {
            is DeviceReadResult.Known -> if (listed.value.none { it.id.hex == plan.newValue }) {
                return PreflightResult.Refused(RefuseReason.NOT_ALLOW_LISTED, "the configuration is not on the modem")
            }
            DeviceReadResult.Unsupported -> return PreflightResult.Unsupported
            // A list that cannot be read does not stop the change: the bridge checks the configuration itself.
            is DeviceReadResult.Failed, null -> Unit
        }
        return PreflightResult.Ready
    }

    @Suppress("ReturnCount")
    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = mutex.withLock {
        val provider = configs ?: return@withLock ApplyResult.Unsupported
        // No known previous configuration: the selection is sent with no expected value and the old one is not saved.
        val previous = plan.previousValue?.takeIf(::isId)
        if (previous == null && !plan.previousUnknown) {
            return@withLock ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the plan has no previous configuration")
        }
        if (!isId(plan.newValue)) {
            return@withLock ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the plan has no new configuration")
        }
        val state = safe { memory.load() } ?: PdcSelectionMemory()
        // The stock ID goes to disk before the first change, so `off` can always find it again.
        val kept = if (state.stock == null && previous != null) state.copy(stock = previous) else state
        // When the stock ID cannot be written, the selection still runs and the result says so.
        val saved = kept == state || memory.save(kept)
        val result = guardedApply(writeTimeout) {
            provider.select(ModemConfigId(plan.newValue), previous?.let(::ModemConfigId), txn).logOldValueNotSaved(TAG, "the modem configuration")
        }
        when (result) {
            is ApplyResult.Applied -> if (plan.newValue == kept.stock) forgetStock()
            is ApplyResult.Refused, is ApplyResult.Failed, ApplyResult.Unsupported ->
                // Nothing changed: forget a stock ID that this change kept.
                if (kept != state) memory.save(state)
            is ApplyResult.Uncertain -> Unit
        }
        (if (result is ApplyResult.Applied && previous == null) result.copy(oldValueNotSaved = true) else result).savedFlag(saved)
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    @Suppress("ReturnCount")
    override suspend fun revert(record: JournalRecord): RevertResult = mutex.withLock {
        val provider = configs ?: return@withLock RevertResult.Unsupported
        val current = observe(Target(record.featureId, record.sim ?: SimSlot.DEVICE))
        // An active configuration that cannot be read does not stop the revert.
        revertPrecheck(record, current)?.let { return@withLock it }
        val previous = record.prevValue?.takeIf(::isId)
            ?: return@withLock RevertResult.NothingToRevert("The record has no previous configuration, so none can be put back.")
        // A revert is its own change for the bridge mutation log, so it has its own transaction.
        val result = guardedRevert(writeTimeout) { provider.revertSelection(ModemConfigId(previous), newTxn()).logOldValueNotSaved(TAG, "the modem configuration") }
        if (result is RevertResult.Reverted && previous == safe { memory.load() }?.stock) forgetStock()
        result
    }

    /** NightJar holds no change any more: the stock configuration is active. */
    private suspend fun forgetStock() {
        if (!memory.save(PdcSelectionMemory())) NjLog.w(TAG, "The stock configuration is back, but the action memory cannot be written.")
    }

    private inline fun <T> safe(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "A read failed.", e)
        null
    }

    companion object {
        /** The feature and action ID. */
        const val ID: String = "pdc_mcfg_selection"

        /** The desired value that means the configuration from before NightJar changed it. */
        const val STOCK: String = ""

        /** The mechanism name in the journal: a modem configuration selection. */
        const val MECHANISM: String = "pdc"

        /** The capability to select a modem configuration through the bridge writer. */
        const val CAP_SELECT: String = "ctl.pdc.select"

        /** The capability to restart the modem; the activation needs it. */
        const val CAP_RESTART: String = "ctl.modem.restart"

        /** The prefix of a research mode value that names one configuration: `mode:cfg_<hex>`. */
        const val CONFIG_MODE_PREFIX: String = "mode:cfg_"

        /** The longest wait for the selection, the activation, a modem restart and the read-back. */
        val WRITE_TIMEOUT: Duration = 120.seconds

        private const val TAG = "NjPdcSelection"

        /**
         * The canonical value of a feature value: `off` is [STOCK], and `mode:cfg_<hex>` is that
         * configuration ID. `on` names no configuration, so it is not encoded and nothing is planned.
         */
        fun encode(featureValue: String): String? = when {
            featureValue == "off" -> STOCK
            featureValue.startsWith(CONFIG_MODE_PREFIX) -> featureValue.removePrefix(CONFIG_MODE_PREFIX).takeIf(::isId)
            else -> null
        }

        /** True when [value] is a configuration ID in canonical form. */
        internal fun isId(value: String): Boolean = runCatching { ModemConfigId(value) }.isSuccess
    }
}

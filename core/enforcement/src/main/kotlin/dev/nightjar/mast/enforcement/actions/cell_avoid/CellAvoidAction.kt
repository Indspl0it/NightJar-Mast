package dev.nightjar.mast.enforcement.actions.cell_avoid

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
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.ReactiveTrigger
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeFeature
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Avoids a cell that the user marked as untrusted, or that the app blocks from evidence ("avoid
 * suspect cell"). The mark sets the feature to on in the policy and names the cell
 * ([ReactiveTriggerSource]); the avoidance ends when the user removes the mark, or when the app
 * lifts its own block because no other tower has service (the auto-block coordinator ends the
 * trigger then). The action has no time limit of its own and does not know who set the trigger.
 *
 * Mechanisms, by the network type of the cell:
 * - 2G or 3G cell: the network-type controller blocks 2G or 3G on that SIM. The controller never
 *   writes a mask without LTE and NR, so the SIM keeps service on the newer networks. It works on
 *   every rooted phone.
 * - LTE or NR cell: the cell bar of an OEM radio extension ([CellBarPort]), with the channel and
 *   the cell ID from the cell history. The bar stays until the mark is removed. A phone without
 *   the extension cannot avoid an LTE or NR cell, and the action refuses it.
 *
 * Values, in the canonical form of this action (hexadecimal bytes): [ON] (`01`) while the action
 * avoids the cell of the active reaction, or still holds an avoidance after the reaction ended,
 * [OFF] (`00`) otherwise. A 2G or 3G avoidance is read from the phone, so a reset of the network
 * types shows as off and the reconciler applies it again. A cell bar cannot be read back from the
 * modem: it counts as held until the action removes it or the modem restarts ([ModemRestartCount]).
 * After a restart the value shows off, and the reconciler bars the cell again while the mark stays.
 * A bar that fails then is reported once, like any failed change. There is no timer.
 *
 * Rules:
 * - A new avoidance, its removal and every revert run at once. None waits for a call.
 * - The memory goes to disk before each change, so a crash leaves a state that a revert can undo.
 *   A memory that cannot be read counts as empty, and a memory that cannot be written never stops
 *   a change: the change runs and the result says that the old value was not saved.
 * - A removal of an avoidance goes back toward stock, so it never waits.
 * - It causes no signalling of its own.
 * - The revert of a removal is refused: an ended avoidance is never applied again by a revert. A
 *   new incident starts a new one.
 *
 * @param featureId The feature and action ID.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class CellAvoidAction(
    override val featureId: String,
    private val controller: NetworkTypeController,
    private val bars: CellBarPort?,
    private val triggers: ReactiveTriggerSource,
    private val memory: ActionMemoryStore<CellAvoidMemory>,
    private val restarts: ModemRestartCount = ModemRestartCount.NONE,
) : ActionPlugin {
    override val meta: PluginMeta = PluginMeta(
        id = featureId,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(CELL_AVOID),
        provides = emptySet(),
    )

    override val signallingCost: Boolean = true

    /** The contribution of this feature to the network-type controller: 2G or 3G, never more. */
    private val feature = NetworkTypeFeature(featureId, NetworkTypeBits.TWO_G or NetworkTypeBits.THREE_G)

    private val mutex = Mutex()

    /** How a cell is avoided. */
    private sealed interface Route {
        data class NetType(val bits: Long) : Route
        data class Bar(val cell: BarCell) : Route
    }

    /** How the removal of an avoidance ended. */
    private sealed interface Removal {
        data object Done : Removal
        data class Failed(val reason: String) : Removal
        data class Uncertain(val reason: String) : Removal
    }

    override suspend fun changeKind(desired: DesiredState): ChangeKind =
        ChangeKind(MECHANISM, risky = desired.value == ON)

    override suspend fun observe(target: Target): ActualState {
        if (target.sim.isDevice) return ActualState.unknown(target)
        val state = memory.load() ?: CellAvoidMemory()
        val value = valueOf(target, state) ?: return ActualState.unknown(target)
        return ActualState(target, value, absent = false)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != featureId || (desired.value != ON && desired.value != OFF)) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        if (desired.value == ON) {
            // On without a mark that names a cell: there is nothing to avoid.
            val cell = triggers.active(featureId, desired.target.sim)?.cellKey
            if (cell == null || !CellKeys.isValid(cell)) return PlanOutcome.NoChange
        }
        // A new avoidance can cut service where only that cell or network type exists.
        return PlanOutcome.of(desired, actual, MECHANISM, risky = desired.value == ON)
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (plan.target.sim.isDevice) return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the action needs one SIM")
        if (plan.newValue != ON && plan.newValue != OFF) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        if (plan.newValue == OFF) return PreflightResult.Ready
        val cell = triggers.active(featureId, plan.target.sim)?.cellKey
            ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "no untrusted tower mark names a cell")
        routeOf(cell) ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, CANNOT_AVOID)
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        if (plan.target.sim.isDevice) return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the action needs one SIM")
        return when (plan.newValue) {
            ON -> mutex.withLock { avoid(plan, txn) }
            // The removal goes back to stock and never waits.
            OFF -> mutex.withLock { end(plan, txn) }
            else -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
    }

    @Suppress("ReturnCount")
    private suspend fun avoid(plan: Plan, txn: TxnId): ApplyResult {
        val target = plan.target
        val trigger = triggers.active(featureId, target.sim)
            ?: return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "no untrusted tower mark is active")
        val cell = trigger.cellKey?.takeIf(CellKeys::isValid)
            ?: return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the untrusted tower mark names no cell")
        val route = routeOf(cell) ?: return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, CANNOT_AVOID)
        // A memory that cannot be read counts as empty: the change goes on.
        var state = memory.load() ?: CellAvoidMemory()
        // A value that cannot be read does not stop the change: it applies and the old value is not saved.
        val now = valueOf(target, state)
        if (now != null && !plan.previousUnknown && now != plan.previousValue) {
            return ApplyResult.Refused(RefuseReason.PREV_MISMATCH, "expected ${plan.previousValue}, found $now")
        }
        val oldUnknown = plan.previousUnknown || now == null
        val key = keyOf(target)
        // An avoidance of another cell ends first.
        state.of(key)?.let { old ->
            when (val removal = remove(old, target, txn)) {
                Removal.Done -> Unit
                is Removal.Failed -> return ApplyResult.Failed("the earlier avoidance did not end: ${removal.reason}")
                is Removal.Uncertain -> return ApplyResult.Uncertain("the earlier avoidance did not answer: ${removal.reason}")
            }
            state = state.without(key)
            // The new avoidance writes the memory again below. A failed write here changes nothing.
            memory.save(state)
        }
        val result = when (route) {
            is Route.NetType -> avoidByNetType(target, trigger, cell, route.bits, state, txn)
            is Route.Bar -> avoidByBar(target, trigger, cell, route.cell, state, txn)
        }
        return if (oldUnknown) result.savedFlag(false) else result
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun avoidByNetType(
        target: Target,
        trigger: ReactiveTrigger,
        cell: String,
        bits: Long,
        state: CellAvoidMemory,
        txn: TxnId,
    ): ApplyResult {
        val actual = controller.observe(feature, target)
        // Network types that cannot be read do not stop the change: it goes ahead with no expected
        // value, and the old value is not saved.
        val current = NetworkTypeBits.fromHex(actual.value)
        val avoidance = Avoidance(keyOf(target), trigger.id, cell, txn.toText(), bits = bits)
        var saved: Boolean
        var oldUnknown = current == null
        if (current != bits) {
            val newValue = NetworkTypeBits.toHex(bits)
            val inner = if (current == null) {
                Plan(target, null, false, newValue, NetworkTypeController.MECHANISM, risky = true, previousUnknown = true)
            } else {
                Plan(target, actual.value, false, newValue, NetworkTypeController.MECHANISM, risky = true)
            }
            // The controller check also runs the voice check: a mask that blocks more 2G asks first.
            when (val check = controller.preflight(feature, inner)) {
                PreflightResult.Ready -> Unit
                is PreflightResult.Refused -> return ApplyResult.Refused(check.reason, check.detail)
                PreflightResult.Unsupported -> return ApplyResult.Unsupported
            }
            // The memory goes to disk before the change. When it cannot be written, the change still runs.
            saved = memory.save(state.with(avoidance))
            when (val result = controller.apply(feature, inner, txn)) {
                is ApplyResult.Applied -> if (result.oldValueNotSaved) oldUnknown = true
                is ApplyResult.Uncertain -> return result
                else -> {
                    memory.save(state)
                    return result
                }
            }
        } else {
            saved = memory.save(state.with(avoidance))
        }
        return readBack(target, state.with(avoidance)).savedFlag(saved && !oldUnknown)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private suspend fun avoidByBar(
        target: Target,
        trigger: ReactiveTrigger,
        cell: String,
        bar: BarCell,
        state: CellAvoidMemory,
        txn: TxnId,
    ): ApplyResult {
        val port = bars ?: return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, CANNOT_AVOID)
        val avoidance = Avoidance(
            keyOf(target),
            trigger.id,
            cell,
            txn.toText(),
            bar = StoredBarCell.of(bar),
            restartCount = restarts.count(),
        )
        // The memory goes to disk before the change. When it cannot be written, the change still runs.
        val saved = memory.save(state.with(avoidance))
        return when (val result = call { port.bar(target.sim, bar, txn) } ?: BarResult.Uncertain("call_failed")) {
            BarResult.Done -> readBack(target, state.with(avoidance)).savedFlag(saved)
            BarResult.DoneOldNotSaved -> readBack(target, state.with(avoidance)).savedFlag(false)
            is BarResult.Refused -> {
                memory.save(state)
                ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, result.reason)
            }
            is BarResult.Failed -> {
                memory.save(state)
                ApplyResult.Failed(result.reason)
            }
            is BarResult.Uncertain -> ApplyResult.Uncertain(result.reason)
        }
    }

    /** Ends the avoidance of [plan]. */
    private suspend fun end(plan: Plan, txn: TxnId): ApplyResult {
        val state = memory.load() ?: CellAvoidMemory()
        val key = keyOf(plan.target)
        val held = state.of(key) ?: return readBack(plan.target, state)
        return when (val removal = remove(held, plan.target, txn)) {
            Removal.Done -> {
                // The avoidance is gone from the phone. A failed memory write is no error.
                val after = state.without(key)
                memory.save(after)
                readBack(plan.target, after)
            }
            is Removal.Failed -> ApplyResult.Failed(removal.reason)
            is Removal.Uncertain -> ApplyResult.Uncertain(removal.reason)
        }
    }

    /** Removes [avoidance] from the phone. It never waits and is never vetoed. */
    private suspend fun remove(avoidance: Avoidance, target: Target, txn: TxnId): Removal {
        if (avoidance.bits != null) {
            val actual = controller.observe(feature, target)
            val current = NetworkTypeBits.fromHex(actual.value)
            if (current == 0L) return Removal.Done
            // Network types that cannot be read do not stop the end: it goes ahead with no expected value.
            val inner = if (current == null) {
                Plan(target, null, false, NO_BITS, NetworkTypeController.MECHANISM, risky = true, previousUnknown = true)
            } else {
                Plan(target, actual.value, false, NO_BITS, NetworkTypeController.MECHANISM, risky = true)
            }
            return when (val result = controller.apply(feature, inner, txn)) {
                is ApplyResult.Applied -> Removal.Done
                is ApplyResult.Uncertain -> Removal.Uncertain(result.detail)
                is ApplyResult.Refused -> Removal.Failed(result.detail)
                is ApplyResult.Failed -> Removal.Failed(result.error)
                ApplyResult.Unsupported -> Removal.Failed("the network-type controller does not support the slot")
            }
        }
        val bar = avoidance.bar?.toCell() ?: return Removal.Done
        val port = bars ?: return Removal.Failed("the cell bar is not available")
        return when (val result = call { port.unbar(target.sim, bar, txn) } ?: BarResult.Uncertain("call_failed")) {
            BarResult.Done, BarResult.DoneOldNotSaved -> Removal.Done
            is BarResult.Refused -> Removal.Failed(result.reason)
            is BarResult.Failed -> Removal.Failed(result.reason)
            is BarResult.Uncertain -> Removal.Uncertain(result.reason)
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult {
        if (record.state == JournalState.ABORTED) return RevertResult.NothingToRevert("The transaction changed nothing.")
        if (record.state == JournalState.REVERTED) return RevertResult.NothingToRevert("The transaction is already reverted.")
        val target = Target(featureId, record.sim ?: SimSlot.DEVICE)
        if (target.sim.isDevice) return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "the action needs one SIM")
        if (record.newValue != ON) {
            return RevertResult.Refused(RefuseReason.NOT_AVAILABLE, "an ended avoidance is not applied again")
        }
        // The revert of an avoidance goes back to stock and never waits.
        return mutex.withLock {
            // A memory that cannot be read knows of no avoidance, so nothing is known to revert.
            val state = memory.load()
                ?: return@withLock RevertResult.NothingToRevert("The avoidance memory cannot be read, so no avoidance is known.")
            val key = keyOf(target)
            val held = state.of(key) ?: return@withLock RevertResult.NothingToRevert("Nothing is avoided now.")
            when (val removal = remove(held, target, record.txnId)) {
                Removal.Done -> Unit
                is Removal.Failed -> return@withLock RevertResult.Failed(removal.reason)
                is Removal.Uncertain -> return@withLock RevertResult.Uncertain(removal.reason)
            }
            // The avoidance is gone from the phone. A failed memory write is no error.
            val rest = state.without(key)
            memory.save(rest)
            val after = valueOf(target, rest)
                ?: return@withLock RevertResult.Uncertain("the avoidance cannot be read back")
            RevertResult.Reverted(after)
        }
    }

    /** The value after a change, read from the phone and from [state], the memory after the change. */
    private suspend fun readBack(target: Target, state: CellAvoidMemory): ApplyResult {
        val value = valueOf(target, state) ?: return ApplyResult.Uncertain("the avoidance cannot be read back")
        return ApplyResult.Applied(value)
    }

    /** The value of [target] with [state], or null when the network types cannot be read. */
    private suspend fun valueOf(target: Target, state: CellAvoidMemory): String? {
        val held = state.of(keyOf(target)) ?: return OFF
        val holds = when {
            held.bits != null -> {
                val blocked = NetworkTypeBits.fromHex(controller.observe(feature, target).value) ?: return null
                blocked and held.bits == held.bits
            }
            // The modem forgets a bar when it restarts: a bar from before the last restart is lost.
            held.bar != null -> held.restartCount == restarts.count()
            else -> false
        }
        if (!holds) return OFF
        val trigger = triggers.active(featureId, target.sim) ?: return ON
        return if (trigger.cellKey == null || trigger.cellKey == held.cellKey) ON else OFF
    }

    /** How the cell with [cellKey] is avoided on this phone, or null when it cannot be. */
    private suspend fun routeOf(cellKey: String): Route? = when (CellKeys.netTypeOf(cellKey)) {
        GSM -> Route.NetType(NetworkTypeBits.TWO_G)
        UMTS -> Route.NetType(NetworkTypeBits.THREE_G)
        LTE, NR -> bars?.let { port -> call { port.locate(cellKey) } }?.let { Route.Bar(it) }
        else -> null
    }

    private fun keyOf(target: Target): String = "${target.featureId}@${target.sim.index}"

    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> call(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "A cell bar call of $featureId failed (${e::class.java.simpleName}).")
        null
    }

    companion object {
        /** The mechanism name in the journal. */
        const val MECHANISM: String = "cell_avoid"

        /** The action avoids the cell. */
        const val ON: String = "01"

        /** The action avoids nothing. */
        const val OFF: String = "00"

        /** The control capability of the cell avoidance. */
        val CELL_AVOID: CapabilityId = CapabilityId("ctl.cell.avoid")

        /** The reason when this phone cannot avoid the cell. */
        const val CANNOT_AVOID: String = "cell_cannot_be_avoided"

        private const val TAG = "NjCellAvoid"
        private const val GSM = "gsm"
        private const val UMTS = "umts"
        private const val LTE = "lte"
        private const val NR = "nr"
        private val NO_BITS: String = NetworkTypeBits.toHex(0L)

        /**
         * The canonical value of a feature value: `on` is [ON], `off` is [OFF]. Any other value (the
         * automatic and suggest values of the presets) is not encoded: only the incident reaction
         * turns the avoidance on.
         */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> ON
            "off" -> OFF
            else -> null
        }
    }
}

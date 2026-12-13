package dev.nightjar.mast.enforcement.actions.supl_xtra_control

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
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import dev.nightjar.mast.enforcement.mechanisms.module.ModuleOverlayPort
import dev.nightjar.mast.enforcement.mechanisms.module.OverlayReply
import dev.nightjar.mast.enforcement.restore.RevertTarget
import dev.nightjar.mast.enforcement.runtime.HookDependentAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** The Android A-GPS switch: the global setting `assisted_gps_enabled`. */
interface AgpsSettingPort {
    /** True when A-GPS is on, false when off, null when the setting cannot be read. */
    suspend fun isEnabled(): Boolean?

    /** Sets A-GPS on or off. */
    suspend fun set(enabled: Boolean): ControlResult
}

/**
 * What the SUPL action remembers.
 *
 * @property stock The A-GPS setting from before NightJar turned it off, or null when NightJar does
 *   not hold it.
 * @property xtraOverlay True while NightJar holds the XTRA overlay of `gps.conf`.
 * @property overlayUnavailable True when the last hold found no boot module or no `gps.conf`: the
 *   hold then has no overlay part.
 * @property mode The mode that NightJar holds: [SuplAgpsAction.MODE_OFF],
 *   [SuplAgpsAction.MODE_STRIP_IMSI] or null. A memory from before this field reads as off when it
 *   holds A-GPS or the overlay.
 * @property niLockStock The GNSS lock from before NightJar set the network-initiated bit, or null
 *   when NightJar does not hold the lock.
 * @property niLockSlot The SIM slot whose lock NightJar holds.
 * @property niLockUnavailable True when the last hold could not use the lock (no data SIM, no lock
 *   in the configuration, or no such call): the hold then has no lock part.
 * @property setIdWithheld True while NightJar holds the SET ID back through the hook.
 * @property setIdUnavailable True when the last off hold found the hook not working: that hold
 *   then has no SET ID part.
 */
@Serializable
data class AgpsMemory(
    val stock: Boolean? = null,
    val xtraOverlay: Boolean = false,
    val overlayUnavailable: Boolean = false,
    val mode: String? = null,
    val niLockStock: Int? = null,
    val niLockSlot: Int? = null,
    val niLockUnavailable: Boolean = false,
    val setIdWithheld: Boolean = false,
    val setIdUnavailable: Boolean = false,
)

/**
 * SUPL and XTRA control. Each part is its own setting with its own stored value for the revert:
 *
 * - A-GPS: the Android switch `assisted_gps_enabled`. With A-GPS off the phone asks no SUPL server
 *   for its own location requests.
 * - XTRA: with the boot module, an overlay of `gps.conf` that points the XTRA servers at the
 *   loopback address. It takes effect at the next boot.
 * - Network-initiated SUPL: the GNSS lock of the carrier configuration of the data SIM gets the
 *   network-initiated bit, through an override that is not persistent. Emergency sessions stay
 *   allowed in every lock value.
 * - SIM identity: a hook in the system server answers the SET ID request of the GNSS HAL with "no
 *   SET ID" instead of the IMSI or the phone number. It is a refusal, never an invented identity.
 *
 * Feature values:
 * - `mode:off` holds every part. A part that this phone cannot do (no boot module, no data SIM, no
 *   hook) is skipped, and the other parts hold.
 * - `mode:strip_imsi` holds only the SIM identity part. Without a working hook it is refused.
 * - `off` releases every part in reverse order and puts each stored value back. A release never
 *   waits.
 *
 * Values, in the canonical form of this action (hexadecimal bytes): [HELD_OFF] (`01`) when every
 * possible part of off holds; [STRIP_IMSI] (`03`) when only the SIM identity part holds; [PARTIAL]
 * (`02`) when NightJar holds parts that match neither (for example after the phone dropped the lock
 * override); [FREE] (`00`) when NightJar holds nothing.
 *
 * A memory that cannot be read counts as empty. A memory that cannot be written never stops a
 * change: the change runs, this process keeps the state that the file did not take, and the result
 * says that the old values were not saved.
 */
@Suppress("TooManyFunctions", "LargeClass")
class SuplAgpsAction(
    private val port: AgpsSettingPort?,
    private val memory: ActionMemoryStore<AgpsMemory>,
    private val overlay: ModuleOverlayPort? = null,
    private val niLock: GnssLockPort? = null,
    private val setId: SetIdHoldPort? = null,
) : ActionPlugin, HookDependentAction, RevertTarget {
    override val featureId: String = ID

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(GPS_CONF),
        provides = emptySet(),
    )

    override val signallingCost: Boolean = false

    private val mutex = Mutex()

    /** The state that a failed write left only in this process. It is newer than the file. */
    @Volatile
    private var unsaved: AgpsMemory? = null

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

    override suspend fun observe(target: Target): ActualState {
        val agps = port ?: return ActualState.unknown(target)
        val enabled = read(agps) ?: return ActualState.unknown(target)
        return ActualState(target, value(enabled, live(loadState())))
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != ID || desired.value !in WANTED) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        // A partial hold ([PARTIAL]) differs from every wanted value, so the next apply completes it.
        return PlanOutcome.of(desired, actual, MECHANISM)
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (port == null) return PreflightResult.Unsupported
        if (plan.newValue !in WANTED) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        if (plan.newValue == STRIP_IMSI) {
            // Strip needs a working hook. Refuse in the preflight, as apply would, so that a change
            // that waits for the hook is refused before the runtime writes a record for each try.
            val hook = setId ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, NO_SET_ID_HOOK)
            val status = call { hook.status() }
            if (status != HookModeStatus.READY) {
                return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, reasonOf(status))
            }
        }
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val agps = port ?: return ApplyResult.Unsupported
        if (plan.newValue !in WANTED) {
            return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        return mutex.withLock {
            // Releasing puts stock values back: the memory that goes with it needs no flag.
            val outcome = change(agps, plan.newValue, txn)
            applyResult(outcome).savedFlag(unsaved == null || plan.newValue == FREE)
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    /**
     * [PARTIAL] (and any value that is not wanted) is a state that no write makes: a revert to it
     * releases every part and puts back the stored values, so the phone then reads [FREE].
     */
    override fun revertTarget(previous: String): String = if (previous in WANTED) previous else FREE

    override suspend fun revert(record: JournalRecord): RevertResult {
        val agps = port ?: return RevertResult.Unsupported
        if (record.state == JournalState.ABORTED) return RevertResult.NothingToRevert("The transaction changed nothing.")
        if (record.state == JournalState.REVERTED) return RevertResult.NothingToRevert("The transaction is already reverted.")
        val back = record.prevValue?.let(::revertTarget) ?: FREE
        return mutex.withLock {
            // A memory that cannot be read holds no stored value, so a release has nothing to put back.
            if (back == FREE && unsaved == null && memory.load() == null) {
                return@withLock RevertResult.NothingToRevert("The SUPL memory cannot be read, so no stored values are known.")
            }
            when (val outcome = change(agps, back, record.txnId)) {
                is Outcome.Done -> RevertResult.Reverted(outcome.value)
                is Outcome.No -> RevertResult.of(outcome.result)
                is Outcome.Unread -> RevertResult.Uncertain(outcome.detail)
            }
        }
    }

    private sealed interface Outcome {
        data class Done(val value: String) : Outcome
        data class No(val result: ControlResult) : Outcome
        data class Unread(val detail: String) : Outcome
    }

    private fun applyResult(outcome: Outcome): ApplyResult = when (outcome) {
        is Outcome.Done -> ApplyResult.Applied(outcome.value)
        is Outcome.No -> ApplyResult.of(outcome.result)
        is Outcome.Unread -> ApplyResult.Uncertain(outcome.detail)
    }

    private suspend fun change(agps: AgpsSettingPort, value: String, txn: TxnId): Outcome = when (value) {
        HELD_OFF -> hold(agps, txn)
        STRIP_IMSI -> strip(agps, txn)
        else -> release(agps, txn)
    }

    // ---------------------------------------------------------------------------------------------
    // Off: every part

    /** Turns A-GPS off, sets the XTRA overlay, the network-initiated lock and the SET ID hold. */
    @Suppress("ReturnCount")
    private suspend fun hold(agps: AgpsSettingPort, txn: TxnId): Outcome {
        val current = read(agps) ?: return failed("the A-GPS setting cannot be read")
        val state = loadState()
        val held = state.copy(stock = state.stock ?: current, mode = MODE_OFF)
        // When the memory cannot be written, the change still runs and the result says so.
        persist(held)
        if (current) {
            val result = set(agps, false)
            if (result !is ControlResult.Done) {
                persist(state)
                return Outcome.No(result)
            }
        }
        holdOverlay(held, txn)?.let { return undoAgps(agps, turnedOff = current, before = state, outcome = it) }
        holdNiLock()?.let { return undoAgps(agps, turnedOff = current, before = state, outcome = it) }
        holdSetId(txn, required = false)?.let { return it }
        return readBack(agps)
    }

    /**
     * A part after the A-GPS switch refused or failed, so the change is reported as failed: the
     * A-GPS setting that this call turned off goes back on in the same call, and the memory forgets
     * the stock value and the mode again ([before]). The parts that did apply (for example the
     * overlay before a failed lock) stay recorded, so Off or Restore everything puts them back.
     * Nothing is tried again. When the setting cannot be put back, the memory keeps the stock value,
     * so Off still turns A-GPS back on. An answer that is not known ([Outcome.Unread]) changes
     * nothing here: the part may have applied.
     */
    private suspend fun undoAgps(
        agps: AgpsSettingPort,
        turnedOff: Boolean,
        before: AgpsMemory,
        outcome: Outcome,
    ): Outcome {
        if (outcome !is Outcome.No || !turnedOff) return outcome
        if (set(agps, true) is ControlResult.Done) {
            save { it.copy(stock = before.stock, mode = before.mode) }
        }
        return outcome
    }

    /** Sets the XTRA overlay when it is not set. Null when done or not possible. */
    private suspend fun holdOverlay(held: AgpsMemory, txn: TxnId): Outcome? {
        val bridge = overlay ?: return null
        if (held.xtraOverlay) return null
        return when (val reply = call { bridge.set(GPS_CONF_OVERLAY, XTRA_VALUES, txn) }) {
            is OverlayReply.Done -> {
                save { it.copy(xtraOverlay = true, overlayUnavailable = false) }
                null
            }
            is OverlayReply.Unavailable -> {
                save { it.copy(overlayUnavailable = true) }
                null
            }
            is OverlayReply.Refused -> refused(reply.code)
            is OverlayReply.Failed -> failed(reply.code)
            is OverlayReply.Unknown -> Outcome.Unread(reply.detail)
            null -> Outcome.Unread("the overlay request failed")
        }
    }

    /**
     * Sets the network-initiated bit of the GNSS lock of the data SIM, after the old lock is stored.
     * A lock that the phone dropped (it restarted) is set again over the stored value. Null when done
     * or not possible.
     */
    @Suppress("ReturnCount")
    private suspend fun holdNiLock(): Outcome? {
        val lockPort = niLock ?: return null
        val state = loadState()
        val slot = state.niLockSlot.takeIf { state.niLockStock != null } ?: call { lockPort.dataSlot() }
        if (slot == null) {
            save { it.copy(niLockUnavailable = true) }
            return null
        }
        val current = call { lockPort.lock(slot) } ?: return failed("the GNSS lock cannot be read")
        if (current < 0) {
            // No lock in the configuration: there is no value to put back, so the lock is not used.
            save { it.copy(niLockUnavailable = true) }
            return null
        }
        if (state.niLockStock == null) {
            save { it.copy(niLockStock = current, niLockSlot = slot, niLockUnavailable = false) }
        }
        if (current and GnssLockPort.NETWORK_INITIATED != 0) return null
        return when (val result = call { lockPort.setLock(slot, current or GnssLockPort.NETWORK_INITIATED) }) {
            is ControlResult.Done -> null
            ControlResult.Unsupported -> {
                save { it.copy(niLockStock = null, niLockSlot = null, niLockUnavailable = true) }
                null
            }
            null -> Outcome.Unread("the GNSS lock call failed")
            else -> {
                if (state.niLockStock == null) save { it.copy(niLockStock = null, niLockSlot = null) }
                Outcome.No(result)
            }
        }
    }

    /**
     * Turns the SET ID hold on, after the memory says so. When [required] is false (off), a hook
     * that does not work is skipped; when true (strip), it refuses. Null when done or skipped.
     */
    @Suppress("ReturnCount")
    private suspend fun holdSetId(txn: TxnId, required: Boolean): Outcome? {
        val hook = setId ?: return if (required) refused(NO_SET_ID_HOOK) else null
        val status = call { hook.status() }
        if (status != HookModeStatus.READY) {
            if (required) return refused(reasonOf(status))
            // A hold from before stays recorded, so a later release still clears the hook policy.
            save { it.copy(setIdUnavailable = true) }
            return null
        }
        val state = loadState()
        if (state.setIdWithheld && call { hook.withheld() } == true) return null
        save { it.copy(setIdWithheld = true, setIdUnavailable = false) }
        return when (val result = call { hook.setWithheld(true, txn) }) {
            is ControlResult.Done -> null
            null -> Outcome.Unread("the SET ID hook call failed")
            else -> {
                save { it.copy(setIdWithheld = false) }
                if (!required && result == ControlResult.Unsupported) {
                    save { it.copy(setIdUnavailable = true) }
                    null
                } else {
                    Outcome.No(result)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Strip IMSI: the SET ID part only

    /** Releases the parts of off, then turns the SET ID hold on. Refused without a working hook. */
    @Suppress("ReturnCount")
    private suspend fun strip(agps: AgpsSettingPort, txn: TxnId): Outcome {
        val hook = setId ?: return refused(NO_SET_ID_HOOK)
        val status = call { hook.status() }
        if (status != HookModeStatus.READY) return refused(reasonOf(status))
        releaseOffParts(agps, txn)?.let { return it }
        save { it.copy(mode = MODE_STRIP_IMSI) }
        holdSetId(txn, required = true)?.let { return it }
        return readBack(agps)
    }

    // ---------------------------------------------------------------------------------------------
    // Release

    /** Releases every part and forgets the memory. */
    @Suppress("ReturnCount")
    private suspend fun release(agps: AgpsSettingPort, txn: TxnId): Outcome {
        releaseSetId(txn)?.let { return it }
        releaseOffParts(agps, txn)?.let { return it }
        // Everything is back. A memory that cannot be written is no error.
        if (loadState() != AgpsMemory()) persist(AgpsMemory())
        return readBack(agps)
    }

    /** Turns the SET ID hold off. A hook that is gone holds nothing. Null when done. */
    private suspend fun releaseSetId(txn: TxnId): Outcome? {
        val state = loadState()
        if (!state.setIdWithheld) return null
        val hook = setId
        if (hook != null) {
            when (val result = call { hook.setWithheld(false, txn) }) {
                is ControlResult.Done, ControlResult.Unsupported -> Unit
                null -> return Outcome.Unread("the SET ID hook call failed")
                else -> return Outcome.No(result)
            }
        }
        save { it.copy(setIdWithheld = false) }
        return null
    }

    /**
     * Releases the parts of off in reverse order: the lock, the XTRA overlay, then A-GPS with its
     * stored setting. Keeps the SET ID fields. Null when done.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private suspend fun releaseOffParts(agps: AgpsSettingPort, txn: TxnId): Outcome? {
        releaseNiLock()?.let { return it }
        val state = loadState()
        val bridge = overlay
        if (state.xtraOverlay && bridge != null) {
            when (val reply = call { bridge.clear(GPS_CONF_OVERLAY, txn) }) {
                is OverlayReply.Done, is OverlayReply.Unavailable -> Unit
                is OverlayReply.Refused -> return refused(reply.code)
                is OverlayReply.Failed -> return failed(reply.code)
                is OverlayReply.Unknown -> return Outcome.Unread(reply.detail)
                null -> return Outcome.Unread("the overlay request failed")
            }
            save { it.copy(xtraOverlay = false) }
        }
        val stock = state.stock
        if (stock != null) {
            val current = read(agps) ?: return failed("the A-GPS setting cannot be read")
            if (current != stock) {
                val result = set(agps, stock)
                if (result !is ControlResult.Done) return Outcome.No(result)
            }
        }
        save {
            it.copy(stock = null, xtraOverlay = false, overlayUnavailable = false, niLockUnavailable = false, mode = null)
        }
        return null
    }

    /** Puts the stored GNSS lock back. Null when done or when NightJar holds no lock. */
    @Suppress("ReturnCount")
    private suspend fun releaseNiLock(): Outcome? {
        val state = loadState()
        val stock = state.niLockStock ?: return null
        val slot = state.niLockSlot
        val lockPort = niLock
        if (slot != null && lockPort != null) {
            val current = call { lockPort.lock(slot) } ?: return failed("the GNSS lock cannot be read")
            if (current >= 0 && current != stock) {
                when (val result = call { lockPort.setLock(slot, stock) }) {
                    is ControlResult.Done, ControlResult.Unsupported -> Unit
                    null -> return Outcome.Unread("the GNSS lock call failed")
                    else -> return Outcome.No(result)
                }
            }
        }
        save { it.copy(niLockStock = null, niLockSlot = null) }
        return null
    }

    // ---------------------------------------------------------------------------------------------
    // State

    /**
     * [state] with the parts that dropped away on the phone taken out: a lock override that the
     * phone no longer has, and a SET ID hold that the hooks no longer have. The value then shows
     * [PARTIAL], so the next apply sets them again.
     */
    private suspend fun live(state: AgpsMemory): AgpsMemory {
        var result = state
        val lockPort = niLock
        val slot = state.niLockSlot
        if (lockPort != null && slot != null && state.niLockStock != null) {
            val current = call { lockPort.lock(slot) }
            if (current != null && current >= 0 && current and GnssLockPort.NETWORK_INITIATED == 0) {
                result = result.copy(niLockStock = null)
            }
        }
        val hook = setId
        if (hook != null && state.setIdWithheld && call { hook.withheld() } == false) {
            result = result.copy(setIdWithheld = false)
        }
        return result
    }

    private fun value(enabled: Boolean, state: AgpsMemory): String =
        valueFor(enabled, state, needsOverlay = overlay != null, needsNiLock = niLock != null, needsSetId = setId != null)

    private suspend fun readBack(agps: AgpsSettingPort): Outcome {
        val enabled = read(agps) ?: return Outcome.Unread("the A-GPS setting cannot be read back")
        return Outcome.Done(value(enabled, live(loadState())))
    }

    /**
     * The current memory: the state that a failed write left in this process, else the file, else
     * an empty memory when the file cannot be read.
     */
    private suspend fun loadState(): AgpsMemory = unsaved ?: memory.load() ?: AgpsMemory()

    /** Stores [next]. A failed write keeps it in this process. False when the file did not take it. */
    private suspend fun persist(next: AgpsMemory): Boolean {
        val stored = memory.save(next)
        unsaved = if (stored) null else next
        return stored
    }

    /** Changes the current memory with [edit] and stores it. False when the file did not take it. */
    private suspend fun save(edit: (AgpsMemory) -> AgpsMemory): Boolean {
        val state = loadState()
        val next = edit(state)
        return if (next == state) unsaved == null else persist(next)
    }

    private fun failed(detail: String): Outcome = Outcome.No(ControlResult.Failed(detail))

    private fun refused(code: String): Outcome = Outcome.No(ControlResult.Refused(RefuseReason.NOT_AVAILABLE, code))

    private fun reasonOf(status: HookModeStatus?): String = when (status) {
        HookModeStatus.UNRESOLVED -> HOOK_UNRESOLVED
        HookModeStatus.STARTING -> HOOK_STARTING
        HookModeStatus.ABSENT -> NO_SET_ID_HOOK
        HookModeStatus.READY, null -> "the SET ID hook state cannot be read"
    }

    private suspend fun read(agps: AgpsSettingPort): Boolean? = call { agps.isEnabled() }

    private suspend fun set(agps: AgpsSettingPort, enabled: Boolean): ControlResult =
        call { agps.set(enabled) } ?: ControlResult.Failed("the A-GPS command failed")

    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> call(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "A SUPL control call failed (${e::class.java.simpleName}).")
        null
    }

    companion object {
        const val ID: String = "supl_xtra_control"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "agps_setting"

        /** Every possible part of off holds. */
        const val HELD_OFF: String = "01"

        /** NightJar holds nothing. */
        const val FREE: String = "00"

        /** NightJar holds parts that match no wanted value: the next apply completes them. Never a wanted value. */
        const val PARTIAL: String = "02"

        /** Only the SIM identity part holds. */
        const val STRIP_IMSI: String = "03"

        /** The mode of `mode:off` in the memory. */
        const val MODE_OFF: String = "off"

        /** The mode of `mode:strip_imsi` in the memory. */
        const val MODE_STRIP_IMSI: String = "strip_imsi"

        /** Refusal: no SET ID hook on this phone. */
        const val NO_SET_ID_HOOK: String = "hook_absent"

        /** Refusal: the SET ID hook did not resolve on this build. */
        const val HOOK_UNRESOLVED: String = "hook_unresolved"

        /** Refusal: the hook module is still starting. */
        const val HOOK_STARTING: String = "hook_starting"

        private val WANTED = setOf(HELD_OFF, FREE, STRIP_IMSI)

        /** The capability of the feature descriptor. */
        val GPS_CONF: CapabilityId = CapabilityId("ctl.gps_conf.overlay")

        /** The overlay name of the HAL `gps.conf` in the bridge. */
        const val GPS_CONF_OVERLAY: String = "gps_conf"

        /**
         * The overlay keys: the three XTRA servers point at the loopback address, so the HAL
         * downloads no XTRA data. No emergency key is touched.
         */
        val XTRA_VALUES: Map<String, String> = mapOf(
            "XTRA_SERVER_1" to "http://127.0.0.1",
            "XTRA_SERVER_2" to "http://127.0.0.1",
            "XTRA_SERVER_3" to "http://127.0.0.1",
        )

        private const val TAG = "NjSuplAgps"

        /**
         * The value of A-GPS [enabled] with the stored [state]. A part with no port on this phone
         * ([needsOverlay], [needsNiLock], [needsSetId] false) counts as done for off. Strip needs
         * the SET ID hold itself.
         */
        fun valueFor(
            enabled: Boolean,
            state: AgpsMemory,
            needsOverlay: Boolean = false,
            needsNiLock: Boolean = false,
            needsSetId: Boolean = false,
        ): String {
            val offParts = state.stock != null || state.xtraOverlay || state.niLockStock != null
            val mode = state.mode ?: if (state.stock != null || state.xtraOverlay) MODE_OFF else null
            val overlayDone = !needsOverlay || state.xtraOverlay || state.overlayUnavailable
            val lockDone = !needsNiLock || state.niLockStock != null || state.niLockUnavailable
            val setIdDone = !needsSetId || state.setIdWithheld || state.setIdUnavailable
            return when (mode) {
                MODE_OFF ->
                    if (!enabled && state.stock != null && overlayDone && lockDone && setIdDone) HELD_OFF else PARTIAL
                MODE_STRIP_IMSI -> if (!offParts && state.setIdWithheld) STRIP_IMSI else PARTIAL
                else -> if (offParts || state.setIdWithheld) PARTIAL else FREE
            }
        }

        /**
         * `mode:off` is [HELD_OFF], `mode:strip_imsi` is [STRIP_IMSI], `off` is [FREE]. `on`, the
         * value of the shield switch, is [STRIP_IMSI]: the shield hides the SIM identity from
         * location servers, which is the strip mode.
         */
        fun encode(featureValue: String): String? = when (featureValue) {
            "mode:off" -> HELD_OFF
            "mode:strip_imsi", "on" -> STRIP_IMSI
            "off" -> FREE
            else -> null
        }
    }
}

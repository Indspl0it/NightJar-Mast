package dev.nightjar.mast.enforcement.actions.root_toggle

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
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.block_2g.Enable2gReasonPort
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
import dev.nightjar.mast.enforcement.mechanisms.nettype.MaskReading
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeBits
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootToggle
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One configuration of a toggle action: the feature value that selects it and the value that each
 * setting must have while it is enforced.
 *
 * @property aliases Other feature values that select the same configuration, for example the mode
 *   name of a preset that means the same settings as [featureValue].
 * @property onlyWhen When set, [wanted] applies only while it returns true. While it returns false
 *   the configuration holds nothing: the settings have their own values again.
 */
data class ToggleConfig(
    val featureValue: String,
    val wanted: Map<RootToggle, Boolean>,
    val aliases: Set<String> = emptySet(),
    val onlyWhen: (() -> Boolean)? = null,
) {
    init {
        require(wanted.isNotEmpty()) { "A configuration sets at least one setting." }
        require(featureValue != "off" && "off" !in aliases) { "The value off is never a configuration." }
    }

    /** True when [value] selects this configuration. */
    fun selectedBy(value: String): Boolean = value == featureValue || value in aliases

    /** The settings that this configuration sets now. */
    fun wantedNow(): Map<RootToggle, Boolean> = if (onlyWhen?.invoke() == false) emptyMap() else wanted
}

/** Tells whether 2G is blocked on a SIM, for the voice check before VoLTE goes off. */
fun interface TwoGBlocked {
    /**
     * True when every 2G type is blocked on [slot], false when 2G is allowed, null when it cannot
     * be read. It never throws, except for cancellation.
     */
    suspend fun blocked(slot: Int): Boolean?

    companion object {
        /**
         * The 2G state from the two places that can block 2G: the "enable 2G" reason ([reason]) and
         * the user-reason mask of the network-type controller ([controller]). Blocked when either
         * allows no 2G type; allowed when both can be read and allow 2G; else unknown. A phone
         * without the "enable 2G" reason uses the controller only.
         */
        fun of(controller: NetworkTypeController, reason: Enable2gReasonPort): TwoGBlocked = TwoGBlocked { slot ->
            val byReason = readSafely { reasonBlocked(reason.read(slot)) }
            val byMask = readSafely { controller.twoGBlocked(slot) }
            when {
                byReason == true || byMask == true -> true
                byReason == false && byMask == false -> false
                else -> null
            }
        }

        /** True or false from a readable reason mask; false for a phone without the reason; null when unreadable. */
        private fun reasonBlocked(reading: MaskReading): Boolean? = when (reading) {
            is MaskReading.Mask -> reading.bits and NetworkTypeBits.TWO_G == 0L
            is MaskReading.Unavailable -> if (Enable2gReasonPort.isMissing(reading)) false else null
        }

        @Suppress("TooGenericExceptionCaught")
        private suspend fun readSafely(block: suspend () -> Boolean?): Boolean? = try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * An action on the on/off telephony settings of the root binder, for example "require encryption"
 * (null ciphering refused) or "VoLTE and Wi-Fi calling off".
 *
 * Values, in the canonical form of this action (one hexadecimal byte): [OFF] (`00`) when NightJar
 * enforces nothing on the target, else the number of the enforced configuration (`01` is the first
 * of [configs]). The value comes from the action memory and the settings read now: a configuration
 * counts as enforced only while every one of its settings has the wanted value, so a carrier or a
 * user change shows as `00` and the reconciler applies it again.
 *
 * Record and restore: before NightJar first changes a setting it stores the setting's value in the
 * memory ([ToggleMemoryStore]). The memory goes to disk before the phone changes. Turning the
 * action off, or a revert to off, puts back only those values; a setting that NightJar never
 * changed stays as the user left it.
 *
 * Rules:
 * - Every change and every revert runs at once. None waits for a call.
 * - A memory that cannot be read counts as empty. A memory that cannot be written never stops a
 *   change: it runs, and the result says that the old values were not saved.
 * - A per-subscription setting needs a SIM slot target. When every setting is device-wide, all
 *   targets share one memory entry.
 *
 * - A configuration that turns VoLTE off on a SIM where 2G is blocked is refused: without VoLTE
 *   and 2G the SIM cannot make or receive calls ([twoG]).
 *
 * @param capabilities The control capabilities that the action needs, for the capability registry.
 * @param twoG Tells whether 2G is blocked on a SIM, for the voice check before VoLTE goes off. Null
 *   for an action that never turns VoLTE off.
 * @param guard The guard of the phone process. While a configuration is in force, the action holds
 *   its wanted values there, so the phone cannot change them back. The hold changes before each
 *   write (and is released before a revert writes the old values back), and every observe puts it
 *   back in place, for example after a reboot or an app restart. Null: nothing is held, and a
 *   change by the phone shows as drift.
 * @param heldBack Tells whether the reconciler holds the feature back (the phone kept changing it
 *   back). While it does, the action holds nothing in the phone process, so the setting is free for
 *   the user and the phone, as the screen says. Null: never held back.
 *
 * A configuration with a condition ([ToggleConfig.onlyWhen]) changes its settings when the
 * condition changes: the reconciler asks [ownConditionChanged] before it counts that as a reset by
 * the phone.
 */
@Suppress("LongParameterList")
class RootToggleAction(
    override val featureId: String,
    val configs: List<ToggleConfig>,
    private val port: RootTogglePort,
    private val memory: ToggleMemoryStore,
    capabilities: Set<CapabilityId>,
    override val signallingCost: Boolean,
    private val twoG: TwoGBlocked? = null,
    private val guard: SettingGuardPort? = null,
    private val heldBack: HeldBackQuery? = null,
) : ActionPlugin, OwnConditionAction {
    init {
        require(configs.isNotEmpty() && configs.size <= ToggleEntry.MAX_CONFIG) { "Not a valid configuration list." }
    }

    override val meta: PluginMeta = PluginMeta(
        id = featureId,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = capabilities,
        provides = emptySet(),
    )

    private val mutex = Mutex()
    private val deviceWide: Boolean = configs.all { config -> config.wanted.keys.none { it.perSubscription } }

    /** Every setting that any configuration changes. */
    private val toggles: Set<RootToggle> = configs.flatMapTo(LinkedHashSet()) { it.wanted.keys }

    /** The canonical value of a feature value, or null when the action cannot back it. */
    fun encode(featureValue: String): String? = encode(configs, featureValue)

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM, risky = true)

    override suspend fun observe(target: Target): ActualState {
        if (target.featureId != featureId) return ActualState.unknown(target)
        val place = placeOf(target.sim) ?: return ActualState.unknown(target)
        return mutex.withLock {
            val stored = memory.load() ?: ToggleMemory()
            val entry = stored.entry(place.key)
            // A feature that the reconciler holds back enforces nothing now: its settings are not held.
            val enforced = if (heldBack?.heldBack(featureId, target.sim) == true) 0 else entry.config
            hold(place, heldOf(enforced, place))
            val value = valueOf(entry, place) ?: return@withLock ActualState.unknown(target)
            ActualState(target, value)
        }
    }

    /**
     * True when the stored configuration of [target] has a condition and the current value differs
     * from it only because that condition changed since the last change of the action:
     * - the condition is off now (for example the phone joined a trusted Wi-Fi network) and the
     *   memory still holds the user's own values, which the action must put back;
     * - the condition is on again and the memory holds no values (the action put them back while the
     *   condition was off), and a setting is not at its wanted value, which the action must set.
     *
     * A setting that the phone changed while the condition stayed on, with the user's values in the
     * memory, is not explained by the condition: that is a reset by the phone. It reads a snapshot
     * of the memory and the settings without the action lock, so no I/O runs under a lock; the
     * reconciler calls it after [observe] in the same pass.
     */
    override suspend fun ownConditionChanged(target: Target): Boolean {
        if (target.featureId != featureId) return false
        val place = placeOf(target.sim) ?: return false
        val entry = (memory.load() ?: return false).entry(place.key)
        val chosen = configs.getOrNull(entry.config - 1)?.takeIf { it.onlyWhen != null } ?: return false
        val now = chosen.wantedNow()
        if (now.isEmpty()) return entry.held.isNotEmpty()
        if (entry.held.isNotEmpty()) return false
        return now.any { (toggle, wanted) ->
            val read = port.read(toggle, place.slotFor(toggle))
            read != null && read != wanted
        }
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != featureId || configOf(desired.value) == null) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        if (desired.value == actual.value) {
            // Off while the memory still names a configuration or holds values (a setting changed by
            // someone else, or a condition that set nothing): clear it, so the values go back and the
            // phone-process guard holds nothing for a feature that is off.
            val leftover = desired.value == OFF && placeOf(desired.target.sim)?.let { place ->
                memory.load()?.entry(place.key)?.let { it.config != 0 || it.held.isNotEmpty() }
            } == true
            if (!leftover) return PlanOutcome.NoChange
        }
        val previous = actual.value ?: return PlanOutcome.Unknown
        // A plan must change the value. Clearing held values keeps the value (off), so that plan states
        // no item before; its revert goes back to off, the same state.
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
        val place = placeOf(plan.target.sim) ?: return PreflightResult.Unsupported
        val next = configOf(plan.newValue)
            ?: return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "The value ${plan.newValue} is not known.")
        // A phone process that restarts refuses the change before any journal entry: the event that
        // says the phone is ready again lets the reconciler run it.
        if (phoneNotReady(place)) return PhoneReadiness.refusal()
        voiceRefusal(place, next)?.let { return it }
        // A setting that cannot be read does not stop the change: it applies and the old value is not saved.
        return PreflightResult.Ready
    }

    /** True when a read of one setting of this action finds the phone not ready. */
    private suspend fun phoneNotReady(place: Place): Boolean {
        val toggle = toggles.first()
        return try {
            port.phoneNotReady(toggle, place.slotFor(toggle))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    /**
     * The voice check before VoLTE goes off on a SIM: without VoLTE a call needs 2G, so VoLTE stays
     * on while 2G is blocked on that SIM. A VoLTE switch that is already off cuts nothing, and a 2G
     * state that cannot be read does not stop the change. Null when the change may go on.
     */
    private suspend fun voiceRefusal(place: Place, next: Int): PreflightResult.Refused? {
        val check = twoG ?: return null
        if (next == 0) return null
        if (configs[next - 1].wantedNow()[RootToggle.IMS_VOLTE] != false) return null
        val slot = place.slotFor(RootToggle.IMS_VOLTE) ?: return null
        if (port.read(RootToggle.IMS_VOLTE, slot) == false) return null
        if (check.blocked(slot) != true) return null
        return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, VOLTE_KEPT_FOR_VOICE)
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val place = placeOf(plan.target.sim) ?: return ApplyResult.Unsupported
        val next = configOf(plan.newValue) ?: return ApplyResult.Failed("The value ${plan.newValue} is not known.")
        return withContext(NonCancellable) {
            mutex.withLock {
                val stored = memory.load() ?: ToggleMemory()
                // Settings that cannot be read do not stop the change: the previous value is not compared.
                val current = valueOf(stored.entry(place.key), place)
                if (current != null && !plan.previousUnknown && !plan.previousAbsent && current != plan.previousValue) {
                    return@withLock ApplyResult.Refused(
                        RefuseReason.PREV_MISMATCH,
                        "Expected ${plan.previousValue}, found $current.",
                    )
                }
                when (val step = transition(stored, place, next)) {
                    is Step.Done -> ApplyResult.Applied(step.readBack, oldValueNotSaved = step.oldUnknown || current == null)
                        .savedFlag(step.saved)
                    is Step.NotWritten -> ApplyResult.Failed(step.detail)
                    is Step.Uncertain -> ApplyResult.Uncertain(step.detail)
                    is Step.Refused -> ApplyResult.Refused(step.reason, step.detail)
                }
            }
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult {
        if (record.featureId != featureId || record.mechanism != MECHANISM) return RevertResult.Unsupported
        val sim = record.sim ?: SimSlot.DEVICE
        val place = placeOf(sim) ?: return RevertResult.Unsupported
        val backValue = if (record.prevAbsent) OFF else record.prevValue
        val back = configOf(backValue)
            ?: return RevertResult.NothingToRevert("The earlier value was not saved, so there is none to put back.")
        return withContext(NonCancellable) {
            mutex.withLock {
                // A memory that cannot be read holds no enforced configuration and no held value.
                val stored = memory.load()
                    ?: return@withLock RevertResult.NothingToRevert("The action memory cannot be read, so no earlier values are known.")
                // Settings that cannot be read do not stop the revert.
                val target = Target(featureId, sim)
                val entry = stored.entry(place.key)
                val current = valueOf(entry, place)
                    ?.let { ActualState(target, it) } ?: ActualState.unknown(target)
                // The value can already read as the old one while the memory still names the
                // configuration: a setting that someone else changed, or a condition that set nothing
                // now (on a trusted Wi-Fi network). The precheck would stop there and leave the
                // memory and the phone-process hold in place, so the action would keep holding a
                // setting of a feature that is off. The move to the old configuration clears both
                // and puts the user's own values back.
                val precheck = revertPrecheck(record, current)
                val leftover = record.state != JournalState.ABORTED && record.state != JournalState.REVERTED &&
                    current.value == backValue && (entry.config != back || (back == 0 && entry.held.isNotEmpty()))
                if (precheck != null && !leftover) return@withLock precheck
                when (val step = transition(stored, place, back)) {
                    // A clean-up that wrote no setting keeps the answer of the precheck: nothing to revert.
                    is Step.Done ->
                        if (precheck is RevertResult.NothingToRevert && !step.wrote) precheck else RevertResult.Reverted(step.readBack)
                    is Step.NotWritten -> RevertResult.Failed(step.detail)
                    is Step.Uncertain -> RevertResult.Uncertain(step.detail)
                    is Step.Refused -> RevertResult.Refused(step.reason, step.detail)
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------

    /** Where the settings of one target live: its memory key and its SIM slot (null when device-wide). */
    private class Place(val key: String, val slot: Int?) {
        fun slotFor(toggle: RootToggle): Int? = if (toggle.perSubscription) slot else null
    }

    private fun placeOf(sim: SimSlot): Place? {
        if (deviceWide) return Place("$featureId@d", null)
        if (sim.isDevice || sim.index !in 0..RootBinderRequest.MAX_SLOT) return null
        val key = "$featureId@${sim.index}"
        return if (ToggleMemoryCodec.isKey(key)) Place(key, sim.index) else null
    }

    /** The configuration number of [value]: 0 for [OFF], or null when it is not a value of this action. */
    private fun configOf(value: String?): Int? {
        if (value == OFF) return 0
        val number = value?.takeIf { it.length == 2 }?.toIntOrNull(HEX_RADIX) ?: return null
        return number.takeIf { it in 1..configs.size }
    }

    /** The value of [entry] with the settings read now, or null when a setting cannot be read. */
    private suspend fun valueOf(entry: ToggleEntry, place: Place): String? {
        val config = entry.config
        if (config == 0 || config > configs.size) return OFF
        val now = configs[config - 1].wantedNow()
        // A configuration that sets nothing now is in force once every held value is back.
        if (now.isEmpty()) return if (entry.held.isEmpty()) valueText(config) else OFF
        for ((toggle, wanted) in now) {
            val now = port.read(toggle, place.slotFor(toggle)) ?: return null
            if (now != wanted) return OFF
        }
        return valueText(config)
    }

    /** The settings that configuration [config] holds on [place] now: its wanted values. Empty for none. */
    private fun heldOf(config: Int, place: Place): Map<HeldSetting, Boolean> {
        if (config <= 0 || config > configs.size) return emptyMap()
        return configs[config - 1].wantedNow().entries.associate { (toggle, value) ->
            HeldSetting(toggle, place.slotFor(toggle)) to value
        }
    }

    /** Sends the holds of [place] to the guard. Its result never stops a change. The caller holds [mutex]. */
    private suspend fun hold(place: Place, values: Map<HeldSetting, Boolean>) {
        guard?.hold(place.key, values)
    }

    private sealed interface Step {
        data class Done(val readBack: String, val saved: Boolean, val oldUnknown: Boolean = false, val wrote: Boolean = true) : Step
        data class NotWritten(val detail: String) : Step
        data class Uncertain(val detail: String) : Step
        data class Refused(val reason: RefuseReason, val detail: String) : Step
    }

    /**
     * Moves the target from its stored configuration to [next]: holds the value of each newly
     * changed setting, writes the wanted values, and puts back the held values of the settings that
     * [next] does not change. The memory goes to disk before the first phone call. The caller holds
     * [mutex].
     */
    private suspend fun transition(stored: ToggleMemory, place: Place, next: Int): Step {
        val entry = stored.entry(place.key)
        val wanted: Map<RootToggle, Boolean> = if (next == 0) emptyMap() else configs[next - 1].wantedNow()
        val involved = toggles.filter { it in wanted || it.code in entry.held }
        val now = LinkedHashMap<RootToggle, Boolean>()
        // A setting that cannot be read is written anyway, and its old value is not saved.
        var oldUnknown = false
        for (toggle in involved) {
            val read = port.read(toggle, place.slotFor(toggle))
            if (read == null) oldUnknown = true else now[toggle] = read
        }
        val newHeld = LinkedHashMap<Int, Boolean>()
        for (toggle in wanted.keys) {
            val held = entry.held[toggle.code] ?: now[toggle] ?: continue
            newHeld[toggle.code] = held
        }
        val writes = ArrayList<Pair<RootToggle, Boolean>>()
        for ((toggle, value) in wanted) if (now[toggle] != value) writes += toggle to value
        for (toggle in involved) {
            if (toggle in wanted) continue
            val prior = entry.held[toggle.code] ?: continue
            if (now[toggle] != prior) writes += toggle to prior
        }

        // Write-ahead: every held value stays in the memory until the phone has changed.
        val ahead = stored.with(place.key, ToggleEntry(next, entry.held + newHeld))
        // When the memory cannot be written, the change still runs and the result says so.
        memory.save(ahead)
        // The guard holds the new values before the first write, so no outside write lands between
        // the write and the hold. A revert releases the hold before it writes the old values back.
        hold(place, heldOf(next, place))

        for ((index, write) in writes.withIndex()) {
            when (val result = port.write(write.first, place.slotFor(write.first), write.second)) {
                ToggleWrite.Done -> Unit
                is ToggleWrite.NotWritten ->
                    return if (index == 0) {
                        // Nothing changed on the phone: the memory and the hold go back. A failed write is no error.
                        memory.save(stored)
                        hold(place, heldOf(entry.config, place))
                        Step.NotWritten("The phone service did not take ${write.first.name}: ${result.reason}")
                    } else {
                        Step.Uncertain("A later setting was not written: ${result.reason}")
                    }
                is ToggleWrite.Uncertain -> return Step.Uncertain("The write of ${write.first.name} did not answer: ${result.reason}")
            }
        }

        val final = stored.with(place.key, if (next == 0) ToggleEntry.NONE else ToggleEntry(next, newHeld))
        val kept = memory.save(final)
        val readBack = valueOf((if (kept) final else ahead).entry(place.key), place)
            ?: return Step.Uncertain("The settings cannot be read back.")
        return Step.Done(readBack, kept, oldUnknown, wrote = writes.isNotEmpty())
    }

    companion object {
        /** NightJar enforces nothing on the target. */
        const val OFF: String = "00"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "root_binder_toggle"

        /** The refusal when VoLTE stays on because 2G is blocked on the SIM, so calls keep working. */
        const val VOLTE_KEPT_FOR_VOICE: String = "volte_kept_for_voice: 2G is blocked on this SIM"

        private const val HEX_RADIX = 16

        /** The canonical value of configuration [number] (1 is the first). */
        fun valueText(number: Int): String = "%02x".format(number)

        /**
         * The canonical value of a feature value: `off` is [OFF], the feature value of a
         * configuration (or one of its aliases) is its number. Any other value is not encoded, and
         * the caller must not plan it.
         */
        fun encode(configs: List<ToggleConfig>, featureValue: String): String? {
            if (featureValue == "off") return OFF
            val index = configs.indexOfFirst { it.selectedBy(featureValue) }
            return if (index < 0) null else valueText(index + 1)
        }
    }
}

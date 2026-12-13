package dev.nightjar.mast.enforcement.actions.coarse_location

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
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.savedFlag
import dev.nightjar.mast.enforcement.runtime.DesiredValueResolver
import dev.nightjar.mast.enforcement.runtime.PartialStateAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/**
 * Coarse location mode: one switch that limits precise location. It owns no setting of its own.
 * It sets policy overrides for its member location actions, and each member then changes its own
 * setting in its own journal transaction:
 * - the drive-test (MDT) report block: on;
 * - the LPP gating: on;
 * - the SUPL control: `mode:off`.
 *
 * The mode never sends invented coordinates. A member that is not available on this phone does not
 * stop the others; the mode then shows as partly on.
 *
 * Values, in the canonical form of this action: [ON] (`01`) when the mode holds its overrides and
 * every member has its value, [PARTIAL] (`02`) when the mode holds its overrides and a member does
 * not have its value (not available, not applied yet, or failed), [OFF] (`00`) when the mode holds
 * no overrides. The journal value of the mode is its override state: [ON] only when every member
 * override is set, [PARTIAL] while one is not set.
 *
 * A member override that the policy refuses (for example while the phone's install level is not known
 * yet at start) stays in the memory with its reason. Each later reconcile pass asks the policy again;
 * passes start only on events. A pass where the policy still refuses every such member plans no change
 * and writes no journal row. When the policy takes a member, the pass sets it.
 *
 * Before the mode sets an override, it saves the user override that the member had (or none), so
 * turning the mode off puts each member back to the value that the user or the level gave it.
 * A memory that cannot be read counts as empty. A memory that cannot be written never stops the
 * mode: it turns on, and the result says that the old overrides were not saved.
 */
class CoarseLocationAction(
    private val policy: () -> PolicyEngineApi?,
    private val members: () -> Collection<ActionPlugin>,
    private val memory: ActionMemoryStore<CoarseLocationMemory>,
    private val check: MemberOverrideCheck = MemberOverrideCheck.TAKES_ALL,
) : ActionPlugin, DesiredValueResolver, PartialStateAction {

    override val partialValue: String = PARTIAL

    override val featureId: String = ID

    override val meta: PluginMeta = PluginMeta(
        id = ID,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        // The feature descriptor names the member capabilities. The mode itself needs none.
        requires = emptySet(),
        provides = emptySet(),
    )

    // Each member has its own emergency behaviour. The mode only sets policy values.

    // Policy values cause no network signalling.
    override val signallingCost: Boolean = false

    private val mutex = Mutex()

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM, risky = true)

    override suspend fun observe(target: Target): ActualState {
        val state = memory.load() ?: CoarseLocationMemory()
        if (keyOf(target.sim) !in state.sims) return ActualState(target, OFF)
        // A member that is absent on this phone is no part of the mode here: it never makes the mode partly on.
        val allSet = presentMembers(target.sim).all { memberHasValue(it, target.sim) }
        return ActualState(target, if (allSet) ON else PARTIAL)
    }

    /**
     * The value that turning the mode on gives now: [ON] when every member override can be set, [PARTIAL]
     * when the policy refuses one of them now. The runtime plans and commits that value, so the journal never
     * says on while a member override is not set.
     */
    override suspend fun resolve(desired: DesiredState): DesiredState {
        if (desired.value != ON) return desired
        val state = memory.load() ?: CoarseLocationMemory()
        val sim = desired.target.sim
        val pending = if (keyOf(sim) in state.sims) unsetOf(state, sim) else MEMBERS.associate { it.featureId to PENDING }
        val staying = pending.filter { (featureId, reason) -> !canSet(sim, featureId, reason) && !isAbsent(sim, featureId) }
        return if (staying.isEmpty()) desired else desired.copy(value = PARTIAL)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.value != ON && desired.value != OFF && desired.value != PARTIAL) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        val on = actual.value != OFF
        if (desired.value == OFF && !on) return PlanOutcome.NoChange
        if (desired.value != OFF && on) {
            // The mode is on. Only a member override that is not set and that the policy takes now is a change.
            // A member that the policy still refuses gives no change, so a pass writes no journal row for it.
            val state = memory.load() ?: CoarseLocationMemory()
            val sim = desired.target.sim
            if (unsetOf(state, sim).none { (featureId, reason) -> canSet(sim, featureId, reason) }) {
                return PlanOutcome.NoChange
            }
        }
        // A partly-on mode that stays partly on (a member that the policy still refuses) has no new value for the
        // journal: a plan must change the value. The members that the policy takes now are set on the change that
        // ends partly on, when the refused member is taken or the user switches the mode.
        if (desired.value == actual.value) return PlanOutcome.NoChange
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
        if (policy() == null) return PreflightResult.Unsupported
        if (plan.newValue != ON && plan.newValue != OFF && plan.newValue != PARTIAL) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        if (plan.newValue != OFF && plan.previousValue == OFF) {
            // The policy takes no member override now. The refusal comes before the journal, and the
            // reconciler asks again on the next event that can make a member available.
            val sim = plan.target.sim
            val reasons = MEMBERS.mapNotNull { member -> refusalOf(sim, member)?.let { member.featureId to it } }
            if (reasons.size == MEMBERS.size) {
                return PreflightResult.Refused(
                    RefuseReason.NOT_AVAILABLE,
                    "no member override can be set: " + reasons.joinToString { (id, reason) -> "$id ($reason)" },
                )
            }
        }
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = mutex.withLock {
        val engine = policy() ?: return@withLock ApplyResult.Unsupported
        when (plan.newValue) {
            ON, PARTIAL -> turnOn(engine, plan.target.sim)
            OFF -> turnOff(engine, plan.target.sim)
            else -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult {
        // The mode's own target is its overrides: on when every member override is set, partly on while one
        // is not set. The members verify their own settings.
        val state = memory.load() ?: CoarseLocationMemory()
        return VerifyResult.of(plan, ActualState(plan.target, overrideValueOf(state, plan.target.sim)))
    }

    @Suppress("ReturnCount")
    override suspend fun revert(record: JournalRecord): RevertResult = mutex.withLock {
        when (record.state) {
            JournalState.ABORTED -> return@withLock RevertResult.NothingToRevert(NOTHING_CHANGED)
            JournalState.REVERTED -> return@withLock RevertResult.NothingToRevert(ALREADY_REVERTED)
            else -> Unit
        }
        val engine = policy() ?: return@withLock RevertResult.Unsupported
        // A memory that cannot be read knows of no mode, so nothing is known to revert.
        val state = memory.load()
            ?: return@withLock RevertResult.NothingToRevert("The mode memory cannot be read, so no mode is known.")
        val sim = record.sim ?: SimSlot.DEVICE
        val isOn = keyOf(sim) in state.sims
        // The record turned the mode on: turn it off. The record turned it off: turn it on again.
        val wantOn = record.newValue == OFF
        if (wantOn == isOn) return@withLock RevertResult.NothingToRevert("The mode already has the previous value.")
        val result = if (wantOn) turnOn(engine, sim) else turnOff(engine, sim)
        when (result) {
            is ApplyResult.Applied -> RevertResult.Reverted(result.readBack)
            is ApplyResult.Refused -> RevertResult.Refused(result.reason, result.detail)
            is ApplyResult.Failed -> RevertResult.Failed(result.error)
            is ApplyResult.Uncertain -> RevertResult.Uncertain(result.detail)
            ApplyResult.Unsupported -> RevertResult.Unsupported
        }
    }

    /**
     * Saves the members' current user overrides, then sets the mode overrides. When the mode is already
     * on, it sets only the member overrides that are not set and that the policy takes now.
     */
    private suspend fun turnOn(engine: PolicyEngineApi, sim: SimSlot): ApplyResult {
        val state = memory.load() ?: CoarseLocationMemory()
        val key = keyOf(sim)
        if (key in state.sims) return setUnsetMembers(engine, sim, state)
        // The members have one value for the whole phone. When the mode is already on for another SIM,
        // the overrides now in force are the mode's own: the user values saved then are the ones to keep.
        val before = state.sims.values.firstOrNull() ?: userOverrides(engine, sim)
        val sims = state.sims + (key to before)
        // The earlier overrides go to disk first, so turning the mode off can put them back. Every member
        // counts as not set until its override is set, so the next pass completes a change that is cut off
        // midway. When the memory cannot be saved, the mode still turns on and the result says so.
        val pending = MEMBERS.associate { it.featureId to PENDING }
        val saved = memory.save(state.copy(sims = sims, unset = state.unset + (key to pending), checked = state.checked + key))
        val unset = LinkedHashMap<String, String>()
        for (member in MEMBERS) {
            // An absent member gets no override; it is set when it is present on a later pass.
            if (isAbsent(sim, member.featureId)) {
                unset[member.featureId] = ABSENT
                continue
            }
            setMember(engine, sim, member)?.let { reason -> unset[member.featureId] = reason }
        }
        if (unset.size == MEMBERS.size) {
            // Nothing changed: forget the mode again.
            memory.save(state)
            return ApplyResult.Refused(
                RefuseReason.NOT_AVAILABLE,
                "no member override can be set: " + unset.entries.joinToString { (id, reason) -> "$id ($reason)" },
            )
        }
        val next = landed(state.copy(sims = sims), MEMBER_IDS.filter { it !in unset }).withUnset(key, unset)
        memory.save(next)
        return ApplyResult.Applied(overrideValueOf(next, sim)).savedFlag(saved)
    }

    /**
     * Sets the member overrides that the mode could not set before and that the policy takes now. A member
     * that is still refused keeps its reason. Refused when none of them can be set.
     */
    private suspend fun setUnsetMembers(
        engine: PolicyEngineApi,
        sim: SimSlot,
        state: CoarseLocationMemory,
    ): ApplyResult {
        val key = keyOf(sim)
        val missing = unsetOf(state, sim)
        if (missing.isEmpty()) return ApplyResult.Applied(ON)
        val still = LinkedHashMap<String, String>()
        val set = ArrayList<String>()
        for (member in MEMBERS.filter { it.featureId in missing }) {
            val reason = missing.getValue(member.featureId)
            if (!canSet(sim, member.featureId, reason)) {
                still[member.featureId] = if (isAbsent(sim, member.featureId)) ABSENT else refusalOf(sim, member) ?: reason
                continue
            }
            val failure = setMember(engine, sim, member)
            if (failure == null) set += member.featureId else still[member.featureId] = failure
        }
        if (set.isEmpty()) {
            memory.save(state.withUnset(key, still))
            return ApplyResult.Refused(
                RefuseReason.NOT_AVAILABLE,
                "the overrides of ${still.keys.joinToString()} cannot be set",
            )
        }
        val next = landed(state, set).withUnset(key, still)
        val saved = memory.save(next)
        return ApplyResult.Applied(overrideValueOf(next, sim)).savedFlag(saved)
    }

    /** Puts back the saved user override of each member (or none), then forgets the mode. */
    private suspend fun turnOff(engine: PolicyEngineApi, sim: SimSlot): ApplyResult {
        val state = memory.load() ?: CoarseLocationMemory()
        val key = keyOf(sim)
        val before = state.sims[key] ?: return ApplyResult.Applied(OFF)
        val others = state.sims - key
        if (others.isNotEmpty()) {
            // The member overrides are for the whole phone, and the mode is still on for another SIM:
            // they stay. A failed memory write is no error here; the read-back then shows the mode on.
            memory.save(state.copy(sims = others, unset = state.unset - key, checked = state.checked - key))
            return ApplyResult.Applied(OFF)
        }
        // A member whose mode override was never set still holds the value of the user: it stays. A memory
        // from before the unset list knows of no such member, so every saved override goes back.
        val never = if (key in state.checked) state.unset[key].orEmpty().keys else emptySet()
        // A member whose override the user changed after the mode set its own keeps the user's value.
        val changed = userChangedSince(engine, sim)
        val failed = MEMBERS.filter { it.featureId !in never && it.featureId !in changed }.filterNot { member ->
            setOverride(engine, sim, member.featureId, before[member.featureId]) == null
        }
        if (failed.isNotEmpty()) {
            // The mode stays on, so a later run tries again. Nothing is half forgotten.
            return ApplyResult.Failed("the overrides of ${failed.joinToString { it.featureId }} cannot be put back")
        }
        // The overrides are back. A failed memory write is no error.
        memory.save(CoarseLocationMemory())
        return ApplyResult.Applied(OFF)
    }

    /** The members of [sim] whose mode override is not set, with the reason key of each. Empty while the mode is off. */
    private fun unsetOf(state: CoarseLocationMemory, sim: SimSlot): Map<String, String> {
        val key = keyOf(sim)
        return when {
            key !in state.sims -> emptyMap()
            key in state.checked -> state.unset[key].orEmpty()
            // A memory from before the unset list: NightJar does not know which member overrides are set, so
            // each member is checked again on the next pass. Setting an override that is already set changes nothing.
            else -> MEMBERS.associate { it.featureId to PENDING }
        }
    }

    /** The override value of the mode on [sim]: off, on when every member override is set, partly on otherwise. */
    private fun overrideValueOf(state: CoarseLocationMemory, sim: SimSlot): String = when {
        keyOf(sim) !in state.sims -> OFF
        unsetOf(state, sim).values.all { it == ABSENT } -> ON
        else -> PARTIAL
    }

    /**
     * True when the mode may try the member [featureId] again now. A member whose write failed for another
     * reason than a refusal waits for the user: a failed change is reported, not tried again.
     */
    private suspend fun canSet(sim: SimSlot, featureId: String, reason: String): Boolean {
        if (reason == REASON_FAILED) return false
        val member = MEMBERS.firstOrNull { it.featureId == featureId } ?: return false
        if (isAbsent(sim, featureId)) return false
        return refusalOf(sim, member) == null
    }

    /** True when the policy says that the member [featureId] is absent on this phone. A failed check is false. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun isAbsent(sim: SimSlot, featureId: String): Boolean = try {
        check.absent(sim, featureId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The presence check of $featureId failed (${e::class.java.simpleName}).")
        false
    }

    /** The members that are not absent on this phone, in member order. */
    private suspend fun presentMembers(sim: SimSlot): List<Member> = MEMBERS.filterNot { isAbsent(sim, it.featureId) }

    /** The reason key why the policy refuses the mode value of [member] now, or null when it takes it. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun refusalOf(sim: SimSlot, member: Member): String? = try {
        check.refusal(sim, member.featureId, member.wireValue)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The policy check of ${member.featureId} failed (${e::class.java.simpleName}).")
        null
    }

    /** Sets the mode value of [member]. Null when it is set, or the reason key why it is not. */
    private suspend fun setMember(engine: PolicyEngineApi, sim: SimSlot, member: Member): String? {
        val error = setOverride(engine, sim, member.featureId, member.wireValue) ?: return null
        // A refusal has its reason in the policy; any other error is a failed write.
        return refusalOf(sim, member) ?: error
    }

    /**
     * The feature IDs of the members that do not have their mode value on [sim] now, in member order.
     * Empty while the mode is off on [sim]. The screens name these members when the mode is partly on.
     */
    suspend fun membersNotAtValue(sim: SimSlot): List<String> {
        val state = memory.load() ?: CoarseLocationMemory()
        if (keyOf(sim) !in state.sims) return emptyList()
        return presentMembers(sim).filterNot { memberHasValue(it, sim) }.map { it.featureId }
    }

    /**
     * The reason key of each member of [sim] whose mode override is not set: a policy refusal key, or
     * [REASON_FAILED]. A member that the mode has not tried yet has no reason. Empty while the mode is off.
     */
    suspend fun memberReasons(sim: SimSlot): Map<String, String> {
        val state = memory.load() ?: return emptyMap()
        return unsetOf(state, sim).filterValues { it != PENDING && it != ABSENT }
    }

    /** The current user override value of each member on [sim], or null when it has none. */
    private fun userOverrides(engine: PolicyEngineApi, sim: SimSlot): Map<String, String?> {
        val entries = engine.desired.value
        return MEMBERS.associate { member ->
            val entry = entries.firstOrNull { it.featureId == member.featureId && it.sim == sim }
            member.featureId to entry?.takeIf { it.source == SOURCE_OVERRIDE }?.value
        }
    }

    /**
     * The members whose override in force is a user override with another value than the mode's own: the user
     * changed it after the mode set it (for example Off of a member that is absent on this phone). A member with no
     * override, a level value or an unavailable value is not in the set.
     */
    private fun userChangedSince(engine: PolicyEngineApi, sim: SimSlot): Set<String> {
        val entries = engine.desired.value
        return MEMBERS.filterTo(HashSet()) { member ->
            val entry = entries.firstOrNull { it.featureId == member.featureId && it.sim == sim }
            entry != null && entry.source == SOURCE_OVERRIDE && entry.value != member.wireValue
        }.mapTo(HashSet()) { it.featureId }
    }

    /** Sets or removes one override. Null when it is set, or [REASON_FAILED] when the policy refuses it or the call fails. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun setOverride(
        engine: PolicyEngineApi,
        sim: SimSlot,
        featureId: String,
        value: String?,
    ): String? = try {
        engine.setOverride(sim, featureId, value)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The message of a refusal holds only its reason key, so the log says why the member stays as it is.
        NjLog.w(TAG, "The override of $featureId was not set (${e::class.java.simpleName}: ${e.message}).")
        REASON_FAILED
    }

    /** [state] where the members [ids] have their mode override for the whole phone: no SIM lists them as unset. */
    private fun landed(state: CoarseLocationMemory, ids: Collection<String>): CoarseLocationMemory {
        val done = ids.toSet()
        return state.copy(unset = state.unset.mapValues { (_, members) -> members - done }.filterValues { it.isNotEmpty() })
    }

    /** True when the member action exists and reads its mode value. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun memberHasValue(member: Member, sim: SimSlot): Boolean {
        val action = members().firstOrNull { it.featureId == member.featureId && it !== this } ?: return false
        val actual = try {
            action.observe(Target(member.featureId, sim))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NjLog.w(TAG, "The member ${member.featureId} cannot be read (${e::class.java.simpleName}).")
            return false
        }
        return actual.value == member.canonicalValue
    }

    /** One member action: its feature, the policy value that the mode sets, and the value it reads then. */
    internal data class Member(val featureId: String, val wireValue: String, val canonicalValue: String)

    companion object {
        /** The feature and action ID. */
        const val ID: String = "coarse_location"

        /** The mechanism name in the journal. */
        const val MECHANISM: String = "policy_override"

        /** The mode holds its overrides and every member has its value. */
        const val ON: String = "01"

        /** The mode holds no overrides. */
        const val OFF: String = "00"

        /** The mode holds its overrides and a member does not have its value. */
        const val PARTIAL: String = "02"

        /** The source of a desired entry that a user override made. */
        const val SOURCE_OVERRIDE: String = "override"
        private const val TAG = "NjCoarseLocation"

        private const val NOTHING_CHANGED = "The transaction changed nothing."

        private const val ALREADY_REVERTED = "The transaction is already reverted."

        /** The member actions. Their values are the canonical values that those actions define. */
        internal val MEMBERS: List<Member> = listOf(
            Member(featureId = "disable_mdt", wireValue = "on", canonicalValue = "01"),
            Member(featureId = "lpp_gating", wireValue = "on", canonicalValue = "01"),
            Member(featureId = "supl_xtra_control", wireValue = "mode:off", canonicalValue = "01"),
        )

        /** The feature IDs of the member actions, in member order. */
        val MEMBER_IDS: List<String> = MEMBERS.map { it.featureId }

        /** Encodes a feature value: `on` and `off` only. */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> ON
            "off" -> OFF
            else -> null
        }

        /** The reason of a member whose override the mode has not tried yet. */
        const val PENDING: String = "pending"

        /** The reason of a member whose override write failed for another reason than a refusal. */
        const val REASON_FAILED: String = "failed"

        /** The reason of a member that is absent on this phone: it is no part of the mode here. */
        const val ABSENT: String = "absent"

        /** The memory key of [sim]. */
        internal fun keyOf(sim: SimSlot): String = sim.index.toString()
    }
}

/**
 * The stored state of coarse location mode.
 *
 * @property sims For each SIM key where the mode is on: the user override that each member had
 *   before the mode set its own (null: none).
 * @property unset For each SIM key where the mode is on: the members whose mode override is not set,
 *   with the reason key of each (a policy refusal key, [CoarseLocationAction.PENDING] or
 *   [CoarseLocationAction.REASON_FAILED]). A key with no entry has every member override set.
 * @property checked The SIM keys whose [unset] list is known. A key in [sims] that is not here comes from a
 *   memory written before the unset list existed: every member of that SIM is checked again.
 */
@Serializable
data class CoarseLocationMemory(
    val sims: Map<String, Map<String, String?>> = emptyMap(),
    val unset: Map<String, Map<String, String>> = emptyMap(),
    val checked: Set<String> = emptySet(),
) {
    /** This memory where the unset members of [key] are [members], and the list of [key] is known. */
    internal fun withUnset(key: String, members: Map<String, String>): CoarseLocationMemory =
        copy(unset = if (members.isEmpty()) unset - key else unset + (key to members), checked = checked + key)
}

/**
 * Asks the policy whether it takes a member override now, without setting it. The app gives the shield
 * service's own availability rule, so the answer is the one that setting the override gives.
 */
interface MemberOverrideCheck {
    /** The reason key why the policy refuses [value] for [featureId] on [sim] now, or null when it takes it. */
    suspend fun refusal(sim: SimSlot, featureId: String, value: String): String?

    /**
     * True when [featureId] is absent on this phone: its capability does not work here (for example the profile
     * has no modem setting files for it). An install level, a hook or an availability that is not known yet is
     * not absent.
     */
    suspend fun absent(sim: SimSlot, featureId: String): Boolean

    companion object {
        /** The check with no policy to ask: it takes every override, and every member is present. */
        val TAKES_ALL: MemberOverrideCheck = object : MemberOverrideCheck {
            override suspend fun refusal(sim: SimSlot, featureId: String, value: String): String? = null

            override suspend fun absent(sim: SimSlot, featureId: String): Boolean = false
        }
    }
}

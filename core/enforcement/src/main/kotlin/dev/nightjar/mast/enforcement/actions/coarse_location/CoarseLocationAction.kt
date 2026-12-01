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
 * no overrides. Turning the mode on while it is partly on changes nothing more.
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
) : ActionPlugin {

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
        val allSet = MEMBERS.all { memberHasValue(it, target.sim) }
        return ActualState(target, if (allSet) ON else PARTIAL)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.value != ON && desired.value != OFF) return PlanOutcome.Unknown
        if (!actual.known || actual.absent) return PlanOutcome.Unknown
        val on = actual.value != OFF
        if (desired.value == ON && on) return PlanOutcome.NoChange
        if (desired.value == OFF && !on) return PlanOutcome.NoChange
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

    override suspend fun preflight(plan: Plan): PreflightResult {
        if (policy() == null) return PreflightResult.Unsupported
        if (plan.newValue != ON && plan.newValue != OFF) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        return PreflightResult.Ready
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult = mutex.withLock {
        val engine = policy() ?: return@withLock ApplyResult.Unsupported
        when (plan.newValue) {
            ON -> turnOn(engine, plan.target.sim)
            OFF -> turnOff(engine, plan.target.sim)
            else -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult {
        // The mode's own target is its overrides. The members verify their own settings.
        val state = memory.load() ?: CoarseLocationMemory()
        val value = if (keyOf(plan.target.sim) in state.sims) ON else OFF
        return VerifyResult.of(plan, ActualState(plan.target, value))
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

    /** Saves the members' current user overrides, then sets the mode overrides. */
    private suspend fun turnOn(engine: PolicyEngineApi, sim: SimSlot): ApplyResult {
        val state = memory.load() ?: CoarseLocationMemory()
        val key = keyOf(sim)
        if (key in state.sims) return ApplyResult.Applied(ON)
        val before = userOverrides(engine, sim)
        // The earlier overrides go to disk first, so turning the mode off can put them back. When
        // they cannot be saved, the mode still turns on and the result says so.
        val saved = memory.save(state.copy(sims = state.sims + (key to before)))
        val set = MEMBERS.count { member -> setOverride(engine, sim, member.featureId, member.wireValue) }
        if (set == 0) {
            // Nothing changed: forget the mode again.
            memory.save(state)
            return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "no member override can be set")
        }
        return ApplyResult.Applied(ON).savedFlag(saved)
    }

    /** Puts back the saved user override of each member (or none), then forgets the mode. */
    private suspend fun turnOff(engine: PolicyEngineApi, sim: SimSlot): ApplyResult {
        val state = memory.load() ?: CoarseLocationMemory()
        val key = keyOf(sim)
        val before = state.sims[key] ?: return ApplyResult.Applied(OFF)
        val failed = MEMBERS.filterNot { member ->
            setOverride(engine, sim, member.featureId, before[member.featureId])
        }
        if (failed.isNotEmpty()) {
            // The mode stays on, so a later run tries again. Nothing is half forgotten.
            return ApplyResult.Failed("the overrides of ${failed.joinToString { it.featureId }} cannot be put back")
        }
        // The overrides are back. A failed memory write is no error.
        memory.save(state.copy(sims = state.sims - key))
        return ApplyResult.Applied(OFF)
    }

    /** The current user override value of each member on [sim], or null when it has none. */
    private fun userOverrides(engine: PolicyEngineApi, sim: SimSlot): Map<String, String?> {
        val entries = engine.desired.value
        return MEMBERS.associate { member ->
            val entry = entries.firstOrNull { it.featureId == member.featureId && it.sim == sim }
            member.featureId to entry?.takeIf { it.source == SOURCE_OVERRIDE }?.value
        }
    }

    /** Sets or removes one override. False when the policy refuses it or the call fails. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun setOverride(
        engine: PolicyEngineApi,
        sim: SimSlot,
        featureId: String,
        value: String?,
    ): Boolean = try {
        engine.setOverride(sim, featureId, value)
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NjLog.w(TAG, "The override of $featureId was not set (${e::class.java.simpleName}).")
        false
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

        /** Encodes a feature value: `on` and `off` only. */
        fun encode(featureValue: String): String? = when (featureValue) {
            "on" -> ON
            "off" -> OFF
            else -> null
        }

        /** The memory key of [sim]. */
        internal fun keyOf(sim: SimSlot): String = sim.index.toString()
    }
}

/**
 * The stored state of coarse location mode.
 *
 * @property sims For each SIM key where the mode is on: the user override that each member had
 *   before the mode set its own (null: none).
 */
@Serializable
data class CoarseLocationMemory(val sims: Map<String, Map<String, String?>> = emptyMap())

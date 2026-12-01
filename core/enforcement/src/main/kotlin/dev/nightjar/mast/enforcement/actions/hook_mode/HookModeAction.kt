package dev.nightjar.mast.enforcement.actions.hook_mode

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
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import dev.nightjar.mast.enforcement.runtime.HookDependentAction
import dev.nightjar.mast.enforcement.runtime.revertPrecheck
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One feature that sets the mode of one hook of the hook module.
 *
 * @property featureId The feature and action ID, for example `esim_change_confirm`.
 * @property kind The hook policy entry that the feature owns. Only one feature may own a kind.
 * @property capability The control capability that the action needs.
 * @property modes The hook mode of each feature value (the wire text of the policy value, for
 *   example `off`, `on` or `mode:detect`). A value that is not in the map is not encoded.
 */
data class HookModeFeature(
    val featureId: String,
    val kind: HookPolicyKind,
    val capability: CapabilityId,
    val modes: Map<String, HookAction>,
) {
    init {
        require(featureId.isNotBlank()) { "A hook mode feature needs an ID." }
        require(modes.isNotEmpty()) { "A hook mode feature needs at least one value." }
    }
}

/**
 * An action that sets the mode of one hook of the hook module through the hook policy table, for
 * example the SIM toolkit policy or the eSIM change confirmation.
 *
 * Values, in the canonical form of this action (hexadecimal bytes): [ALLOW] (`00`, the hook only
 * observes and reports), [PROMPT] (`01`, the hook holds the event and asks the user) and [BLOCK]
 * (`02`, the hook refuses the event). An action that the user starts always passes.
 *
 * Rules:
 * - A change or a revert to any mode runs at once. None waits for a call.
 * - The journal keeps the previous mode, so a revert writes it back. The current mode must still
 *   be the new mode of the record, otherwise the revert is refused.
 * - Without a [HookModePort] binding, or while the hook module is absent, the action is not
 *   supported. The hook keeps its stock behaviour then.
 * - It causes no signalling: the mode changes nothing on the radio.
 */
class HookModeAction(
    private val feature: HookModeFeature,
    private val port: HookModePort?,
) : ActionPlugin, HookDependentAction {
    override val meta: PluginMeta = PluginMeta(
        id = feature.featureId,
        version = 1,
        apiLevels = CORE_API_LEVEL..CORE_API_LEVEL,
        requires = setOf(feature.capability),
        provides = emptySet(),
    )

    override val featureId: String = feature.featureId
    override val signallingCost: Boolean = false

    private val mutex = Mutex()

    /** The canonical value of a feature value of this feature, or null when it is not encoded. */
    fun encode(featureValue: String): String? = encode(feature, featureValue)

    override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(MECHANISM)

    override suspend fun observe(target: Target): ActualState {
        val hook = port ?: return ActualState.unknown(target)
        if (status(hook) != HookModeStatus.READY) return ActualState.unknown(target)
        val mode = mode(hook) ?: return ActualState.unknown(target)
        return ActualState(target, valueOf(mode), absent = false)
    }

    override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome {
        if (desired.target.featureId != featureId || actionOf(desired.value) == null) return PlanOutcome.Unknown
        if (!actual.known || actual.absent || actionOf(actual.value) == null) return PlanOutcome.Unknown
        return PlanOutcome.of(desired, actual, MECHANISM, risky = false)
    }

    override suspend fun preflight(plan: Plan): PreflightResult {
        val hook = port ?: return PreflightResult.Unsupported
        if (actionOf(plan.newValue) == null) {
            return PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        }
        return when (status(hook)) {
            HookModeStatus.READY -> PreflightResult.Ready
            HookModeStatus.UNRESOLVED -> PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, HOOK_UNRESOLVED)
            HookModeStatus.STARTING -> PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, HOOK_STARTING)
            HookModeStatus.ABSENT -> PreflightResult.Unsupported
            null -> PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "the hook state cannot be read")
        }
    }

    override suspend fun apply(plan: Plan, txn: TxnId): ApplyResult {
        val hook = port ?: return ApplyResult.Unsupported
        val next = actionOf(plan.newValue)
            ?: return ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, "the value ${plan.newValue} is not known")
        return mutex.withLock {
            readyRefusal(hook)?.let { return@withLock it }
            // A mode that cannot be read does not stop the change: it applies and the old value is not saved.
            val current = mode(hook)
            if (current != null && !plan.previousUnknown && valueOf(current) != plan.previousValue) {
                return@withLock ApplyResult.Refused(
                    RefuseReason.PREV_MISMATCH,
                    "expected ${plan.previousValue}, found ${valueOf(current)}",
                )
            }
            val unsaved = current == null || plan.previousUnknown
            when (val result = set(hook, next, txn)) {
                is ControlResult.Done -> mode(hook)?.let { ApplyResult.Applied(valueOf(it), oldValueNotSaved = unsaved) }
                    ?: ApplyResult.Uncertain("the hook acknowledgement cannot be read")
                else -> ApplyResult.of(result)
            }
        }
    }

    override suspend fun verify(plan: Plan): VerifyResult = VerifyResult.of(plan, observe(plan.target))

    override suspend fun revert(record: JournalRecord): RevertResult {
        val hook = port ?: return RevertResult.Unsupported
        val back = actionOf(record.prevValue)
            ?: return RevertResult.NothingToRevert("The earlier mode was not saved, so there is no mode to put back.")
        return mutex.withLock {
            when (val status = status(hook)) {
                HookModeStatus.READY -> Unit
                // Not installed or not resolved: the hook does nothing, which is the observe mode.
                HookModeStatus.ABSENT, HookModeStatus.UNRESOLVED ->
                    return@withLock if (back == HookAction.ALLOW) {
                        RevertResult.NothingToRevert("The hook is inactive.")
                    } else {
                        val reason = if (status == HookModeStatus.ABSENT) HOOK_ABSENT else HOOK_UNRESOLVED
                        RevertResult.Refused(RefuseReason.NOT_AVAILABLE, reason)
                    }
                // The engine tries a failed revert again.
                HookModeStatus.STARTING -> return@withLock RevertResult.Failed(HOOK_STARTING)
                null -> return@withLock RevertResult.Failed("the hook state cannot be read")
            }
            // A mode that cannot be read does not stop the revert.
            val target = Target(featureId, record.sim ?: SimSlot.DEVICE)
            val current = mode(hook)?.let { ActualState(target, valueOf(it)) } ?: ActualState.unknown(target)
            revertPrecheck(record, current)?.let { return@withLock it }
            when (val result = set(hook, back, record.txnId)) {
                is ControlResult.Done -> mode(hook)?.let { RevertResult.Reverted(valueOf(it)) }
                    ?: RevertResult.Uncertain("the hook acknowledgement cannot be read")
                else -> RevertResult.of(result)
            }
        }
    }

    /** The refusal of an apply while the hook is not ready, or null when it is ready. */
    private suspend fun readyRefusal(hook: HookModePort): ApplyResult? = when (status(hook)) {
        HookModeStatus.READY -> null
        HookModeStatus.UNRESOLVED -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, HOOK_UNRESOLVED)
        HookModeStatus.STARTING -> ApplyResult.Refused(RefuseReason.NOT_AVAILABLE, HOOK_STARTING)
        HookModeStatus.ABSENT -> ApplyResult.Unsupported
        null -> ApplyResult.Failed("the hook state cannot be read")
    }

    private suspend fun status(hook: HookModePort): HookModeStatus? = call("status") { hook.status(feature.kind) }

    private suspend fun mode(hook: HookModePort): HookAction? = call("mode") { hook.mode(feature.kind) }

    private suspend fun set(hook: HookModePort, action: HookAction, txn: TxnId): ControlResult =
        call("set") { hook.setMode(feature.kind, action, txn) } ?: ControlResult.Failed("the hook call failed")

    /** Runs a hook call. A failure gives null, so the state counts as not known. */
    private suspend fun <T> call(what: String, block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The hook call '$what' of $featureId failed (${e::class.java.simpleName}).")
        null
    }

    companion object {
        /** The mechanism name in the journal. */
        const val MECHANISM: String = "hook_policy"

        /** The hook only observes and reports. */
        const val ALLOW: String = "00"

        /** The hook holds the event and asks the user. */
        const val PROMPT: String = "01"

        /** The hook refuses the event. */
        const val BLOCK: String = "02"

        /** The hook module runs, but the hook did not resolve its target. */
        const val HOOK_UNRESOLVED: String = "hook_unresolved"

        /** The hook module is not installed or not active. */
        const val HOOK_ABSENT: String = "hook_absent"

        /** The hook module is starting. */
        const val HOOK_STARTING: String = "hook_starting"

        private const val TAG = "NjHookMode"

        /** The canonical value of [action]. */
        fun valueOf(action: HookAction): String = when (action) {
            HookAction.ALLOW -> ALLOW
            HookAction.PROMPT -> PROMPT
            HookAction.BLOCK -> BLOCK
        }

        /** The hook mode of a canonical [value], or null when it is not one of the three values. */
        fun actionOf(value: String?): HookAction? = when (value) {
            ALLOW -> HookAction.ALLOW
            PROMPT -> HookAction.PROMPT
            BLOCK -> HookAction.BLOCK
            else -> null
        }

        /**
         * The canonical value of [featureValue] for [feature], or null when the feature does not
         * name that value. The caller must not plan a null value.
         */
        fun encode(feature: HookModeFeature, featureValue: String): String? = feature.modes[featureValue]?.let(::valueOf)
    }
}

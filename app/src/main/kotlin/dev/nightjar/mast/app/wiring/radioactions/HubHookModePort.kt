package dev.nightjar.mast.app.wiring.radioactions

import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyRule
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyTable
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModePort
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus
import nightjar.contract.v1.PipelineHealth

/**
 * The hook mode switch of each hook kind on the hook policy channel of [HookHubLink].
 *
 * - The mode of a kind is its first rule without a match key, else the table default: the same
 *   rule as the snapshot that the hooks get.
 * - A change reads the current table, replaces only the entry of that kind and pushes the whole
 *   table, so the entries of the other hooks stay as they were.
 * - Before the first table of this app process the mode is observe, the hook default: the first
 *   push of this process replaces any older snapshot in the phone process, because its version is
 *   higher.
 * - The status comes from the registered hooked processes and the hooks that they installed.
 */
class HubHookModePort(private val link: HookHubLink) : HookModePort {

    override suspend fun status(kind: HookPolicyKind): HookModeStatus {
        val hookId = HookHubLink.HOOK_IDS[kind] ?: return HookModeStatus.UNRESOLVED
        return statusOf(link.state.value, link.hookStatuses.value[hookId])
    }

    override suspend fun mode(kind: HookPolicyKind): HookAction = link.currentPolicy?.let { modeOf(it, kind) } ?: HookAction.ALLOW

    override suspend fun setMode(kind: HookPolicyKind, action: HookAction, txn: TxnId): ControlResult =
        link.updatePolicy(txn) { table -> withMode(table, kind, action) }

    companion object {
        /**
         * The status of one hook from the module [state] and the health of that hook. A hook that
         * reports OK is ready in any state of the module: it lives in a process that registered,
         * also when it is not the phone process (for example the system server). The module state
         * only decides when the hook has no OK health.
         */
        fun statusOf(state: HookState, health: PipelineHealth?): HookModeStatus = when {
            state == HookState.ABSENT -> HookModeStatus.ABSENT
            health?.state == PipelineHealth.State.STATE_OK -> HookModeStatus.READY
            state == HookState.LOADING -> HookModeStatus.STARTING
            else -> HookModeStatus.UNRESOLVED
        }

        /** The mode of [kind] in [table]: its first rule without a match key, else the table default. */
        fun modeOf(table: HookPolicyTable, kind: HookPolicyKind): HookAction =
            table.rules.firstOrNull { it.kind == kind && it.match.isEmpty() }?.action ?: table.defaultAction

        /**
         * [table] with the mode of [kind] set to [action]: every rule of [kind] without a match key
         * is removed, and one rule goes first. Every other rule and the default stay the same.
         */
        fun withMode(table: HookPolicyTable, kind: HookPolicyKind, action: HookAction): HookPolicyTable {
            val rule = HookPolicyRule(kind, match = "", action = action)
            val others = table.rules.filterNot { it.kind == kind && it.match.isEmpty() }
            return table.copy(rules = listOf(rule) + others)
        }
    }
}

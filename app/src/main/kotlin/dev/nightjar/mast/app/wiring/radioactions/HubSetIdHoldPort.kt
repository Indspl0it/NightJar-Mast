package dev.nightjar.mast.app.wiring.radioactions

import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.SetIdHoldPort

/**
 * The SET ID hold of the system-server hook on the hook policy channel of [HookHubLink]. The hold is
 * the parameter [PARAM] = [WITHHOLD] in the entry of the hook [HOOK_ID]; without it the hook passes
 * the stock answer. The hook module reads the same names.
 */
class HubSetIdHoldPort(private val link: HookHubLink) : SetIdHoldPort {

    override suspend fun status(): HookModeStatus =
        HubHookModePort.statusOf(link.state.value, link.hookStatuses.value[HOOK_ID])

    override suspend fun withheld(): Boolean = link.hookParamsOf(HOOK_ID)?.get(PARAM) == WITHHOLD

    override suspend fun setWithheld(withhold: Boolean, txn: TxnId): ControlResult =
        link.setHookParams(HOOK_ID, if (withhold) mapOf(PARAM to WITHHOLD) else null, txn)

    companion object {
        /** The hook ID of the SET ID hook in the system server. */
        const val HOOK_ID: String = "aosp_supl_set_id"

        /** The parameter of the hold. */
        const val PARAM: String = "set_id"

        /** The parameter value that turns the hold on. */
        const val WITHHOLD: String = "withhold"
    }
}

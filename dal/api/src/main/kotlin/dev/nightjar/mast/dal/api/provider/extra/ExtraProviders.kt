package dev.nightjar.mast.dal.api.provider.extra

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.PipelineHealth

/**
 * Reads and switches off supplementary services: call forwarding, call waiting, caller ID
 * restriction and call barring. It serves the forwarding watchdog and its revert.
 *
 * Every change takes a journal transaction and returns a [ControlResult]. A change is skipped while
 * a call is active: the apply path makes one call-state check.
 *
 * @since apiLevel 1
 */
public interface SupplementaryServiceProvider : Plugin {
    /**
     * Reads [service] of [sim] through [path]. A path that this device does not support gives a
     * state with the result `RESULT_UNSUPPORTED`. A read never changes the service.
     */
    public suspend fun query(sim: SimSlot, service: SsService, path: SsPath): ForwardingState

    /**
     * Switches off [service] of [sim]. Only a user confirmation starts this call. The call causes
     * signalling, so the signalling rate limit applies.
     */
    public suspend fun deactivate(sim: SimSlot, service: SsService, txn: TxnId): ControlResult
}

/**
 * Reads and changes voice over LTE and Wi-Fi calling. It serves the Wi-Fi calling controls and the
 * unfamiliar Wi-Fi rule.
 *
 * Every change takes a journal transaction and returns a [ControlResult]. Android keeps its own path
 * for an emergency call. These controls do not change that path.
 *
 * @since apiLevel 1
 */
public interface ImsControlProvider : Plugin {
    /** Reads the IMS registration and calling state of [sim]. */
    public suspend fun state(sim: SimSlot): ImsStatus

    /** Switches voice over LTE on or off for [sim]. */
    public suspend fun setVolte(sim: SimSlot, enabled: Boolean, txn: TxnId): ControlResult

    /** Sets the Wi-Fi calling [mode] for [sim]. */
    public suspend fun setVowifi(sim: SimSlot, mode: VowifiMode, txn: TxnId): ControlResult
}

/**
 * The channel to the hook module. It carries the eSIM policy, the user prompts of the hooks and
 * the health of each hook.
 *
 * When the hook module is absent, [state] is [HookState.ABSENT], [hookStatuses] is empty, every
 * [pushPolicy] returns [ControlResult.Unsupported], [decisionRequests] emits nothing, and [answer]
 * does nothing.
 *
 * @since apiLevel 1
 */
public interface HookPolicyChannel : Plugin {
    /** The state of the hook module. */
    public val state: StateFlow<HookState>

    /** The health of each hook, by hook identifier. */
    public val hookStatuses: StateFlow<Map<String, PipelineHealth>>

    /**
     * Pushes [table] to the hook module. It replaces the earlier table. On success the result is
     * [ControlResult.Done] with the acknowledged table version as read-back
     * ([HookPolicyTable.encodeAck]). A hook that acknowledges another version gives
     * [ControlResult.Failed].
     */
    public suspend fun pushPolicy(table: HookPolicyTable, txn: TxnId): ControlResult

    /** The prompts of the hooks: the eSIM profile operations. */
    public fun decisionRequests(): Flow<HookDecisionRequest>

    /**
     * Answers the prompt [requestId] with [decision]. An answer to an unknown or timed-out request
     * does nothing: the hook already applied the table default.
     */
    public suspend fun answer(requestId: Long, decision: HookDecision)
}

/**
 * Reads and changes device settings outside the radio: packages, bug report upload,
 * the egress firewall and the GNSS configuration overlay.
 *
 * Every change takes a journal transaction and returns a [ControlResult]. The firewall and the GNSS
 * overlay need the boot module; without it they return [ControlResult.Unsupported].
 *
 * @since apiLevel 1
 */
public interface DeviceControlProvider : Plugin {
    /** Enables or disables the app package [pkg]. */
    public suspend fun setPackageEnabled(pkg: String, enabled: Boolean, txn: TxnId): ControlResult

    /** Allows or stops the automatic upload of bug reports and modem logs. */
    public suspend fun setBugReportUpload(enabled: Boolean, txn: TxnId): ControlResult

    /**
     * Reads the egress firewall rules. Without the boot module the result is
     * [DeviceReadResult.Unsupported]. Null means not known yet.
     */
    public suspend fun firewallRules(): DeviceReadResult<List<EgressRule>>?

    /** Replaces the egress firewall rules. It needs the boot module. */
    public suspend fun setFirewallRules(rules: List<EgressRule>, txn: TxnId): ControlResult

    /**
     * Reads the GNSS configuration overlay values, by key. Without the boot module the result is
     * [DeviceReadResult.Unsupported]. Null means not known yet.
     */
    public suspend fun gpsConfOverlay(): DeviceReadResult<Map<String, String>>?

    /** Replaces the GNSS configuration overlay values. It needs the boot module. */
    public suspend fun setGpsConfOverlay(values: Map<String, String>, txn: TxnId): ControlResult
}

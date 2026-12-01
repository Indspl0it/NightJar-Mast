package dev.nightjar.mast.app.wiring.bridge

import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReply
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeRequests
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.support.PackageChange
import java.util.concurrent.atomic.AtomicLong
import nightjar.contract.v1.ExtStatus
import nightjar.contract.v1.SystemCommand

/**
 * Sends `SystemCommand.PackageEnable` to the bridge.
 *
 * @param requests The bridge request channel. It is read at each call, so a new connection is used.
 * @param timeoutMs The longest wait for the answer of one command.
 */
class BridgePackageEnable(
    private val requests: () -> BridgeRequests,
    private val timeoutMs: Long = TIMEOUT_MS,
) {
    private val nextTxn = AtomicLong(System.currentTimeMillis())

    /** The next change number. It is never 0, and it grows with each call. */
    private fun newTxn(): TxnId = TxnId(nextTxn.incrementAndGet())

    /**
     * Enables or disables [packageName] under a new change number. A disable uses [disableAction].
     * The answer says if the bridge did it and if it saved the old state.
     */
    suspend fun setEnabled(
        packageName: String,
        enabled: Boolean,
        disableAction: SystemCommand.PackageEnable.Action,
    ): PackageChange = if (enabled) enable(packageName) else disable(packageName, disableAction)

    /** Enables [packageName] under a new change number. */
    suspend fun enable(packageName: String): PackageChange = enable(packageName, newTxn())

    /** Disables [packageName] under a new change number. See the disable with a given number. */
    suspend fun disable(packageName: String, action: SystemCommand.PackageEnable.Action): PackageChange =
        disable(packageName, action, newTxn())

    /** Enables [packageName] for the user. The answer says if the bridge did it and if it saved the old state. */
    suspend fun enable(packageName: String, txn: TxnId): PackageChange = send(
        txn,
        SystemCommand.PackageEnable(
            package_name = packageName,
            action = SystemCommand.PackageEnable.Action.ACTION_ENABLE,
        ),
    )

    /**
     * Disables [packageName] for the user. [action] must be one of the two disable actions.
     * The answer says if the bridge did it. A disable that the bridge refuses gives [PackageChange.FAILED].
     */
    suspend fun disable(packageName: String, action: SystemCommand.PackageEnable.Action, txn: TxnId): PackageChange {
        if (action != SystemCommand.PackageEnable.Action.ACTION_DISABLE_LOG_UPLOADER &&
            action != SystemCommand.PackageEnable.Action.ACTION_DISABLE_CARRIER_PRIVILEGED
        ) {
            return PackageChange.FAILED
        }
        return send(
            txn,
            SystemCommand.PackageEnable(
                package_name = packageName,
                action = action,
            ),
        )
    }

    private suspend fun send(txn: TxnId, change: SystemCommand.PackageEnable): PackageChange {
        val reply = requests().sendSystemCommand(SystemCommand(txn_id = txn.value, package_enable = change), timeoutMs)
        if (reply !is BridgeReply.Answered) return PackageChange.FAILED
        OldValueNotSaved.log(TAG, reply.value.old_value_not_saved)
        return PackageChange(
            done = reply.value.status == ExtStatus.EXT_STATUS_OK,
            oldValueNotSaved = reply.value.old_value_not_saved,
        )
    }

    companion object {
        private const val TAG = "NjPackageEnable"

        /** The longest wait for the bridge answer of one command. */
        const val TIMEOUT_MS: Long = 15_000L
    }
}

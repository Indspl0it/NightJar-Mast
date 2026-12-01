package dev.nightjar.mast.app.wiring.radioactions

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Process
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.app.wiring.monitoring.MonitoringSignals
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeClient

/**
 * Wakes the app when the root bridge sees a modem crash or a modem restart and no app connection
 * is up. The bridge sends one explicit broadcast to this receiver, with a fixed command, for each
 * such event.
 *
 * The broadcast starts the app process, and the app start tasks start the normal monitoring path.
 * The receiver only asks the bridge client to connect at once ([BridgeClient.reconnectNow]), and
 * tells the monitoring service controller that a refused service start can work now.
 * At the connection the client reads the restart record of the bridge and hands each restart that
 * the app did not see to the bus (see `ModemRestartLedger`), so the restart counter, the cell bar
 * re-apply, the detectors and the health recorder see it once, with its real time.
 *
 * The receiver is not exported, so no other app can send to it. The root bridge reaches it
 * because root is not held back by the export flag. It also checks the sender: only root, the
 * system or the app itself, and a sender that Android does not name. A broadcast with another
 * action does nothing. The receiver takes no data from the intent.
 */
class ModemRestartWakeReceiver : BroadcastReceiver() {

    /** The dependencies of the receiver. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun bridgeClient(): BridgeClient

        fun monitoringSignals(): MonitoringSignals
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_MODEM_RESTARTED) return
        if (!isTrustedSender(sentFromUid, Process.myUid())) return
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)
        deps.bridgeClient().reconnectNow()
        // A start of the monitoring service that the system refused can work now: tell the controller.
        deps.monitoringSignals().wake()
    }

    companion object {
        /**
         * The action of the wake broadcast. The bridge has the same text in its fixed wake command
         * (`MAST_WAKE_ACTION` in the `nj-exec` crate).
         */
        const val ACTION_MODEM_RESTARTED: String = "dev.nightjar.mast.action.MODEM_RESTARTED"

        /** The UID that Android reports when it does not know the sender. */
        private const val UNKNOWN_UID = -1
        private const val ROOT_UID = 0
        private const val SYSTEM_UID = 1000

        /** True for root, the system, the app itself, and a sender that Android does not name. */
        fun isTrustedSender(senderUid: Int, ownUid: Int): Boolean =
            senderUid == ROOT_UID ||
                senderUid == SYSTEM_UID ||
                senderUid == ownUid ||
                senderUid == UNKNOWN_UID
    }
}

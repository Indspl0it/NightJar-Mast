package dev.nightjar.mast.app.wiring.module

import android.app.Notification
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.R
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.app.wiring.receiver.runUntilDone
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import kotlinx.coroutines.CoroutineScope

/**
 * The offer to restart the phone after a good boot module install.
 *
 * - One notification on the health channel: "NightJar installed the boot module", with a "Restart now"
 *   button. A second offer replaces the first.
 * - The button sends an explicit broadcast to [ModuleRebootReceiver], which only this app can
 *   reach. The restart then runs at once (see [RootPhoneReboot]).
 * - When the channel is blocked, nothing is posted. The install screen still says that a restart
 *   is needed.
 */
class ModuleRebootNotifier(
    private val context: Context,
    private val sink: NoticeSink,
    private val smallIcon: Int,
) {
    init {
        require(smallIcon != 0) { "The restart offer needs a small icon resource." }
    }

    /** Posts the offer. Returns false when the channel is blocked. */
    fun offer(): Boolean {
        if (!sink.canPost(CHANNEL)) return false
        sink.notify(TAG, ID, build())
        return true
    }

    /** Builds the offer without posting it. */
    fun build(): Notification {
        val text = context.getString(R.string.module_reboot_text)
        val restart = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, ModuleRebootReceiver::class.java).setAction(ModuleRebootReceiver.ACTION_RESTART),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = Notification.Action.Builder(null, context.getString(R.string.module_reboot_action), restart).build()
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentTitle(context.getString(R.string.module_reboot_title))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .addAction(action)
            .build()
    }

    companion object {
        /** The tag of the restart offer. */
        const val TAG: String = "nj_module_reboot"

        /** The notification ID of the restart offer. */
        const val ID: Int = 1

        /** The channel: health notices. */
        const val CHANNEL: String = AlertChannelId.HEALTH

        /** The request code of the button. Negative, so it stays apart from the incident and system codes. */
        const val REQUEST_CODE: Int = -71_001
    }
}

/**
 * Receives the "Restart now" button of the restart offer and starts the phone restart in the app
 * scope. It is not exported: only the app's own pending intent reaches it. A broadcast with
 * another action does nothing.
 */
class ModuleRebootReceiver : BroadcastReceiver() {

    /** The dependencies of the receiver. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun phoneReboot(): RootPhoneReboot

        @AppStartScope
        fun scope(): CoroutineScope
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESTART) return
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)
        // The restart runs in the app scope, so it does not depend on the lifetime of the receiver.
        // The broadcast stays open until it ends, so Android does not freeze the process first.
        runUntilDone(deps.scope(), "NjModuleReboot", "the restart") { deps.phoneReboot().reboot() }
    }

    companion object {
        /** The action of the "Restart now" button. */
        const val ACTION_RESTART: String = "dev.nightjar.mast.action.RESTART_FOR_MODULE"
    }
}

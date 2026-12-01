package dev.nightjar.mast.app.wiring.policy3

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
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.alerts.system.SelfAlertGate
import dev.nightjar.mast.alerts.system.SelfAlertKind
import dev.nightjar.mast.app.wiring.alerts.UnsavedPriorNotifier
import dev.nightjar.mast.app.wiring.receiver.runUntilDone
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.servicelost.RadioChangeReverter
import dev.nightjar.mast.policy.reconcile.servicelost.ServiceLostNotices
import kotlinx.coroutines.CoroutineScope

/**
 * The quiet notice "SIM lost service after a NightJar change", with the action "Put it back".
 *
 * - One notification for each SIM, on the silent protection channel. A second notice for the same SIM
 *   replaces the first. The watcher removes it when the SIM has service again.
 * - The action sends an explicit broadcast to [ServiceLostReceiver], which only this app can reach.
 *   It puts back the open radio changes of that SIM at once (see [RadioChangeReverter]).
 * - The tap on the notice opens the Protect screen.
 * - When the channel is blocked, nothing is posted.
 */
class ServiceLostNotifier(
    private val context: Context,
    private val sink: NoticeSink,
    private val smallIcon: Int,
    private val gate: SelfAlertGate = SelfAlertGate.ALLOW_ALL,
) : ServiceLostNotices {
    init {
        require(smallIcon != 0) { "The service lost notice needs a small icon resource." }
    }

    override fun show(sim: SimSlot, featureId: String) {
        if (!gate.allows(SelfAlertKind.PROTECTION_CHANGES) || !sink.canPost(CHANNEL)) return
        sink.notify(TAG, sim.index, build(sim, featureId))
    }

    override fun putBackFailed(sim: SimSlot) {
        if (!gate.allows(SelfAlertKind.PROTECTION_CHANGES) || !sink.canPost(CHANNEL)) return
        sink.notify(TAG, sim.index, build(sim, featureId = null, failed = true))
    }

    override fun clear(sim: SimSlot) {
        sink.cancel(TAG, sim.index)
    }

    /**
     * Builds the notice of [sim] without posting it. [featureId] names the change that came before
     * the loss. With [failed] the text says that the put-back did not work.
     */
    fun build(sim: SimSlot, featureId: String?, failed: Boolean = false): Notification {
        val number = sim.index + 1
        val name = featureId?.let { UnsavedPriorNotifier.featureName(context, it) }
        val text = when {
            failed -> context.getString(R.string.service_lost_put_back_failed, number)
            name == null -> context.getString(R.string.service_lost_text, number)
            else -> context.getString(R.string.service_lost_text_feature, number, name)
        }
        val putBack = PendingIntent.getBroadcast(
            context,
            requestCode(sim, ACTION_CODE),
            Intent(context, ServiceLostReceiver::class.java)
                .setAction(ServiceLostReceiver.ACTION_PUT_BACK)
                .putExtra(ServiceLostReceiver.EXTRA_SIM, sim.index),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = PendingIntent.getActivity(
            context,
            requestCode(sim, OPEN_CODE),
            RouteIntents.open(context, Route.Protect, RouteBackstack.NONE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val action = Notification.Action.Builder(null, context.getString(R.string.service_lost_action), putBack).build()
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(open)
            .setContentTitle(context.getString(R.string.service_lost_title, number))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .addAction(action)
            .build()
    }

    companion object {
        /** The tag of the notice. It keeps it apart from other notices. */
        const val TAG: String = "nj_service_lost"

        /** The channel: silent, for protective actions. */
        const val CHANNEL: String = AlertChannelId.PROTECTION

        private const val ACTION_CODE: Int = -72_000
        private const val OPEN_CODE: Int = -72_100

        /** The request code of one button or tap of [sim]. Negative, so it stays apart from the incident codes. */
        fun requestCode(sim: SimSlot, base: Int): Int = base - sim.index
    }
}

/**
 * Receives the "Put it back" action of the service lost notice and puts back the open radio changes
 * of the SIM in the app scope. It is not exported: only the app's own pending intent reaches it. A
 * broadcast with another action does nothing.
 */
class ServiceLostReceiver : BroadcastReceiver() {

    /** The dependencies of the receiver. */
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface Dependencies {
        fun reverter(): RadioChangeReverter

        fun notices(): ServiceLostNotices

        @AppStartScope
        fun scope(): CoroutineScope
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PUT_BACK) return
        val index = intent.getIntExtra(EXTRA_SIM, NO_SIM)
        if (index < 0) return
        val sim = SimSlot(index)
        val deps = EntryPointAccessors.fromApplication(context.applicationContext, Dependencies::class.java)
        // The revert runs in the app scope, so it does not depend on the lifetime of the receiver.
        // The broadcast stays open until it ends, so Android does not freeze the process first.
        runUntilDone(deps.scope(), "NjServiceLost", "the put-back") {
            // The notice goes away only when every change is back. A failed put-back says so.
            if (deps.reverter().revert(sim)) deps.notices().clear(sim) else deps.notices().putBackFailed(sim)
        }
    }

    companion object {
        /** The action of the "Put it back" button. */
        const val ACTION_PUT_BACK: String = "dev.nightjar.mast.action.PUT_BACK_RADIO_CHANGE"

        /** The extra with the SIM index. */
        const val EXTRA_SIM: String = "sim"

        private const val NO_SIM: Int = -1
    }
}

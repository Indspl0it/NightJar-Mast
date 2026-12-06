package dev.nightjar.mast.app.wiring.towers

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import dev.nightjar.mast.R
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.alerts.system.SelfAlertGate
import dev.nightjar.mast.alerts.system.SelfAlertKind
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.autoblock.AutoBlockNotices

/**
 * The messages of the automatic tower block: the phone now avoids a tower, the app lifted the block
 * because no other tower has service, and a block that did not apply.
 *
 * - One notification for each SIM, on the silent protection channel. A newer message for the same
 *   SIM replaces the older one.
 * - The tap opens the Protect screen.
 * - When the channel is blocked or the user turned this kind of message off, nothing is posted.
 */
class AutoBlockNotifier(
    private val context: Context,
    private val sink: NoticeSink,
    private val smallIcon: Int,
    private val gate: SelfAlertGate = SelfAlertGate.ALLOW_ALL,
) : AutoBlockNotices {
    init {
        require(smallIcon != 0) { "The auto-block message needs a small icon resource." }
    }

    override fun blocked(sim: SimSlot, cellKey: String) {
        post(sim, R.string.auto_block_title, R.string.auto_block_text)
    }

    override fun lifted(sim: SimSlot, cellKey: String) {
        post(sim, R.string.auto_block_lifted_title, R.string.auto_block_lifted_text)
    }

    override fun failed(sim: SimSlot, cellKey: String) {
        post(sim, R.string.auto_block_failed_title, R.string.auto_block_failed_text)
    }

    private fun post(sim: SimSlot, title: Int, text: Int) {
        if (sim.index < 0) return
        if (!gate.allows(SelfAlertKind.PROTECTION_CHANGES) || !sink.canPost(CHANNEL)) return
        sink.notify(TAG, sim.index, build(sim, title, text))
    }

    /** Builds the message of [sim] without posting it. */
    fun build(sim: SimSlot, title: Int, text: Int): Notification {
        val body = context.getString(text)
        val open = PendingIntent.getActivity(
            context,
            OPEN_CODE - sim.index,
            RouteIntents.open(context, Route.Protect, RouteBackstack.NONE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setContentIntent(open)
            .setContentTitle(context.getString(title, sim.index + 1))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .build()
    }

    companion object {
        /** The tag of the message. It keeps it apart from other messages. */
        const val TAG: String = "nj_auto_block"

        /** The channel: silent, for protective actions. */
        const val CHANNEL: String = AlertChannelId.PROTECTION

        private const val OPEN_CODE: Int = -73_100
    }
}

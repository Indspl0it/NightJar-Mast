package dev.nightjar.mast.alerts.notify

import android.app.Notification
import android.content.Context
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.channel.AlertGroupKey
import dev.nightjar.mast.alerts.post.NotificationTexts
import dev.nightjar.mast.alerts.route.RouteAction
import dev.nightjar.mast.alerts.route.RouteBackstack
import dev.nightjar.mast.alerts.route.RouteIntents
import dev.nightjar.mast.alerts.system.NoticeSink
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier

/**
 * The [Notifier] of the app: it posts one notification per incident through [sink].
 *
 * Rules:
 * - A heads-up (the "threat" channel) needs a threat and a request that is not
 *   quiet. Every other alert goes silently to the "suspicious" channel.
 * - A blocked channel, or notifications that are off, post nothing.
 * - A second post for the same incident replaces its notification.
 * - [resolve] replaces a notification that this process posted with a silent "back to normal"
 *   notification. Without one it does nothing.
 * - The tap opens the incident screen with the timeline under it. No tap changes radio state.
 * - Every notification is local only.
 * - A failure to build or post is swallowed: an alert must never stop the incident pipeline.
 *
 * @param smallIcon the status bar icon. It must be a monochrome drawable resource.
 */
class AlertNotifier(
    private val context: Context,
    private val sink: NoticeSink,
    private val smallIcon: Int = R.drawable.nj_alert_small_icon,
) : Notifier {

    private val lock = Any()

    // Notifications from this process by ID, with their tag, oldest first. Bounded.
    private val posted = LinkedHashMap<Long, String>()

    override suspend fun post(alert: AlertRequest) {
        val headsUp = alert.verdict == Verdict.LIKELY_ATTACK && !alert.quiet
        val channel = if (headsUp) AlertChannelId.LIKELY else AlertChannelId.WORTH
        val texts = textsOf(alert.type)
        guarded {
            if (!sink.canPost(channel)) return@guarded
            val builder = base(channel, alert.incidentId)
                .setContentTitle(titleOf(alert, texts.first))
                .setContentText(textOf(alert))
                .setStyle(Notification.BigTextStyle().bigText(bigTextOf(alert, texts.second)))
                .setWhen(alert.openedMs.coerceAtLeast(0L))
                .setShowWhen(true)
                .setCategory(Notification.CATEGORY_STATUS)
            if (!alert.sim.isDevice) builder.setGroup(AlertGroupKey.forSim(alert.sim.index))
            if (!headsUp) builder.quiet(inGroup = !alert.sim.isDevice)
            sink.notify(TAG, notificationId(alert.incidentId), builder.build())
            remember(alert.incidentId.value, TAG)
        }
    }

    override suspend fun resolve(incidentId: IncidentId) {
        val tag = synchronized(lock) { posted[incidentId.value] } ?: return
        guarded {
            if (!sink.canPost(AlertChannelId.NORMAL)) {
                // A resolved notice that cannot show must not leave the old alert.
                synchronized(lock) { posted.remove(incidentId.value) }
                sink.cancel(tag, notificationId(incidentId))
                return@guarded
            }
            val notification = base(AlertChannelId.NORMAL, incidentId)
                .setContentTitle(context.getString(R.string.alert_resolved_title))
                .setContentText(context.getString(R.string.alert_resolved_text))
                .setOnlyAlertOnce(true)
                .quiet()
                .build()
            sink.notify(TAG, notificationId(incidentId), notification)
        }
    }

    override suspend fun cancel(incidentId: IncidentId) {
        val tag = synchronized(lock) { posted.remove(incidentId.value) }
        guarded {
            sink.cancel(tag ?: TAG, notificationId(incidentId))
        }
    }

    /** "Threat · Encryption off". */
    private fun titleOf(alert: AlertRequest, finding: Int): String = NotificationTexts.title(
        context,
        NotificationTexts.verdictWord(context, alert.verdict),
        context.getString(finding),
    )

    /** "SIM 1 · 14:01". */
    private fun textOf(alert: AlertRequest): String = listOf(
        NotificationTexts.simLabel(context, setOf(alert.sim)),
        NotificationTexts.clock(alert.openedMs.coerceAtLeast(0L)),
    ).joinToString(NotificationTexts.SEPARATOR)

    /** The text, then the one-line summary of the incident type. */
    private fun bigTextOf(alert: AlertRequest, summary: Int): String =
        context.getString(R.string.alert_post_big_text, textOf(alert), context.getString(summary))

    private fun base(channel: String, incidentId: IncidentId): Notification.Builder =
        Notification.Builder(context, channel)
            .setSmallIcon(smallIcon)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setContentIntent(
                RouteIntents.pending(
                    context,
                    Route.Incident(incidentId.value),
                    RouteBackstack.TIMELINE,
                    incidentId.value,
                    RouteAction.OPEN,
                ),
            )

    private fun remember(id: Long, tag: String) = synchronized(lock) {
        posted.remove(id)
        posted[id] = tag
        while (posted.size > MAX_TRACKED) posted.remove(posted.keys.first())
    }

    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            // An alert never stops the caller. The incident stays on the timeline.
        }
    }

    companion object {
        /** The notification tag of incident alerts. System notices use their own tag. */
        const val TAG: String = "nj_incident"

        /** The incidents whose notification this process remembers for [resolve]. */
        const val MAX_TRACKED: Int = 256

        /** The notification ID of [incidentId]. The same incident always gets the same ID. */
        fun notificationId(incidentId: IncidentId): Int = java.lang.Long.hashCode(incidentId.value)

        /** The title and summary string resources of [type]. */
        fun textsOf(type: IncidentType): Pair<Int, Int> = when (type) {
            IncidentType.FORCED_2G -> R.string.alert_forced_2g_title to R.string.alert_forced_2g_summary
            IncidentType.ENCRYPTION_OFF -> R.string.alert_encryption_off_title to R.string.alert_encryption_off_summary
            IncidentType.SIM_ID_REQUESTED -> R.string.alert_sim_id_asked_title to R.string.alert_sim_id_asked_summary
            IncidentType.UNTRUSTED_TOWER -> R.string.alert_untrusted_tower_title to R.string.alert_untrusted_tower_summary
            IncidentType.LOCKED_OUT -> R.string.alert_locked_out_title to R.string.alert_locked_out_summary
            IncidentType.LOCATION_REQUESTED -> R.string.alert_location_asked_title to R.string.alert_location_asked_summary
            IncidentType.SIM_COMMAND -> R.string.alert_sim_command_title to R.string.alert_sim_command_summary
            IncidentType.FORWARDING_CHANGED ->
                R.string.alert_forwarding_changed_title to R.string.alert_forwarding_changed_summary
            IncidentType.MODEM_CRASHED -> R.string.alert_modem_crashed_title to R.string.alert_modem_crashed_summary
            IncidentType.SERVICE_DROPPED -> R.string.alert_service_dropped_title to R.string.alert_service_dropped_summary
            IncidentType.DEVICE_INTEGRITY ->
                R.string.alert_device_integrity_title to R.string.alert_device_integrity_summary
            IncidentType.NETWORK_DOWNGRADED ->
                R.string.alert_network_downgraded_title to R.string.alert_network_downgraded_summary
        }
    }
}

/**
 * Posts without sound or vibration. The platform builder has no per-post silent switch: a child of
 * a group that alerts only for its summary stays quiet while no summary is posted. A post that is
 * already in a SIM group keeps that group, and its summary rules decide.
 */
private fun Notification.Builder.quiet(inGroup: Boolean = false): Notification.Builder = apply {
    if (!inGroup) setGroup(QUIET_GROUP)
    setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
}

private const val QUIET_GROUP = "nj_quiet"

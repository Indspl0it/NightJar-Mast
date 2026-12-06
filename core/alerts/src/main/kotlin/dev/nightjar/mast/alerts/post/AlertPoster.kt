package dev.nightjar.mast.alerts.post

import android.annotation.SuppressLint
import android.app.Notification
import android.content.Context
import dev.nightjar.mast.alerts.R
import dev.nightjar.mast.alerts.actions.AlertActions
import dev.nightjar.mast.alerts.actions.AlertTapKind
import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.channel.AlertGroupKey
import dev.nightjar.mast.alerts.content.AlertContent
import dev.nightjar.mast.alerts.content.AlertLevel
import dev.nightjar.mast.alerts.content.TextRef
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.notify.AlertNotifier
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot

/** What one call of [AlertPoster.post] did. */
enum class PostResult {
    /** A notification was posted or replaced. */
    POSTED,

    /** The decision posts nothing (hold, drop or no alert). */
    NOTHING_TO_POST,

    /** A back to normal notification of an info incident. Info incidents get none. */
    SKIPPED_INFO,

    /**
     * The channel is blocked or notifications are off. Nothing shows. For a back to normal
     * notification the old alert is removed, so that no stale alert stays.
     */
    BLOCKED,

    /** The content belongs to another incident. Nothing was posted. */
    CONTENT_MISMATCH,

    /** The system refused the post. The incident stays on the timeline. */
    FAILED,
}

/**
 * Builds and posts the notification of one alert decision.
 *
 * - The title is the verdict word and the finding: "Threat · Encryption off". The small
 *   icon is the monochrome verdict shape: a burst for Threat, a triangle for Suspicious
 *   and a circle for Back to normal.
 * - One line gives the SIM, the cell and the start time: "SIM 1 · Cell 50117 · 14:01". The content
 *   is cut to the glance level, so no analyzer name, number or ID shows. The big text adds the
 *   one-line summary.
 * - Back to normal has the title "Back to normal · SIM 1" and the text "Encryption off ended at 14:05."
 * - Every alert is private on the lock screen. Its public version shows only "NightJar" and the
 *   verdict word.
 * - The alerts of one SIM share a group key. With two or more alerts in a group, a silent group
 *   summary shows. With fewer, the summary goes away.
 * - Back to normal replaces the alert of the incident (same tag and ID) and goes away after the
 *   decision timeout (4 hours). Info incidents get no back to normal notification.
 * - A heads-up makes a sound. Every other post is silent: it is a group child that alerts only
 *   through its summary, and the summary never alerts.
 * - At most one action button ("Lock down SIM 1" for a Threat, "Mark untrusted" for a Worth
 *   a look of a cell type). A button only opens a sheet. It never changes radio state.
 * - A failure to build or post is caught and returned as [PostResult.FAILED]. An alert never stops
 *   the incident pipeline.
 *
 * Posting is synchronous and does no disk or network I/O.
 */
class AlertPoster(
    private val context: Context,
    private val sink: PostSink,
) {
    private val lock = Any()

    /**
     * Posts [decision] for the incident of [content], which is of [type].
     *
     * [content] must be the content of the same incident. Any level works: the poster cuts it to
     * the glance level.
     */
    fun post(decision: Decision, content: AlertContent, type: IncidentType): PostResult {
        if (content.incidentId != decision.incidentId.value) return PostResult.CONTENT_MISMATCH
        val glance = if (content.level == AlertLevel.GLANCE) content else content.at(AlertLevel.GLANCE)
        return synchronized(lock) {
            guarded {
                when (decision) {
                    is Decision.Post -> postAlert(decision, glance, type)
                    is Decision.Update -> postUpdate(decision, glance, type)
                    is Decision.BackToNormal -> postBackToNormal(decision, glance)
                    is Decision.Hold, is Decision.NoAlert -> PostResult.NOTHING_TO_POST
                }
            }
        }
    }

    /** Removes the notification of [incidentId], then updates the group summaries. */
    fun cancel(incidentId: IncidentId): PostResult = synchronized(lock) {
        guarded {
            sink.cancel(TAG, AlertNotifier.notificationId(incidentId))
            refreshAllSummaries()
            PostResult.POSTED
        }
    }

    private fun postAlert(decision: Decision.Post, content: AlertContent, type: IncidentType): PostResult {
        if (!sink.canPost(decision.channel)) return PostResult.BLOCKED
        val headsUp = decision.kind == NotificationKind.HEADS_UP
        val line = line(content)
        val builder = base(decision.channel, decision.incidentId, decision.verdict, decision.sims, tapKindOf(decision.verdict))
            .setContentTitle(title(decision.verdict, content))
            .setContentText(line.ifEmpty { null })
            .setStyle(Notification.BigTextStyle().bigText(bigText(line, content)))
            .setCategory(if (headsUp) Notification.CATEGORY_ALARM else Notification.CATEGORY_STATUS)
            .setGroupAlertBehavior(if (headsUp) Notification.GROUP_ALERT_CHILDREN else Notification.GROUP_ALERT_SUMMARY)
        addAction(builder, decision.verdict, type, decision.incidentId, decision.sims, content.reasons)
        sink.notify(TAG, AlertNotifier.notificationId(decision.incidentId), builder.build())
        refreshSummary(groupOf(decision.sims))
        return PostResult.POSTED
    }

    private fun postUpdate(decision: Decision.Update, content: AlertContent, type: IncidentType): PostResult {
        if (!sink.canPost(decision.channel)) return PostResult.BLOCKED
        val line = line(content)
        val fold = foldText(decision.foldCount, decision.firstEpochMs, decision.lastEpochMs)
        val builder = base(decision.channel, decision.incidentId, decision.verdict, decision.sims, tapKindOf(decision.verdict))
            .setContentTitle(title(decision.verdict, content))
            .setContentText(line.ifEmpty { null })
            .setSubText(fold)
            .setStyle(Notification.BigTextStyle().bigText(bigText(line, content)))
            .setWhen(maxOf(decision.firstEpochMs, decision.lastEpochMs).coerceAtLeast(0L))
            .setShowWhen(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        addAction(builder, decision.verdict, type, decision.incidentId, decision.sims, content.reasons)
        sink.notify(TAG, AlertNotifier.notificationId(decision.incidentId), builder.build())
        refreshSummary(groupOf(decision.sims))
        return PostResult.POSTED
    }

    private fun postBackToNormal(decision: Decision.BackToNormal, content: AlertContent): PostResult {
        if (decision.verdict == Verdict.INFO) return PostResult.SKIPPED_INFO
        val id = AlertNotifier.notificationId(decision.incidentId)
        val group = groupOf(decision.sims)
        if (!decision.notify) {
            // "Back to normal" is off: the old alert goes, and nothing new shows.
            sink.cancel(TAG, id)
            refreshSummary(group)
            return PostResult.NOTHING_TO_POST
        }
        if (!sink.canPost(AlertChannelId.NORMAL)) {
            // A back to normal notice that cannot show must not leave the old alert.
            sink.cancel(TAG, id)
            refreshSummary(group)
            return PostResult.BLOCKED
        }
        val text = endedText(content)
        val timeout = if (decision.timeoutMs > 0L) decision.timeoutMs else Decision.BACK_TO_NORMAL_TIMEOUT_MS
        val builder = base(AlertChannelId.NORMAL, decision.incidentId, null, decision.sims, AlertTapKind.BACK_TO_NORMAL)
            .setContentTitle(backToNormalTitle(content))
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setTimeoutAfter(timeout)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
        sink.notify(TAG, id, builder.build())
        refreshSummary(group)
        return PostResult.POSTED
    }

    /**
     * The common part of every alert: shape icon, tap target, group, privacy.
     *
     * @param verdict the verdict of the alert, or null for back to normal.
     */
    private fun base(
        channel: String,
        incidentId: IncidentId,
        verdict: Verdict?,
        sims: Set<SimSlot>,
        tap: AlertTapKind,
    ): Notification.Builder {
        val word = if (verdict == null) context.getString(R.string.alert_resolved_title) else verdictWord(verdict)
        val icon = VerdictShape.of(verdict).drawable
        val publicVersion = Notification.Builder(context, channel)
            .setSmallIcon(icon)
            .setContentTitle(context.getString(R.string.alert_post_public_title, word))
            .setLocalOnly(true)
            .build()
        return Notification.Builder(context, channel)
            .setSmallIcon(icon)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setGroup(groupOf(sims))
            .setContentIntent(AlertActions.pending(context, AlertActions.tap(tap, incidentId), incidentId))
    }

    private fun addAction(
        builder: Notification.Builder,
        verdict: Verdict,
        type: IncidentType,
        incidentId: IncidentId,
        sims: Set<SimSlot>,
        reasons: Collection<String>,
    ) {
        val button = AlertActions.buttons(verdict, type, incidentId, buttonSlot(sims), reasons).firstOrNull() ?: return
        val label = resolve(button.label) ?: return
        val intent = AlertActions.pending(context, button.target, incidentId)
        builder.addAction(Notification.Action.Builder(null, label, intent).build())
    }

    private fun verdictWord(verdict: Verdict): String = NotificationTexts.verdictWord(context, verdict)

    /**
     * The text of an alert: "SIM 1 · Cell 50117 · 14:01". A part that is not known or does not
     * resolve is left out. The time is the start of the incident, in 24-hour form.
     */
    private fun line(content: AlertContent): String = listOfNotNull(
        resolve(content.sim.text),
        content.cell?.let { resolve(it) },
        content.startEpochMs?.let { clock(it) },
    ).joinToString(SEPARATOR)

    /** "Threat · Encryption off". With no finding text, only the verdict word. */
    private fun title(verdict: Verdict, content: AlertContent): String {
        val word = verdictWord(verdict)
        val finding = resolve(content.title) ?: return word
        return context.getString(R.string.alert_post_title, word, finding)
    }

    /** "Back to normal · SIM 1". With no SIM text, only "Back to normal". */
    private fun backToNormalTitle(content: AlertContent): String {
        val word = context.getString(R.string.alert_resolved_title)
        val sim = resolve(content.sim.text) ?: return word
        return context.getString(R.string.alert_post_title, word, sim)
    }

    /** "Encryption off ended at 14:05." With no end time, "Encryption off ended." */
    private fun endedText(content: AlertContent): String {
        val finding = resolve(content.title) ?: return context.getString(R.string.alert_resolved_text)
        val end = content.endEpochMs
        return if (end == null) {
            context.getString(R.string.alert_post_ended, finding)
        } else {
            context.getString(R.string.alert_post_ended_at, finding, clock(end))
        }
    }

    private fun clock(epochMs: Long): String = NotificationTexts.clock(epochMs)

    private fun bigText(line: String, content: AlertContent): String {
        val summary = resolve(content.summary) ?: return line
        if (line.isEmpty()) return summary
        return context.getString(R.string.alert_post_big_text, line, summary)
    }

    /** "3 times, 14:02 to 14:31" in 24-hour form. */
    private fun foldText(count: Int, firstMs: Long, lastMs: Long): String {
        val first = clock(minOf(firstMs, lastMs))
        val last = clock(maxOf(firstMs, lastMs))
        return context.resources.getQuantityString(R.plurals.alert_post_fold, count, count, first, last)
    }

    /** Posts, replaces or removes the summary of [group] so that it shows only with two or more alerts. */
    private fun refreshSummary(group: String) {
        val children = sink.active().filter { it.tag == TAG && it.group == group && !it.summary }
        val summaryId = summaryId(group)
        if (children.size < MIN_SUMMARY_CHILDREN || !sink.canPost(AlertChannelId.WORTH)) {
            sink.cancel(SUMMARY_TAG, summaryId)
            return
        }
        val label = groupLabel(group)
        val count = context.resources.getQuantityString(R.plurals.alert_post_summary_count, children.size, children.size)
        val style = Notification.InboxStyle().setBigContentTitle(label)
        for (child in children.take(MAX_SUMMARY_LINES)) {
            val text = listOfNotNull(child.title, child.text).joinToString(SEPARATOR)
            if (text.isNotEmpty()) style.addLine(text)
        }
        val hidden = children.size - MAX_SUMMARY_LINES
        if (hidden > 0) {
            style.setSummaryText(context.resources.getQuantityString(R.plurals.alert_post_summary_more, hidden, hidden))
        }
        val publicVersion = Notification.Builder(context, AlertChannelId.WORTH)
            .setSmallIcon(R.drawable.nj_alert_small_icon)
            .setContentTitle(context.getString(R.string.alert_post_public_summary))
            .setContentText(count)
            .setLocalOnly(true)
            .build()
        val summary = Notification.Builder(context, AlertChannelId.WORTH)
            .setSmallIcon(R.drawable.nj_alert_small_icon)
            .setContentTitle(label)
            .setContentText(count)
            .setStyle(style)
            .setGroup(group)
            .setGroupSummary(true)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_CHILDREN)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setAutoCancel(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setContentIntent(
                AlertActions.pending(context, AlertActions.tap(AlertTapKind.DIGEST, IncidentId(0)), IncidentId(0)),
            )
            .build()
        sink.notify(SUMMARY_TAG, summaryId, summary)
    }

    private fun refreshAllSummaries() {
        val groups = sink.active()
            .filter { it.tag == TAG || it.tag == SUMMARY_TAG }
            .mapNotNullTo(LinkedHashSet()) { it.group }
        for (group in groups) refreshSummary(group)
    }

    private fun groupLabel(group: String): String {
        val slot = SINGLE_SLOTS.firstOrNull { AlertGroupKey.forSim(it) == group }
        return if (slot == null) {
            context.getString(R.string.alert_sim_device)
        } else {
            context.getString(R.string.alert_sim_one, (slot + 1).toString())
        }
    }

    @SuppressLint("DiscouragedApi")
    private fun resolve(ref: TextRef): String? {
        val id = context.resources.getIdentifier(ref.key, "string", context.packageName)
        if (id == 0) return null
        return try {
            if (ref.args.isEmpty()) context.getString(id) else context.getString(id, *ref.args.toTypedArray())
        } catch (e: RuntimeException) {
            // A missing resource or a bad format argument gives no text, never a crash.
            null
        }
    }

    private inline fun guarded(block: () -> PostResult): PostResult = try {
        block()
    } catch (e: RuntimeException) {
        // For example a SecurityException when the notification permission is missing.
        PostResult.FAILED
    }

    companion object {
        /** The tag of incident alerts. It is the tag of the incident notifier, so posts replace each other. */
        const val TAG: String = AlertNotifier.TAG

        /** The tag of the group summaries. */
        const val SUMMARY_TAG: String = "nj_incident_summary"

        /** A group shows its summary from this many alerts. */
        const val MIN_SUMMARY_CHILDREN: Int = 2

        /** The summary lists at most this many alerts, then "and n more". */
        const val MAX_SUMMARY_LINES: Int = 5

        private const val SEPARATOR = NotificationTexts.SEPARATOR

        // The SIM slots that have a group label of their own. Larger slots use the device label.
        private val SINGLE_SLOTS = 0..7

        /**
         * The group key of an alert on [sims]: the key of the SIM for one SIM, else the device key.
         * The device key also holds the alerts that name both SIMs.
         */
        fun groupOf(sims: Set<SimSlot>): String {
            val single = sims.singleOrNull()
            return if (single == null || single.isDevice) {
                AlertGroupKey.forSim(SimSlot.DEVICE.index)
            } else {
                AlertGroupKey.forSim(single.index)
            }
        }

        /** The SIM slot of the action button: the one SIM, or the device for both SIMs. */
        fun buttonSlot(sims: Set<SimSlot>): SimSlot = sims.singleOrNull() ?: SimSlot.DEVICE

        /** The notification ID of the summary of [group]. Stable for the same group. */
        fun summaryId(group: String): Int = group.hashCode()
    }
}

/** The tap target kind of an alert of [verdict]. */
private fun tapKindOf(verdict: Verdict): AlertTapKind = when (verdict) {
    Verdict.LIKELY_ATTACK -> AlertTapKind.LIKELY_ATTACK
    Verdict.WORTH_A_LOOK, Verdict.INFO -> AlertTapKind.WORTH_A_LOOK
}

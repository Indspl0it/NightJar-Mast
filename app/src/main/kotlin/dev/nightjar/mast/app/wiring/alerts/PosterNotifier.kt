package dev.nightjar.mast.app.wiring.alerts

import dev.nightjar.mast.alerts.channel.AlertChannelId
import dev.nightjar.mast.alerts.content.AlertContent
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.decide.SuppressedReason
import dev.nightjar.mast.alerts.post.AlertPoster
import dev.nightjar.mast.alerts.post.PostResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import kotlinx.coroutines.CancellationException

/**
 * The incident [Notifier] of the correlator, posted through the alerts module's [AlertPoster]
 * (verdict shape icon, one plain line with the SIM, SIM groups with a silent summary, a private
 * lock screen version).
 *
 * One notification per incident: the poster and [fallback] use the same tag and ID, so a post by
 * either replaces the other. Each call posts through one of them only.
 *
 * - [post] reads the incident for its content and SIM slots. A heads-up needs a Threat, a
 *   request that is not quiet. Every other alert is silent on the
 *   "suspicious" channel.
 * - An info request (only the safe-mode watchdog makes one), an incident that cannot be read, a
 *   content that cannot be built, or a post that the poster cannot make go to [fallback], so an
 *   alert is never lost.
 * - [resolve] replaces an alert that the poster posted in this process with "back to normal". When
 *   the incident cannot be read, the alert is removed, so no stale alert stays. Any other alert
 *   goes to [fallback], which resolves only the ones it posted.
 * - [cancel] removes the alert through both.
 * - No call throws, except cancellation: an alert never stops the incident pipeline.
 *
 * @param poster posts one decision ([AlertPoster.post]).
 * @param removePost removes the alert of an incident ([AlertPoster.cancel]).
 * @param incident reads an incident from the store, or null when it is not stored.
 * @param content builds the content of an incident at the given wall-clock time.
 */
internal class PosterNotifier(
    private val poster: (Decision, AlertContent, IncidentType) -> PostResult,
    private val removePost: (IncidentId) -> Unit,
    private val incident: suspend (IncidentId) -> Incident?,
    private val content: suspend (Incident, Long) -> AlertContent,
    private val fallback: Notifier,
    private val wallMs: () -> Long,
) : Notifier {

    private val lock = Any()

    /** The incidents with an alert of the poster, oldest first. Guarded by [lock]. */
    private val posted = LinkedHashSet<Long>()

    override suspend fun post(alert: AlertRequest) {
        if (alert.verdict == Verdict.INFO) return fallback.post(alert)
        val stored = read(alert.incidentId)
        val built = stored?.let { build(it) }
        if (stored == null || built == null) return fallback.post(alert)
        val headsUp = !alert.quiet && alert.verdict == Verdict.LIKELY_ATTACK
        val decision = Decision.Post(
            incidentId = alert.incidentId,
            kind = if (headsUp) NotificationKind.HEADS_UP else NotificationKind.SILENT,
            channel = if (headsUp) AlertChannelId.LIKELY else AlertChannelId.WORTH,
            verdict = alert.verdict,
            sims = stored.sims,
            reason = when {
                headsUp -> null
                alert.verdict == Verdict.LIKELY_ATTACK -> SuppressedReason.RATE_LIMIT
                else -> null
            },
            supersedesHeld = false,
        )
        when (postSafely(decision, built, stored.type)) {
            PostResult.POSTED -> remember(alert.incidentId)
            PostResult.FAILED, PostResult.CONTENT_MISMATCH -> fallback.post(alert)
            // A blocked channel shows nothing through either path.
            PostResult.BLOCKED, PostResult.NOTHING_TO_POST, PostResult.SKIPPED_INFO -> Unit
        }
    }

    override suspend fun resolve(incidentId: IncidentId) {
        if (!forget(incidentId)) return fallback.resolve(incidentId)
        val stored = read(incidentId)
        val built = stored?.let { build(it) }
        if (stored == null || built == null) {
            removeSafely(incidentId)
            return
        }
        val result = postSafely(Decision.BackToNormal(incidentId, stored.verdict, stored.sims), built, stored.type)
        if (result == PostResult.FAILED || result == PostResult.CONTENT_MISMATCH) removeSafely(incidentId)
    }

    override suspend fun cancel(incidentId: IncidentId) {
        forget(incidentId)
        removeSafely(incidentId)
        fallback.cancel(incidentId)
    }

    private fun remember(id: IncidentId) = synchronized(lock) {
        posted.remove(id.value)
        posted.add(id.value)
        while (posted.size > MAX_TRACKED) posted.remove(posted.first())
    }

    private fun forget(id: IncidentId): Boolean = synchronized(lock) { posted.remove(id.value) }

    private suspend fun read(id: IncidentId): Incident? = try {
        incident(id)?.takeIf { it.id == id }
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The incident of an alert cannot be read.", e)
        null
    }

    private suspend fun build(stored: Incident): AlertContent? = try {
        content(stored, wallMs().coerceAtLeast(0L))
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The content of an alert cannot be built.", e)
        null
    }

    private fun postSafely(decision: Decision, built: AlertContent, type: IncidentType): PostResult = try {
        poster(decision, built, type)
    } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
        NjLog.w(TAG, "The alert cannot be posted.", e)
        PostResult.FAILED
    }

    private fun removeSafely(id: IncidentId) {
        try {
            removePost(id)
        } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
            NjLog.w(TAG, "The alert cannot be removed.", e)
        }
    }

    companion object {
        private const val TAG: String = "PosterNotifier"

        /** The most incidents whose alert this process remembers. */
        const val MAX_TRACKED: Int = 256
    }
}

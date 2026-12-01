package dev.nightjar.mast.app.wiring.alerts

import android.util.AtomicFile
import dev.nightjar.mast.alerts.content.AlertContent
import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.decide.NotificationKind
import dev.nightjar.mast.alerts.mute.MuteLog
import dev.nightjar.mast.alerts.mute.MuteRecord
import dev.nightjar.mast.alerts.mute.MuteSource
import dev.nightjar.mast.alerts.pipeline.AlertPost
import dev.nightjar.mast.alerts.pipeline.AlertStateStore
import dev.nightjar.mast.alerts.pipeline.LoggedNotification
import dev.nightjar.mast.alerts.pipeline.NotificationLog
import dev.nightjar.mast.alerts.pipeline.NotificationLogRow
import dev.nightjar.mast.alerts.post.PostResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.MuteDao
import dev.nightjar.mast.store.api.MuteRow
import dev.nightjar.mast.store.api.NotificationLogDao
import dev.nightjar.mast.store.api.NotificationRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException

/** The `notifications` table of the store, for the alert pipeline. */
internal class StoreNotificationLog(private val dao: NotificationLogDao) : NotificationLog {

    override suspend fun insert(row: NotificationLogRow): Long = dao.insert(
        NotificationRow(
            tsMs = row.tsMs,
            incidentId = row.incidentId,
            simId = row.simId,
            kind = row.kind,
            channel = row.channel,
            verdict = row.verdict,
            suppressedReason = row.suppressedReason,
            deliveredMs = row.deliveredMs,
        ),
    )

    override suspend fun markDelivered(rowId: Long, deliveredMs: Long): Boolean = dao.markDelivered(rowId, deliveredMs)

    override suspend fun forIncident(incidentId: Long): List<LoggedNotification> =
        dao.forIncident(incidentId).map(::loggedOf)

    override suspend fun heldForDigest(limit: Int): List<LoggedNotification> = dao.heldForDigest(limit).map(::loggedOf)

    override suspend fun recordDigest(atMs: Long, delivered: Boolean, rowIds: List<Long>): Long =
        dao.recordDigest(atMs, delivered, rowIds)

    companion object {
        fun loggedOf(row: NotificationRow): LoggedNotification = LoggedNotification(
            id = row.id,
            row = NotificationLogRow(
                tsMs = row.tsMs,
                incidentId = row.incidentId,
                simId = row.simId,
                kind = row.kind,
                channel = row.channel,
                verdict = row.verdict,
                suppressedReason = row.suppressedReason,
                deliveredMs = row.deliveredMs,
            ),
            digestId = row.digestId,
        )
    }
}

/**
 * The `mutes` table of the store, for the mute repository.
 *
 * - A row with a source key that the app does not know keeps its mute and reads as a Settings
 *   mute: the user made it, and only its label is unknown.
 * - A row with a SIM value below -1 cannot name a slot. It is left out, so it never hides an alert,
 *   and the count of such rows is logged.
 */
internal class StoreMuteLog(private val dao: MuteDao) : MuteLog {

    override suspend fun insert(record: MuteRecord): Long = dao.insert(
        MuteRow(
            signalId = record.signalId,
            simId = record.sim?.index?.toLong(),
            mutedMs = record.mutedMs,
            untilMs = record.untilMs,
            source = record.source.key,
            unmutedMs = record.unmutedMs,
        ),
    )

    override suspend fun unmute(id: Long, unmutedMs: Long): Boolean = dao.unmute(id, unmutedMs)

    override fun observeAll(): Flow<List<MuteRecord>> = dao.observeAll().map { rows ->
        val records = rows.mapNotNull(::recordOf)
        val dropped = rows.size - records.size
        if (dropped > 0) NjLog.w(TAG, "Mute rows with no valid SIM slot were left out: $dropped")
        records
    }

    companion object {
        private const val TAG: String = "StoreMuteLog"

        fun recordOf(row: MuteRow): MuteRecord? {
            val sim = when (val value = row.simId) {
                null -> null
                in SIM_RANGE -> SimSlot(value.toInt())
                else -> return null
            }
            return MuteRecord(
                id = row.id,
                signalId = row.signalId,
                sim = sim,
                mutedMs = row.mutedMs,
                untilMs = row.untilMs,
                source = MuteSource.fromKey(row.source) ?: MuteSource.SETTINGS,
                unmutedMs = row.unmutedMs,
            )
        }

        private val SIM_RANGE = -1L..Int.MAX_VALUE.toLong()
    }
}

/**
 * Keeps the rate state text of the alert pipeline in one private file. The write replaces the
 * whole file in one step ([AtomicFile]), so a crash during a save leaves the old state. A missing
 * file reads as no saved state. A file over [MAX_BYTES] is not read: the pipeline then starts from
 * an empty state, which can allow one more heads-up and never hides an alert.
 */
internal class FileAlertStateStore(
    file: File,
    private val io: CoroutineDispatcher,
) : AlertStateStore {
    private val atomic = AtomicFile(file)

    override suspend fun load(): String? = withContext(io) {
        try {
            val bytes = atomic.baseFile.length()
            check(bytes <= MAX_BYTES) { "The saved alert state is too large: $bytes bytes." }
            String(atomic.readFully(), Charsets.UTF_8)
        } catch (_: FileNotFoundException) {
            null
        }
    }

    override suspend fun save(text: String) = withContext(io) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "The alert state is too large to save: ${bytes.size} bytes." }
        atomic.baseFile.parentFile?.mkdirs()
        val out = atomic.startWrite()
        try {
            out.write(bytes)
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
    }

    companion object {
        /** The largest state file that is read or written. */
        const val MAX_BYTES: Long = 1L shl 20
    }
}

/**
 * Shows one decision of the alert pipeline through the alerts module's poster.
 *
 * - The content is built from the incident at the time of the post.
 * - When the content cannot be built, or the poster fails, the incident notifier of the alerts
 *   module ([fallback]) shows the alert under the same tag and ID, so an alert is never lost and an
 *   incident never has two alerts. The result is then [PostResult.POSTED] when the fallback ran,
 *   and [PostResult.FAILED] when it threw too.
 * - A blocked channel shows nothing through either path.
 */
internal class PipelineAlertPost(
    private val poster: (Decision, AlertContent, IncidentType) -> PostResult,
    private val content: suspend (Incident, Long) -> AlertContent,
    private val fallback: Notifier,
    private val wallMs: () -> Long,
) : AlertPost {

    override suspend fun post(decision: Decision, incident: Incident): PostResult {
        val built = try {
            content(incident, wallMs().coerceAtLeast(0L))
        } catch (e: CancellationException) {
            throw e
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            NjLog.w(TAG, "The content of an alert cannot be built.", e)
            null
        }
        val result = if (built == null) {
            PostResult.FAILED
        } else {
            try {
                poster(decision, built, incident.type)
            } catch (@Suppress("TooGenericExceptionCaught") e: RuntimeException) {
                NjLog.w(TAG, "The alert cannot be posted.", e)
                PostResult.FAILED
            }
        }
        return when (result) {
            PostResult.FAILED, PostResult.CONTENT_MISMATCH -> fallBack(decision, incident)
            else -> result
        }
    }

    private suspend fun fallBack(decision: Decision, incident: Incident): PostResult = try {
        when (decision) {
            is Decision.BackToNormal -> fallback.resolve(decision.incidentId)
            is Decision.Post -> fallback.post(requestOf(decision.incidentId, incident, decision.kind != NotificationKind.HEADS_UP))
            is Decision.Update -> fallback.post(requestOf(decision.incidentId, incident, quiet = true))
            // The pipeline calls this port only for decisions that show something.
            else -> return PostResult.NOTHING_TO_POST
        }
        PostResult.POSTED
    } catch (e: CancellationException) {
        throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        NjLog.w(TAG, "The fallback alert cannot be posted.", e)
        PostResult.FAILED
    }

    private fun requestOf(id: IncidentId, incident: Incident, quiet: Boolean) = AlertRequest(
        incidentId = id,
        type = incident.type,
        verdict = incident.verdict,
        // One SIM names its slot. No SIM or several SIMs give the device value.
        sim = incident.sims.singleOrNull() ?: SimSlot.DEVICE,
        openedMs = incident.startEpochMs.coerceAtLeast(0L),
        quiet = quiet,
    )

    companion object {
        private const val TAG: String = "PipelineAlertPost"
    }
}

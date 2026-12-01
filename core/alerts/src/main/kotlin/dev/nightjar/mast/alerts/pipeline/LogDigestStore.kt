package dev.nightjar.mast.alerts.pipeline

import dev.nightjar.mast.alerts.digest.DigestStore
import dev.nightjar.mast.alerts.digest.HeldItem
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * The [DigestStore] of the morning digest, on the notification log.
 *
 * - [held] lists the rows that wait for the digest ([NotificationLog.heldForDigest]), at most
 *   [MAX_HELD]. A row without an incident is left out: the pipeline never writes one.
 * - An item is closed when its incident is closed now. The SIM slots come from the incident, or
 *   from the row when the incident cannot be read. An incident that cannot be read counts as open,
 *   so the digest lists it as "suspicious", never as "back to normal".
 * - A row with an unknown verdict code reads as "suspicious", the verdict that the digest holds.
 * - [markDigested] writes the digest row and the digest ID of each item in one store transaction.
 *
 * A failed log read or write throws, so the digest keeps the items for its next run.
 */
class LogDigestStore(
    private val log: NotificationLog,
    private val incidents: IncidentReader,
    private val readTimeoutMs: Long = AlertPipeline.DEFAULT_READ_TIMEOUT_MS,
) : DigestStore {
    init {
        require(readTimeoutMs > 0) { "The read timeout must be positive." }
    }

    override suspend fun held(): List<HeldItem> {
        val rows = log.heldForDigest(MAX_HELD).filter { AlertPipeline.isHeldForDigest(it) }
        val read = HashMap<Long, Incident?>()
        return rows.mapNotNull { logged ->
            val id = logged.row.incidentId ?: return@mapNotNull null
            val incident = if (read.containsKey(id)) read[id] else readIncident(IncidentId(id)).also { read[id] = it }
            HeldItem(
                rowId = logged.id,
                incidentId = IncidentId(id),
                verdict = logged.row.verdict?.let { Verdict.fromCode(it) } ?: Verdict.WORTH_A_LOOK,
                sims = incident?.sims ?: simsOf(logged.row.simId),
                closed = incident?.open == false,
                heldMs = logged.row.tsMs,
            )
        }.sortedWith(compareBy({ it.heldMs }, { it.rowId }))
    }

    override suspend fun markDigested(items: List<HeldItem>, atMs: Long, delivered: Boolean): Long =
        log.recordDigest(atMs, delivered, items.map { it.rowId }.distinct())

    /** The incident, or null when it is not stored or cannot be read now. */
    private suspend fun readIncident(id: IncidentId): Incident? = try {
        withTimeoutOrNull(readTimeoutMs) { incidents.incident(id).first() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    companion object {
        /** The most held rows one digest reads. */
        const val MAX_HELD: Int = 500

        /** The SIM slots of a `sim_id` value. Null (several SIMs) or a value out of range gives none. */
        internal fun simsOf(simId: Long?): Set<SimSlot> = when {
            simId == null -> emptySet()
            simId == -1L -> setOf(SimSlot.DEVICE)
            simId in 0L..Int.MAX_VALUE.toLong() -> setOf(SimSlot(simId.toInt()))
            else -> emptySet()
        }
    }
}

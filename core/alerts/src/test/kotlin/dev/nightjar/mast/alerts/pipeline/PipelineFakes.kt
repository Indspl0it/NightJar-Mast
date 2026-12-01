package dev.nightjar.mast.alerts.pipeline

import dev.nightjar.mast.alerts.decide.Decision
import dev.nightjar.mast.alerts.post.PostResult
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.read.IncidentReader
import dev.nightjar.mast.core.api.read.TimeSpan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import java.io.IOException

/** An in-memory `notifications` table. */
internal class FakeNotificationLog : NotificationLog {
    val rows = ArrayList<LoggedNotification>()
    var failInsert: Exception? = null
    private var nextId = 1L

    override suspend fun insert(row: NotificationLogRow): Long {
        failInsert?.let { throw it }
        val id = nextId++
        rows += LoggedNotification(id, row, digestId = null)
        return id
    }

    override suspend fun markDelivered(rowId: Long, deliveredMs: Long): Boolean {
        val i = rows.indexOfFirst { it.id == rowId }
        if (i < 0) return false
        rows[i] = rows[i].copy(row = rows[i].row.copy(deliveredMs = deliveredMs))
        return true
    }

    override suspend fun forIncident(incidentId: Long): List<LoggedNotification> =
        rows.filter { it.row.incidentId == incidentId }

    override suspend fun heldForDigest(limit: Int): List<LoggedNotification> =
        rows.filter { AlertPipeline.isHeldForDigest(it) }.take(limit)

    override suspend fun recordDigest(atMs: Long, delivered: Boolean, rowIds: List<Long>): Long {
        val id = nextId++
        val digest = NotificationLogRow(atMs, null, null, "digest", "nj_digest", null, null, if (delivered) atMs else null)
        rows += LoggedNotification(id, digest, digestId = id)
        rowIds.forEach { rowId ->
            val i = rows.indexOfFirst { it.id == rowId }
            if (i >= 0) rows[i] = rows[i].copy(digestId = id)
        }
        return id
    }

    fun kinds(): List<String> = rows.map { r -> r.row.suppressedReason?.let { "${r.row.kind}:$it" } ?: r.row.kind }
}

/** A saved rate state text. */
internal class FakeStateStore(var text: String? = null) : AlertStateStore {
    var failLoad = false
    var failSave = false
    var saves = 0

    override suspend fun load(): String? {
        if (failLoad) throw IOException("read failed")
        return text
    }

    override suspend fun save(text: String) {
        if (failSave) throw IOException("write failed")
        saves++
        this.text = text
    }
}

/** Incidents by ID. An ID in [failing] throws on read. */
internal class FakeIncidents : IncidentReader {
    val byId = HashMap<Long, Incident>()
    val failing = HashSet<Long>()

    override fun incident(id: IncidentId): Flow<Incident?> =
        if (id.value in failing) flow { throw IOException("store closed") } else flowOf(byId[id.value])

    override fun incidents(span: TimeSpan): Flow<List<Incident>> = flowOf(byId.values.toList())

    override fun recent(limit: Int): Flow<List<Incident>> = flowOf(byId.values.take(limit))
}

/** Records every decision it shows. Returns [result], or BLOCKED when [enabled] is false. */
internal class RecordingPost(private val enabled: () -> Boolean) : AlertPost {
    val shown = ArrayList<Decision>()
    var result: PostResult = PostResult.POSTED
    var fail: Exception? = null

    override suspend fun post(decision: Decision, incident: Incident): PostResult {
        fail?.let { throw it }
        shown += decision
        return if (enabled()) result else PostResult.BLOCKED
    }
}

package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.core.api.store.ArrivalStore
import dev.nightjar.mast.store.api.BatchingWriter
import dev.nightjar.mast.store.api.DownloadLogDao
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.JournalDao
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.PinDao
import javax.inject.Inject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow

/** Size limits of one collection. Each limit that is reached produces an export gap record. */
internal data class CollectLimits(
    /** Incidents a range selection may hold. */
    val maxIncidents: Int = 1_000,
    /** Findings over all selected incidents. */
    val maxFindings: Int = 20_000,
    /** Distinct evidence and pinned event ids over all selected incidents. */
    val maxExplicitEvents: Int = 100_000,
    /** Events read in one window query. */
    val eventPageSize: Int = 256,
    /** Events with the same millisecond that one window read may hold. More are skipped with a gap. */
    val maxEventsSameMs: Int = 10_000,
    /** Ids in one lookup by id. */
    val idChunk: Int = 500,
    /** Newest journal transactions scanned for transactions inside the windows. */
    val journalScan: Int = 2_000,
    /** Monitoring gaps, restarts or download rows copied for one selection, for each kind. */
    val maxRowsPerKind: Int = 100_000,
) {
    init {
        require(maxIncidents > 0 && maxFindings > 0 && maxExplicitEvents > 0) { "Limits are positive" }
        require(eventPageSize > 0 && maxEventsSameMs > 0 && idChunk > 0) { "Limits are positive" }
        require(journalScan > 0 && maxRowsPerKind > 0) { "Limits are positive" }
    }
}

/**
 * Collects the store rows of an export selection as [CollectedRecord]s, in time order.
 *
 * The output is a cold [Flow]. Each collection reads the store again. Order is by `ts`, then by
 * record type (incident, finding, event, gap, restart, journal, download, arrival), then by source and row id,
 * so the same store and selection always give the same sequence.
 *
 * Memory stays bounded. Events stream page by page. Only ids, timestamps and the selected incidents,
 * findings and journal rows stay in memory, and every list has a limit (see [CollectLimits]).
 *
 * Missing data is never written as zero. A selected incident or evidence event that the store no
 * longer holds, a journal transaction that an action names but the store no longer holds, and rows
 * skipped at a limit each produce a gap record with origin "export". Stored monitoring gaps inside
 * the windows produce gap records with origin "monitoring".
 *
 * The flow is cancellation safe: it holds no open resource between store calls and checks for
 * cancellation before each record. A store error ends the flow with that error, so a bundle is never
 * built from a partial read without the caller knowing.
 */
class RecordCollector internal constructor(
    private val eventDao: EventDao,
    private val pinDao: PinDao,
    private val incidentDao: IncidentDao,
    private val findingDao: FindingDao,
    private val journalDao: JournalDao,
    private val modemHealthDao: ModemHealthDao,
    private val downloadLogDao: DownloadLogDao,
    private val arrivalStore: ArrivalStore,
    private val batchingWriter: BatchingWriter,
    private val limits: CollectLimits,
) {
    @Inject
    constructor(
        eventDao: EventDao,
        pinDao: PinDao,
        incidentDao: IncidentDao,
        findingDao: FindingDao,
        journalDao: JournalDao,
        modemHealthDao: ModemHealthDao,
        downloadLogDao: DownloadLogDao,
        arrivalStore: ArrivalStore,
        batchingWriter: BatchingWriter,
    ) : this(
        eventDao, pinDao, incidentDao, findingDao, journalDao, modemHealthDao, downloadLogDao, arrivalStore,
        batchingWriter, CollectLimits(),
    )

    /**
     * The records of [selection].
     *
     * Queued writes are committed first, so events that arrived just before the export are included.
     *
     * @param requestedMs the time the user confirmed the export. It is the time of gap records that
     *   have no time of their own, such as a selected incident that no longer exists.
     */
    fun collect(selection: ExportSelection, requestedMs: Long): Flow<CollectedRecord> = flow {
        batchingWriter.flush()
        val plan = plan(selection, requestedMs)
        val sources = buildList<Source> {
            add(ListSource(plan.incidents))
            add(ListSource(plan.findings))
            add(WindowEventSource(plan.spans))
            add(ExplicitEventSource(plan.explicitEvents))
            add(ListSource(plan.gaps))
            add(MonitoringGapSource(plan.spans))
            add(RestartSource(plan.spans))
            add(ArrivalSource(plan.spans))
            add(ListSource(plan.journal))
            if (selection.includeDownloadLog) add(DownloadSource(plan.spans))
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            var best: Source? = null
            var bestItem: Item? = null
            for (source in sources) {
                val head = source.head() ?: continue
                if (bestItem == null || ITEM_ORDER.compare(head, bestItem) < 0) {
                    best = source
                    bestItem = head
                }
            }
            if (best == null || bestItem == null) break
            best.pop()
            emit(bestItem.record)
        }
    }

    // ---- Planning: everything except the event, gap, restart and download streams ----

    /** Every list is sorted in [ITEM_ORDER]. */
    private class Plan(
        val incidents: List<Item>,
        val findings: List<Item>,
        val journal: List<Item>,
        val gaps: List<Item>,
        val spans: SpanIndex,
        /** Evidence and pinned events outside every window, sorted by (ts, id). */
        val explicitEvents: List<EventKey>,
    )

    private data class EventKey(val tsMs: Long, val id: Long)

    /** Counts rows dropped at a limit and keeps the earliest time among them. */
    private class DropCounter {
        var count = 0L
            private set
        var firstMs = Long.MAX_VALUE
            private set

        fun add(tsMs: Long) {
            count++
            if (tsMs < firstMs) firstMs = tsMs
        }
    }

    private suspend fun plan(selection: ExportSelection, requestedMs: Long): Plan {
        val gaps = ArrayList<Item>()
        val windows = ArrayList<Window>()
        val incidents = selectIncidents(selection, requestedMs, windows, gaps)

        val incidentItems = ArrayList<Item>(incidents.size)
        val findingRows = ArrayList<Pair<FindingRow, List<Long>>>()
        val findingDrops = DropCounter()
        val requestedIds = LinkedHashSet<Long>()
        val explicitDrops = DropCounter()
        val pinnedByIncident = ArrayList<Pair<IncidentRow, List<Long>>>()
        // Journal txn id of each action, with the gap to write when the store no longer holds it.
        val linkedTxns = ArrayList<Pair<String, Item>>()

        fun request(eventId: Long, ownerTs: Long) {
            if (eventId in requestedIds) return
            if (requestedIds.size < limits.maxExplicitEvents) requestedIds += eventId else explicitDrops.add(ownerTs)
        }

        for (incident in incidents) {
            currentCoroutineContext().ensureActive()
            val simIds = incidentDao.simIds(incident.id)
            val actions = incidentDao.actions(incident.id)
            val data = RecordData.incident(incident, simIds, incidentDao.cells(incident.id), incidentDao.gates(incident.id), actions)
            incidentItems += Item(CollectedRecord(RecordType.INCIDENT, incident.openedMs, data), SOURCE_INCIDENTS, incident.id.toULong())
            if (selection is ExportSelection.Incidents) {
                windows += Window.ofIncident(incident, simIds)
                pinDao.pinsForIncident(incident.id).mapNotNullTo(windows) { Window.ofPin(it) }
            }
            for (action in actions) {
                val txn = action.journalTxn ?: continue
                linkedTxns += txn to exportGap(ExportGapCause.JOURNAL_UNAVAILABLE, ExportGapScope.JOURNAL, action.tsMs, action.id, 1)
            }
            val pinned = pinDao.pinnedEventIds(incident.id)
            pinned.forEach { request(it, incident.openedMs) }
            pinnedByIncident += incident to pinned

            for (finding in findingDao.findingsForIncident(incident.id)) {
                if (findingRows.size >= limits.maxFindings) {
                    findingDrops.add(finding.tsMs)
                    continue
                }
                val evidence = findingDao.evidence(finding.id).sortedBy { it.seq }.map { it.eventId }
                evidence.forEach { request(it, finding.tsMs) }
                findingRows += finding to evidence
            }
        }
        if (findingDrops.count > 0) {
            gaps += exportGap(ExportGapCause.EXPORT_LIMIT, ExportGapScope.FINDINGS, findingDrops.firstMs, null, findingDrops.count)
        }
        if (explicitDrops.count > 0) {
            gaps += exportGap(ExportGapCause.EXPORT_LIMIT, ExportGapScope.EVIDENCE, explicitDrops.firstMs, null, explicitDrops.count)
        }

        val spans = SpanIndex.of(windows)

        // Look up every requested event once. Keep only the ones no window covers: the window stream
        // writes the others.
        val foundIds = HashSet<Long>()
        val explicit = ArrayList<EventKey>()
        for (chunk in requestedIds.chunked(limits.idChunk)) {
            currentCoroutineContext().ensureActive()
            for (row in eventDao.eventsByIds(chunk)) {
                if (!foundIds.add(row.id)) continue
                if (!spans.covers(row.tsMs, row.simId)) explicit += EventKey(row.tsMs, row.id)
            }
        }
        explicit.sortWith(compareBy({ it.tsMs }, { it.id }))

        val findingItems = ArrayList<Item>(findingRows.size)
        for ((finding, evidence) in findingRows) {
            findingItems += Item(
                CollectedRecord(RecordType.FINDING, finding.tsMs, RecordData.finding(finding, evidence)),
                SOURCE_FINDINGS,
                finding.id.toULong(),
            )
            val missing = evidence.distinct().count { it in requestedIds && it !in foundIds }
            if (missing > 0) {
                gaps += exportGap(ExportGapCause.EVIDENCE_UNAVAILABLE, ExportGapScope.EVIDENCE, finding.tsMs, finding.id, missing.toLong())
            }
        }
        for ((incident, pinned) in pinnedByIncident) {
            val missing = pinned.distinct().count { it in requestedIds && it !in foundIds }
            if (missing > 0) {
                gaps += exportGap(
                    ExportGapCause.EVIDENCE_UNAVAILABLE, ExportGapScope.PINNED_EVENTS, incident.openedMs, incident.id, missing.toLong(),
                )
            }
        }

        val journal = journal(linkedTxns, spans, gaps)
        return Plan(
            incidents = incidentItems.sortedWith(ITEM_ORDER),
            findings = findingItems.sortedWith(ITEM_ORDER),
            journal = journal,
            gaps = gaps.sortedWith(ITEM_ORDER),
            spans = spans,
            explicitEvents = explicit,
        )
    }

    /** The incidents of the selection. A range adds its own window. Missing incidents add gaps. */
    private suspend fun selectIncidents(
        selection: ExportSelection,
        requestedMs: Long,
        windows: MutableList<Window>,
        gaps: MutableList<Item>,
    ): List<IncidentRow> = when (selection) {
        is ExportSelection.Incidents -> {
            val found = ArrayList<IncidentRow>()
            for (id in selection.incidentIds.sorted()) {
                val row = incidentDao.incident(id)
                if (row == null) {
                    gaps += exportGap(ExportGapCause.INCIDENT_UNAVAILABLE, ExportGapScope.INCIDENTS, requestedMs, id, 1)
                } else {
                    found += row
                }
            }
            found
        }
        is ExportSelection.Range -> {
            windows += Window(selection.fromMs, selection.toMs, null)
            val all = incidentDao.incidentsBetween(selection.fromMs, selection.toMs)
                .distinctBy { it.id }
                .sortedWith(compareBy({ it.openedMs }, { it.id }))
            if (all.size > limits.maxIncidents) {
                val dropped = all.size - limits.maxIncidents
                gaps += exportGap(
                    ExportGapCause.EXPORT_LIMIT, ExportGapScope.INCIDENTS, all[limits.maxIncidents].openedMs, null, dropped.toLong(),
                )
            }
            all.take(limits.maxIncidents)
        }
    }

    /**
     * Journal transactions of the selected actions, plus the transactions that began inside a span and
     * the transactions that revert an included one. The journal has no time query, so the newest
     * [CollectLimits.journalScan] transactions are scanned. When the scan may have missed older ones
     * inside the spans, a limit gap with an unknown count is added.
     */
    private suspend fun journal(linked: List<Pair<String, Item>>, spans: SpanIndex, gaps: MutableList<Item>): List<Item> {
        val rows = LinkedHashMap<String, JournalRow>()
        for ((txn, missingGap) in linked) {
            if (txn in rows) continue
            val row = journalDao.get(txn)
            if (row == null) gaps += missingGap else rows[txn] = row
        }
        val windowFrom = spans.fromMs
        val recent = if (windowFrom != null || rows.isNotEmpty()) journalDao.observeRecent(limits.journalScan).first() else emptyList()
        if (windowFrom != null) {
            for (row in recent) {
                if (spans.containsTime(row.begunMs)) rows.putIfAbsent(row.txnId, row)
            }
            val oldest = recent.lastOrNull()
            if (recent.size >= limits.journalScan && oldest != null && oldest.begunMs >= windowFrom) {
                gaps += exportGap(ExportGapCause.EXPORT_LIMIT, ExportGapScope.JOURNAL, windowFrom, null, null)
            }
        }
        // Reverts can chain. Repeat until no revert joins: each pass adds at least one row, so the
        // loop ends after at most recent.size passes.
        var added = true
        while (added) {
            added = false
            for (row in recent) {
                val original = row.revertOfTxn ?: continue
                if (original in rows && row.txnId !in rows) {
                    rows[row.txnId] = row
                    added = true
                }
            }
        }
        return rows.values
            .map { Item(CollectedRecord(RecordType.JOURNAL, it.begunMs, RecordData.journal(it)), SOURCE_JOURNAL, txnKey(it.txnId)) }
            .sortedWith(ITEM_ORDER)
    }

    // ---- Merge sources. Each source gives its items in ITEM_ORDER. ----

    /** One record with its merge keys. */
    private class Item(val record: CollectedRecord, val source: Int, val key: ULong)

    private abstract class Source {
        private val buffer = ArrayDeque<Item>()
        private var done = false

        /** The next item, loading more when the buffer is empty, or null when the source is done. */
        suspend fun head(): Item? {
            while (buffer.isEmpty() && !done) {
                if (!fill(buffer)) done = true
            }
            return buffer.firstOrNull()
        }

        fun pop() {
            buffer.removeFirst()
        }

        /** Adds the next items in merge order. Returns false when there are no more. */
        protected abstract suspend fun fill(out: ArrayDeque<Item>): Boolean
    }

    private class ListSource(private val items: List<Item>) : Source() {
        private var given = false

        override suspend fun fill(out: ArrayDeque<Item>): Boolean {
            if (given) return false
            given = true
            out.addAll(items)
            return items.isNotEmpty()
        }
    }

    /**
     * The events inside the spans, read page by page in (ts, id) order. A page that starts at the last
     * read millisecond skips the rows at that millisecond that were already read. Only events that a
     * window of the span covers are written: events of another SIM are outside the selection.
     */
    private inner class WindowEventSource(private val index: SpanIndex) : Source() {
        private var spanAt = 0
        private var cursorTs: Long? = null
        private var cursorId = 0L
        private var readAtCursor = 0

        override suspend fun fill(out: ArrayDeque<Item>): Boolean {
            val span = index.spans.getOrNull(spanAt) ?: return false
            val fromMs = cursorTs ?: span.fromMs
            val want = readAtCursor + limits.eventPageSize
            val rows = eventDao.eventsBetween(fromMs, span.toMs, limit = want)
            val fresh = rows.filter { isAfterCursor(it) }
            for (row in fresh) {
                if (span.covers(row.tsMs, row.simId)) out.addLast(eventItem(row, SOURCE_WINDOW_EVENTS))
            }
            val last = fresh.lastOrNull()
            when {
                rows.size < want -> nextSpan()
                // The page held only rows already read. This happens only when the store breaks its
                // order contract. Skip the millisecond so the read always moves on.
                last == null -> skipMillisecond(span, out, fromMs)
                else -> {
                    readAtCursor = if (last.tsMs == cursorTs) readAtCursor + fresh.size else fresh.count { it.tsMs == last.tsMs }
                    cursorTs = last.tsMs
                    cursorId = last.id
                    if (readAtCursor >= limits.maxEventsSameMs) skipMillisecond(span, out, last.tsMs)
                }
            }
            return true
        }

        private fun isAfterCursor(row: EventRow): Boolean {
            val ts = cursorTs ?: return true
            return row.tsMs > ts || (row.tsMs == ts && row.id > cursorId)
        }

        /** Stops reading at [ms] and writes a limit gap there. The number of skipped events is unknown. */
        private fun skipMillisecond(span: Span, out: ArrayDeque<Item>, ms: Long) {
            out.addLast(exportGap(ExportGapCause.EXPORT_LIMIT, ExportGapScope.EVENTS, ms, null, null, SOURCE_WINDOW_EVENTS))
            if (ms == Long.MAX_VALUE || ms + 1 >= span.toMs) {
                nextSpan()
            } else {
                cursorTs = ms + 1
                cursorId = 0L
                readAtCursor = 0
            }
        }

        private fun nextSpan() {
            spanAt++
            cursorTs = null
            cursorId = 0L
            readAtCursor = 0
        }
    }

    /**
     * Evidence and pinned events that no window covers, read by id in chunks in (ts, id) order.
     * An event deleted after planning, for example by retention, gives a gap.
     */
    private inner class ExplicitEventSource(private val keys: List<EventKey>) : Source() {
        private var at = 0

        override suspend fun fill(out: ArrayDeque<Item>): Boolean {
            if (at >= keys.size) return false
            val end = minOf(keys.size, at + limits.idChunk)
            val chunk = keys.subList(at, end)
            at = end
            val rows = eventDao.eventsByIds(chunk.map { it.id }).associateBy { it.id }
            val items = ArrayList<Item>(chunk.size + 1)
            val missing = DropCounter()
            for (key in chunk) {
                val row = rows[key.id]
                if (row == null) missing.add(key.tsMs) else items += eventItem(row, SOURCE_EXPLICIT_EVENTS)
            }
            if (missing.count > 0) {
                items += exportGap(
                    ExportGapCause.EVIDENCE_UNAVAILABLE, ExportGapScope.EVIDENCE, missing.firstMs, null, missing.count,
                    SOURCE_EXPLICIT_EVENTS,
                )
            }
            items.sortWith(ITEM_ORDER)
            out.addAll(items)
            return true
        }
    }

    /**
     * Rows of one kind read span by span, up to [CollectLimits.maxRowsPerKind]. At the limit the
     * source writes one limit gap with an unknown count and stops.
     */
    private abstract inner class SpanRowSource<T>(
        private val index: SpanIndex,
        private val scope: String,
        private val sourceId: Int,
    ) : Source() {
        private var spanAt = 0
        private var written = 0
        private var stopped = false

        /** The rows of [span], sorted by time, then id. */
        abstract suspend fun rows(span: Span): List<T>

        abstract fun tsOf(row: T): Long

        abstract fun item(row: T): Item

        /** True when the row overlaps the span before the current one, so it was written already. */
        open fun seenBefore(row: T, previous: Span?): Boolean = false

        override suspend fun fill(out: ArrayDeque<Item>): Boolean {
            if (stopped) return false
            val span = index.spans.getOrNull(spanAt) ?: return false
            val previous = index.spans.getOrNull(spanAt - 1)
            spanAt++
            for (row in rows(span)) {
                if (seenBefore(row, previous)) continue
                if (written >= limits.maxRowsPerKind) {
                    stopped = true
                    out.addLast(exportGap(ExportGapCause.EXPORT_LIMIT, scope, tsOf(row), null, null, sourceId))
                    break
                }
                written++
                out.addLast(item(row))
            }
            return true
        }
    }

    /**
     * Stored monitoring gaps that overlap a span. Spans are sorted and apart, so a gap that overlaps an
     * earlier span starts before that span ends.
     */
    private inner class MonitoringGapSource(index: SpanIndex) :
        SpanRowSource<MonitoringGapRow>(index, ExportGapScope.MONITORING_GAPS, SOURCE_MONITORING_GAPS) {
        override suspend fun rows(span: Span) =
            modemHealthDao.gaps(span.fromMs, span.toMs).sortedWith(compareBy({ it.startMs }, { it.id }))

        override fun tsOf(row: MonitoringGapRow) = row.startMs

        override fun seenBefore(row: MonitoringGapRow, previous: Span?) = previous != null && row.startMs < previous.toMs

        override fun item(row: MonitoringGapRow) =
            Item(CollectedRecord(RecordType.GAP, row.startMs, RecordData.monitoringGap(row)), SOURCE_MONITORING_GAPS, row.id.toULong())
    }

    private inner class RestartSource(index: SpanIndex) :
        SpanRowSource<ModemRestartRow>(index, ExportGapScope.RESTARTS, SOURCE_RESTARTS) {
        override suspend fun rows(span: Span) =
            modemHealthDao.restarts(span.fromMs, span.toMs).sortedWith(compareBy({ it.tsMs }, { it.id }))

        override fun tsOf(row: ModemRestartRow) = row.tsMs

        override fun item(row: ModemRestartRow) =
            Item(CollectedRecord(RecordType.RESTART, row.tsMs, RecordData.restart(row)), SOURCE_RESTARTS, row.id.toULong())
    }

    private inner class DownloadSource(index: SpanIndex) :
        SpanRowSource<DownloadRow>(index, ExportGapScope.DOWNLOADS, SOURCE_DOWNLOADS) {
        override suspend fun rows(span: Span) =
            downloadLogDao.between(span.fromMs, span.toMs).sortedWith(compareBy({ it.tsMs }, { it.id }))

        override fun tsOf(row: DownloadRow) = row.tsMs

        override fun item(row: DownloadRow) =
            Item(CollectedRecord(RecordType.DOWNLOAD, row.tsMs, RecordData.download(row)), SOURCE_DOWNLOADS, row.id.toULong())
    }

    /**
     * The arrivals inside a span. A record has no row id, so its order among arrivals of the same
     * millisecond is the order in which the store returns them (oldest first, then insertion order).
     */
    private inner class ArrivalSource(index: SpanIndex) :
        SpanRowSource<ArrivalRecord>(index, ExportGapScope.ARRIVALS, SOURCE_ARRIVALS) {
        private var ordinal = 0UL

        override suspend fun rows(span: Span) =
            arrivalStore.between(span.fromMs, span.toMs).sortedBy { it.atMs }

        override fun tsOf(row: ArrivalRecord) = row.atMs

        override fun item(row: ArrivalRecord) =
            Item(CollectedRecord(RecordType.ARRIVAL, row.atMs, RecordData.arrival(row)), SOURCE_ARRIVALS, ordinal++)
    }

    private fun eventItem(row: EventRow, source: Int) =
        Item(CollectedRecord(RecordType.EVENT, row.tsMs, RecordData.event(row)), source, row.id.toULong())

    private fun exportGap(
        cause: String,
        scope: String,
        startMs: Long,
        refId: Long?,
        count: Long?,
        source: Int = SOURCE_PLAN_GAPS,
    ): Item = Item(
        CollectedRecord(RecordType.GAP, startMs, RecordData.exportGap(cause, scope, startMs, refId, count)),
        source,
        refId?.toULong() ?: ULong.MAX_VALUE,
    )

    private companion object {
        const val SOURCE_INCIDENTS = 0
        const val SOURCE_FINDINGS = 1
        const val SOURCE_WINDOW_EVENTS = 2
        const val SOURCE_EXPLICIT_EVENTS = 3
        const val SOURCE_PLAN_GAPS = 4
        const val SOURCE_MONITORING_GAPS = 5
        const val SOURCE_RESTARTS = 6
        const val SOURCE_JOURNAL = 7
        const val SOURCE_DOWNLOADS = 8
        const val SOURCE_ARRIVALS = 9

        val TYPE_RANK: Map<String, Int> = listOf(
            RecordType.INCIDENT, RecordType.FINDING, RecordType.EVENT, RecordType.GAP,
            RecordType.RESTART, RecordType.JOURNAL, RecordType.DOWNLOAD, RecordType.ARRIVAL,
        ).withIndex().associate { (rank, type) -> type to rank }

        /**
         * Time, then record type, then source, then row id. Export gaps of one source at one time with
         * the same id fall back to their data text, so the order never depends on the store.
         */
        val ITEM_ORDER: Comparator<Item> = compareBy<Item>({ it.record.ts }, { TYPE_RANK.getValue(it.record.type) }, { it.source })
            .thenComparator { a, b -> a.key.compareTo(b.key) }
            .thenBy { if (it.record.type == RecordType.GAP) it.record.data.toString() else "" }

        /** The journal txn id is unsigned decimal text. Text that does not parse sorts last. */
        fun txnKey(text: String): ULong = text.toULongOrNull() ?: ULong.MAX_VALUE
    }
}

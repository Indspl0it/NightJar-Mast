package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.AnalyzerHistoryRow
import dev.nightjar.mast.store.api.AnalyzerStateRow
import dev.nightjar.mast.store.api.BackupRow
import dev.nightjar.mast.store.api.BaselineRow
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.CorpusResultRow
import dev.nightjar.mast.store.api.CorpusTraceRow
import dev.nightjar.mast.store.api.DataPackRow
import dev.nightjar.mast.store.api.DesiredStateRow
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.IncidentSimRow
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.MapRegionRow
import dev.nightjar.mast.store.api.ModemRateRollupRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.MuteRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.NotificationRow
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.PinnedEventRow
import dev.nightjar.mast.store.api.PolicyOverrideRow
import dev.nightjar.mast.store.api.PolicyStateRow
import dev.nightjar.mast.store.api.PolicyTriggerRow
import dev.nightjar.mast.store.api.RawFrameRow
import dev.nightjar.mast.store.api.RawSliceRow
import dev.nightjar.mast.store.api.ReplayRunRow
import dev.nightjar.mast.store.api.ResearchAuditRow
import dev.nightjar.mast.store.api.SchemaMetaRow
import dev.nightjar.mast.store.api.SibNeighbourListRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.TileBoxRow
import dev.nightjar.mast.store.api.TowerRow
import dev.nightjar.mast.store.api.TwoGPresenceRow
import dev.nightjar.mast.store.api.WifiFamiliarRow
import dev.nightjar.mast.store.api.WipeLogRow

/** Every table of the schema, in memory. Only [FakeDatabase] touches it, under its lock. */
internal class Tables {
    private val all = mutableListOf<Restorable>()

    private fun <T : Restorable> register(table: T): T = table.also { all += it }

    private fun <T : Any> ids(name: String, idOf: (T) -> Long, withId: (T, Long) -> T): IdTable<T> =
        register(IdTable(name, idOf, withId))

    private fun <K : Any, T : Any> keys(keyOf: (T) -> K): KeyTable<K, T> = register(KeyTable(keyOf))

    fun snapshot(): List<Any> = all.map { it.copyState() }

    fun restore(snapshot: List<Any>) {
        all.zip(snapshot).forEach { (table, state) -> table.restoreState(state) }
    }

    // Core, events, raw evidence.
    val schemaMeta = keys<String, SchemaMetaRow> { it.key }
    val sims = ids<SimRow>("sims", { it.id }) { r, id -> r.copy(id = id) }
    val events = ids<EventRow>("events", { it.id }) { r, id -> r.copy(id = id) }
    val rawFrames = ids<RawFrameRow>("raw_frames", { it.id }) { r, id -> r.copy(id = id) }
    val rawSlices = ids<RawSliceRow>("raw_slices", { it.id }) { r, id -> r.copy(id = id) }
    val pins = ids<PinRow>("pins", { it.id }) { r, id -> r.copy(id = id) }
    val pinnedEvents = keys<PinnedEventRow, PinnedEventRow> { it }

    // Incidents and findings.
    val incidents = ids<IncidentRow>("incidents", { it.id }) { r, id -> r.copy(id = id) }
    val incidentSims = keys<IncidentSimRow, IncidentSimRow> { it }
    val incidentCells = keys<IncidentCellRow, IncidentCellRow> { it }
    val incidentGates = keys<Pair<Long, String>, IncidentGateRow> { it.incidentId to it.gateId }
    val incidentActions = ids<IncidentActionRow>("incident_actions", { it.id }) { r, id -> r.copy(id = id) }
    val findings = ids<FindingRow>("findings", { it.id }) { r, id -> r.copy(id = id) }
    val findingEvidence = keys<Pair<Long, Long>, FindingEvidenceRow> { it.findingId to it.eventId }

    // Radio history.
    val cells = keys<String, CellRow> { it.cellKey }
    val cellSightings = ids<CellSightingRow>("cell_sightings", { it.id }) { r, id -> r.copy(id = id) }
    val cellSamples = ids<CellSampleRow>("cell_samples", { it.id }) { r, id -> r.copy(id = id) }
    val cellSampleRollups = keys<Pair<Long, Long>, CellSampleRollupRow> { it.simId to it.minuteMs }
    val neighbourReports = ids<NeighbourReportRow>("neighbour_reports", { it.id }) { r, id -> r.copy(id = id) }
    val sibNeighbourLists = ids<SibNeighbourListRow>("sib_neighbour_lists", { it.id }) { r, id -> r.copy(id = id) }
    val locationFixes = ids<LocationFixRow>("location_fixes", { it.id }) { r, id -> r.copy(id = id) }
    val modemRates = keys<Triple<Long, String, Long>, ModemRateRow> { Triple(it.tsMs, it.msgClass, it.simId) }
    val modemRateRollups =
        keys<Triple<Long, String, Long>, ModemRateRollupRow> { Triple(it.minuteMs, it.msgClass, it.simId) }
    val modemRestarts = ids<ModemRestartRow>("modem_restarts", { it.id }) { r, id -> r.copy(id = id) }
    val monitoringGaps = ids<MonitoringGapRow>("monitoring_gaps", { it.id }) { r, id -> r.copy(id = id) }
    val netTypeSpans = ids<NetTypeSpanRow>("net_type_spans", { it.id }) { r, id -> r.copy(id = id) }
    val twoGPresence = keys<Pair<String, String>, TwoGPresenceRow> { it.plmn to it.placeKey }
    val wifiFamiliar = keys<String, WifiFamiliarRow> { it.bssidHash }

    // Public data.
    val towers = ids<TowerRow>("towers", { it.id }) { r, id -> r.copy(id = id) }
    val dataPacks = ids<DataPackRow>("data_packs", { it.id }) { r, id -> r.copy(id = id) }
    val tileBoxes = ids<TileBoxRow>("tile_boxes", { it.id }) { r, id -> r.copy(id = id) }
    val mapRegions = keys<Pair<String, String>, MapRegionRow> { it.id to it.build }
    val downloads = ids<DownloadRow>("downloads", { it.id }) { r, id -> r.copy(id = id) }

    // Control state.
    val baselines = ids<BaselineRow>("baselines", { it.id }) { r, id -> r.copy(id = id) }
    val analyzerState = keys<Pair<String, Long>, AnalyzerStateRow> { it.analyzerId to it.simId }
    val analyzerHistory = keys<Pair<String, Long>, AnalyzerHistoryRow> { it.analyzerId to it.simSlot }
    val policyState = keys<Long, PolicyStateRow> { it.simId }
    val policyOverrides = keys<Pair<Long, String>, PolicyOverrideRow> { it.simId to it.featureId }
    val policyTriggers = ids<PolicyTriggerRow>("policy_triggers", { it.id }) { r, id -> r.copy(id = id) }
    val desiredState = keys<Pair<Long, String>, DesiredStateRow> { it.simId to it.featureId }
    val journal = keys<String, JournalRow> { it.txnId }
    val backups = ids<BackupRow>("backups", { it.id }) { r, id -> r.copy(id = id) }

    // Activity logs.
    val notifications = ids<NotificationRow>("notifications", { it.id }) { r, id -> r.copy(id = id) }
    val mutes = ids<MuteRow>("mutes", { it.id }) { r, id -> r.copy(id = id) }
    val exports = ids<ExportRow>("exports", { it.id }) { r, id -> r.copy(id = id) }
    val replayRuns = ids<ReplayRunRow>("replay_runs", { it.id }) { r, id -> r.copy(id = id) }
    val corpusTraces = ids<CorpusTraceRow>("corpus_traces", { it.id }) { r, id -> r.copy(id = id) }
    val corpusResults =
        keys<Triple<Long, String, Int>, CorpusResultRow> { Triple(it.runId, it.analyzerId, it.analyzerVersion) }
    val researchAudit = ids<ResearchAuditRow>("research_audit", { it.id }) { r, id -> r.copy(id = id) }
    val wipeLog = ids<WipeLogRow>("wipe_log", { it.id }) { r, id -> r.copy(id = id) }

    // Foreign-key checks. Each throws when a non-null reference has no parent row.

    fun checkSim(simId: Long?, table: String) =
        constraint(simId == null || simId in sims) { "$table.sim_id $simId has no sims row" }

    fun checkIncident(incidentId: Long?, table: String) =
        constraint(incidentId == null || incidentId in incidents) { "$table.incident_id $incidentId has no incident" }

    fun checkEvent(eventId: Long, table: String) =
        constraint(eventId in events) { "$table.event_id $eventId has no event" }

    fun checkFinding(findingId: Long?, table: String) =
        constraint(findingId == null || findingId in findings) { "$table.finding_id $findingId has no finding" }

    fun checkReplayRun(runId: Long?, table: String) =
        constraint(runId == null || runId in replayRuns) { "$table run id $runId has no replay run" }

    fun checkJournal(txnId: String?, table: String) =
        constraint(txnId == null || txnId in journal) { "$table journal txn $txnId has no journal row" }

    /** Deletes findings and everything that cascades from them. */
    fun deleteFindings(predicate: (FindingRow) -> Boolean) {
        val gone = findings.deleteWhere(predicate).toSet()
        if (gone.isEmpty()) return
        findingEvidence.deleteWhere { it.findingId in gone }
    }

    /** Deletes events and the pinned-event links that cascade from them. */
    fun deleteEvents(predicate: (EventRow) -> Boolean) {
        val gone = events.deleteWhere(predicate).toSet()
        pinnedEvents.deleteWhere { it.eventId in gone }
    }
}

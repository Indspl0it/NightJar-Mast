package dev.nightjar.mast.store.api.fake

import dev.nightjar.mast.store.api.CellDao
import dev.nightjar.mast.store.api.CellRow
import dev.nightjar.mast.store.api.CellSampleRollupRow
import dev.nightjar.mast.store.api.CellSampleRow
import dev.nightjar.mast.store.api.CellSightingRow
import dev.nightjar.mast.store.api.LocationDao
import dev.nightjar.mast.store.api.LocationFixRow
import dev.nightjar.mast.store.api.ModemHealthDao
import dev.nightjar.mast.store.api.ModemRateRollupRow
import dev.nightjar.mast.store.api.ModemRateRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.NeighbourReportRow
import dev.nightjar.mast.store.api.NetTypeSpanRow
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.SibNeighbourListRow
import dev.nightjar.mast.store.api.TwoGPresenceDao
import dev.nightjar.mast.store.api.TwoGPresenceRow
import dev.nightjar.mast.store.api.WifiFamiliarDao
import dev.nightjar.mast.store.api.WifiFamiliarRow
import kotlinx.coroutines.flow.Flow

// Batch inserts shared by the DAO fakes and the batching writer.

internal fun Tables.insertSightingsInto(rows: List<CellSightingRow>): List<Long> {
    rows.forEach { checkSim(it.simId, "cell_sightings") }
    return rows.map { cellSightings.insert(it) }
}

internal fun Tables.insertSamplesInto(rows: List<CellSampleRow>): List<Long> {
    rows.forEach { checkSim(it.simId, "cell_samples") }
    return rows.map { cellSamples.insert(it) }
}

internal fun Tables.insertNeighbourReportsInto(rows: List<NeighbourReportRow>): List<Long> {
    rows.forEach { checkSim(it.simId, "neighbour_reports") }
    return rows.map { neighbourReports.insert(it) }
}

internal fun Tables.insertSibListsInto(rows: List<SibNeighbourListRow>): List<Long> {
    rows.forEach { checkSim(it.simId, "sib_neighbour_lists") }
    return rows.map { sibNeighbourLists.insert(it) }
}

internal fun Tables.insertFixesInto(rows: List<LocationFixRow>): List<Long> = rows.map { locationFixes.insert(it) }

internal fun Tables.upsertRatesInto(rows: List<ModemRateRow>) = rows.forEach { modemRates.put(it) }

/** Spans of one SIM that overlap the range, ordered by start. Shared with the timeline read model. */
internal fun Tables.spansOverlapping(simId: Long?, fromMs: Long, toMs: Long): List<NetTypeSpanRow> =
    netTypeSpans.values()
        .filter { (simId == null || it.simId == simId) && overlaps(it.startMs, it.endMs, fromMs, toMs) }
        .sortedWith(compareBy({ it.startMs }, { it.id }))

/** Gaps that overlap the range, ordered by start. Shared with the timeline read model. */
internal fun Tables.gapsOverlapping(fromMs: Long, toMs: Long): List<MonitoringGapRow> =
    monitoringGaps.values().filter { overlaps(it.startMs, it.endMs, fromMs, toMs) }
        .sortedWith(compareBy({ it.startMs }, { it.id }))

/** Restarts in the range, ordered by time. Shared with the timeline read model. */
internal fun Tables.restartsBetween(fromMs: Long, toMs: Long): List<ModemRestartRow> =
    modemRestarts.values().filter { inRange(it.tsMs, fromMs, toMs) }.sortedWith(compareBy({ it.tsMs }, { it.id }))

/** Sightings of a cell in the range, ordered by time. Shared with the cell history read model. */
internal fun Tables.sightingsOf(cellKey: String, fromMs: Long, toMs: Long): List<CellSightingRow> =
    cellSightings.values().filter { it.cellKey == cellKey && inRange(it.tsMs, fromMs, toMs) }
        .sortedWith(compareBy({ it.tsMs }, { it.id }))

/** In-memory [CellDao]. */
class FakeCellDao(private val db: FakeDatabase = FakeDatabase()) : CellDao {
    override suspend fun upsertCell(row: CellRow) = db.write { cells.put(row) }

    override suspend fun cell(cellKey: String): CellRow? = db.read { cells[cellKey] }

    override fun observeCell(cellKey: String): Flow<CellRow?> = db.observe { cells[cellKey] }

    override suspend fun cellsSeenSince(sinceMs: Long): List<CellRow> = db.read {
        cells.values().filter { it.lastSeenMs >= sinceMs }
            .sortedWith(compareByDescending<CellRow> { it.lastSeenMs }.thenBy { it.cellKey })
    }

    override suspend fun cellsByPciArfcn(pci: Int, arfcn: Int): List<CellRow> =
        db.read { cells.values().filter { it.pci == pci && it.arfcn == arfcn }.sortedBy { it.cellKey } }

    override suspend fun cellsByArea(mcc: Int, mnc: Int, tacLac: Long): List<CellRow> = db.read {
        cells.values().filter { it.mcc == mcc && it.mnc == mnc && it.tacLac == tacLac }.sortedBy { it.cellKey }
    }

    override suspend fun insertSightings(rows: List<CellSightingRow>): List<Long> = db.write { insertSightingsInto(rows) }

    override suspend fun sightings(cellKey: String, fromMs: Long, toMs: Long): List<CellSightingRow> =
        db.read { sightingsOf(cellKey, fromMs, toMs) }
}

/** In-memory [SampleDao]. */
class FakeSampleDao(private val db: FakeDatabase = FakeDatabase()) : SampleDao {
    override suspend fun insertSamples(rows: List<CellSampleRow>): List<Long> = db.write { insertSamplesInto(rows) }

    override suspend fun samples(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRow> = db.read {
        cellSamples.values().filter { it.simId == simId && inRange(it.tsMs, fromMs, toMs) }
            .sortedWith(compareBy({ it.tsMs }, { it.id }))
    }

    override suspend fun upsertRollups(rows: List<CellSampleRollupRow>) = db.write {
        rows.forEach { checkSim(it.simId, "cell_sample_rollups") }
        rows.forEach { cellSampleRollups.put(it) }
    }

    override suspend fun rollups(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRollupRow> = db.read {
        cellSampleRollups.values().filter { it.simId == simId && inRange(it.minuteMs, fromMs, toMs) }
            .sortedBy { it.minuteMs }
    }

    override suspend fun insertNeighbourReports(rows: List<NeighbourReportRow>): List<Long> =
        db.write { insertNeighbourReportsInto(rows) }

    override suspend fun neighbourReports(simId: Long, fromMs: Long, toMs: Long): List<NeighbourReportRow> = db.read {
        neighbourReports.values().filter { it.simId == simId && inRange(it.tsMs, fromMs, toMs) }
            .sortedWith(compareBy({ it.tsMs }, { it.id }))
    }

    override suspend fun insertSibLists(rows: List<SibNeighbourListRow>): List<Long> = db.write { insertSibListsInto(rows) }

    override suspend fun latestSibList(servingCellKey: String): SibNeighbourListRow? = db.read {
        sibNeighbourLists.values().filter { it.servingCellKey == servingCellKey }
            .maxWithOrNull(compareBy({ it.tsMs }, { it.id }))
    }

    override suspend fun insertSpan(row: NetTypeSpanRow): Long = db.write {
        checkSim(row.simId, "net_type_spans")
        netTypeSpans.insert(row)
    }

    override suspend fun closeSpan(id: Long, endMs: Long): Boolean =
        db.write { netTypeSpans.update(id) { it.copy(endMs = endMs) } }

    override suspend fun openSpan(simId: Long): NetTypeSpanRow? = db.read {
        netTypeSpans.values().filter { it.simId == simId && it.endMs == null }
            .maxWithOrNull(compareBy({ it.startMs }, { it.id }))
    }

    override suspend fun spans(simId: Long, fromMs: Long, toMs: Long): List<NetTypeSpanRow> =
        db.read { spansOverlapping(simId, fromMs, toMs) }
}

/** In-memory [LocationDao]. */
class FakeLocationDao(private val db: FakeDatabase = FakeDatabase()) : LocationDao {
    private val byTime = compareBy<LocationFixRow>({ it.tsMs }, { it.id })

    override suspend fun insertFixes(rows: List<LocationFixRow>): List<Long> = db.write { insertFixesInto(rows) }

    override suspend fun fixes(fromMs: Long, toMs: Long): List<LocationFixRow> =
        db.read { locationFixes.values().filter { inRange(it.tsMs, fromMs, toMs) }.sortedWith(byTime) }

    override suspend fun latestFix(): LocationFixRow? = db.read { locationFixes.values().maxWithOrNull(byTime) }

    override fun observeLatestFix(): Flow<LocationFixRow?> = db.observe { locationFixes.values().maxWithOrNull(byTime) }
}

/** In-memory [ModemHealthDao]. */
class FakeModemHealthDao(private val db: FakeDatabase = FakeDatabase()) : ModemHealthDao {
    override suspend fun upsertRates(rows: List<ModemRateRow>) = db.write { upsertRatesInto(rows) }

    override suspend fun rates(fromMs: Long, toMs: Long, msgClass: String?): List<ModemRateRow> = db.read {
        modemRates.values().filter { inRange(it.tsMs, fromMs, toMs) && (msgClass == null || it.msgClass == msgClass) }
            .sortedWith(compareBy({ it.tsMs }, { it.msgClass }, { it.simId }))
    }

    override suspend fun upsertRateRollups(rows: List<ModemRateRollupRow>) = db.write {
        rows.forEach { modemRateRollups.put(it) }
    }

    override suspend fun rateRollups(fromMs: Long, toMs: Long, msgClass: String?): List<ModemRateRollupRow> = db.read {
        modemRateRollups.values()
            .filter { inRange(it.minuteMs, fromMs, toMs) && (msgClass == null || it.msgClass == msgClass) }
            .sortedWith(compareBy({ it.minuteMs }, { it.msgClass }, { it.simId }))
    }

    override suspend fun insertRestart(row: ModemRestartRow): Long = db.write { modemRestarts.insert(row) }

    override suspend fun restarts(fromMs: Long, toMs: Long): List<ModemRestartRow> =
        db.read { restartsBetween(fromMs, toMs) }

    override suspend fun insertGap(row: MonitoringGapRow): Long = db.write { monitoringGaps.insert(row) }

    override suspend fun closeGap(id: Long, endMs: Long): Boolean =
        db.write { monitoringGaps.update(id) { it.copy(endMs = endMs) } }

    override suspend fun openGaps(): List<MonitoringGapRow> = db.read {
        monitoringGaps.values().filter { it.endMs == null }.sortedWith(compareBy({ it.startMs }, { it.id }))
    }

    override suspend fun gaps(fromMs: Long, toMs: Long): List<MonitoringGapRow> = db.read { gapsOverlapping(fromMs, toMs) }
}

/** In-memory [TwoGPresenceDao]. */
class FakeTwoGPresenceDao(private val db: FakeDatabase = FakeDatabase()) : TwoGPresenceDao {
    override suspend fun upsert(row: TwoGPresenceRow) = db.write { twoGPresence.put(row) }

    override suspend fun get(plmn: String, placeKey: String): TwoGPresenceRow? = db.read { twoGPresence[plmn to placeKey] }

    override suspend fun forPlmn(plmn: String): List<TwoGPresenceRow> =
        db.read { twoGPresence.values().filter { it.plmn == plmn }.sortedBy { it.placeKey } }
}

/** In-memory [WifiFamiliarDao]. */
class FakeWifiFamiliarDao(private val db: FakeDatabase = FakeDatabase()) : WifiFamiliarDao {
    override suspend fun upsert(row: WifiFamiliarRow) = db.write { wifiFamiliar.put(row) }

    override suspend fun get(bssidHash: String): WifiFamiliarRow? = db.read { wifiFamiliar[bssidHash] }

    override suspend fun bySsid(ssidHash: String): List<WifiFamiliarRow> =
        db.read { wifiFamiliar.values().filter { it.ssidHash == ssidHash }.sortedBy { it.bssidHash } }

    override fun observeFamiliar(): Flow<List<WifiFamiliarRow>> =
        db.observe { wifiFamiliar.values().filter { it.familiar }.sortedBy { it.bssidHash } }

    override fun observeAll(): Flow<List<WifiFamiliarRow>> =
        db.observe { wifiFamiliar.values().sortedBy { it.bssidHash } }
}

package dev.nightjar.mast.store.api

import kotlinx.coroutines.flow.Flow

/** The cell aggregate and cell sightings. */
interface CellDao {
    /** Inserts the cell, or replaces the row with the same cell key. */
    suspend fun upsertCell(row: CellRow)

    suspend fun cell(cellKey: String): CellRow?

    /** The rows of [cellKeys], by cell key. A key with no row is not in the map. The default reads one by one. */
    suspend fun cellsByKeys(cellKeys: Collection<String>): Map<String, CellRow> {
        val out = LinkedHashMap<String, CellRow>()
        for (key in cellKeys.distinct()) cell(key)?.let { out[key] = it }
        return out
    }

    fun observeCell(cellKey: String): Flow<CellRow?>

    /** Cells with `lastSeenMs >= sinceMs`, most recently seen first. */
    suspend fun cellsSeenSince(sinceMs: Long): List<CellRow>

    /** Cells with this PCI and ARFCN, ordered by cell key. */
    suspend fun cellsByPciArfcn(pci: Int, arfcn: Int): List<CellRow>

    /** Cells in one tracking or location area, ordered by cell key. */
    suspend fun cellsByArea(mcc: Int, mnc: Int, tacLac: Long): List<CellRow>

    suspend fun insertSightings(rows: List<CellSightingRow>): List<Long>

    suspend fun sightings(cellKey: String, fromMs: Long, toMs: Long): List<CellSightingRow>

    /**
     * The number of distinct local calendar days on which the phone saw the cell, with or without a
     * position fix. The default counts the days of the stored sightings. A database keeps one row for
     * each cell and day, so the count stays after the sightings age out.
     */
    suspend fun seenDays(cellKey: String): Int {
        val zone = java.time.ZoneId.systemDefault()
        return sightings(cellKey, 0L, Long.MAX_VALUE)
            .map { java.time.Instant.ofEpochMilli(it.tsMs.coerceAtLeast(0L)).atZone(zone).toLocalDate() }
            .toSet()
            .size
    }

    /**
     * The [seenDays] of many cells, by cell key. A cell with no day is not in the map. A database
     * counts them all with one grouped statement; the default asks for each cell.
     */
    suspend fun seenDaysOf(cellKeys: Collection<String>): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        for (key in cellKeys.distinct()) {
            val days = seenDays(key)
            if (days > 0) out[key] = days
        }
        return out
    }
}

/** Serving-cell samples, rollups, neighbour lists and network-type spans. */
interface SampleDao {
    suspend fun insertSamples(rows: List<CellSampleRow>): List<Long>

    suspend fun samples(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRow>

    /**
     * The newest sample of the SIM with a time before [beforeMs], or null. A sample holds until the
     * next one, so this row is the value that is in force at [beforeMs]. The default reads the rows;
     * a database reads one row.
     */
    suspend fun lastSampleBefore(simId: Long, beforeMs: Long): CellSampleRow? =
        samples(simId, Long.MIN_VALUE, beforeMs).lastOrNull()

    /**
     * The samples of the SIM in `[fromMs, toMs)` whose network type, NR state or serving cell differs
     * from the sample before them; the first sample of the range is always in. The default reads the
     * rows and drops the repeats; a database drops them in SQL.
     */
    suspend fun changeSamples(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRow> {
        val out = ArrayList<CellSampleRow>()
        var last: CellSampleRow? = null
        for (row in samples(simId, fromMs, toMs)) {
            val before = last
            if (before == null || before.netType != row.netType || before.cellKey != row.cellKey ||
                before.nrState != row.nrState
            ) {
                out += row
            }
            last = row
        }
        return out
    }

    /** Inserts rollups, or replaces rows with the same (simId, minuteMs). */
    suspend fun upsertRollups(rows: List<CellSampleRollupRow>)

    /** Rollups with `minuteMs` in the range, ordered by minute. */
    suspend fun rollups(simId: Long, fromMs: Long, toMs: Long): List<CellSampleRollupRow>

    /**
     * The first sample (the lowest row id) of each serving cell of the SIM in `[fromMs, toMs)`,
     * oldest first, at most [limit]. The default reads the rows; a database groups in SQL.
     */
    suspend fun firstSamplesByCell(simId: Long, fromMs: Long, toMs: Long, limit: Int): List<CellSampleRow> {
        if (limit <= 0) return emptyList()
        val first = LinkedHashMap<String, CellSampleRow>()
        for (row in samples(simId, fromMs, toMs)) {
            val key = row.cellKey ?: continue
            if (key !in first) first[key] = row
        }
        return first.values.sortedBy { it.tsMs }.take(limit)
    }

    /**
     * The start of each [bucketMs] bucket in `[fromMs, toMs)` that holds a sample or a minute
     * rollup of the SIM, oldest first. The default reads the rows; a database answers it in SQL.
     */
    suspend fun activeBuckets(simId: Long, fromMs: Long, toMs: Long, bucketMs: Long): List<Long> {
        require(bucketMs > 0) { "A bucket must be longer than 0 ms: $bucketMs" }
        val starts = HashSet<Long>()
        for (row in samples(simId, fromMs, toMs)) starts += Math.floorDiv(row.tsMs, bucketMs) * bucketMs
        for (row in rollups(simId, fromMs, toMs)) starts += Math.floorDiv(row.minuteMs, bucketMs) * bucketMs
        return starts.sorted()
    }

    suspend fun insertNeighbourReports(rows: List<NeighbourReportRow>): List<Long>

    suspend fun neighbourReports(simId: Long, fromMs: Long, toMs: Long): List<NeighbourReportRow>

    suspend fun insertSibLists(rows: List<SibNeighbourListRow>): List<Long>

    /** The newest advertised-neighbour list of the serving cell, or null. */
    suspend fun latestSibList(servingCellKey: String): SibNeighbourListRow?

    /** Inserts a span. To keep one open span per SIM, close the previous one first. */
    suspend fun insertSpan(row: NetTypeSpanRow): Long

    /** Sets the end of a span. Returns false when no such span exists. */
    suspend fun closeSpan(id: Long, endMs: Long): Boolean

    /** The open span of the SIM (no end), or null. */
    suspend fun openSpan(simId: Long): NetTypeSpanRow?

    /** Spans of the SIM that overlap the range, ordered by start. */
    suspend fun spans(simId: Long, fromMs: Long, toMs: Long): List<NetTypeSpanRow>
}

/** Own location fixes. */
interface LocationDao {
    suspend fun insertFixes(rows: List<LocationFixRow>): List<Long>

    suspend fun fixes(fromMs: Long, toMs: Long): List<LocationFixRow>

    /** The fix with the highest `tsMs`, or null. */
    suspend fun latestFix(): LocationFixRow?

    fun observeLatestFix(): Flow<LocationFixRow?>
}

/** Modem message rates, restarts and monitoring gaps. */
interface ModemHealthDao {
    /** Inserts rates, or replaces rows with the same (tsMs, msgClass, simId). */
    suspend fun upsertRates(rows: List<ModemRateRow>)

    /** Rates in the range, optionally for one message class. */
    suspend fun rates(fromMs: Long, toMs: Long, msgClass: String? = null): List<ModemRateRow>

    /** Inserts rollups, or replaces rows with the same (minuteMs, msgClass, simId). */
    suspend fun upsertRateRollups(rows: List<ModemRateRollupRow>)

    suspend fun rateRollups(fromMs: Long, toMs: Long, msgClass: String? = null): List<ModemRateRollupRow>

    suspend fun insertRestart(row: ModemRestartRow): Long

    suspend fun restarts(fromMs: Long, toMs: Long): List<ModemRestartRow>

    /** Opens a gap. The row's `endMs` should be null. */
    suspend fun insertGap(row: MonitoringGapRow): Long

    /** Sets the end of a gap. Returns false when no such gap exists. */
    suspend fun closeGap(id: Long, endMs: Long): Boolean

    /** Gaps with no end, ordered by start. */
    suspend fun openGaps(): List<MonitoringGapRow>

    /** Gaps that overlap the range, ordered by start. */
    suspend fun gaps(fromMs: Long, toMs: Long): List<MonitoringGapRow>
}

/** Learned 2G presence per network and place. */
interface TwoGPresenceDao {
    /** Inserts the row, or replaces the row with the same (plmn, placeKey). */
    suspend fun upsert(row: TwoGPresenceRow)

    suspend fun get(plmn: String, placeKey: String): TwoGPresenceRow?

    /** Rows of the network, ordered by place key. */
    suspend fun forPlmn(plmn: String): List<TwoGPresenceRow>
}

/** Wi-Fi networks used on separate days. */
interface WifiFamiliarDao {
    /** Inserts the row, or replaces the row with the same BSSID hash. */
    suspend fun upsert(row: WifiFamiliarRow)

    suspend fun get(bssidHash: String): WifiFamiliarRow?

    /** Rows with this SSID hash, ordered by BSSID hash. */
    suspend fun bySsid(ssidHash: String): List<WifiFamiliarRow>

    /** Familiar networks (see [WifiFamiliarRow.familiar]), ordered by BSSID hash. */
    fun observeFamiliar(): Flow<List<WifiFamiliarRow>>

    /** Every kept network, familiar or not yet, ordered by BSSID hash. The Wi-Fi rules screen counts them. */
    fun observeAll(): Flow<List<WifiFamiliarRow>>
}

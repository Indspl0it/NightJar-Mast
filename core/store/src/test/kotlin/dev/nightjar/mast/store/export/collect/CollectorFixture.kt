package dev.nightjar.mast.store.export.collect

import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.DownloadRow
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.IncidentCellRow
import dev.nightjar.mast.store.api.IncidentGateRow
import dev.nightjar.mast.store.api.IncidentRow
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.PinReason
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.PinnedEventRow
import dev.nightjar.mast.store.api.SimRow
import dev.nightjar.mast.store.api.fake.FakeStore
import dev.nightjar.mast.store.export.chain.Jcs

/** Store rows for the collector tests. Every identifier is synthetic. */
internal object CollectorFixture {

    fun collector(store: FakeStore, limits: CollectLimits = CollectLimits()) = RecordCollector(
        eventDao = store.eventDao,
        pinDao = store.pinDao,
        incidentDao = store.incidentDao,
        findingDao = store.findingDao,
        journalDao = store.journalDao,
        modemHealthDao = store.modemHealthDao,
        downloadLogDao = store.downloadLogDao,
        arrivalStore = store.arrivalStore,
        batchingWriter = store.batchingWriter,
        limits = limits,
    )

    /** One record as a golden-file line: type, time and canonical data. */
    fun line(record: CollectedRecord): String = "${record.type} ${record.ts} ${Jcs.serialize(record.data)}"

    suspend fun sims(store: FakeStore) {
        store.eventDao.upsertSim(SimRow(id = 1, iccidHash = "hash-a", slot = 0, chipColor = "sim_a", firstSeenMs = 0, lastSeenMs = 0))
        store.eventDao.upsertSim(SimRow(id = 2, iccidHash = "hash-b", slot = 1, chipColor = "sim_b", firstSeenMs = 0, lastSeenMs = 0))
    }

    fun event(
        id: Long,
        seq: Long,
        tsMs: Long,
        simId: Long?,
        payload: ByteArray,
        elapsedNs: Long = 5_000_000_000L,
        rawRefs: ByteArray? = null,
        qdbRef: String? = null,
        cellKey: String? = "cell-a",
    ) = EventRow(
        id = id,
        bootId = "b1",
        source = 1,
        seq = seq,
        tsElapsedNs = elapsedNs,
        tsMs = tsMs,
        simId = simId,
        confidence = 2,
        backend = "qualcomm",
        type = 7,
        schemaVersion = 1,
        payload = Blob.of(payload),
        rawRefs = rawRefs?.let { Blob.of(it) },
        qdbRef = qdbRef,
        cellKey = cellKey,
    )

    fun incident(id: Long, openedMs: Long, lastMs: Long, closedMs: Long? = null) = IncidentRow(
        id = id,
        kind = "forced_2g",
        verdict = 2,
        verdictMax = 2,
        verdictPreGate = 2,
        state = if (closedMs == null) "open" else "closed",
        signatureHash = "sig-$id",
        primaryCellKey = "cell-a",
        openedMs = openedMs,
        lastMs = lastMs,
        closedMs = closedMs,
        ruleVersion = "1",
    )

    fun finding(id: Long, incidentId: Long, tsMs: Long, simId: Long? = 1) = FindingRow(
        id = id,
        incidentId = incidentId,
        analyzerId = "network_downgrade",
        analyzerVersion = 3,
        analyzerOrigin = "bundled",
        signalId = "downgrade_2g",
        severity = "high",
        strength = "strong",
        reasonKey = "forced_2g",
        simId = simId,
        cellKey = "cell-a",
        tsMs = tsMs,
        gatesEvaluated = """[{"gate":"attach_window","fired":true}]""",
    )

    fun journal(
        txn: String,
        begunMs: Long,
        committedMs: Long?,
        prev: ByteArray,
        new: ByteArray,
        readback: ByteArray?,
        trigger: String,
        revertOf: String? = null,
    ) = JournalRow(
        txnId = txn,
        featureId = "block_2g",
        actionId = "set_pref",
        mechanism = "framework",
        target = "preferred_network",
        simId = 1,
        prevValue = Blob.of(prev),
        newValue = Blob.of(new),
        readback = readback?.let { Blob.of(it) },
        state = "committed",
        trigger = trigger,
        revertOfTxn = revertOf,
        begunMs = begunMs,
        committedMs = committedMs,
    )

    /**
     * The golden store: one closed incident on SIM 1 with an all-SIM pin, one finding with an evidence
     * event that aged out, a pinned event outside every window, a journal transaction and its revert,
     * an unrelated transaction, monitoring gaps inside and outside the window, a restart and a download.
     */
    suspend fun seedGolden(store: FakeStore) {
        sims(store)
        store.incidentDao.insertIncident(incident(10, openedMs = 1_000_000, lastMs = 1_060_000, closedMs = 1_120_000))
        store.incidentDao.addSims(10, listOf(1))
        store.incidentDao.addCells(listOf(IncidentCellRow(10, "cell-a", "serving")))
        store.incidentDao.putGate(IncidentGateRow(10, "attach_window", 1_010_000))
        store.incidentDao.putGate(IncidentGateRow(10, "two_g_normal_here", 1_015_000, detail = "pk-77"))

        store.journalDao.begin(journal("77", 1_020_000, 1_020_500, byteArrayOf(0x0b), byteArrayOf(0x09), byteArrayOf(0x09), "preset"))
        store.journalDao.begin(journal("78", 5_000_000, 5_000_100, byteArrayOf(0x09), byteArrayOf(0x0b), null, "restore_all", "77"))
        store.journalDao.begin(journal("90", 9_000_000, 9_000_100, byteArrayOf(0x01), byteArrayOf(0x02), null, "preset"))
        store.incidentDao.insertAction(
            IncidentActionRow(
                id = 30, incidentId = 10, featureId = "block_2g", journalTxn = "77",
                initiatedBy = "policy", outcome = "applied", tsMs = 1_020_000,
            ),
        )

        store.eventDao.insertEvents(
            listOf(
                event(100, 1, 1_004_000, 1, byteArrayOf(0x01, 0x02)),
                event(101, 2, 1_004_500, 1, byteArrayOf(0xff.toByte()), elapsedNs = 5_500_000_000L, rawRefs = byteArrayOf(0x05), qdbRef = "q1"),
                event(102, 3, 1_050_000, 2, byteArrayOf(0x03), elapsedNs = 6_000_000_000L, cellKey = "cell-b"),
                event(103, 4, 800_000, 1, byteArrayOf(0x09)),
                event(104, 5, 1_100_000, 1, byteArrayOf(0x04), elapsedNs = 9_100_000_000_000_000L),
                event(105, 6, 2_000_000, 1, byteArrayOf(0x05), elapsedNs = 7_000_000_000L),
            ),
        )

        store.findingDao.insertFinding(finding(20, 10, 1_005_000))
        store.findingDao.insertEvidence(
            listOf(FindingEvidenceRow(20, 100, 0), FindingEvidenceRow(20, 101, 1), FindingEvidenceRow(20, 999, 2)),
        )

        store.pinDao.insertPin(
            PinRow(id = 40, incidentId = 10, fromMs = 900_000, toMs = 1_199_999, reason = PinReason.INCIDENT_WINDOW, createdMs = 1_200_000),
        )
        store.pinDao.insertPinnedEvents(listOf(PinnedEventRow(10, 105)))

        store.modemHealthDao.insertGap(MonitoringGapRow(id = 50, startMs = 950_000, endMs = 960_000, cause = "bridge_down"))
        store.modemHealthDao.insertGap(MonitoringGapRow(id = 51, startMs = 1_150_000, endMs = null, cause = "app_killed"))
        store.modemHealthDao.insertGap(MonitoringGapRow(id = 52, startMs = 3_000_000, endMs = 3_100_000, cause = "reboot"))
        store.modemHealthDao.insertRestart(ModemRestartRow(id = 60, tsMs = 1_070_000, reason = "ssr", ssrCount = 1, cellKey = "cell-a"))
        store.downloadLogDao.insert(
            DownloadRow(
                id = 70, tsMs = 1_080_000, jobId = "j1", purpose = "tiles", host = "tiles.example.org", path = "/tiles/12/2876/1820.pbf",
                bytesIn = 2048, status = 200, durationMs = 120, regionBox = "77.0,12.0,78.0,13.0",
            ),
        )
    }
}

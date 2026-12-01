package dev.nightjar.mast.store.export.collect

import app.cash.turbine.test
import dev.nightjar.mast.core.api.store.ArrivalRecord
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.EventRow
import dev.nightjar.mast.store.api.FindingEvidenceRow
import dev.nightjar.mast.store.api.IncidentActionRow
import dev.nightjar.mast.store.api.JournalDao
import dev.nightjar.mast.store.api.JournalRow
import dev.nightjar.mast.store.api.ModemRestartRow
import dev.nightjar.mast.store.api.MonitoringGapRow
import dev.nightjar.mast.store.api.PinReason
import dev.nightjar.mast.store.api.PinRow
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.fake.FakeStore
import dev.nightjar.mast.store.export.chain.JsonInt
import dev.nightjar.mast.store.export.chain.JsonNull
import dev.nightjar.mast.store.export.chain.JsonObject
import dev.nightjar.mast.store.export.chain.JsonString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

class RecordCollectorTest {

    private fun CollectedRecord.long(key: String): Long? = (data.fields[key] as? JsonInt)?.value

    private fun CollectedRecord.string(key: String): String? = (data.fields[key] as? JsonString)?.value

    private fun List<CollectedRecord>.eventIds(): List<Long> = filter { it.type == RecordType.EVENT }.map { it.long("id")!! }

    private fun List<CollectedRecord>.gaps(cause: String): List<CollectedRecord> =
        filter { it.type == RecordType.GAP && it.string("cause") == cause }

    // ---- Selection ----

    @Test
    fun selectionRejectsEmptyOrBadInput() {
        assertFailsWith<IllegalArgumentException> { ExportSelection.Incidents(emptySet()) }
        assertFailsWith<IllegalArgumentException> { ExportSelection.Incidents(setOf(0)) }
        assertFailsWith<IllegalArgumentException> { ExportSelection.Incidents(setOf(-4)) }
        assertFailsWith<IllegalArgumentException> {
            ExportSelection.Incidents((1L..ExportSelection.MAX_SELECTED_INCIDENTS + 1L).toSet())
        }
        assertFailsWith<IllegalArgumentException> { ExportSelection.Range(5, 5) }
        assertFailsWith<IllegalArgumentException> { ExportSelection.Range(6, 5) }
    }

    @Test
    fun recordRejectsUnknownOrWithdrawnType() {
        assertFailsWith<IllegalArgumentException> { CollectedRecord("note", 0, JsonObject()) }
        assertFailsWith<IllegalArgumentException> { CollectedRecord("suite_event", 0, JsonObject()) }
    }

    // ---- Order and scope ----

    @Test
    fun recordsComeInTimeOrder() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10, 11), includeDownloadLog = true), requestedMs = 1_300_000)
            .toList()

        assertEquals(records.map { it.ts }.sorted(), records.map { it.ts })
    }

    @Test
    fun downloadRowsAreLeftOutUnlessChosen() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 1_300_000)
            .toList()

        assertTrue(records.none { it.type == RecordType.DOWNLOAD })
        assertTrue(records.any { it.type == RecordType.RESTART })
    }

    @Test
    fun rangeSelectionTakesEventsInTheRangeAndOverlappingIncidents() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Range(1_000_000, 1_060_000), requestedMs = 1_300_000)
            .toList()

        assertEquals(listOf(10L), records.filter { it.type == RecordType.INCIDENT }.map { it.long("id") })
        // 100, 101 and 102 are inside the range. 104 is after it. The pinned event 105 is evidence.
        assertEquals(listOf(100L, 101L, 102L, 105L), records.eventIds())
        assertTrue(records.none { it.type == RecordType.GAP && it.string("origin") == GapOrigin.MONITORING })
    }

    @Test
    fun incidentLinkedToOneSimKeepsOnlyThatSimInItsSpan() = runTest {
        val store = FakeStore()
        CollectorFixture.sims(store)
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.incidentDao.addSims(10, listOf(1))
        store.eventDao.insertEvents(
            listOf(
                CollectorFixture.event(1, 1, 1_500, 1, byteArrayOf(1)),
                CollectorFixture.event(2, 2, 1_500, 2, byteArrayOf(2)),
                CollectorFixture.event(3, 3, 1_600, null, byteArrayOf(3)),
                CollectorFixture.event(4, 4, 2_000, 1, byteArrayOf(4)),
                CollectorFixture.event(5, 5, 2_001, 1, byteArrayOf(5)),
            ),
        )

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        // The incident window includes its last millisecond and ends one millisecond later.
        assertEquals(listOf(1L, 4L), records.eventIds())
    }

    @Test
    fun evidenceOfAnotherSimInsideTheSpanIsWrittenOnce() = runTest {
        val store = FakeStore()
        CollectorFixture.sims(store)
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.incidentDao.addSims(10, listOf(1))
        store.eventDao.insertEvents(listOf(CollectorFixture.event(7, 1, 1_500, 2, byteArrayOf(7))))
        store.findingDao.insertFinding(CollectorFixture.finding(20, 10, 1_500))
        store.findingDao.insertEvidence(listOf(FindingEvidenceRow(20, 7, 0)))

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        assertEquals(listOf(7L), records.eventIds())
    }

    // ---- Missing data is a gap, never a zero ----

    @Test
    fun agedOutEvidenceGivesGapWithCount() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 1_300_000)
            .toList()

        val gap = records.gaps(ExportGapCause.EVIDENCE_UNAVAILABLE).single()
        assertEquals(1_005_000L, gap.ts)
        assertEquals(20L, gap.long("ref_id"))
        assertEquals(1L, gap.long("count"))
        assertEquals(JsonNull, gap.data.fields["end_ms"])
    }

    @Test
    fun missingIncidentGivesGapAtRequestTime() = runTest {
        val store = FakeStore()

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(42)), requestedMs = 7_000)
            .toList()

        val gap = records.single()
        assertEquals(RecordType.GAP, gap.type)
        assertEquals(ExportGapCause.INCIDENT_UNAVAILABLE, gap.string("cause"))
        assertEquals(7_000L, gap.ts)
        assertEquals(42L, gap.long("ref_id"))
    }

    @Test
    fun emptyRangeGivesNoRecords() = runTest {
        val records = CollectorFixture.collector(FakeStore())
            .collect(ExportSelection.Range(0, 10_000, includeDownloadLog = true), requestedMs = 10_000)
            .toList()

        assertEquals(emptyList<CollectedRecord>(), records)
    }

    @Test
    fun arrivalsInsideTheWindowAreCollectedInTimeOrderWithTheirCountryCode() = runTest {
        val store = FakeStore()
        store.arrivalStore.add(ArrivalRecord(2_000, SimSlot(1), "525", null, "far_away", 95))
        store.arrivalStore.add(ArrivalRecord(1_000, SimSlot(0), "424", "AE", "new_country", 190))
        store.arrivalStore.add(ArrivalRecord(50_000, SimSlot(0), "404", "IN", "new_country", 60))

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Range(0, 10_000), requestedMs = 10_000)
            .toList()

        val arrivals = records.filter { it.type == RecordType.ARRIVAL }
        assertEquals(listOf(1_000L, 2_000L), arrivals.map { it.ts })
        assertEquals("424", arrivals[0].string("mcc"))
        assertEquals("AE", arrivals[0].string("place_name"))
        assertEquals(190L, arrivals[0].long("off_minutes"))
        assertEquals(0L, arrivals[0].long("sim_id"))
        assertEquals(JsonNull, arrivals[1].data.fields["place_name"])
        assertEquals("far_away", arrivals[1].string("reason"))
    }

    @Test
    fun openMonitoringGapHasNullEnd() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 1_300_000)
            .toList()

        val open = records.single { it.type == RecordType.GAP && it.long("id") == 51L }
        assertEquals(JsonNull, open.data.fields["end_ms"])
        assertEquals("app_killed", open.string("cause"))
    }

    @Test
    fun monitoringGapAcrossTwoSpansIsWrittenOnce() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 1_100))
        store.incidentDao.insertIncident(CollectorFixture.incident(11, openedMs = 5_000, lastMs = 5_100))
        store.modemHealthDao.insertGap(MonitoringGapRow(id = 9, startMs = 1_050, endMs = 5_050, cause = "bridge_down"))

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10, 11)), requestedMs = 9_000)
            .toList()

        assertEquals(1, records.count { it.type == RecordType.GAP && it.long("id") == 9L })
    }

    @Test
    fun eventDeletedAfterPlanningGivesEvidenceGap() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)
        // The first lookup by id sees every event. Later lookups see none, as if retention ran.
        var lookups = 0
        val eventDao = object : EventDao by store.eventDao {
            override suspend fun eventsByIds(ids: Collection<Long>): List<EventRow> =
                if (lookups++ == 0) store.eventDao.eventsByIds(ids) else emptyList()
        }
        val collector = RecordCollector(
            eventDao, store.pinDao, store.incidentDao, store.findingDao, store.journalDao, store.modemHealthDao,
            store.downloadLogDao, store.arrivalStore, store.batchingWriter, CollectLimits(),
        )

        val records = collector.collect(ExportSelection.Incidents(setOf(10)), requestedMs = 1_300_000).toList()

        assertTrue(105L !in records.eventIds())
        val late = records.gaps(ExportGapCause.EVIDENCE_UNAVAILABLE).single { it.ts == 2_000_000L }
        assertEquals(1L, late.long("count"))
        assertEquals(JsonNull, late.data.fields["ref_id"])
    }

    // ---- Paging and limits ----

    @Test
    fun eventsAtOneMillisecondAcrossPagesAreReadOnceEach() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.eventDao.insertEvents((1L..7L).map { CollectorFixture.event(it, it, 1_500, null, byteArrayOf(it.toByte())) })
        store.eventDao.insertEvents(listOf(CollectorFixture.event(8, 8, 1_600, null, byteArrayOf(8))))

        val records = CollectorFixture.collector(store, CollectLimits(eventPageSize = 2))
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        assertEquals((1L..8L).toList(), records.eventIds())
        assertTrue(records.none { it.type == RecordType.GAP })
    }

    @Test
    fun tooManyEventsAtOneMillisecondGiveLimitGap() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.eventDao.insertEvents((1L..5L).map { CollectorFixture.event(it, it, 1_500, null, byteArrayOf(it.toByte())) })
        store.eventDao.insertEvents(listOf(CollectorFixture.event(6, 6, 1_505, null, byteArrayOf(6))))

        val records = CollectorFixture.collector(store, CollectLimits(eventPageSize = 2, maxEventsSameMs = 3))
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        // Pages of 2: events 1 and 2, then 3 and 4. Four events at 1500 pass the limit of 3, so the rest
        // of that millisecond is skipped and a gap with an unknown count marks it.
        assertEquals(listOf(1L, 2L, 3L, 4L, 6L), records.eventIds())
        val gap = records.gaps(ExportGapCause.EXPORT_LIMIT).single()
        assertEquals(1_500L, gap.ts)
        assertEquals(ExportGapScope.EVENTS, gap.string("scope"))
        assertEquals(JsonNull, gap.data.fields["count"])
    }

    @Test
    fun explicitEventLimitGivesGapWithDroppedCount() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.eventDao.insertEvents((1L..3L).map { CollectorFixture.event(it, it, 10_000 + it, null, byteArrayOf(1)) })
        store.findingDao.insertFinding(CollectorFixture.finding(20, 10, 1_500, simId = null))
        store.findingDao.insertEvidence((1L..3L).map { FindingEvidenceRow(20, it, it.toInt()) })

        val records = CollectorFixture.collector(store, CollectLimits(maxExplicitEvents = 1))
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        assertEquals(listOf(1L), records.eventIds())
        val gap = records.gaps(ExportGapCause.EXPORT_LIMIT).single()
        assertEquals(ExportGapScope.EVIDENCE, gap.string("scope"))
        assertEquals(2L, gap.long("count"))
        // Events skipped at the limit are not reported as aged out.
        assertTrue(records.gaps(ExportGapCause.EVIDENCE_UNAVAILABLE).isEmpty())
    }

    @Test
    fun findingLimitGivesGapWithDroppedCount() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.findingDao.insertFinding(CollectorFixture.finding(20, 10, 1_200, simId = null))
        store.findingDao.insertFinding(CollectorFixture.finding(21, 10, 1_300, simId = null))

        val records = CollectorFixture.collector(store, CollectLimits(maxFindings = 1))
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        assertEquals(listOf(20L), records.filter { it.type == RecordType.FINDING }.map { it.long("id") })
        val gap = records.gaps(ExportGapCause.EXPORT_LIMIT).single()
        assertEquals(ExportGapScope.FINDINGS, gap.string("scope"))
        assertEquals(1_300L, gap.ts)
        assertEquals(1L, gap.long("count"))
    }

    @Test
    fun rowLimitPerKindGivesGap() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.modemHealthDao.insertRestart(ModemRestartRow(id = 1, tsMs = 1_100))
        store.modemHealthDao.insertRestart(ModemRestartRow(id = 2, tsMs = 1_200))

        val records = CollectorFixture.collector(store, CollectLimits(maxRowsPerKind = 1))
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        assertEquals(1, records.count { it.type == RecordType.RESTART })
        val gap = records.gaps(ExportGapCause.EXPORT_LIMIT).single()
        assertEquals(ExportGapScope.RESTARTS, gap.string("scope"))
        assertEquals(1_200L, gap.ts)
    }

    @Test
    fun damagedPinIsIgnored() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.pinDao.insertPin(PinRow(incidentId = 10, fromMs = 9_000, toMs = 8_000, reason = PinReason.USER, createdMs = 1))
        store.eventDao.insertEvents(listOf(CollectorFixture.event(1, 1, 8_500, null, byteArrayOf(1))))

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        assertTrue(records.eventIds().isEmpty())
    }

    // ---- Journal ----

    @Test
    fun linkedJournalTxnMissingFromStoreGivesGap() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)
        val journalDao = object : JournalDao by store.journalDao {
            override suspend fun get(txnId: String): JournalRow? = null
        }
        val collector = RecordCollector(
            store.eventDao, store.pinDao, store.incidentDao, store.findingDao, journalDao, store.modemHealthDao,
            store.downloadLogDao, store.arrivalStore, store.batchingWriter, CollectLimits(),
        )

        val records = collector.collect(ExportSelection.Incidents(setOf(10)), requestedMs = 1_300_000).toList()

        val gap = records.gaps(ExportGapCause.JOURNAL_UNAVAILABLE).single()
        assertEquals(1_020_000L, gap.ts)
        assertEquals(30L, gap.long("ref_id"))
        // The scan still finds the transaction inside the window and its revert.
        assertEquals(listOf("77", "78"), records.filter { it.type == RecordType.JOURNAL }.map { it.string("txn_id") })
    }

    @Test
    fun revertChainIsFollowed() = runTest {
        val store = FakeStore()
        CollectorFixture.seedGolden(store)
        store.journalDao.begin(
            CollectorFixture.journal("79", 6_000_000, 6_000_100, byteArrayOf(0x0b), byteArrayOf(0x09), null, "preset", "78"),
        )

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 1_300_000)
            .toList()

        assertEquals(listOf("77", "78", "79"), records.filter { it.type == RecordType.JOURNAL }.map { it.string("txn_id") })
    }

    @Test
    fun journalScanLimitGivesGapWithUnknownCount() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.journalDao.begin(CollectorFixture.journal("5", 1_100, null, byteArrayOf(1), byteArrayOf(2), null, "preset"))
        store.journalDao.begin(CollectorFixture.journal("6", 1_200, null, byteArrayOf(1), byteArrayOf(2), null, "preset"))
        store.incidentDao.insertAction(
            IncidentActionRow(incidentId = 10, featureId = "block_2g", journalTxn = "5", initiatedBy = "user", outcome = "applied", tsMs = 1_100),
        )

        val records = CollectorFixture.collector(store, CollectLimits(journalScan = 1))
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        assertEquals(listOf("5", "6"), records.filter { it.type == RecordType.JOURNAL }.map { it.string("txn_id") })
        val gap = records.gaps(ExportGapCause.EXPORT_LIMIT).single()
        assertEquals(ExportGapScope.JOURNAL, gap.string("scope"))
        assertEquals(JsonNull, gap.data.fields["count"])
    }

    // ---- Writer, cancellation ----

    @Test
    fun queuedWritesAreCommittedBeforeCollection() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.batchingWriter.offer(QueuedRow.Event(CollectorFixture.event(1, 1, 1_500, null, byteArrayOf(1))))

        val records = CollectorFixture.collector(store)
            .collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000)
            .toList()

        assertEquals(listOf(1L), records.eventIds())
    }

    @Test
    fun cancelledCollectionStopsReading() = runTest {
        val store = FakeStore()
        store.incidentDao.insertIncident(CollectorFixture.incident(10, openedMs = 1_000, lastMs = 2_000))
        store.eventDao.insertEvents((1L..10L).map { CollectorFixture.event(it, it, 1_000 + it, null, byteArrayOf(1)) })
        var pages = 0
        val eventDao = object : EventDao by store.eventDao {
            override suspend fun eventsBetween(fromMs: Long, toMs: Long, simId: Long?, types: Set<Int>?, limit: Int): List<EventRow> {
                pages++
                return store.eventDao.eventsBetween(fromMs, toMs, simId, types, limit)
            }
        }
        val collector = RecordCollector(
            eventDao, store.pinDao, store.incidentDao, store.findingDao, store.journalDao, store.modemHealthDao,
            store.downloadLogDao, store.arrivalStore, store.batchingWriter, CollectLimits(eventPageSize = 2),
        )

        collector.collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000).test {
            assertEquals(RecordType.INCIDENT, awaitItem().type)
            assertEquals(RecordType.EVENT, awaitItem().type)
            cancelAndIgnoreRemainingEvents()
        }
        pages = 0
        val partial = collector.collect(ExportSelection.Incidents(setOf(10)), requestedMs = 9_000).take(2).toList()

        assertEquals(listOf(RecordType.INCIDENT, RecordType.EVENT), partial.map { it.type })
        // The collection stopped after the first page of two events, not after all six pages.
        assertEquals(1, pages)
    }
}

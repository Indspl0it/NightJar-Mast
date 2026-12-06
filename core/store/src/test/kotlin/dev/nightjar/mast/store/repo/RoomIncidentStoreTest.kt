package dev.nightjar.mast.store.repo

import app.cash.turbine.test
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.store.api.CellKey
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The contract of the core:api fake incident store, run against the Room store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomIncidentStoreTest {
    private lateinit var db: NightJarDatabase
    private lateinit var clock: FixedRepoClock
    private lateinit var store: RoomIncidentStore
    private lateinit var journal: MapJournalStore

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        clock = FixedRepoClock()
        journal = MapJournalStore()
        store = RoomIncidentStore(db, clock, journal)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun newIncidentsGetIdsFromOneAndComeBackEqual() = runTest {
        db.addSim(slot = 0)
        val first = store.upsert(incident())
        val second = store.upsert(incident(startEpochMs = FixedRepoClock.WALL_MS - 50_000L))

        assertEquals(1L, first.value)
        assertEquals(2L, second.value)
        assertEquals(incident(id = 1L).asStored(), store.get(first))
    }

    @Test
    fun explicitIdIsKeptAndLaterNewIdsAreAboveIt() = runTest {
        assertEquals(40L, store.upsert(incident(id = 40L)).value)
        assertEquals(41L, store.upsert(incident()).value)
    }

    @Test
    fun negativeIdIsRejected() = runTest {
        assertFailsWith<IllegalArgumentException> { store.upsert(incident(id = -1L)) }
    }

    @Test
    fun upsertReplacesFieldsCellsGatesAndFindings() = runTest {
        val id = store.upsert(incident())
        val replaced = incident(id = id.value, open = false, verdict = Verdict.LIKELY_ATTACK).copy(
            cells = listOf(cell(9)),
            gatesApplied = setOf(GateId.ARRIVAL),
            signals = listOf(finding(signalKey = "other_signal")),
            sims = setOf(SimSlot(0)),
        )

        store.upsert(replaced)

        assertEquals(replaced, store.get(id))
    }

    @Test
    fun aGateThatStaysKeepsItsFiredTime() = runTest {
        val id = store.upsert(incident())
        val firstFired = db.incidentDao().gates(id.value).single().firedMs
        clock.wall += 5_000L

        store.upsert(incident(id = id.value, endEpochMs = FixedRepoClock.WALL_MS - 1_000L))

        assertEquals(firstFired, db.incidentDao().gates(id.value).single().firedMs)
    }

    @Test
    fun addFindingsSkipsFindingsTheIncidentHolds() = runTest {
        val id = store.upsert(incident())
        val extra = finding(signalKey = "second_signal", tsEpochMs = FixedRepoClock.WALL_MS - 20_000L)

        store.addFindings(id, listOf(finding(), extra, extra))

        assertEquals(listOf(finding(), extra), store.get(id)?.signals)
    }

    @Test
    fun aReloadedFindingKeepsItsSourceEventAndIsNotAddedTwice() = runTest {
        val triggered = finding(signalKey = "triggered_signal").copy(sourceEventSeq = 77L)
        val id = store.upsert(incident(signals = listOf(triggered)))

        assertEquals(77L, store.get(id)?.signals?.single()?.sourceEventSeq)

        store.addFindings(id, listOf(triggered))
        assertEquals(listOf(triggered), store.get(id)?.signals)
    }

    @Test
    fun addFindingsToAMissingIncidentDoesNothing() = runTest {
        store.addFindings(IncidentId(99L), listOf(finding()))

        assertNull(store.get(IncidentId(99L)))
        assertTrue(db.findingDao().findingsForIncident(99L).isEmpty())
    }

    @Test
    fun listIsNewestFirstInclusiveAndLimited() = runTest {
        val base = FixedRepoClock.WALL_MS - 100_000L
        val a = store.upsert(incident(startEpochMs = base, endEpochMs = base))
        val b = store.upsert(incident(startEpochMs = base + 10L, endEpochMs = base + 10L))
        val c = store.upsert(incident(startEpochMs = base + 10L, endEpochMs = base + 10L))
        store.upsert(incident(startEpochMs = base + 20L, endEpochMs = base + 20L))

        assertEquals(listOf(c, b, a), store.list(base, base + 10L, limit = 10).map { it.id })
        assertEquals(listOf(c), store.list(base, base + 10L, limit = 1).map { it.id })
        assertTrue(store.list(base + 10L, base, limit = 10).isEmpty())
        assertFailsWith<IllegalArgumentException> { store.list(base, base, limit = 0) }
    }

    @Test
    fun listAlertsLeavesOutInfoBeforeTheLimitAndLoadsTheFindings() = runTest {
        val base = FixedRepoClock.WALL_MS - 100_000L
        val alertOld = store.upsert(
            incident(startEpochMs = base, endEpochMs = base, signals = listOf(finding(signalKey = "old"))),
        )
        val alertNew = store.upsert(
            incident(startEpochMs = base + 10L, endEpochMs = base + 10L, signals = listOf(finding(signalKey = "new"))),
        )
        // Newer Info incidents must not push the alerts out of a window of two.
        store.upsert(incident(startEpochMs = base + 20L, endEpochMs = base + 20L, verdict = Verdict.INFO))
        store.upsert(incident(startEpochMs = base + 30L, endEpochMs = base + 30L, verdict = Verdict.INFO))

        val alerts = store.listAlerts(base, base + 100L, limit = 2)

        assertEquals(listOf(alertNew, alertOld), alerts.map { it.id })
        assertTrue(alerts.all { it.verdict != Verdict.INFO })
        assertEquals(listOf("new"), alerts.first().signals.map { it.signalKey })
        assertEquals(listOf(alertNew), store.listAlerts(base, base + 100L, limit = 1).map { it.id })
        assertTrue(store.listAlerts(base + 100L, base, limit = 5).isEmpty())
        assertFailsWith<IllegalArgumentException> { store.listAlerts(base, base, limit = 0) }
    }

    @Test
    fun listAlertSummariesLeavesOutInfoBeforeTheLimitAndLoadsNoFindings() = runTest {
        val base = FixedRepoClock.WALL_MS - 100_000L
        val alertOld = store.upsert(
            incident(startEpochMs = base, endEpochMs = base, signals = listOf(finding(signalKey = "old"))),
        )
        val alertNew = store.upsert(
            incident(startEpochMs = base + 10L, endEpochMs = base + 10L, signals = listOf(finding(signalKey = "new"))),
        )
        store.upsert(incident(startEpochMs = base + 20L, endEpochMs = base + 20L, verdict = Verdict.INFO))
        store.upsert(incident(startEpochMs = base + 30L, endEpochMs = base + 30L, verdict = Verdict.INFO))

        val alerts = store.listAlertSummaries(base, base + 100L, limit = 2)

        assertEquals(listOf(alertNew, alertOld), alerts.map { it.id })
        assertTrue(alerts.all { it.verdict != Verdict.INFO })
        assertTrue(alerts.all { it.signals.isEmpty() })
        assertEquals(listOf(alertNew), store.listAlertSummaries(base, base + 100L, limit = 1).map { it.id })
        assertTrue(store.listAlertSummaries(base + 100L, base, limit = 5).isEmpty())
        assertFailsWith<IllegalArgumentException> { store.listAlertSummaries(base, base, limit = 0) }
    }

    @Test
    fun aListLoadsEveryIncidentWithItsPartsLikeGet() = runTest {
        db.addSim(slot = 0)
        db.addJournalTxn(TxnId(5L).toText())
        val base = FixedRepoClock.WALL_MS - 100_000L
        val ids = (0 until 5).map { n ->
            val at = base + n * 100L
            store.upsert(
                incident(
                    startEpochMs = at,
                    endEpochMs = at,
                    signals = listOf(finding(signalKey = "signal_$n"), finding(signalKey = "extra_$n")),
                ).copy(actionsTaken = if (n == 2) listOf(TxnId(5L)) else emptyList()),
            )
        }

        val listed = store.list(base, base + 1_000L, limit = 10)

        assertEquals(ids.reversed(), listed.map { it.id })
        for (incident in listed) assertEquals(store.get(incident.id), incident)
        assertTrue(listed.all { it.signals.size == 2 })
        assertEquals(listOf(TxnId(5L)), listed.single { it.id == ids[2] }.actionsTaken)
    }

    @Test
    fun summariesLeaveOutTheFindingsAndKeepEveryOtherField() = runTest {
        db.addSim(slot = 0)
        val base = FixedRepoClock.WALL_MS - 100_000L
        store.upsert(incident(startEpochMs = base, endEpochMs = base))
        // Slot 1 has no SIM row: its slot comes back from the findings, also in a summary.
        store.upsert(
            incident(startEpochMs = base + 10L, endEpochMs = base + 10L, sims = setOf(SimSlot(1)), signals = listOf(finding(sim = SimSlot(1)))),
        )
        store.upsert(
            incident(startEpochMs = base + 20L, endEpochMs = base + 20L, sims = setOf(SimSlot.DEVICE), signals = listOf(finding(sim = SimSlot.DEVICE))),
        )

        val full = store.list(base, base + 1_000L, limit = 10)
        val summaries = store.listSummaries(base, base + 1_000L, limit = 10)

        assertEquals(3, full.size)
        assertEquals(full.map { it.copy(signals = emptyList()) }, summaries)
        assertEquals(setOf(SimSlot(1)), summaries.single { it.startEpochMs == base + 10L }.sims)
        assertTrue(store.listSummaries(base + 1_000L, base, limit = 10).isEmpty())
        assertFailsWith<IllegalArgumentException> { store.listSummaries(base, base, limit = 0) }
    }

    @Test
    fun aTypeFilterOfSummariesRunsBeforeTheLimit() = runTest {
        db.addSim(slot = 0)
        val base = FixedRepoClock.WALL_MS - 100_000L
        val rare = store.upsert(
            incident(startEpochMs = base, endEpochMs = base, signals = emptyList()).copy(type = IncidentType.SIM_COMMAND),
        )
        // Newer incidents of another type fill any limit that ran first.
        repeat(6) { n -> store.upsert(incident(startEpochMs = base + 10L + n, endEpochMs = base + 10L + n)) }

        val found = store.listSummariesOfType(IncidentType.SIM_COMMAND, base, base + 1_000L, limit = 2)

        assertEquals(listOf(rare), found.map { it.id })
        assertTrue(found.single().signals.isEmpty())
        assertEquals(setOf(SimSlot(0)), found.single().sims)
        assertTrue(store.listSummariesOfType(IncidentType.SIM_COMMAND, base + 1L, base + 1_000L, limit = 2).isEmpty())
        assertTrue(store.listSummariesOfType(IncidentType.SIM_COMMAND, base + 1_000L, base, limit = 2).isEmpty())
        assertFailsWith<IllegalArgumentException> { store.listSummariesOfType(IncidentType.SIM_COMMAND, base, base, limit = 0) }
    }

    @Test
    fun theIncidentsOfOneCellComeWithoutFindingsNewestFirstAndLimited() = runTest {
        db.addSim(slot = 0)
        val base = FixedRepoClock.WALL_MS - 100_000L
        val first = store.upsert(incident(startEpochMs = base, endEpochMs = base).copy(cells = listOf(cell(100), cell(7))))
        val second = store.upsert(incident(startEpochMs = base + 10L, endEpochMs = base + 10L).copy(cells = listOf(cell(100))))
        store.upsert(incident(startEpochMs = base + 20L, endEpochMs = base + 20L).copy(cells = listOf(cell(9))))
        val key = requireNotNull(CellKey.of(cell(100)))

        val found = store.incidentsForCell(key, limit = 10)

        assertEquals(listOf(second, first), found.map { it.id })
        assertTrue(found.all { it.signals.isEmpty() })
        assertEquals(listOf(second), store.incidentsForCell(key, limit = 1).map { it.id })
        assertTrue(store.incidentsForCell(requireNotNull(CellKey.of(cell(555))), limit = 10).isEmpty())
        assertFailsWith<IllegalArgumentException> { store.incidentsForCell(key, limit = 0) }
    }

    @Test
    fun getManyReadsTheIncidentsWithFindingsAndSkipsMissingIds() = runTest {
        db.addSim(slot = 0)
        val a = store.upsert(incident(signals = listOf(finding(signalKey = "one"))))
        val b = store.upsert(incident(startEpochMs = FixedRepoClock.WALL_MS - 50_000L, signals = listOf(finding(signalKey = "two"))))

        val many = store.getMany(listOf(a, b, IncidentId(999L), a)).associateBy { it.id }

        assertEquals(setOf(a, b), many.keys)
        assertEquals(store.get(a), many[a])
        assertEquals(listOf("two"), many.getValue(b).signals.map { it.signalKey })
        assertTrue(store.getMany(emptyList()).isEmpty())
    }

    @Test
    fun incidentRowsOpenedInARangeComeNewestFirstWithTheLimitAndTheCountInSql() = runTest {
        val base = FixedRepoClock.WALL_MS - 100_000L
        val ids = (0 until 5).map { n -> store.upsert(incident(startEpochMs = base + n * 10L, endEpochMs = base + n * 10L)) }

        val rows = db.incidentDao().incidentsOpenedBetween(base + 10L, base + 40L, limit = 2)

        // The range is half open: the incident that opened at base + 40 is out.
        assertEquals(listOf(ids[3].value, ids[2].value), rows.map { it.id })
        assertEquals(3, db.incidentDao().countOpenedBetween(base + 10L, base + 40L))
        assertEquals(0, db.incidentDao().countOpenedBetween(base + 40L, base + 10L))
        assertTrue(db.incidentDao().incidentsOpenedBetween(base, base + 100L, limit = 0).isEmpty())
    }

    @Test
    fun batchReadsTakeMoreIdsThanOneStatementCanBind() = runTest {
        val ids = (1L..2_000L).toList()

        assertTrue(db.incidentDao().incidentsByIds(ids).isEmpty())
        assertTrue(db.incidentDao().cellsFor(ids).isEmpty())
        assertTrue(db.incidentDao().gatesFor(ids).isEmpty())
        assertTrue(db.incidentDao().actionsFor(ids).isEmpty())
        assertTrue(db.incidentDao().simIdsFor(ids).isEmpty())
        assertTrue(db.findingDao().findingsForIncidents(ids).isEmpty())
        assertTrue(db.findingDao().evidenceForFindings(ids).isEmpty())
    }

    @Test
    fun reviewAndUserVerdictChangeOnlyExistingIncidents() = runTest {
        val id = store.upsert(incident())

        store.markReviewed(id)
        store.setUserVerdict(id, UserVerdict.FALSE_ALARM)
        store.markReviewed(IncidentId(77L))
        store.setUserVerdict(IncidentId(77L), UserVerdict.USEFUL)

        val stored = store.get(id)
        assertEquals(true, stored?.reviewed)
        assertEquals(UserVerdict.FALSE_ALARM, stored?.userVerdict)
        assertNull(store.get(IncidentId(77L)))

        store.setUserVerdict(id, UserVerdict.NONE)
        assertEquals(UserVerdict.NONE, store.get(id)?.userVerdict)
        assertNull(db.incidentDao().incident(id.value)?.userVerdictMs)
    }

    @Test
    fun observeOpenEmitsTheCurrentListThenEachChange() = runTest {
        val first = store.upsert(incident())

        store.observeOpen().test {
            assertEquals(listOf(first), awaitItem().map { it.id })

            val second = store.upsert(incident(startEpochMs = FixedRepoClock.WALL_MS - 50_000L))
            assertEquals(listOf(second, first), awaitItem().map { it.id })

            store.upsert(incident(id = first.value, open = false))
            assertEquals(listOf(second), awaitItem().map { it.id })

            store.addFindings(second, listOf(finding(signalKey = "late_signal")))
            assertEquals(2, awaitItem().single().signals.size)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun simWithoutRowComesBackFromItsFindings() = runTest {
        val id = store.upsert(incident(sims = setOf(SimSlot(1)), signals = listOf(finding(sim = SimSlot(1)))))

        assertEquals(setOf(SimSlot(1)), store.get(id)?.sims)
        assertTrue(db.incidentDao().simIds(id.value).isEmpty())
    }

    @Test
    fun linkedSimAndDeviceIncidentRoundTrip() = runTest {
        val simId = db.addSim(slot = 0)
        val linked = store.upsert(incident())
        val device = store.upsert(
            incident(sims = setOf(SimSlot.DEVICE), signals = listOf(finding(sim = SimSlot.DEVICE))),
        )

        assertEquals(listOf(simId), db.incidentDao().simIds(linked.value))
        assertEquals(setOf(SimSlot(0)), store.get(linked)?.sims)
        assertEquals(setOf(SimSlot.DEVICE), store.get(device)?.sims)
    }

    @Test
    fun actionsLinkOnlyJournalTransactionsAndStayAsHistory() = runTest {
        db.addJournalTxn(TxnId(5L).toText())
        val id = store.upsert(incident().copy(actionsTaken = listOf(TxnId(5L), TxnId(6L))))

        assertEquals(listOf(TxnId(5L)), store.get(id)?.actionsTaken)

        store.upsert(incident(id = id.value))
        assertEquals(listOf(TxnId(5L)), store.get(id)?.actionsTaken)
    }

    @Test
    fun actionValuesComeFromTheJournalRecordAndTheOutcomeIsRefreshed() = runTest {
        val committed = TxnId(5L)
        val openTxn = TxnId(6L)
        val noRecord = TxnId(7L)
        listOf(committed, openTxn, noRecord).forEach { db.addJournalTxn(it.toText()) }
        journal.records[committed] = journalRecord(committed, trigger = "override")
        journal.records[openTxn] = journalRecord(openTxn, state = JournalState.BEGUN, trigger = "trigger:9")

        val id = store.upsert(incident().copy(actionsTaken = listOf(committed, openTxn, noRecord)))

        val rows = db.incidentDao().actions(id.value).associateBy { it.journalTxn }
        val first = rows.getValue(committed.toText())
        assertEquals(
            listOf("block_2g", "user", "applied", "500"),
            listOf(first.featureId, first.initiatedBy, first.outcome, first.tsMs.toString()),
        )
        val open = rows.getValue(openTxn.toText())
        assertEquals(listOf("policy", "unknown"), listOf(open.initiatedBy, open.outcome))
        val missing = rows.getValue(noRecord.toText())
        assertEquals(
            listOf("unknown", "unknown", "unknown"),
            listOf(missing.featureId, missing.initiatedBy, missing.outcome),
        )

        journal.records[committed] = journalRecord(committed, state = JournalState.REVERTED, trigger = "override")
        journal.records[openTxn] = journalRecord(
            openTxn,
            state = JournalState.ABORTED,
            trigger = "trigger:9",
            abortReason = "emergency_veto",
        )
        store.upsert(store.get(id)!!)

        val after = db.incidentDao().actions(id.value).associateBy { it.journalTxn }
        assertEquals("reverted", after.getValue(committed.toText()).outcome)
        assertEquals("vetoed", after.getValue(openTxn.toText()).outcome)
        assertEquals(3, after.size)
    }

    @Test
    fun outcomeAndInitiatorMapOnlyWhatTheJournalTells() {
        val txn = TxnId(1L)
        assertEquals("failed", RoomIncidentStore.outcomeOf(journalRecord(txn, state = JournalState.FAILED)))
        assertEquals(
            "unknown",
            RoomIncidentStore.outcomeOf(journalRecord(txn, state = JournalState.ABORTED, abortReason = "busy")),
        )
        assertEquals("unknown", RoomIncidentStore.initiatedByOf(journalRecord(txn, trigger = "lockdown")))
        assertEquals("user", RoomIncidentStore.initiatedByOf(journalRecord(txn, trigger = "restore_all")))
        assertEquals("policy", RoomIncidentStore.initiatedByOf(journalRecord(txn, trigger = "preset")))
        assertEquals("policy", RoomIncidentStore.initiatedByOf(journalRecord(txn, trigger = "source:preset")))
        assertEquals("policy", RoomIncidentStore.initiatedByOf(journalRecord(txn, trigger = "source:overlay:incident:7:block_2g:0")))
        assertEquals("user", RoomIncidentStore.initiatedByOf(journalRecord(txn, trigger = "source:override")))
        assertEquals("user", RoomIncidentStore.initiatedByOf(journalRecord(txn, trigger = "user")))
        assertEquals("unknown", RoomIncidentStore.initiatedByOf(journalRecord(txn, trigger = "source:lockdown")))
    }

    @Test
    fun evidenceLinksOneEventRowForEachSequenceNumberNearestToTheFinding() = runTest {
        val at = FixedRepoClock.WALL_MS - 30_000L
        db.addEvent(seq = 30L, tsMs = at - 1_000L)
        val second = db.addEvent(seq = 31L, tsMs = at - 500L)
        val nearest = db.addEvent(seq = 30L, tsMs = at - 200L, source = 2)
        // Too old: outside the window.
        db.addEvent(seq = 30L, tsMs = at - RoomIncidentStore.EVIDENCE_LOOKBACK_MS - 1L, source = 3)

        val id = store.upsert(incident(signals = listOf(finding(tsEpochMs = at, evidenceSeqs = listOf(30L, 31L, 30L)))))

        val findingId = db.findingDao().findingsForIncident(id.value).single().id
        assertEquals(
            setOf(nearest, second),
            db.findingDao().evidence(findingId).map { it.eventId }.toSet(),
        )
        assertEquals(listOf(30L, 31L, 30L), store.get(id)?.signals?.single()?.evidenceSeqs)
    }

    @Test
    fun theTriggeringEventLinksOnItsSourceAndBackendNotOnTheNumberAlone() = runTest {
        val at = FixedRepoClock.WALL_MS - 30_000L
        val trigger = db.addEvent(seq = 40L, tsMs = at - 5_000L, source = 1, backend = "aosp")
        // Same number, nearer to the finding, from another source and from another backend.
        db.addEvent(seq = 40L, tsMs = at - 100L, source = 2, backend = "aosp")
        db.addEvent(seq = 40L, tsMs = at - 50L, source = 1, backend = "qualcomm")

        val id = store.upsert(
            incident(
                signals = listOf(
                    finding(
                        tsEpochMs = at,
                        evidenceSeqs = listOf(40L),
                        sourceEventSeq = 40L,
                        sourceEventSource = 1,
                        sourceEventBackend = "aosp",
                    ),
                ),
            ),
        )

        val findingId = db.findingDao().findingsForIncident(id.value).single().id
        assertEquals(listOf(trigger), db.findingDao().evidence(findingId).map { it.eventId })
    }

    @Test
    fun aTriggeringEventThatIsNotCommittedYetLinksNoEventOfAnotherSource() = runTest {
        val at = FixedRepoClock.WALL_MS - 30_000L
        db.addEvent(seq = 40L, tsMs = at - 100L, source = 2, backend = "aosp")

        val id = store.upsert(
            incident(
                signals = listOf(
                    finding(
                        tsEpochMs = at,
                        evidenceSeqs = listOf(40L),
                        sourceEventSeq = 40L,
                        sourceEventSource = 1,
                        sourceEventBackend = "aosp",
                    ),
                ),
            ),
        )

        val findingId = db.findingDao().findingsForIncident(id.value).single().id
        assertTrue(db.findingDao().evidence(findingId).isEmpty())
        assertEquals(listOf(40L), store.get(id)?.signals?.single()?.evidenceSeqs)
    }

    @Test
    fun evidenceOfASimFindingLinksOnlyEventsOfThatSimOrOfNoSim() = runTest {
        val at = FixedRepoClock.WALL_MS - 30_000L
        val sim0 = db.addSim(slot = 0)
        val sim1 = db.addSim(slot = 1)
        db.addEvent(seq = 50L, tsMs = at - 100L, source = 2, simId = sim1)
        val own = db.addEvent(seq = 50L, tsMs = at - 400L, source = 3, simId = sim0)
        db.addEvent(seq = 51L, tsMs = at - 100L, source = 2, simId = sim1)
        val deviceWide = db.addEvent(seq = 51L, tsMs = at - 300L, source = 3, simId = null)

        val id = store.upsert(incident(signals = listOf(finding(tsEpochMs = at, evidenceSeqs = listOf(50L, 51L)))))

        val findingId = db.findingDao().findingsForIncident(id.value).single().id
        assertEquals(setOf(own, deviceWide), db.findingDao().evidence(findingId).map { it.eventId }.toSet())
    }

    @Test
    fun evidenceOfADeviceFindingLinksOnlyEventsOfNoSim() = runTest {
        val at = FixedRepoClock.WALL_MS - 30_000L
        val sim0 = db.addSim(slot = 0)
        db.addEvent(seq = 60L, tsMs = at - 100L, source = 2, simId = sim0)
        val deviceWide = db.addEvent(seq = 60L, tsMs = at - 900L, source = 3, simId = null)

        val id = store.upsert(
            incident(
                sims = setOf(SimSlot.DEVICE),
                signals = listOf(finding(tsEpochMs = at, sim = SimSlot.DEVICE, evidenceSeqs = listOf(60L))),
            ),
        )

        val findingId = db.findingDao().findingsForIncident(id.value).single().id
        assertEquals(listOf(deviceWide), db.findingDao().evidence(findingId).map { it.eventId })
    }

    @Test
    fun aReplaceKeepsTheRowsOfUnchangedFindings() = runTest {
        val id = store.upsert(incident())
        val before = db.findingDao().findingsForIncident(id.value).single().id

        store.upsert(incident(id = id.value).copy(foldCount = 2))

        assertEquals(before, db.findingDao().findingsForIncident(id.value).single().id)
    }

    @Test
    fun endIsNeverBeforeStartWhenTheWallClockJumpedBack() = runTest {
        val start = FixedRepoClock.WALL_MS - 10_000L
        val id = store.upsert(
            incident(startEpochMs = start, endEpochMs = start).copy(endEpochMs = start - 5_000L),
        )

        val stored = store.get(id)
        assertEquals(stored?.startNs, stored?.endNs)
    }

    @Test
    fun verdictMaxKeepsTheHighestVerdict() = runTest {
        val id = store.upsert(incident(verdict = Verdict.LIKELY_ATTACK))
        store.upsert(incident(id = id.value, verdict = Verdict.INFO))

        assertEquals(Verdict.LIKELY_ATTACK.code, db.incidentDao().incident(id.value)?.verdictMax)
        assertEquals(Verdict.INFO, store.get(id)?.verdict)
    }
}

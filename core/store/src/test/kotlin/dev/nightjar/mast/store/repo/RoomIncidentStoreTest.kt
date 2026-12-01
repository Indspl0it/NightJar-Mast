package dev.nightjar.mast.store.repo

import app.cash.turbine.test
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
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
    fun evidenceLinksTheEventRowsOfEachSequenceNumberNearTheFinding() = runTest {
        val at = FixedRepoClock.WALL_MS - 30_000L
        val first = db.addEvent(seq = 30L, tsMs = at - 1_000L)
        val second = db.addEvent(seq = 31L, tsMs = at - 500L)
        val otherSource = db.addEvent(seq = 30L, tsMs = at - 200L, source = 2)
        db.addEvent(seq = 30L, tsMs = at - RoomIncidentStore.EVIDENCE_LOOKBACK_MS - 1L, source = 3)

        val id = store.upsert(incident(signals = listOf(finding(tsEpochMs = at, evidenceSeqs = listOf(30L, 31L, 30L)))))

        val findingId = db.findingDao().findingsForIncident(id.value).single().id
        assertEquals(
            setOf(first, second, otherSource),
            db.findingDao().evidence(findingId).map { it.eventId }.toSet(),
        )
        assertEquals(listOf(30L, 31L, 30L), store.get(id)?.signals?.single()?.evidenceSeqs)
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

package dev.nightjar.mast.store.activity

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import org.robolectric.RuntimeEnvironment
import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.Blob
import dev.nightjar.mast.store.api.CorpusResultRow
import dev.nightjar.mast.store.api.CorpusTraceRow
import dev.nightjar.mast.store.api.ExportRow
import dev.nightjar.mast.store.api.MuteRow
import dev.nightjar.mast.store.api.NotificationRow
import dev.nightjar.mast.store.api.ReplayRunRow
import dev.nightjar.mast.store.api.ReplayState
import dev.nightjar.mast.store.api.ResearchAuditRow
import dev.nightjar.mast.store.api.WipeLogRow
import dev.nightjar.mast.store.control.JournalEntity
import dev.nightjar.mast.store.incidents.IncidentEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The tables of the activity logs hold only what this test database lists: the tables of this
 * package plus the two parents that they point to (incidents and the journal).
 */
@Database(
    entities = [
        IncidentEntity::class,
        JournalEntity::class,
        NotificationEntity::class,
        MuteEntity::class,
        ExportEntity::class,
        ReplayRunEntity::class,
        CorpusTraceEntity::class,
        CorpusResultEntity::class,
        ResearchAuditEntity::class,
        WipeLogEntity::class,
    ],
    version = 1,
    exportSchema = false,
)
abstract class ActivityTestDatabase : RoomDatabase() {
    abstract fun notificationLogDao(): RoomNotificationLogDao
    abstract fun muteDao(): RoomMuteDao
    abstract fun exportLogDao(): RoomExportLogDao
    abstract fun replayDao(): RoomReplayDao
    abstract fun corpusDao(): RoomCorpusDao
    abstract fun researchAuditDao(): RoomResearchAuditDao
}

@RunWith(RobolectricTestRunner::class)
class ActivityDaoTest {
    private lateinit var db: ActivityTestDatabase

    @Before
    fun open() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, ActivityTestDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun close() {
        db.close()
    }

    private fun sql(statement: String) {
        val writable: SupportSQLiteDatabase = db.openHelper.writableDatabase
        writable.execSQL(statement)
    }

    private fun insertIncident(id: Long) = sql(
        "INSERT INTO incidents (id, kind, verdict, verdict_max, verdict_pre_gate, state, signature_hash, " +
            "opened_ms, last_ms, rule_version) VALUES ($id, 'info', 0, 0, 0, 'open', 'sig', 100, 100, 'v1')",
    )

    private fun insertJournal(txn: String) = sql(
        "INSERT INTO journal (txn_id, feature_id, action_id, mechanism, target, state, `trigger`, begun_ms) " +
            "VALUES ('$txn', 'feature', 'action', 'research', 'target', 'begun', 'research', 100)",
    )

    private fun notification(
        tsMs: Long,
        kind: String = "heads_up",
        simId: Long? = 1,
        incidentId: Long? = null,
        digestId: Long? = null,
    ) = NotificationRow(tsMs = tsMs, kind = kind, simId = simId, incidentId = incidentId, digestId = digestId)

    private fun held(tsMs: Long) = NotificationRow(tsMs = tsMs, kind = "suppressed", suppressedReason = "frequency")

    @Test
    fun heldForDigestGivesOnlyUndeliveredFrequencyHoldsOldestFirst() = runTest {
        val dao = db.notificationLogDao()
        val late = dao.insert(held(30))
        val early = dao.insert(held(10))
        val delivered = dao.insert(held(15))
        dao.markDelivered(delivered, 16)
        dao.insert(held(12).copy(digestId = 99))
        dao.insert(NotificationRow(tsMs = 11, kind = "suppressed", suppressedReason = "rate_limit"))
        dao.insert(notification(13))

        assertThat(dao.heldForDigest(10).map { it.id }).containsExactly(early, late).inOrder()
        assertThat(dao.heldForDigest(1).map { it.id }).containsExactly(early)
    }

    @Test
    fun recordDigestGroupsTheItemsUnderTheNewDigestRow() = runTest {
        val dao = db.notificationLogDao()
        val a = dao.insert(held(10))
        val b = dao.insert(held(20))

        val digest = dao.recordDigest(atMs = 100, delivered = true, rowIds = listOf(a, b, 9_999))

        val group = dao.forDigest(digest)
        assertThat(group.map { it.id }).containsExactly(a, b, digest).inOrder()
        val row = group.single { it.id == digest }
        assertThat(row.kind).isEqualTo("digest")
        assertThat(row.deliveredMs).isEqualTo(100L)
        assertThat(dao.heldForDigest(10)).isEmpty()

        val blocked = dao.recordDigest(atMs = 200, delivered = false, rowIds = emptyList())
        assertThat(dao.forDigest(blocked).single().deliveredMs).isNull()
    }

    @Test
    fun recordDigestTakesMoreItemsThanOneStatementBinds() = runTest {
        val dao = db.notificationLogDao()
        val ids = (1..1_200).map { dao.insert(held(it.toLong())) }
        val digest = dao.recordDigest(atMs = 5_000, delivered = true, rowIds = ids)
        assertThat(dao.forDigest(digest)).hasSize(1_201)
    }

    private fun replayRun(createdMs: Long, state: String = ReplayState.QUEUED) = ReplayRunRow(
        createdMs = createdMs,
        source = "corpus",
        analyzers = "[]",
        state = state,
    )

    // ----- notifications -----

    @Test
    fun notificationInsertAssignsIdsAndReadsBackEveryColumn() = runTest {
        val dao = db.notificationLogDao()
        insertIncident(7)
        val row = NotificationRow(
            tsMs = 500,
            incidentId = 7,
            simId = 1,
            kind = "suppressed",
            channel = "alerts",
            verdict = 2,
            suppressedReason = "rate_limit",
            digestId = 4,
            deliveredMs = 600,
        )
        val first = dao.insert(row)
        val second = dao.insert(notification(tsMs = 600))
        assertThat(second).isGreaterThan(first)
        assertThat(dao.between(0, 1_000).first()).isEqualTo(row.copy(id = first))
    }

    @Test
    fun markDeliveredSetsTimeAndReportsMissingRows() = runTest {
        val dao = db.notificationLogDao()
        val id = dao.insert(notification(tsMs = 100))
        assertThat(dao.markDelivered(id, 250)).isTrue()
        assertThat(dao.between(0, 1_000).single().deliveredMs).isEqualTo(250)
        assertThat(dao.markDelivered(id + 99, 250)).isFalse()
    }

    @Test
    fun countSinceCountsOneKindAndFiltersBySim() = runTest {
        val dao = db.notificationLogDao()
        dao.insert(notification(tsMs = 100, simId = 1))
        dao.insert(notification(tsMs = 200, simId = 1))
        dao.insert(notification(tsMs = 300, simId = 2))
        dao.insert(notification(tsMs = 300, simId = 1, kind = "silent"))
        assertThat(dao.countSince("heads_up", sinceMs = 150)).isEqualTo(2)
        assertThat(dao.countSince("heads_up", sinceMs = 150, simId = 1)).isEqualTo(1)
        assertThat(dao.countSince("heads_up", sinceMs = 0, simId = 2)).isEqualTo(1)
        assertThat(dao.countSince("heads_up", sinceMs = 301)).isEqualTo(0)
    }

    @Test
    fun notificationsAreFoundByIncidentDigestAndTimeRange() = runTest {
        val dao = db.notificationLogDao()
        insertIncident(7)
        val a = dao.insert(notification(tsMs = 300, incidentId = 7, digestId = 5))
        val b = dao.insert(notification(tsMs = 100, incidentId = 7))
        val c = dao.insert(notification(tsMs = 200, digestId = 5))
        assertThat(dao.forIncident(7).map { it.id }).containsExactly(b, a).inOrder()
        assertThat(dao.forDigest(5).map { it.id }).containsExactly(c, a).inOrder()
        assertThat(dao.between(100, 300).map { it.id }).containsExactly(b, c).inOrder()
    }

    @Test
    fun deletingAnIncidentKeepsItsNotificationsAndClearsTheLink() = runTest {
        val dao = db.notificationLogDao()
        insertIncident(7)
        val id = dao.insert(notification(tsMs = 100, incidentId = 7))
        sql("DELETE FROM incidents WHERE id = 7")
        assertThat(dao.between(0, 1_000).single()).isEqualTo(notification(tsMs = 100).copy(id = id))
    }

    // ----- mutes -----

    @Test
    fun activeAtListsOnlyMutesInForceOrderedByStartTime() = runTest {
        val dao = db.muteDao()
        val open = dao.insert(MuteRow(signalId = "a", mutedMs = 200, source = "incident"))
        val timed = dao.insert(MuteRow(signalId = "b", mutedMs = 100, untilMs = 500, source = "settings"))
        dao.insert(MuteRow(signalId = "c", mutedMs = 100, untilMs = 300, source = "settings"))
        dao.insert(MuteRow(signalId = "d", mutedMs = 900, source = "suggestion"))
        val unmuted = dao.insert(MuteRow(signalId = "e", mutedMs = 100, source = "incident"))
        assertThat(dao.unmute(unmuted, 250)).isTrue()
        assertThat(dao.activeAt(400).map { it.id }).containsExactly(timed, open).inOrder()
    }

    @Test
    fun unmuteReportsMissingMutesAndObserveAllIsNewestFirst() = runTest {
        val dao = db.muteDao()
        val old = dao.insert(MuteRow(signalId = "a", mutedMs = 100, source = "incident"))
        val new = dao.insert(MuteRow(signalId = "b", mutedMs = 200, simId = 2, source = "settings"))
        assertThat(dao.unmute(new + 99, 300)).isFalse()
        dao.observeAll().test {
            assertThat(awaitItem().map { it.id }).containsExactly(new, old).inOrder()
            dao.unmute(old, 400)
            assertThat(awaitItem().last().unmutedMs).isEqualTo(400)
        }
    }

    // ----- exports and wipes -----

    @Test
    fun exportsKeepEveryColumnAndObserveNewestFirst() = runTest {
        val dao = db.exportLogDao()
        val full = ExportRow(
            tsMs = 100,
            kind = "evidence",
            incidentIds = "[1,2]",
            fromMs = 10,
            toMs = 90,
            redaction = "unredacted",
            includesRaw = true,
            chainHead = "abc",
            fileSha256 = "f0",
            sizeBytes = 42,
        )
        val first = dao.insertExport(full)
        val second = dao.insertExport(
            ExportRow(tsMs = 200, kind = "developer", redaction = "default", fileSha256 = "f1", sizeBytes = 1),
        )
        dao.observeExports().test {
            val items = awaitItem()
            assertThat(items.map { it.id }).containsExactly(second, first).inOrder()
            assertThat(items.last()).isEqualTo(full.copy(id = first))
            assertThat(items.first().includesRaw).isFalse()
        }
    }

    @Test
    fun wipesAreListedNewestFirst() = runTest {
        val dao = db.exportLogDao()
        val old = dao.insertWipe(WipeLogRow(tsMs = 100, scope = "older_than:7"))
        val new = dao.insertWipe(WipeLogRow(tsMs = 200, scope = "all_history"))
        assertThat(dao.wipes().map { it.id }).containsExactly(new, old).inOrder()
        assertThat(dao.wipes().first().scope).isEqualTo("all_history")
    }

    // ----- replay runs -----

    @Test
    fun replayRunKeepsItsCheckpointBytes() = runTest {
        val dao = db.replayDao()
        val row = replayRun(createdMs = 100).copy(
            sourceRef = "range",
            checkpoint = Blob.of(byteArrayOf(1, 2, 3)),
            summary = "{}",
            finishedMs = 150,
        )
        val id = dao.insertRun(row)
        assertThat(dao.run(id)).isEqualTo(row.copy(id = id))
        assertThat(dao.run(id + 99)).isNull()
    }

    @Test
    fun updateRunReplacesTheRowAndReportsMissingRuns() = runTest {
        val dao = db.replayDao()
        val id = dao.insertRun(replayRun(createdMs = 100))
        val done = replayRun(createdMs = 100, state = ReplayState.COMPLETE).copy(id = id, finishedMs = 400)
        assertThat(dao.updateRun(done)).isTrue()
        assertThat(dao.run(id)).isEqualTo(done)
        assertThat(dao.updateRun(done.copy(id = id + 99))).isFalse()
    }

    @Test
    fun unfinishedListsQueuedAndRunningRunsOldestFirst() = runTest {
        val dao = db.replayDao()
        val running = dao.insertRun(replayRun(createdMs = 300, state = ReplayState.RUNNING))
        val queued = dao.insertRun(replayRun(createdMs = 200))
        dao.insertRun(replayRun(createdMs = 100, state = ReplayState.COMPLETE))
        dao.insertRun(replayRun(createdMs = 150, state = ReplayState.FAILED))
        dao.insertRun(replayRun(createdMs = 160, state = ReplayState.CANCELLED))
        assertThat(dao.unfinished().map { it.id }).containsExactly(queued, running).inOrder()
    }

    @Test
    fun observeRunAndObserveRunsFollowChanges() = runTest {
        val dao = db.replayDao()
        val old = dao.insertRun(replayRun(createdMs = 100))
        val new = dao.insertRun(replayRun(createdMs = 200))
        dao.observeRuns().test {
            assertThat(awaitItem().map { it.id }).containsExactly(new, old).inOrder()
        }
        dao.observeRun(old).test {
            assertThat(awaitItem()?.state).isEqualTo(ReplayState.QUEUED)
            dao.updateRun(checkNotNull(dao.run(old)).copy(state = ReplayState.RUNNING))
            assertThat(awaitItem()?.state).isEqualTo(ReplayState.RUNNING)
            dao.deleteRun(old)
            assertThat(awaitItem()).isNull()
        }
    }

    @Test
    fun deleteRunRemovesItsCorpusResultsAndKeepsOtherRuns() = runTest {
        val replay = db.replayDao()
        val corpus = db.corpusDao()
        val gone = replay.insertRun(replayRun(createdMs = 100))
        val kept = replay.insertRun(replayRun(createdMs = 200))
        corpus.upsertResults(listOf(result(gone, "a", 1), result(kept, "a", 1)))
        assertThat(replay.deleteRun(gone)).isTrue()
        assertThat(replay.deleteRun(gone)).isFalse()
        assertThat(corpus.results(gone)).isEmpty()
        assertThat(corpus.results(kept)).hasSize(1)
        assertThat(replay.run(kept)).isNotNull()
    }

    // ----- corpus -----

    private fun trace(sha: String, name: String = "trace") = CorpusTraceRow(
        name = name,
        origin = "srsran",
        fileName = "$name.pcap",
        sha256 = sha,
        labels = "[]",
        importedMs = 100,
    )

    private fun result(runId: Long, analyzer: String, version: Int, tp: Int = 1) = CorpusResultRow(
        runId = runId,
        analyzerId = analyzer,
        analyzerVersion = version,
        tp = tp,
        fp = 0,
        fn = 2,
        precision = 1.0,
        recall = 0.5,
    )

    @Test
    fun duplicateTraceHashIsIgnoredAndReturnsMinusOne() = runTest {
        val dao = db.corpusDao()
        val id = dao.insertTrace(trace("aa", name = "first"))
        assertThat(id).isGreaterThan(0)
        assertThat(dao.insertTrace(trace("aa", name = "second"))).isEqualTo(-1L)
        assertThat(dao.traceBySha256("aa")).isEqualTo(trace("aa", name = "first").copy(id = id))
        assertThat(dao.traceBySha256("missing")).isNull()
    }

    @Test
    fun tracesAreObservedByIdAndDeleted() = runTest {
        val dao = db.corpusDao()
        val a = dao.insertTrace(trace("aa"))
        val b = dao.insertTrace(trace("bb"))
        dao.observeTraces().test {
            assertThat(awaitItem().map { it.id }).containsExactly(a, b).inOrder()
            assertThat(dao.deleteTrace(a)).isTrue()
            assertThat(awaitItem().map { it.id }).containsExactly(b)
        }
        assertThat(dao.deleteTrace(a)).isFalse()
    }

    @Test
    fun upsertResultsReplacesTheSameKeyAndOrdersByAnalyzerThenVersion() = runTest {
        val replay = db.replayDao()
        val corpus = db.corpusDao()
        val run = replay.insertRun(replayRun(createdMs = 100))
        corpus.upsertResults(listOf(result(run, "b", 1), result(run, "a", 2), result(run, "a", 1)))
        corpus.upsertResults(listOf(result(run, "a", 2, tp = 9)))
        val rows = corpus.results(run)
        assertThat(rows.map { it.analyzerId to it.analyzerVersion })
            .containsExactly("a" to 1, "a" to 2, "b" to 1).inOrder()
        assertThat(rows[1].tp).isEqualTo(9)
        assertThat(rows[0].precision).isEqualTo(1.0)
        assertThat(rows[0].recall).isEqualTo(0.5)
    }

    @Test
    fun resultsKeepNullScores() = runTest {
        val replay = db.replayDao()
        val corpus = db.corpusDao()
        val run = replay.insertRun(replayRun(createdMs = 100))
        val unscored = result(run, "a", 1).copy(precision = null, recall = null)
        corpus.upsertResults(listOf(unscored))
        assertThat(corpus.results(run)).containsExactly(unscored)
    }

    // ----- research audit -----

    @Test
    fun auditEntriesKeepEveryColumnAndAreFoundByTimeRange() = runTest {
        val dao = db.researchAuditDao()
        insertJournal("txn-1")
        val write = ResearchAuditRow(
            tsMs = 300,
            tool = "nv_explorer",
            action = "write",
            target = "item",
            isWrite = true,
            journalTxn = "txn-1",
            result = "ok",
        )
        val read = ResearchAuditRow(tsMs = 100, tool = "probe", action = "read", isWrite = false)
        val writeId = dao.insert(write)
        val readId = dao.insert(read)
        assertThat(dao.between(0, 1_000)).containsExactly(read.copy(id = readId), write.copy(id = writeId)).inOrder()
        assertThat(dao.between(100, 300).map { it.id }).containsExactly(readId)
    }

    @Test
    fun observeRecentReturnsTheNewestEntriesFirst() = runTest {
        val dao = db.researchAuditDao()
        val ids = (1L..4L).map { dao.insert(ResearchAuditRow(tsMs = it * 100, tool = "probe", action = "read", isWrite = false)) }
        dao.observeRecent(2).test {
            assertThat(awaitItem().map { it.id }).containsExactly(ids[3], ids[2]).inOrder()
        }
    }
}

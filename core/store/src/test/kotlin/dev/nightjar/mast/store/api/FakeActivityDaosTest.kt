package dev.nightjar.mast.store.api

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.fake.FakeStore
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeActivityDaosTest {
    private val store = FakeStore()

    private fun replayRun(createdMs: Long, state: String) =
        ReplayRunRow(createdMs = createdMs, source = "corpus", analyzers = "[]", state = state)

    @Test
    fun notificationCountsFeedRateLimits() = runTest {
        val dao = store.notificationLogDao
        val simId = store.eventDao.upsertSim(sim())
        dao.insert(NotificationRow(tsMs = 10, simId = simId, kind = "incident"))
        val second = dao.insert(NotificationRow(tsMs = 20, kind = "incident", digestId = 7))
        dao.insert(NotificationRow(tsMs = 30, kind = "digest"))
        assertThat(dao.countSince("incident", sinceMs = 10)).isEqualTo(2)
        assertThat(dao.countSince("incident", sinceMs = 11)).isEqualTo(1)
        assertThat(dao.countSince("incident", sinceMs = 0, simId = simId)).isEqualTo(1)
        assertThat(dao.forDigest(7).map { it.id }).containsExactly(second)
        assertThat(dao.markDelivered(second, 25)).isTrue()
        assertThat(dao.markDelivered(99, 25)).isFalse()
        assertThat(dao.between(20, 30).single().deliveredMs).isEqualTo(25)
        assertFailsWith<IllegalArgumentException> {
            dao.insert(NotificationRow(tsMs = 1, incidentId = 99, kind = "incident"))
        }
    }

    @Test
    fun heldRowsGoIntoOneDigest() = runTest {
        val dao = store.notificationLogDao
        fun held(ts: Long) = NotificationRow(tsMs = ts, kind = "suppressed", suppressedReason = "frequency")
        val late = dao.insert(held(30))
        val early = dao.insert(held(10))
        dao.insert(NotificationRow(tsMs = 5, kind = "suppressed", suppressedReason = "muted"))
        assertThat(dao.heldForDigest(5).map { it.id }).containsExactly(early, late).inOrder()
        assertThat(dao.heldForDigest(1).map { it.id }).containsExactly(early)
        assertFailsWith<IllegalArgumentException> { dao.heldForDigest(0) }

        val digest = dao.recordDigest(atMs = 50, delivered = false, rowIds = listOf(early, late))
        assertThat(dao.forDigest(digest).map { it.id }).containsExactly(early, late, digest).inOrder()
        assertThat(dao.forDigest(digest).last().deliveredMs).isNull()
        assertThat(dao.heldForDigest(5)).isEmpty()
    }

    @Test
    fun mutesAreActiveUntilTheyEndOrAreUnmuted() = runTest {
        val dao = store.muteDao
        val timed = dao.insert(MuteRow(signalId = "forced_2g", mutedMs = 100, untilMs = 200, source = "notification"))
        val open = dao.insert(MuteRow(signalId = "paging", mutedMs = 50, source = "settings"))
        assertThat(dao.activeAt(150).map { it.id }).containsExactly(open, timed).inOrder()
        assertThat(dao.activeAt(250).map { it.id }).containsExactly(open)
        assertThat(dao.unmute(open, 260)).isTrue()
        assertThat(dao.activeAt(270)).isEmpty()
        assertThat(dao.unmute(99, 1)).isFalse()
        dao.observeAll().test {
            assertThat(awaitItem().map { it.id }).containsExactly(timed, open).inOrder()
        }
    }

    @Test
    fun exportAndWipeLogsAreNewestFirst() = runTest {
        val dao = store.exportLogDao
        val export = ExportRow(tsMs = 10, kind = "incident", redaction = "default", fileSha256 = "00", sizeBytes = 1)
        dao.insertExport(export)
        val newer = dao.insertExport(export.copy(tsMs = 20))
        dao.observeExports().test {
            assertThat(awaitItem().first().id).isEqualTo(newer)
        }
        dao.insertWipe(WipeLogRow(tsMs = 5, scope = "all_history"))
        val lastWipe = dao.insertWipe(WipeLogRow(tsMs = 6, scope = "incidents"))
        assertThat(dao.wipes().first().id).isEqualTo(lastWipe)
    }

    @Test
    fun replayRunsListUnfinishedOldestFirst() = runTest {
        val replay = store.replayDao
        val running = replay.insertRun(replayRun(10, ReplayState.RUNNING))
        val queued = replay.insertRun(replayRun(5, ReplayState.QUEUED))
        replay.insertRun(replayRun(1, ReplayState.COMPLETE))
        assertThat(replay.unfinished().map { it.id }).containsExactly(queued, running).inOrder()
        replay.observeRun(running).test {
            assertThat(awaitItem()?.state).isEqualTo(ReplayState.RUNNING)
            replay.updateRun(checkNotNull(replay.run(running)).copy(state = ReplayState.COMPLETE, finishedMs = 20))
            assertThat(awaitItem()?.finishedMs).isEqualTo(20)
        }
        assertThat(replay.updateRun(replayRun(1, ReplayState.QUEUED).copy(id = 99))).isFalse()
    }

    @Test
    fun deleteRunRemovesItsFindingsAndResults() = runTest {
        val replay = store.replayDao
        val runId = replay.insertRun(replayRun(10, ReplayState.COMPLETE))
        val live = store.findingDao.insertFinding(finding(1))
        val replayed = store.findingDao.insertFinding(finding(2, replayRunId = runId))
        store.corpusDao.upsertResults(
            listOf(CorpusResultRow(runId = runId, analyzerId = "network_downgrade", analyzerVersion = 1, tp = 1, fp = 0, fn = 0)),
        )
        assertThat(replay.deleteRun(runId)).isTrue()
        assertThat(store.findingDao.finding(replayed)).isNull()
        assertThat(store.findingDao.finding(live)).isNotNull()
        assertThat(store.corpusDao.results(runId)).isEmpty()
        assertThat(replay.run(runId)).isNull()
        assertThat(replay.deleteRun(runId)).isFalse()
    }

    @Test
    fun corpusIgnoresDuplicateTracesAndReplacesResults() = runTest {
        val dao = store.corpusDao
        val trace = CorpusTraceRow(name = "downgrade", origin = "bundled", fileName = "t.enc", sha256 = "aa", labels = "[]", importedMs = 0)
        val id = dao.insertTrace(trace)
        assertThat(dao.insertTrace(trace.copy(name = "again"))).isEqualTo(-1L)
        assertThat(dao.traceBySha256("aa")?.id).isEqualTo(id)
        assertThat(dao.deleteTrace(id)).isTrue()
        assertThat(dao.deleteTrace(id)).isFalse()
        val runId = store.replayDao.insertRun(replayRun(0, ReplayState.COMPLETE))
        val result = CorpusResultRow(runId = runId, analyzerId = "b", analyzerVersion = 1, tp = 1, fp = 0, fn = 0)
        dao.upsertResults(listOf(result, result.copy(analyzerId = "a"), result.copy(tp = 2)))
        assertThat(dao.results(runId).map { it.analyzerId to it.tp }).containsExactly("a" to 1, "b" to 2).inOrder()
        assertFailsWith<IllegalArgumentException> { dao.upsertResults(listOf(result.copy(runId = 99))) }
    }

    @Test
    fun researchAuditNeedsAnExistingJournalTransaction() = runTest {
        val audit = store.researchAuditDao
        val write = ResearchAuditRow(tsMs = 2, tool = "efs_browser", action = "write", isWrite = true, journalTxn = "1")
        assertFailsWith<IllegalArgumentException> { audit.insert(write) }
        store.journalDao.begin(journal("1", begunMs = 0))
        audit.insert(write)
        audit.insert(ResearchAuditRow(tsMs = 1, tool = "efs_browser", action = "read", isWrite = false))
        assertThat(audit.between(0, 10).map { it.tsMs }).containsExactly(1L, 2L).inOrder()
        audit.observeRecent(1).test {
            assertThat(awaitItem().single().action).isEqualTo("write")
        }
    }
}

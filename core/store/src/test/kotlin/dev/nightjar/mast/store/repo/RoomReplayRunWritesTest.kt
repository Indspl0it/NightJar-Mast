package dev.nightjar.mast.store.repo

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.api.FindingRow
import dev.nightjar.mast.store.api.ReplayRunRow
import dev.nightjar.mast.store.api.ReplayRunWrite
import dev.nightjar.mast.store.api.ReplayState
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomReplayRunWritesTest {
    private lateinit var db: NightJarDatabase
    private lateinit var writes: RoomReplayRunWrites

    @Before
    fun setUp() {
        db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
        writes = RoomReplayRunWrites(db)
    }

    @After
    fun tearDown() = db.close()

    private suspend fun insertRun(state: String = ReplayState.RUNNING): ReplayRunRow {
        val row = ReplayRunRow(createdMs = 100, source = "recorder", analyzers = "[]", state = state)
        return row.copy(id = db.replayDao().insertRun(row))
    }

    private fun findingRow(ts: Long) = FindingRow(
        analyzerId = "null_cipher",
        analyzerVersion = 1,
        analyzerOrigin = "bundled",
        signalId = "null_security",
        severity = "HIGH",
        strength = "strong",
        reasonKey = "null_security",
        tsMs = ts,
        gatesEvaluated = "[]",
    )

    @Test
    fun `a commit in an expected state writes the findings and the run in one go`() = runTest {
        val run = insertRun()
        val next = run.copy(summary = "{}")

        val result = writes.commitSegment(next, listOf(findingRow(1), findingRow(2)), setOf(ReplayState.RUNNING))

        assertThat(result).isEqualTo(ReplayRunWrite.Done)
        assertThat(db.replayDao().run(run.id)?.summary).isEqualTo("{}")
        val stored = db.findingDao().findingsForReplay(run.id)
        assertThat(stored.map { it.tsMs }).containsExactly(1L, 2L)
        assertThat(stored.all { it.incidentId == null && it.replayRunId == run.id }).isTrue()
    }

    @Test
    fun `a commit after a cancel writes nothing and reports the stored state`() = runTest {
        val run = insertRun(ReplayState.CANCELLED)

        val result = writes.commitSegment(run.copy(summary = "{}"), listOf(findingRow(1)), setOf(ReplayState.RUNNING))

        assertThat(result).isEqualTo(ReplayRunWrite.Conflict(ReplayState.CANCELLED))
        assertThat(db.replayDao().run(run.id)?.summary).isNull()
        assertThat(db.findingDao().findingsForReplay(run.id)).isEmpty()
    }

    @Test
    fun `a write for a run that does not exist is missing`() = runTest {
        val ghost = ReplayRunRow(id = 77, createdMs = 1, source = "recorder", analyzers = "[]", state = ReplayState.RUNNING)
        assertThat(writes.replaceIf(ghost, setOf(ReplayState.RUNNING))).isEqualTo(ReplayRunWrite.Missing)
        assertThat(writes.commitSegment(ghost, listOf(findingRow(1)), setOf(ReplayState.RUNNING))).isEqualTo(ReplayRunWrite.Missing)
    }

    @Test
    fun `replaceIf changes the row only from an expected state`() = runTest {
        val run = insertRun(ReplayState.QUEUED)

        assertThat(writes.replaceIf(run.copy(state = ReplayState.RUNNING), setOf(ReplayState.QUEUED))).isEqualTo(ReplayRunWrite.Done)
        assertThat(writes.replaceIf(run.copy(state = ReplayState.COMPLETE), setOf(ReplayState.QUEUED)))
            .isEqualTo(ReplayRunWrite.Conflict(ReplayState.RUNNING))
        assertThat(db.replayDao().run(run.id)?.state).isEqualTo(ReplayState.RUNNING)
    }
}

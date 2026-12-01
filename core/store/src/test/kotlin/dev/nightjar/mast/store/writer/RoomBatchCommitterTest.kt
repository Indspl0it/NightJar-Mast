package dev.nightjar.mast.store.writer

import android.database.sqlite.SQLiteConstraintException
import dev.nightjar.mast.store.api.QueuedRow
import dev.nightjar.mast.store.api.event
import dev.nightjar.mast.store.api.fix
import dev.nightjar.mast.store.api.neighbours
import dev.nightjar.mast.store.api.sample
import dev.nightjar.mast.store.api.sim
import dev.nightjar.mast.store.crypto.RecordingHealthSink
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomBatchCommitterTest {
    private val db = NightJarDatabase.buildInMemory(RuntimeEnvironment.getApplication())
    private val committer = RoomBatchCommitter(db)

    @After
    fun closeDatabase() {
        db.close()
    }

    @Test
    fun aMixedBatchWritesEveryRowToItsTable() = runTest {
        val simId = db.eventDao().upsertSim(sim())
        committer.commit(
            listOf(
                QueuedRow.Event(event(seq = 1, tsMs = 100, simId = simId)),
                QueuedRow.Sample(sample(tsMs = 110, simId = simId)),
                QueuedRow.Location(fix(tsMs = 120)),
                QueuedRow.Neighbours(neighbours(tsMs = 130, simId = simId)),
                QueuedRow.Event(event(seq = 2, tsMs = 140, simId = simId)),
            ),
        )
        assertEquals(listOf(100L, 140L), db.eventDao().eventsBetween(0, Long.MAX_VALUE).map { it.tsMs })
        assertEquals(1, db.sampleDao().samples(simId, 0, Long.MAX_VALUE).size)
        assertEquals(1, db.locationDao().fixes(0, Long.MAX_VALUE).size)
        assertEquals(1, db.sampleDao().neighbourReports(simId, 0, Long.MAX_VALUE).size)
    }

    @Test
    fun aBatchWithOneBadRowWritesNothing() = runTest {
        // The sample names a SIM that does not exist, so the whole transaction rolls back.
        assertFailsWith<SQLiteConstraintException> {
            committer.commit(
                listOf(
                    QueuedRow.Event(event(seq = 1, tsMs = 100)),
                    QueuedRow.Location(fix(tsMs = 120)),
                    QueuedRow.Sample(sample(tsMs = 110, simId = 999)),
                ),
            )
        }
        assertTrue(db.eventDao().eventsBetween(0, Long.MAX_VALUE).isEmpty())
        assertTrue(db.locationDao().fixes(0, Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun anEmptyBatchWritesNothing() = runTest {
        committer.commit(emptyList())
        assertTrue(db.eventDao().eventsBetween(0, Long.MAX_VALUE).isEmpty())
    }

    @Test
    fun theWriterKeepsGoodRowsAndRejectsOnlyTheRowTheDatabaseRefuses() = runTest {
        // The writer times each commit on the dispatcher of its caller and its scope. Room commits on
        // its own threads in real time, so on virtual test time every commit would time out at once.
        // The writer and the flush therefore run on a real dispatcher.
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withContext(Dispatchers.Default) {
                val health = RecordingHealthSink()
                val writer = StoreBatchingWriter(committer, health, writerScope)
                val simId = db.eventDao().upsertSim(sim())
                writer.offer(QueuedRow.Event(event(seq = 1, tsMs = 100, simId = simId)))
                writer.offer(QueuedRow.Sample(sample(tsMs = 110, simId = 999)))
                writer.offer(QueuedRow.Sample(sample(tsMs = 120, simId = simId)))
                writer.flush()

                assertEquals(1, db.eventDao().eventsBetween(0, Long.MAX_VALUE).size)
                assertEquals(listOf(120L), db.sampleDao().samples(simId, 0, Long.MAX_VALUE).map { it.tsMs })
                assertEquals(1L, writer.stats.rejected)
                assertEquals(2L, writer.stats.committed)
                assertTrue(health.states().isEmpty())
                writer.close()
            }
        } finally {
            writerScope.cancel()
        }
        assertTrue(StoreBatchingWriter.isConstraintFailure(SQLiteConstraintException("FOREIGN KEY constraint failed")))
    }
}
